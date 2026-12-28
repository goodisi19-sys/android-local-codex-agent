package io.localcodex.agent.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.ArrayDeque

/** Read-only discovery of explicitly scoped app-private workspace. No regex, shell, or symlink traversal. */
internal class WorkspaceDiscovery(root: File) {
    private val base = root.canonicalFile.toPath()

    fun list(directory: String, cancelled: () -> Boolean): String {
        checkCancellation(cancelled)
        val start = directoryPath(directory)
        val output = BoundedOutput()
        var visited = 0
        Files.newDirectoryStream(start).use { entries ->
            for (p in entries) {
                checkCancellation(cancelled)
                if (++visited > MAX_ENTRIES) { output.partial = true; break }
                val relative = eligiblePath(p) ?: continue
                val attr = attributes(p) ?: continue
                val label = when {
                    attr.isDirectory -> "$relative/"
                    attr.isRegularFile -> relative
                    else -> continue
                }
                if (!output.add(label)) break
            }
        }
        checkCancellation(cancelled)
        return output.finish("No visible files or directories.")
    }

    /** Literal, case-sensitive search; text files are strictly decoded UTF-8 before redaction and matching. */
    fun search(directory: String, query: String, cancelled: () -> Boolean): String {
        checkCancellation(cancelled)
        require(query.isNotBlank() && query.length <= MAX_QUERY_CHARS && query.toByteArray(Charsets.UTF_8).size <= 256 &&
            query.none { it.isISOControl() || isBidi(it) } && SecretRedactor.redact(query) == query) { "Invalid literal search query" }
        val start = directoryPath(directory)
        val queue = ArrayDeque<Pair<Path, Int>>().apply { add(start to 0) }
        val output = BoundedOutput()
        var visited = 0
        var scannedBytes = 0
        outer@ while (queue.isNotEmpty()) {
            checkCancellation(cancelled)
            val (dir, depth) = queue.removeFirst()
            if (dir != base && eligiblePath(dir) == null) continue
            if (attributes(dir)?.isDirectory != true) continue
            val entries = Files.newDirectoryStream(dir)
            try {
                for (p in entries) {
                    checkCancellation(cancelled)
                    if (++visited > MAX_ENTRIES) { output.partial = true; break@outer }
                    val relative = eligiblePath(p) ?: continue
                    val attr = attributes(p) ?: continue
                    if (attr.isDirectory) {
                        if (depth < MAX_DEPTH) queue.add(p to depth + 1) else output.partial = true
                        continue
                    }
                    if (!attr.isRegularFile || attr.size() > MAX_FILE_BYTES) { output.partial = true; continue }
                    val allowance = minOf(MAX_FILE_BYTES, MAX_SCAN_BYTES - scannedBytes)
                    if (allowance <= 0 || attr.size() > allowance) { output.partial = true; break@outer }
                    val result = readBounded(p, allowance, cancelled)
                    scannedBytes += result.bytesRead
                    val text = result.text ?: continue
                    // Drop complete private-key documents and redact credential-like assignments before matching.
                    if (Regex("-----BEGIN [A-Z ]*PRIVATE KEY-----").containsMatchIn(text)) continue
                    val safe = SecretRedactor.redact(text)
                    for ((lineIndex, line) in safe.lineSequence().withIndex()) {
                        checkCancellation(cancelled)
                        val match = line.indexOf(query)
                        if (match < 0) continue
                        val left = (match - 32).coerceAtLeast(0)
                        val right = (match + query.length + 64).coerceAtMost(line.length)
                        val fragment = (if (left > 0) "…" else "") + line.substring(left, right) +
                            (if (right < line.length) "…" else "")
                        if (!output.add("$relative:${lineIndex + 1}: $fragment")) break@outer
                    }
                    if (scannedBytes >= MAX_SCAN_BYTES) { output.partial = true; break@outer }
                }
            } finally { entries.close() }
        }
        checkCancellation(cancelled)
        return output.finish("No matches in scanned text files.")
    }

    private fun directoryPath(relative: String): Path {
        if (relative == "" || relative == ".") return base
        require(relative.length <= 512 && !relative.contains('\\') && !relative.contains(':')) { "Directory must be relative to workspace" }
        val parts = relative.split('/')
        require(parts.all { allowedPart(it) }) { "Invalid, hidden or credential directory path" }
        var result = base
        for (part in parts) {
            result = result.resolve(part)
            require(attributes(result)?.isDirectory == true) { "Invalid workspace directory" }
        }
        require(result.startsWith(base)) { "Directory escapes workspace" }
        return result
    }

    private fun eligiblePath(path: Path): String? {
        val normalized = path.toAbsolutePath().normalize()
        if (!normalized.startsWith(base) || normalized == base) return null
        val relative = base.relativize(normalized)
        val parts = relative.map { it.toString() }
        if (parts.any { !allowedPart(it) }) return null
        var candidate = base
        for (part in parts) {
            candidate = candidate.resolve(part)
            if (Files.isSymbolicLink(candidate)) return null
        }
        return parts.joinToString("/").takeIf { it.length <= 512 }
    }

    private fun allowedPart(name: String): Boolean = WorkspacePathPolicy.allowedPart(name)

    private fun attributes(path: Path): BasicFileAttributes? = try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            .takeUnless { it.isSymbolicLink }
    } catch (_: java.io.IOException) { null }

    private data class TextRead(val text: String?, val bytesRead: Int)
    private fun readBounded(path: Path, allowance: Int, cancelled: () -> Boolean): TextRead {
        if (eligiblePath(path) == null) return TextRead(null, 0)
        val out = ByteArrayOutputStream()
        try {
            Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { input ->
                val buffer = ByteArray(4096)
                while (out.size() < allowance) {
                    checkCancellation(cancelled)
                    val n = input.read(buffer, 0, minOf(buffer.size, allowance - out.size()))
                    if (n < 0) break
                    if (n > 0) out.write(buffer, 0, n)
                }
                // Refuse to search a changed/oversized file; do not read beyond the cap.
                if (attributes(path)?.size() != out.size().toLong()) return TextRead(null, out.size())
            }
            val decoded = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(out.toByteArray())).toString()
            if (decoded.any { (it.isISOControl() && it !in setOf('\n','\r','\t')) || isBidi(it) }) return TextRead(null, out.size())
            return TextRead(decoded, out.size())
        } catch (_: java.io.IOException) { return TextRead(null, out.size()) }
    }

    private class BoundedOutput {
        private val lines = mutableListOf<String>()
        private var bytes = 0
        var partial = false
        fun add(line: String): Boolean {
            val n = line.toByteArray(Charsets.UTF_8).size + 1
            if (lines.size == MAX_RESULTS || bytes + n > MAX_OUTPUT_BYTES) {
                partial = true
                return false
            }
            lines += line
            bytes += n
            return true
        }
        fun finish(empty: String): String = buildString {
            append(if (lines.isEmpty() && partial) "No results within current discovery limits." else if (lines.isEmpty()) empty else lines.joinToString("\n"))
            if (partial) append("\n[Partial results: discovery limits reached]")
        }
    }

    private fun checkCancellation(cancelled: () -> Boolean) {
        check(!cancelled() && !Thread.currentThread().isInterrupted) { "Workspace discovery cancelled" }
    }
    private fun isBidi(c: Char) = c.code in 0x202a..0x202e || c.code in 0x2066..0x2069
    private companion object {
        const val MAX_ENTRIES = 192
        const val MAX_DEPTH = 6
        const val MAX_FILE_BYTES = 64 * 1024
        const val MAX_SCAN_BYTES = 256 * 1024
        const val MAX_QUERY_CHARS = 128
        const val MAX_RESULTS = 20
        const val MAX_OUTPUT_BYTES = 600
    }
}

/** Shared segment policy for all direct and discovery workspace operations. */
internal object WorkspacePathPolicy {
    private val credentialName = Regex("(?:^|[-_.])(?:credentials?|secrets?|passwords?|api[-_]?key|access[-_]?token|refresh[-_]?token)(?:[-_.]|$)")
    fun allowedPart(name: String): Boolean {
        if (name.isBlank() || name.startsWith(".") || name.contains('\\') || name.contains(':') ||
            name.any { it.isISOControl() || isBidi(it) } || SecretRedactor.redact(name) != name) return false
        val lower = name.lowercase(java.util.Locale.ROOT)
        if (credentialName.containsMatchIn(lower)) return false
        if (lower in setOf("credentials","credential","secrets","secret","tokens","token","passwords","password",
                "ssh","keystore","local.properties","google-services.json","id_rsa","id_ed25519","id_ecdsa")) return false
        if (lower.substringBeforeLast('.') in setOf("credentials","credential","secrets","secret","tokens","token","passwords",
                "password","api_key","api-key","access_token","refresh_token","auth","id_rsa","id_ed25519","id_ecdsa")) return false
        return lower.substringAfterLast('.', "") !in setOf("pem","key","p12","pfx","jks","keystore")
    }

    private fun isBidi(c: Char) = c.code in 0x202a..0x202e || c.code in 0x2066..0x2069
}
