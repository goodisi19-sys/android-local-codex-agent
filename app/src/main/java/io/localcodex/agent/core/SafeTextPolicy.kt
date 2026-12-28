package io.localcodex.agent.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption

/** Shared gate for model-facing text reads. Secret-shaped redaction is best-effort;
 * protected key documents and non-text input are rejected completely. */
internal object SafeTextPolicy {
    private val privateKeyMarker=Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----",RegexOption.IGNORE_CASE)

    data class ReadText(val text:String,val unchanged:Boolean)
    private fun decodedRead(bytes:ByteArray):ReadText {
        val decoded=Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
        val sanitized=sanitize(decoded)
        return ReadText(sanitized,sanitized==decoded)
    }
    fun fromBytes(bytes:ByteArray):String=decodedRead(bytes).text
    fun sanitize(text:String):String {
        require(!privateKeyMarker.containsMatchIn(text)) {"Protected key document cannot be read"}
        require(text.none{it.isISOControl() && it !in setOf('\n','\r','\t')}) {"Non-text file cannot be read"}
        return SecretRedactor.redact(text.map{ if(it.code in 0x202a..0x202e || it.code in 0x2066..0x2069) ' ' else it }.joinToString(""))
    }
    fun read(file:File,maxBytes:Long):String=readResult(file,maxBytes).text
    fun readResult(file:File,maxBytes:Long):ReadText = decodedRead(readBytes(file,maxBytes) { false })
    /** Range coordinates are valid only for unchanged safe text. Hash the exact same bounded byte snapshot. */
    fun readRangeSnapshot(file:File,maxBytes:Long,cancelled:()->Boolean):Pair<String,String> {
        val bytes=readBytes(file,maxBytes,cancelled)
        val decoded=decodedRead(bytes)
        require(decoded.unchanged) { "Range cannot expose redacted or transformed file data" }
        val sha=java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){ "%02x".format(it) }
        return decoded.text to sha
    }
    private fun readBytes(file:File,maxBytes:Long,cancelled:()->Boolean):ByteArray {
        require(maxBytes in 1..16_000_000L)
        val output=ByteArrayOutputStream()
        Files.newInputStream(file.toPath(),StandardOpenOption.READ,LinkOption.NOFOLLOW_LINKS).use { input ->
            val buffer=ByteArray(8192)
            while(true) {
                check(!cancelled() && !Thread.currentThread().isInterrupted){"Read cancelled"}
                val n=input.read(buffer)
                if(n<0)break
                require(output.size().toLong()+n<=maxBytes) {"File exceeds read limit"}
                output.write(buffer,0,n)
            }
        }
        return output.toByteArray()
    }
}
