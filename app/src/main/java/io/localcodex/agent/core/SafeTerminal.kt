package io.localcodex.agent.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Narrow read-only diagnostics in one caller-supplied app-private workspace. Not a shell: no
 * command strings, arbitrary applets, Gradle/Python execution, writes, or network operations. */
class SafeTerminal(
    workspace: File,
    private val runner: Runner = ToyboxRunner,
    private val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES
) {
    enum class Operation { SHA256, COUNT_LINES, COUNT_BYTES, ZIP_INFO, APK_INFO }
    data class Request(val operation: Operation, val relativePath: String)
    data class Result(val ok: Boolean, val output: String, val exitCode: Int? = null, val error: Error? = null)
    enum class Error { INVALID_PATH, UNSAFE_FILE, TOO_LARGE, CANCELLED, TIMEOUT, PROCESS_FAILED, INVALID_OUTPUT }

    /** Test seam models process behavior; production uses only ToyboxRunner below. */
    interface Runner {
        fun run(argv: List<String>, cwd: File, input: ByteArray, timeoutMs: Long, cancelled: () -> Boolean): ProcessResult
    }
    data class ProcessResult(val exitCode: Int, val stdout: String, val timedOut: Boolean = false, val cancelled: Boolean = false)

    private val root = workspace.canonicalFile
    private val archive by lazy { SafeArchiveInspector(root) }

    init {
        require(root.isDirectory && root.exists()) { "Workspace must be an existing app-private directory" }
        require(timeoutMs in 1..30_000 && maxFileBytes in 1..(16L * 1024 * 1024))
    }

    /** Result text never contains a path or process stderr. Only a digest or a count is returned. */
    fun execute(request: Request, cancelled: () -> Boolean = { false }): Result {
        if (cancelled() || Thread.currentThread().isInterrupted) return failure(Error.CANCELLED)
        if(request.operation in setOf(Operation.ZIP_INFO,Operation.APK_INFO)){
            val kind=if(request.operation==Operation.APK_INFO) SafeArchiveInspector.Kind.APK else SafeArchiveInspector.Kind.ZIP
            val inspected=archive.inspect(SafeArchiveInspector.Request(request.relativePath,kind,digest=true),cancelled)
            return Result(inspected.ok,inspected.output,error=when(inspected.error){
                null->null
                SafeArchiveInspector.Error.CANCELLED->Error.CANCELLED
                SafeArchiveInspector.Error.TIMEOUT->Error.TIMEOUT
                SafeArchiveInspector.Error.TOO_LARGE->Error.TOO_LARGE
                SafeArchiveInspector.Error.INVALID_PATH->Error.INVALID_PATH
                else->Error.UNSAFE_FILE
            })
        }
        val target = try { resolve(request.relativePath) } catch (_: Exception) { return failure(Error.INVALID_PATH) }
        val attrs = try {
            Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) { return failure(Error.UNSAFE_FILE) }
        if (attrs.isSymbolicLink || !attrs.isRegularFile) return failure(Error.UNSAFE_FILE)
        if (attrs.size() > maxFileBytes) return failure(Error.TOO_LARGE)

        // A bounded snapshot removes the path from the child process entirely.
        val input = try {
            Files.newInputStream(target.toPath(), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS).use { stream ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    if (cancelled() || Thread.currentThread().isInterrupted) return failure(Error.CANCELLED)
                    val n = stream.read(buf, 0, minOf(buf.size.toLong(), maxFileBytes - out.size() + 1).toInt())
                    if (n < 0) break
                    if (out.size().toLong() + n > maxFileBytes) return failure(Error.TOO_LARGE)
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        } catch (_: Exception) { return failure(Error.UNSAFE_FILE) }
        val checked = try {
            if (resolve(request.relativePath) != target) return failure(Error.UNSAFE_FILE)
            Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: Exception) { return failure(Error.UNSAFE_FILE) }
        if (!sameFile(attrs, checked) || input.size.toLong() != attrs.size()) return failure(Error.UNSAFE_FILE)
        val argv = when (request.operation) {
            Operation.SHA256 -> listOf(TOYBOX, "sha256sum")
            Operation.COUNT_LINES -> listOf(TOYBOX, "wc", "-l")
            Operation.COUNT_BYTES -> listOf(TOYBOX, "wc", "-c")
            Operation.ZIP_INFO,Operation.APK_INFO -> error("Archive operation must not invoke Toybox")
        }
        val proc = try { runner.run(argv, root, input, timeoutMs, cancelled) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); return failure(Error.CANCELLED) }
            catch (_: Exception) { return failure(Error.PROCESS_FAILED) }
        if (proc.cancelled || cancelled() || Thread.currentThread().isInterrupted) return failure(Error.CANCELLED)
        if (proc.timedOut) return failure(Error.TIMEOUT)
        if (proc.exitCode != 0) return failure(Error.PROCESS_FAILED, proc.exitCode)
        // Recheck identity/type/size after the child exits. Do not expose raw output or path.
        val after = try {
            if (resolve(request.relativePath) != target) return failure(Error.UNSAFE_FILE)
            Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        }
            catch (_: Exception) { return failure(Error.UNSAFE_FILE) }
        if (!sameFile(attrs, after)) return failure(Error.UNSAFE_FILE)

        val line = proc.stdout.removeSuffix("\n").removeSuffix("\r")
        if (line.any { it == '\n' || it == '\r' }) return failure(Error.INVALID_OUTPUT, proc.exitCode)
        return when (request.operation) {
            Operation.SHA256 -> {
                val hash = Regex("^([a-fA-F0-9]{64})(?:[ \\t]+-)?$").matchEntire(line)?.groupValues?.get(1)
                    ?: return failure(Error.INVALID_OUTPUT, proc.exitCode)
                Result(true, "SHA-256: ${hash.lowercase()}", proc.exitCode)
            }
            Operation.ZIP_INFO,Operation.APK_INFO -> error("Archive operation must not invoke Toybox")
            Operation.COUNT_LINES, Operation.COUNT_BYTES -> {
                val count = Regex("^[ \\t]*([0-9]{1,9})[ \\t]*$").matchEntire(line)?.groupValues?.get(1)?.toLongOrNull()
                    ?: return failure(Error.INVALID_OUTPUT, proc.exitCode)
                if (count !in 0..attrs.size() || (request.operation == Operation.COUNT_BYTES && count != attrs.size()))
                    return failure(Error.INVALID_OUTPUT, proc.exitCode)
                Result(true, if (request.operation == Operation.COUNT_LINES) "Lines: $count" else "Bytes: $count", proc.exitCode)
            }
        }
    }

    private fun sameFile(before: BasicFileAttributes, after: BasicFileAttributes) =
        after.isRegularFile && !after.isSymbolicLink && before.size() == after.size() &&
            before.fileKey() == after.fileKey() && before.lastModifiedTime() == after.lastModifiedTime()

    private fun resolve(relative: String): File {
        require(relative.isNotBlank() && relative.length <= 512 && !File(relative).isAbsolute && !relative.contains('\\'))
        val parts = relative.split('/')
        require(parts.all { WorkspacePathPolicy.allowedPart(it) })
        var current = root
        for (part in parts) {
            current = File(current, part)
            require(!Files.isSymbolicLink(current.toPath()))
        }
        val checked = current.canonicalFile
        require(checked.path.startsWith(root.path + File.separator) && checked != root)
        return checked
    }

    private fun failure(error: Error, exit: Int? = null) = Result(false, when (error) {
        Error.INVALID_PATH, Error.UNSAFE_FILE -> "File is not available in the safe workspace."
        Error.TOO_LARGE -> "File exceeds the safe diagnostic size limit."
        Error.CANCELLED -> "Operation cancelled."
        Error.TIMEOUT -> "Diagnostic timed out."
        Error.PROCESS_FAILED -> "Diagnostic tool failed."
        Error.INVALID_OUTPUT -> "Diagnostic tool returned an invalid result."
    }, exit, error)

    companion object {
        const val TOYBOX = "/system/bin/toybox"
        const val DEFAULT_TIMEOUT_MS = 5_000L
        const val DEFAULT_MAX_FILE_BYTES = 1L * 1024 * 1024
    }

    /** Production runner: absolute toybox path only, fixed applet argv, cleared environment, bounded output. */
    internal object ToyboxRunner : Runner {
        override fun run(argv: List<String>, cwd: File, input: ByteArray, timeoutMs: Long, cancelled: () -> Boolean): ProcessResult {
            require(argv in setOf(listOf(TOYBOX, "sha256sum"), listOf(TOYBOX, "wc", "-l"), listOf(TOYBOX, "wc", "-c")))
            require(cwd.isDirectory)
            val process = ProcessBuilder(argv).directory(cwd).redirectErrorStream(false).apply { environment().clear() }.start()
            val feedOk = java.util.concurrent.atomic.AtomicBoolean(false)
            val feedThread = thread(name = "safe-terminal-stdin", isDaemon = true) {
                try { process.outputStream.use { it.write(input); it.flush() }; feedOk.set(true) }
                catch (_: Exception) { /* process teardown or early exit */ }
            }
            val stdout = BoundedDrain(process.inputStream, MAX_CAPTURE_BYTES)
            val stderr = BoundedDrain(process.errorStream, MAX_CAPTURE_BYTES)
            val outThread = thread(name = "safe-terminal-stdout", isDaemon = true) { stdout.drain() }
            val errThread = thread(name = "safe-terminal-stderr", isDaemon = true) { stderr.drain() }
            try {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
                while (process.isAlive) {
                    if (cancelled() || Thread.currentThread().isInterrupted) {
                        process.destroy(); if (!process.waitFor(100, TimeUnit.MILLISECONDS)) process.destroyForcibly()
                        return ProcessResult(-1, "", cancelled = true)
                    }
                    val remaining = deadline - System.nanoTime()
                    if (remaining <= 0) {
                        process.destroy(); if (!process.waitFor(100, TimeUnit.MILLISECONDS)) process.destroyForcibly()
                        return ProcessResult(-1, "", timedOut = true)
                    }
                    process.waitFor(minOf(50L, TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1L)), TimeUnit.MILLISECONDS)
                }
                process.waitFor()
                feedThread.join(250); outThread.join(250); errThread.join(250)
                return ProcessResult(if (feedOk.get() && !outThread.isAlive && !stdout.overflow) process.exitValue() else -1, stdout.text())
            } finally {
                if (process.isAlive) {
                    process.destroy()
                    try { if (!process.waitFor(100, TimeUnit.MILLISECONDS)) process.destroyForcibly() }
                    catch (_: InterruptedException) { process.destroyForcibly(); Thread.currentThread().interrupt() }
                }
                runCatching { process.inputStream.close() }; runCatching { process.errorStream.close() }
                runCatching { process.outputStream.close() }
                try { feedThread.join(250); outThread.join(250); errThread.join(250) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            }
        }

        private class BoundedDrain(private val input: InputStream, private val cap: Int) {
            private val bytes = ByteArrayOutputStream(cap)
            @Volatile var overflow = false
                private set
            fun drain() {
                val buffer = ByteArray(1024)
                try { while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    synchronized(bytes) { val room = cap - bytes.size(); if (n > room) overflow = true; if (room > 0) bytes.write(buffer, 0, minOf(room, n)) }
                    // Continue draining even after capture is full to avoid child pipe deadlock.
                } } catch (_: Exception) { /* process teardown closes pipes */ }
            }
            fun text(): String = synchronized(bytes) { bytes.toString(Charsets.UTF_8.name()) }
        }
        private const val MAX_CAPTURE_BYTES = 1024
    }
}
