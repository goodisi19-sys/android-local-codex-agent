package io.localcodex.agent.github

import java.nio.file.Files
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class SnapshotImporterTest{
    private val repo=RepoRef("owner","repo")
    private val a="a".repeat(40)
    private val b="b".repeat(40)
    private val tree="c".repeat(40)
    private fun blob(bytes:ByteArray)=MessageDigest.getInstance("SHA-1").run{
        update("blob ${bytes.size}\u0000".toByteArray());digest(bytes).joinToString(""){"%02x".format(it)}
    }
    private data class Entry(val path:String,val bytes:ByteArray,val mode:String="100644",val type:String="blob"){
        fun json(sha:String)="""{"path":"$path","mode":"$mode","type":"$type","sha":"$sha","size":${bytes.size}}"""
    }
    private inner class Transport:GitHubTransport {
        var head=a
        var entries=listOf(Entry("src/main.kt","first".toByteArray()),Entry("README.md","read".toByteArray()),
            Entry(".env","do not request".toByteArray()),Entry("secrets.json","never".toByteArray()),
            Entry("symlink","target".toByteArray(),"120000"),Entry("submodule",byteArrayOf(),"160000","commit"),
            Entry("pic.png",byteArrayOf(0,-1)),Entry("config.txt","password=synthetic-secret".toByteArray()))
        var truncated=false;var corrupt=false
        var calls=mutableListOf<String>()
        override fun execute(request:GitHubRequest):GitHubResponse {
            check(request.method=="GET")
            val url=URI(request.url);val p=url.path
            calls+=p
            val text=when{
                p.endsWith("/git/ref/heads/dev")->"""{"ref":"refs/heads/dev","object":{"type":"commit","sha":"$head"}}"""
                p.endsWith("/git/commits/$head")->"""{"sha":"$head","tree":{"sha":"$tree"}}"""
                p.endsWith("/git/trees/$tree")->"""{"sha":"$tree","truncated":$truncated,"tree":[${entries.joinToString(","){it.json(blob(it.bytes))}}]}"""
                p.contains("/contents/")->{
                    check(url.query=="ref=$head")
                    val e=entries.single{it.path==p.substringAfter("/contents/")}
                    val bytes=if(corrupt)"bad".toByteArray() else e.bytes
                    """{"type":"file","encoding":"base64","path":"${e.path}","sha":"${blob(e.bytes)}","content":"${Base64.getEncoder().encodeToString(bytes)}"}"""
                }
                else->error("unexpected")
            }
            return GitHubResponse(200,emptyMap(),text.toByteArray())
        }
    }
    private fun withWorkspace(block:(File,Transport,GitHubClient)->Unit){
        val parent=Files.createTempDirectory("snapshot-test").toFile()
        try {
            val root=File(parent,"workspace").apply{mkdir()}
            val transport=Transport()
            val client=GitHubClient(GitHubTokenProvider{"ghp_abcdefghijklmnopqrstuvwxyz123456"},transport)
            block(root,transport,client)
        }finally{parent.deleteRecursively()}
    }
    private fun noStage(root:File)=root.parentFile.listFiles()!!.none{it.name.startsWith(".repo-stage-")}
    @Test fun importRequiresConfirmationAndVerifiesExactBytes(){
        withWorkspace{root,t,c->
            File(root,"README.md").writeText("local user file")
            val importer=SnapshotImporter(c,root)
            val p=importer.prepare(repo,"dev")
            assertEquals(4,p.plannedFiles);assertEquals(2,p.omittedPaths);assertEquals(2,p.omittedModes)
            assertFalse(File(root,p.relativeDirectory).exists())
            assertFalse(t.calls.any{it.contains("/contents/")})
            val receipt=importer.confirm(p.token)
            val folder=File(root,receipt.relativeDirectory)
            assertEquals(2,receipt.files);assertEquals(2,receipt.omittedContent)
            assertEquals("first",File(folder,"src/main.kt").readText())
            assertEquals("read",File(folder,"README.md").readText())
            assertEquals("local user file",File(root,"README.md").readText())
            assertFalse(folder.resolve(".env").exists())
            assertFalse(folder.resolve("config.txt").exists())
            assertFalse(t.calls.any{it.endsWith("/.env")||it.endsWith("/secrets.json")||it.endsWith("/symlink")||it.endsWith("/submodule")})
            assertTrue(noStage(root))
            assertThrows(IllegalArgumentException::class.java){importer.confirm(p.token)}
        }
    }
    @Test fun updatedSnapshotKeepsOldEditsAndComparesCommittedManifest(){
        withWorkspace{root,t,c->
            val oldImporter=SnapshotImporter(c,root)
            val old=oldImporter.confirm(oldImporter.prepare(repo,"dev").token)
            val oldText=File(root,old.relativeDirectory+"/src/main.kt")
            oldText.writeText("my edit")
            t.head=b;t.entries=listOf(Entry("src/main.kt","second".toByteArray()),Entry("new.txt","new".toByteArray()))
            val restarted=SnapshotImporter(c,root)
            val p=restarted.prepare(repo,"dev",old.relativeDirectory)
            assertEquals(SnapshotComparison(1,1,1,0),p.comparison)
            val new=restarted.confirm(p.token)
            assertNotEquals(old.relativeDirectory,new.relativeDirectory)
            assertEquals(p.comparison,new.comparison)
            assertEquals("my edit",oldText.readText())
            assertEquals("second",File(root,new.relativeDirectory+"/src/main.kt").readText())
        }
    }
    @Test fun corruptBlobAndCancellationNeverPublish(){
        withWorkspace{root,t,c->
            val importer=SnapshotImporter(c,root)
            val p=importer.prepare(repo,"dev")
            t.corrupt=true
            assertThrows(IllegalArgumentException::class.java){importer.confirm(p.token)}
            assertFalse(File(root,p.relativeDirectory).exists());assertTrue(noStage(root))
            t.corrupt=false
            val q=importer.prepare(repo,"dev")
            val before=t.calls.size
            assertThrows(IllegalStateException::class.java){importer.confirm(q.token){t.calls.size>before+1}}
            assertFalse(File(root,q.relativeDirectory).exists());assertTrue(noStage(root))
        }
    }
    @Test fun expiredChangedTruncatedAndBudgetDenied(){
        withWorkspace{root,t,c->
            var now=0L
            val importer=SnapshotImporter(c,root,nowMs={now})
            val p=importer.prepare(repo,"dev");now=120001
            assertThrows(IllegalArgumentException::class.java){importer.confirm(p.token)}
            val q=importer.prepare(repo,"dev");t.head=b
            assertThrows(IllegalArgumentException::class.java){importer.confirm(q.token)}
            t.truncated=true
            assertThrows(IllegalArgumentException::class.java){importer.prepare(repo,"dev")}
            t.truncated=false
            val bounded=SnapshotImporter(c,root,SnapshotLimits(maxFiles=1))
            assertThrows(IllegalArgumentException::class.java){bounded.prepare(repo,"dev")}
            assertFalse(File(root,"repo-snapshots").exists());assertTrue(noStage(root))
        }
    }
    @Test fun unsafePathConflictAndLocalSymlinkDenied(){
        withWorkspace{root,t,c->
            val importer=SnapshotImporter(c,root)
            val orig=t.entries
            t.entries=orig+Entry("../escape","bad".toByteArray())
            assertThrows(IllegalArgumentException::class.java){importer.prepare(repo,"dev")}
            t.entries=orig+Entry("README.md/child","collision".toByteArray())
            assertThrows(IllegalArgumentException::class.java){importer.prepare(repo,"dev")}
            t.entries=orig
            val p=importer.prepare(repo,"dev")
            val outside=File(root.parentFile,"outside").apply{mkdir()}
            Files.createSymbolicLink(File(root,"repo-snapshots").toPath(),outside.toPath())
            assertThrows(IllegalArgumentException::class.java){importer.confirm(p.token)}
            assertTrue(outside.listFiles()!!.isEmpty());assertTrue(noStage(root))
        }
    }
}
