package io.localcodex.agent.github

import io.localcodex.agent.core.SafeTextPolicy
import io.localcodex.agent.core.SecretRedactor
import io.localcodex.agent.core.WorkspacePathPolicy
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.nio.charset.CodingErrorAction
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.Collections

data class SnapshotLimits(val maxFiles:Int=250,val maxFileBytes:Long=1_000_000L,val maxTotalBytes:Long=16_000_000L,
                          val maxTreeEntries:Int=5000) {
    init { require(maxFiles in 1..500 && maxFileBytes in 1..1_000_000L && maxTotalBytes in 1..32_000_000L && maxTreeEntries in 1..10000) }
}
internal object SnapshotPaths {
    fun structural(path:String):Boolean {
        val parts=path.split('/')
        return path.length in 1..384 && parts.size<=12 && parts.all{part->
            part.isNotBlank() && part !in setOf(".","..") && part.toByteArray().size<=100 &&
                !part.contains('\\') && !part.contains(':') && part.none{it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069 || it.code in setOf(0x200b,0x200c,0x200d,0xfeff)}
        }
    }
    fun allowed(path:String)=structural(path) && isModelReadablePath(path) && path.split('/').all(WorkspacePathPolicy::allowedPart) &&
        SecretRedactor.redact(path)==path
}
internal data class SnapshotTree(val sha:String,val files:List<GitHubTreeEntry>,val omittedPaths:Int,val omittedModes:Int,val omittedSizes:Int)
data class SnapshotComparison(val added:Int,val changed:Int,val removed:Int,val unchanged:Int)
data class SnapshotPreview(val token:String,val repo:RepoRef,val branch:String,val headSha:String,val relativeDirectory:String,
    val plannedFiles:Int,val plannedBytes:Long,val omittedPaths:Int,val omittedModes:Int,val omittedSizes:Int,
    val comparison:SnapshotComparison?)
data class SnapshotReceipt(val repo:RepoRef,val branch:String,val headSha:String,val relativeDirectory:String,
    val files:Int,val bytes:Long,val omittedPaths:Int,val omittedModes:Int,val omittedSizes:Int,val omittedContent:Int,
    val comparison:SnapshotComparison?)

/** Only the trusted host calls prepare then confirms the exact preview. No write REST endpoints.
 * Copies only reviewable UTF-8 bytes from verified regular Git blobs. Old snapshots and user edits remain untouched.
 * Comparison is against the prior imported remote manifest, not against mutable local files.
 */
class SnapshotImporter(private val client:GitHubClient,workspace:File,private val limits:SnapshotLimits=SnapshotLimits(),
                       private val nowMs:()->Long={System.nanoTime()/1_000_000L}){
    private val root=workspace.canonicalFile.toPath()
    private val stagingParent=checkNotNull(root.parent)
    private var pending:Pending?=null
    private data class Baseline(val repo:RepoRef,val branch:String,val sha:String,val files:Map<String,String>)
    private data class Pending(val preview:SnapshotPreview,val files:List<GitHubTreeEntry>,val baseline:Baseline?,val expires:Long)
    init { require(!Files.isSymbolicLink(workspace.toPath()));ensureDirectory(root);ensureDirectory(stagingParent) }

    @Synchronized fun prepare(repo:RepoRef,branch:String,baselineDirectory:String?=null,cancelled:()->Boolean={false}):SnapshotPreview {
        pending=null
        checkActive(cancelled)
        val baseline=baselineDirectory?.let(::readBaseline)
        require(baseline==null || baseline.repo==repo && baseline.branch==branch){"Snapshot baseline belongs to another repo or branch"}
        val tree=client.snapshotTree(repo,branch,limits)
        checkActive(cancelled)
        require(tree.files.isNotEmpty()){"No eligible regular files"}
        val id=UUID.randomUUID().toString()
        val relative="repo-snapshots/$id"
        val preview=SnapshotPreview(UUID.randomUUID().toString(),repo,branch,tree.sha,relative,
            tree.files.size,tree.files.sumOf{it.sizeBytes},tree.omittedPaths,tree.omittedModes,tree.omittedSizes,
            baseline?.let{compare(it.files,tree.files.associate{f->f.path to f.sha})})
        pending=Pending(preview,Collections.unmodifiableList(ArrayList(tree.files)),baseline,nowMs()+120_000L)
        return preview
    }
    @Synchronized fun reject(token:String){if(pending?.preview?.token==token)pending=null}

    @Synchronized fun confirm(token:String,cancelled:()->Boolean={false}):SnapshotReceipt {
        val p=pending
        require(p!=null && p.preview.token==token){"Missing exact snapshot confirmation"}
        pending=null
        require(nowMs()<p.expires){"Snapshot confirmation expired"}
        val v=p.preview
        checkActive(cancelled)
        ensureDirectory(root);ensureDirectory(stagingParent)
        require(client.branchHeadSha(v.repo,v.branch).sha==v.headSha){"Branch changed; obtain fresh preview"}
        val bucket=root.resolve("repo-snapshots")
        if(Files.notExists(bucket,NOFOLLOW_LINKS))Files.createDirectory(bucket)
        ensureDirectory(bucket)
        val target=root.resolve(v.relativeDirectory)
        require(target.parent==bucket && Files.notExists(target,NOFOLLOW_LINKS)){"Snapshot destination already exists"}
        // Staging is a private sibling, outside the agent workspace's reachable tree.
        val stage=Files.createTempDirectory(stagingParent,".repo-stage-")
        val kept=linkedMapOf<String,String>()
        var bytes=0L;var omitted=0
        try{
            for(entry in p.files){
                checkActive(cancelled)
                val file=client.file(v.repo,entry.path,v.headSha)
                require(file.path==entry.path && file.sha==entry.sha && file.bytes.size.toLong()==entry.sizeBytes &&
                    blobSha(file.bytes)==entry.sha){"Snapshot blob identity mismatch"}
                checkActive(cancelled)
                if(!reviewable(file.bytes)){omitted++;continue}
                val output=regularDestination(stage,entry.path)
                Files.newOutputStream(output,CREATE_NEW,WRITE).use{it.write(file.bytes)}
                kept[entry.path]=entry.sha
                bytes+=entry.sizeBytes
            }
            require(kept.isNotEmpty()){"No reviewable text files"}
            writeBaseline(stage.resolve(META),Baseline(v.repo,v.branch,v.headSha,kept))
            val comparison=p.baseline?.let{compare(it.files,kept)}
            checkActive(cancelled)
            require(client.branchHeadSha(v.repo,v.branch).sha==v.headSha){"Branch changed while importing; obtain fresh preview"}
            checkActive(cancelled)
            ensureDirectory(bucket)
            require(Files.notExists(target,NOFOLLOW_LINKS)){"Snapshot destination changed"}
            // ATOMIC_MOVE must be supported. No fallback to a partially published directory.
            Files.move(stage,target,ATOMIC_MOVE)
            return SnapshotReceipt(v.repo,v.branch,v.headSha,v.relativeDirectory,kept.size,bytes,v.omittedPaths,v.omittedModes,v.omittedSizes,omitted,comparison)
        }finally{
            // The unique stage contains only files created by this import, never user files.
            if(Files.exists(stage,NOFOLLOW_LINKS))Files.walk(stage).use{paths->paths.sorted(Comparator.reverseOrder()).forEach{Files.deleteIfExists(it)}}
        }
    }

    private fun regularDestination(stage:Path,relative:String):Path {
        require(SnapshotPaths.allowed(relative))
        var dir=stage
        val parts=relative.split('/')
        for(part in parts.dropLast(1)){
            dir=dir.resolve(part)
            if(Files.notExists(dir,NOFOLLOW_LINKS))Files.createDirectory(dir)
            ensureDirectory(dir)
        }
        return dir.resolve(parts.last()).also{require(it.startsWith(stage) && Files.notExists(it,NOFOLLOW_LINKS))}
    }
    private fun ensureDirectory(path:Path){
        require(Files.isDirectory(path,NOFOLLOW_LINKS) && !Files.isSymbolicLink(path) &&
            path.toRealPath()==path.toAbsolutePath().normalize()){"Unsafe snapshot directory"}
    }
    private fun checkActive(cancelled:()->Boolean){check(!cancelled() && !Thread.currentThread().isInterrupted){"Snapshot import cancelled"}}
    private fun reviewable(bytes:ByteArray):Boolean=runCatching {
        val text=Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        SafeTextPolicy.sanitize(text)==text && !Regex("(?i)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----").containsMatchIn(text)
    }.getOrDefault(false)
    private fun blobSha(bytes:ByteArray):String=MessageDigest.getInstance("SHA-1").run{
        update("blob ${bytes.size}\u0000".toByteArray(Charsets.UTF_8));digest(bytes).joinToString(""){"%02x".format(it)}
    }
    private fun compare(old:Map<String,String>,new:Map<String,String>)=SnapshotComparison(
        new.keys.count{it !in old},new.keys.count{it in old && new[it]!=old[it]},old.keys.count{it !in new},
        new.keys.count{it in old && new[it]==old[it]})
    private fun writeBaseline(path:Path,m:Baseline){
        DataOutputStream(BufferedOutputStream(Files.newOutputStream(path,CREATE_NEW,WRITE))).use{o->
            o.writeInt(1);o.writeUTF(m.repo.owner);o.writeUTF(m.repo.name);o.writeUTF(m.branch);o.writeUTF(m.sha)
            o.writeInt(m.files.size);m.files.forEach{(path,sha)->o.writeUTF(path);o.writeUTF(sha)}
        }
    }
    private fun readBaseline(relative:String):Baseline {
        require(relative.matches(Regex("repo-snapshots/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))){"Invalid snapshot baseline"}
        val dir=root.resolve(relative)
        ensureDirectory(dir.parent);ensureDirectory(dir)
        val path=dir.resolve(META)
        require(Files.isRegularFile(path,NOFOLLOW_LINKS) && Files.size(path) in 1..1_000_000)
        return DataInputStream(BufferedInputStream(Files.newInputStream(path,NOFOLLOW_LINKS))).use{i->
            require(i.readInt()==1)
            val repo=RepoRef(i.readUTF(),i.readUTF());val branch=i.readUTF();val sha=i.readUTF()
            require(sha.matches(Regex("[0-9a-f]{40}")))
            val n=i.readInt();require(n in 1..500)
            val rows=linkedMapOf<String,String>()
            repeat(n){
                val p=i.readUTF();val s=i.readUTF()
                require(SnapshotPaths.allowed(p) && s.matches(Regex("[0-9a-f]{40}")) && rows.put(p,s)==null)
            }
            require(i.read()==-1)
            Baseline(repo,branch,sha,rows)
        }
    }
    private companion object{const val META=".localcodex-snapshot-v1"}
}
