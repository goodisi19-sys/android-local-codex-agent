package io.localcodex.agent.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Metadata-only, bounded ZIP/APK inspection. No decompression, extraction, execution,
 * manifest parsing, CRC verification, or cryptographic signature verification. */
class SafeArchiveInspector(workspace: File, private val limits: Limits = Limits()) {
    enum class Kind { ZIP, APK }
    enum class Error { INVALID_PATH, UNSAFE_FILE, TOO_LARGE, CANCELLED, TIMEOUT, INVALID_FORMAT, UNSAFE_ENTRY, DUPLICATE_ENTRY, SYMLINK_ENTRY, SUSPICIOUS_EXPANSION }
    data class Request(val relativePath: String, val kind: Kind, val digest: Boolean = false)
    data class Limits(val maxFileBytes: Long = 512L * 1024 * 1024, val maxEntries: Int = 8192,
        val maxCentralBytes: Int = 8 * 1024 * 1024, val maxExpandedBytes: Long = 1024L * 1024 * 1024,
        val maxEntryExpandedBytes: Long = 512L * 1024 * 1024, val maxRatio: Long = 250, val timeoutMs: Long = 15_000) {
        init { require(maxFileBytes in 22..(1024L*1024*1024) && maxEntries in 1..8192 && maxCentralBytes in 46..(8*1024*1024) &&
            maxExpandedBytes in 1..(2L*1024*1024*1024) && maxEntryExpandedBytes in 1..maxExpandedBytes && maxRatio in 1..1000 && timeoutMs in 1..30_000) }
    }
    data class Report(val archiveBytes: Long, val entries: Int, val declaredExpandedBytes: Long, val declaredCompressedBytes: Long,
        val androidManifestPresent: Boolean, val classesDexPresent: Boolean, val legacySignatureMetadataPresent: Boolean, val sha256: String?)
    data class Result(val ok: Boolean, val output: String, val report: Report? = null, val error: Error? = null)
    private class Rejected(val reason: Error): Exception()
    private val root=workspace.canonicalFile.also { require(it.isDirectory) }

    fun inspect(request: Request, cancelled: () -> Boolean = { false }): Result {
        val start=System.nanoTime()
        fun check() {
            if(cancelled() || Thread.currentThread().isInterrupted) throw Rejected(Error.CANCELLED)
            if((System.nanoTime()-start)/1_000_000L > limits.timeoutMs) throw Rejected(Error.TIMEOUT)
        }
        try {
            check()
            val target=try { resolve(request.relativePath) } catch (_: Exception) { throw Rejected(Error.INVALID_PATH) }
            val before=attributes(target)
            need(before.isRegularFile && !before.isSymbolicLink,Error.UNSAFE_FILE)
            val size=before.size()
            need(size >= 22,Error.INVALID_FORMAT); need(size<=limits.maxFileBytes,Error.TOO_LARGE)
            val report=FileChannel.open(target.toPath(),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS).use { ch ->
                need(ch.size()==size,Error.UNSAFE_FILE)
                fun read(at: Long,n: Int): ByteArray {
                    check(); need(at>=0 && n>=0 && at<=size-n,Error.INVALID_FORMAT)
                    val b=ByteBuffer.allocate(n)
                    var pos=at
                    while(b.hasRemaining()) { check(); val got=ch.read(b,pos); need(got>0,Error.INVALID_FORMAT); pos+=got }
                    return b.array()
                }
                val tailLen=minOf(size,65557L).toInt(); val tailStart=size-tailLen; val tail=read(tailStart,tailLen)
                val end=(tailLen-22 downTo 0).firstOrNull { u32(tail,it)==0x06054b50L && it+22+u16(tail,it+20)==tailLen }
                    ?: throw Rejected(Error.INVALID_FORMAT)
                val eocd=tailStart+end
                need(u16(tail,end+4)==0 && u16(tail,end+6)==0 && u16(tail,end+8)==u16(tail,end+10),Error.INVALID_FORMAT)
                val count=u16(tail,end+10); val cdSize=u32(tail,end+12); val cdStart=u32(tail,end+16)
                need(count!=65535 && cdSize!=0xffffffffL && cdStart!=0xffffffffL,Error.INVALID_FORMAT) // ZIP64 not supported
                need(count<=limits.maxEntries && cdSize<=limits.maxCentralBytes,Error.TOO_LARGE)
                need(cdStart+cdSize==eocd && count*46L<=cdSize,Error.INVALID_FORMAT)
                val central=read(cdStart,cdSize.toInt())
                val names=HashMap<String,Boolean>(); val ranges=ArrayList<Pair<Long,Long>>()
                var offset=0; var sumSize=0L; var sumComp=0L; var manifest=false; var dex=false; var sf=false; var cert=false
                repeat(count) {
                    check(); need(offset<=central.size-46 && u32(central,offset)==0x02014b50L,Error.INVALID_FORMAT)
                    val flags=u16(central,offset+8); val method=u16(central,offset+10); val crc=u32(central,offset+16)
                    val comp=u32(central,offset+20); val expanded=u32(central,offset+24)
                    val nameLen=u16(central,offset+28); val extraLen=u16(central,offset+30); val commentLen=u16(central,offset+32)
                    val endEntry=offset+46+nameLen+extraLen+commentLen
                    need(nameLen in 1..1024 && endEntry<=central.size && u16(central,offset+34)==0,Error.INVALID_FORMAT)
                    need(flags and 0x080e.inv()==0 && method in setOf(0,8),Error.INVALID_FORMAT) // only UTF-8, data descriptor and normal deflate options
                    if(method==0) need(flags and 6==0,Error.INVALID_FORMAT)
                    need(comp!=0xffffffffL && expanded!=0xffffffffL,Error.INVALID_FORMAT)
                    val mode=(u32(central,offset+38) ushr 16).toInt() and 0xf000
                    need(mode!=0xa000,Error.SYMLINK_ENTRY)
                    need(mode==0 || mode==0x4000 || mode==0x8000,Error.UNSAFE_ENTRY)
                    val encoded=central.copyOfRange(offset+46,offset+46+nameLen)
                    val name=decodeName(encoded,flags)
                    val directory=name.endsWith('/')
                    val normalized=validateName(name)
                    need((mode!=0x4000 || directory) && (mode!=0x8000 || !directory),Error.UNSAFE_ENTRY)
                    need(names.put(normalized,directory)==null,Error.DUPLICATE_ENTRY)
                    if(directory) need(expanded==0L,Error.UNSAFE_ENTRY)
                    need(expanded<=limits.maxEntryExpandedBytes && expanded<=limits.maxExpandedBytes-sumSize,Error.SUSPICIOUS_EXPANSION)
                    need(expanded<=comp*limits.maxRatio || (expanded==0L && comp==0L),Error.SUSPICIOUS_EXPANSION)
                    if(method==0) need(comp==expanded,Error.INVALID_FORMAT)
                    sumSize+=expanded; sumComp+=comp
                    need(sumComp<=size,Error.INVALID_FORMAT)
                    if(!directory) {
                        if(name=="AndroidManifest.xml") manifest=true
                        if(name=="classes.dex") dex=true
                        if(name.startsWith("META-INF/")) {
                            val rest=name.removePrefix("META-INF/").uppercase(Locale.ROOT)
                            if('/' !in rest && rest.endsWith(".SF")) sf=true
                            if('/' !in rest && (rest.endsWith(".RSA")||rest.endsWith(".DSA")||rest.endsWith(".EC"))) cert=true
                        }
                    }
                    checkExtra(central,offset+46+nameLen,extraLen)
                    val localAt=u32(central,offset+42)
                    need(localAt+30<=cdStart,Error.INVALID_FORMAT)
                    val local=read(localAt,30)
                    need(u32(local,0)==0x04034b50L && u16(local,6)==flags && u16(local,8)==method,Error.INVALID_FORMAT)
                    val localNameLen=u16(local,26); val localExtraLen=u16(local,28)
                    need(localNameLen==nameLen,Error.INVALID_FORMAT)
                    val dataAt=localAt+30+localNameLen+localExtraLen; var dataEnd=dataAt+comp
                    need(dataAt<=cdStart && dataEnd<=cdStart && dataEnd>=dataAt,Error.INVALID_FORMAT)
                    need(read(localAt+30,localNameLen).contentEquals(encoded),Error.INVALID_FORMAT)
                    checkExtra(read(localAt+30+localNameLen,localExtraLen),0,localExtraLen)
                    if(flags and 8==0) need(u32(local,14)==crc && u32(local,18)==comp && u32(local,22)==expanded,Error.INVALID_FORMAT)
                    else {
                        // Local values may be zero with a data descriptor. Validate descriptor rather than trusting overlap boundaries.
                        need((u32(local,14)==0L||u32(local,14)==crc) && (u32(local,18)==0L||u32(local,18)==comp) && (u32(local,22)==0L||u32(local,22)==expanded),Error.INVALID_FORMAT)
                        need(dataEnd+12<=cdStart,Error.INVALID_FORMAT)
                        val d=read(dataEnd,minOf(16L,cdStart-dataEnd).toInt())
                        val pos=if(d.size>=16 && u32(d,0)==0x08074b50L) 4 else 0
                        need(u32(d,pos)==crc && u32(d,pos+4)==comp && u32(d,pos+8)==expanded,Error.INVALID_FORMAT)
                        dataEnd+=pos+12
                    }
                    ranges.add(localAt to dataEnd); offset=endEntry
                }
                need(offset==central.size,Error.INVALID_FORMAT)
                var previous=0L
                for((from,to) in ranges.sortedBy { it.first }) { check(); need(from>=previous && to>from,Error.INVALID_FORMAT); previous=to }
                for(name in names.keys) {
                    check(); var slash=name.indexOf('/')
                    while(slash>=0) { need(names[name.substring(0,slash)]!=false,Error.UNSAFE_ENTRY); slash=name.indexOf('/',slash+1) }
                }
                if(request.kind==Kind.APK) need(manifest,Error.INVALID_FORMAT)
                val digest=if(request.digest) {
                    val md=MessageDigest.getInstance("SHA-256"); var at=0L
                    while(at<size){ check(); val n=minOf(65536L,size-at).toInt(); md.update(read(at,n)); at+=n }
                    md.digest().joinToString(""){ "%02x".format(it) }
                } else null
                need(ch.size()==size,Error.UNSAFE_FILE)
                Report(size,count,sumSize,sumComp,manifest,dex,sf&&cert,digest)
            }
            check(); val after=attributes(target)
            need(resolve(request.relativePath)==target && after.isRegularFile && !after.isSymbolicLink && before.size()==after.size() && before.fileKey()==after.fileKey() && before.lastModifiedTime()==after.lastModifiedTime(),Error.UNSAFE_FILE)
            val output=buildString {
                appendLine("Archive bytes: ${report.archiveBytes}"); appendLine("Entries: ${report.entries}")
                appendLine("Declared compressed bytes: ${report.declaredCompressedBytes}"); appendLine("Declared expanded bytes: ${report.declaredExpandedBytes}")
                if(request.kind==Kind.APK){ appendLine("AndroidManifest.xml present: ${report.androidManifestPresent}"); appendLine("classes.dex present: ${report.classesDexPresent}"); appendLine("Legacy signature metadata present: ${report.legacySignatureMetadataPresent}"); appendLine("APK cryptographic signature: NOT VERIFIED") }
                if(report.sha256!=null) appendLine("SHA-256: ${report.sha256}")
                append("Metadata only; compressed data, CRC and content NOT VERIFIED; no extraction performed.")
            }
            return Result(true,output,report)
        } catch(e:Rejected) { return failed(e.reason) }
        catch(_:Exception){ return failed(Error.UNSAFE_FILE) }
    }
    private fun resolve(relative:String):File {
        require(relative.length in 1..512 && !File(relative).isAbsolute && !relative.contains('\\'))
        val parts=relative.split('/'); require(parts.all { WorkspacePathPolicy.allowedPart(it) })
        var current=root
        parts.forEach { current=File(current,it); require(!Files.isSymbolicLink(current.toPath())) }
        val target=current.canonicalFile
        require(target!=root && target.path.startsWith(root.path+File.separator)); return target
    }
    private fun attributes(f:File)=Files.readAttributes(f.toPath(),BasicFileAttributes::class.java,LinkOption.NOFOLLOW_LINKS)
    private fun validateName(name:String):String {
        need(name.length in 1..1024 && !name.startsWith('/') && !name.startsWith('\\') && '\\' !in name && ':' !in name && name.none { it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069 },Error.UNSAFE_ENTRY)
        val cleaned=name.removeSuffix("/")
        need(cleaned.split('/').all { it.isNotBlank() && it!="." && it!=".." && !it.endsWith(' ') && !it.endsWith('.') },Error.UNSAFE_ENTRY)
        return Normalizer.normalize(cleaned,Normalizer.Form.NFC).lowercase(Locale.ROOT)
    }
    private fun decodeName(b:ByteArray,flags:Int):String {
        if(flags and 0x800==0) need(b.all { (it.toInt() and 255)<128 },Error.UNSAFE_ENTRY)
        return try { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(b)).toString() }
        catch(_:Exception){ throw Rejected(Error.UNSAFE_ENTRY) }
    }
    private fun checkExtra(bytes:ByteArray,start:Int,size:Int) {
        // ZIP extra fields can have alignment padding; reject ZIP64 and Unicode path override to avoid conflicting names.
        var p=start; val end=start+size
        while(end-p>=4){ val tag=u16(bytes,p); val len=u16(bytes,p+2); need(tag!=1 && tag!=0x7075 && p+4+len<=end,Error.INVALID_FORMAT); need(tag!=0x756e && tag!=0x000d,Error.UNSAFE_ENTRY); p+=4+len }
        need((p until end).all { bytes[it].toInt()==0 },Error.INVALID_FORMAT)
    }
    private fun need(ok:Boolean,error:Error){ if(!ok) throw Rejected(error) }
    private fun u16(b:ByteArray,i:Int)=(b[i].toInt() and 255) or ((b[i+1].toInt() and 255) shl 8)
    private fun u32(b:ByteArray,i:Int)=u16(b,i).toLong() or (u16(b,i+2).toLong() shl 16)
    private fun failed(error:Error)=Result(false,"Archive inspection declined: ${error.name}. No extraction performed.",error=error)
}
