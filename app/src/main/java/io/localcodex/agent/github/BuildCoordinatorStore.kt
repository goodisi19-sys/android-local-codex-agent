package io.localcodex.agent.github

import java.io.*
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.UUID
import java.util.Collections

class BuildStateQuarantinedException : IllegalStateException("Build intent invalid or unavailable; new dispatch disabled")

/** One private bounded record; absent is distinct from corrupted. Atomic compare-and-set. */
class FileBuildCoordinatorStore(private val file:File):BuildCoordinatorStore {
    private val target=file.absoluteFile
    private val directory=checkNotNull(target.parentFile)
    // All Activity instances in this process share this lock. File lock also covers other processes.
    override fun load():BuildIntent?=guard{readRecord()}
    override fun compareAndSet(expected:BuildIntent?,replacement:BuildIntent):Boolean=guard{
        if(readRecord()!=expected)false else{writeRecord(replacement);true}
    }
    private fun <T> guard(block:()->T):T=synchronized(processLock){
        try {
            check(directory.isDirectory && !Files.isSymbolicLink(directory.toPath()))
            val lockFile=File(directory,"${target.name}.lock")
            check(!Files.isSymbolicLink(lockFile.toPath()))
            RandomAccessFile(lockFile,"rw").use{r->r.channel.lock().use{block()}}
        }catch(_:Exception){throw BuildStateQuarantinedException()}
    }
    private fun readRecord():BuildIntent? {
        val p=target.toPath()
        if(Files.notExists(p,LinkOption.NOFOLLOW_LINKS))return null
        check(!Files.isSymbolicLink(p) && Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS) && Files.size(p) in 1..MAX_BYTES.toLong())
        val bytes=Files.newInputStream(p,StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS).use{input->
            val result=ByteArrayOutputStream();val b=ByteArray(4096)
            while(true){val n=input.read(b);if(n<0)break;check(result.size()+n<=MAX_BYTES);result.write(b,0,n)}
            result.toByteArray()
        }
        return decode(bytes)
    }
    private fun writeRecord(i:BuildIntent){
        val bytes=encode(i)
        val tmp=Files.createTempFile(directory.toPath(),".build-intent-",".tmp")
        try{
            FileOutputStream(tmp.toFile()).use{it.write(bytes);it.fd.sync()}
            Files.move(tmp,target.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
            // Confirm directory durability too. If unavailable, caller does not receive a POST permit.
            FileChannel.open(directory.toPath(),StandardOpenOption.READ).use{it.force(true)}
        }finally{Files.deleteIfExists(tmp)}
    }
    private fun encode(i:BuildIntent):ByteArray{
        validateBuildIntent(i)
        val buffer=ByteArrayOutputStream()
        DataOutputStream(buffer).use{o->
            o.writeInt(MAGIC);o.writeInt(2)
            o.writeLong(i.taskId.mostSignificantBits);o.writeLong(i.taskId.leastSignificantBits)
            with(i.scope){o.writeUTF(repo.owner);o.writeUTF(repo.name);o.writeUTF(branch);o.writeUTF(headSha);o.writeUTF(workflow);o.writeUTF(event);writeInstant(o,notBefore);o.writeInt(priorRunIds.size);priorRunIds.sorted().forEach(o::writeLong);o.writeBoolean(correlationId!=null);correlationId?.let(o::writeUTF)}
            writeInstant(o,i.createdAt);writeInstant(o,i.expiresAt);o.writeUTF(i.state.name);o.writeUTF(i.post.name)
            o.writeByte(if(i.bound!=null)1 else 0);i.bound?.let{o.writeLong(it.id);o.writeLong(it.attempt)}
        }
        return buffer.toByteArray().also{check(it.size<=MAX_BYTES)}
    }
    private fun decode(bytes:ByteArray):BuildIntent=DataInputStream(ByteArrayInputStream(bytes)).use{i->
        check(i.readInt()==MAGIC);val version=i.readInt();check(version in 1..2)
        val id=UUID(i.readLong(),i.readLong());val repo=RepoRef(i.readUTF(),i.readUTF());val branch=i.readUTF();val sha=i.readUTF();val workflow=i.readUTF();val event=i.readUTF();val notBefore=readInstant(i)
        val count=i.readInt();check(count in 0..1024);val ids=LinkedHashSet<Long>();repeat(count){check(ids.add(i.readLong()))}
        val scope=BuildRunScope(repo,branch,sha,workflow,event,notBefore,Collections.unmodifiableSet(ids),if(version==2 && i.readBoolean())i.readUTF() else null)
        val created=readInstant(i);val expires=readInstant(i);val state=BuildIntentState.valueOf(i.readUTF());val post=DispatchOutcome.valueOf(i.readUTF())
        val bound=when(i.readUnsignedByte()){0->null;1->BoundBuildRun(i.readLong(),i.readLong());else->error("Invalid flag")}
        check(i.read()==-1);BuildIntent(id,scope,created,expires,state,post,bound)
    }
    private fun writeInstant(o:DataOutputStream,t:Instant){o.writeLong(t.epochSecond);o.writeInt(t.nano)}
    private fun readInstant(i:DataInputStream):Instant {val seconds=i.readLong();val nanos=i.readInt();check(nanos in 0..999999999);return Instant.ofEpochSecond(seconds,nanos.toLong())}
    private companion object{const val MAGIC=0x42494E54;const val MAX_BYTES=16384;val processLock=Any()}
}
