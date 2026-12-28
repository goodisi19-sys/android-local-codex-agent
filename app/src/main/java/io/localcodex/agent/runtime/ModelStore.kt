package io.localcodex.agent.runtime

import java.io.File
import java.net.URL
import java.net.HttpURLConnection
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption

data class ModelSpec(val id: String, val filename: String, val source: String, val expectedBytes: Long, val sha256: String)
object ModelCatalog {
    val qwen15b = ModelSpec("qwen2.5-1.5b-instruct-q4_k_m", "qwen2.5-1.5b-instruct-q4_k_m.gguf",
        "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/dd26da440ef0330c47919d1ecae0966d24022222/qwen2.5-1.5b-instruct-q4_k_m.gguf",
        1117320736L, "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e")
    val models = listOf(qwen15b)
}

/** App-owned storage; call download only after user initiates it, on an IO worker. */
class ModelStore(private val directory: File) {
    @Synchronized fun verifiedModel(spec: ModelSpec): File? {
        validateSpec(spec)
        val target = File(directory, spec.filename)
        return target.takeIf { it.isFile && it.length() == spec.expectedBytes && sha256(it) == spec.sha256 }
    }
    @Synchronized fun download(spec: ModelSpec, cancelled: () -> Boolean = { false }, onProgress: (Long, Long) -> Unit = { _, _ -> }): File {
        check(!cancelled()) { "Download cancelled" }
        validateSpec(spec)
        verifiedModel(spec)?.let { return it }
        check(directory.exists() || directory.mkdirs()) { "Cannot create model directory" }
        check(directory.usableSpace > spec.expectedBytes + 64_000_000L) { "Insufficient free space" }
        val temp = File.createTempFile("model-", ".part", directory)
        try {
            var url = URL(spec.source)
            var connection: HttpURLConnection? = null
            try {
                for (redirect in 0 until 6) {
                    check(!cancelled()) { "Download cancelled" }
                    val h = url.host.lowercase()
                    check(url.protocol == "https" && url.userInfo == null && url.port in setOf(-1,443) && url.ref == null && (h == "huggingface.co" || h.endsWith(".huggingface.co") || h.endsWith(".hf.co"))) { "Untrusted model download destination" }
                    val conn = url.openConnection() as HttpURLConnection
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = 15000
                    conn.readTimeout = 45000
                    val status = conn.responseCode
                    if (status in 300..399) {
                        val next = conn.getHeaderField("Location") ?: error("Missing redirect")
                        conn.disconnect(); url = URL(url, next)
                    } else {
                        connection = conn
                        check(status == 200) { "Model download HTTP error $status" }
                        break
                    }
                }
                val conn = connection ?: error("Too many redirects")
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                conn.inputStream.use { input -> temp.outputStream().buffered().use { output ->
                    val buffer = ByteArray(128 * 1024)
                    while (true) {
                        check(!cancelled()) { "Download cancelled" }
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        check(total <= spec.expectedBytes) { "Download exceeds expected size" }
                        digest.update(buffer, 0, n); output.write(buffer, 0, n)
                        onProgress(total, spec.expectedBytes)
                    }
                } }
                check(total == spec.expectedBytes) { "Incorrect model size" }
                check(digest.digest().hex() == spec.sha256) { "Model SHA-256 mismatch" }
            } finally { connection?.disconnect() }
            check(!cancelled()) { "Download cancelled" }
            val target = File(directory, spec.filename)
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return target
        } finally { temp.delete() }
    }
    private fun validateSpec(spec: ModelSpec) { require(spec in ModelCatalog.models) { "Unknown model catalog entry" } }
    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(128 * 1024)
            while (true) { val n = input.read(bytes); if (n < 0) break; digest.update(bytes, 0, n) }
        }
        return digest.digest().hex()
    }
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
}
