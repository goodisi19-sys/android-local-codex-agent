package io.localcodex.agent.runtime

import android.content.Context
import io.localcodex.agent.core.ConservativeContextClient
import io.localcodex.agent.core.ChatMessage
import io.localcodex.agent.core.ChatReply
import io.localcodex.agent.core.SecretRedactor
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.ExecutionException
import java.util.concurrent.atomic.AtomicBoolean

data class OmniProbeResult(val available: Boolean, val status: String)
data class OmniReplyMetrics(
    val loadMs: Long?, val wallMs: Long?, val internalFirstTokenMs: Long?,
    val inputTokens: Int, val outputTokens: Int, val stopReason: String
)
data class OmniSmokeEvidence internal constructor(val modelId: String, val modelSha256: String, val passed: Boolean,
    val measuredAtElapsedMs: Long, val metrics: OmniReplyMetrics?, val answer: String) {
    fun copyReport(): String = buildString {
        appendLine("localcodex.omni-smoke.v1 model=$modelId sha256=$modelSha256 passed=$passed backend=cpu-only gpu_proven=false")
        metrics?.let { appendLine("load_ms=${it.loadMs} native_wall_ms=${it.wallMs} internal_ttft_ms=${it.internalFirstTokenMs} input_tokens=${it.inputTokens} output_tokens=${it.outputTokens} stop=${it.stopReason}") }
        appendLine("answer=$answer")
    }
}

/** Byte-framed LCW1 wire protocol. No shell, tools, URLs, paths or model identifiers in request frames. */
internal object Lcw1 {
    internal data class Frame(val ok: Boolean, val reason: String, val metrics: OmniReplyMetrics, val payload: String)

    fun request(messages: List<ChatMessage>, maxTokens: Int): ByteArray {
        require(messages.size in 1..32 && maxTokens in 1..512 && messages.last().role == "user")
        val out = ByteArrayOutputStream()
        fun line(s: String) { out.write(s.toByteArray(Charsets.US_ASCII)); out.write(10) }
        line("LCW1"); line(messages.size.toString()); line(maxTokens.toString())
        var total = 0
        messages.forEachIndexed { index, msg ->
            require(msg.role in setOf("system","user","assistant") && (msg.role != "system" || index == 0))
            val content = SecretRedactor.redact(msg.content).toByteArray(Charsets.UTF_8)
            require(content.size in 1..16384 && content.none { it == 0.toByte() })
            total += content.size
            require(total <= 65536)
            line(msg.role); line(content.size.toString()); out.write(content); out.write(10)
        }
        return out.toByteArray()
    }

    fun response(input: InputStream): Frame {
        fun line(): String {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                require(b >= 0) { "Unexpected protocol EOF" }
                if (b == 10) return String(out.toByteArray(), Charsets.US_ASCII)
                require(b in 32..126 && out.size() < 64) { "Invalid protocol header" }
                out.write(b)
            }
        }
        fun time(): Long? {
            val s = line()
            if (s == "-1") return null
            require(s.matches(Regex("[0-9]{1,10}")))
            return s.toLong().also { require(it <= 86400000L) }
        }
        fun count(max: Int): Int = line().also { require(it.matches(Regex("[0-9]{1,7}"))) }.toInt().also { require(it <= max) }
        require(line() == "LCW1") { "Wrong worker protocol" }
        val state = line()
        require(state in setOf("ok", "error"))
        val reason = line()
        require(reason.matches(Regex("[a-z_]{1,48}")))
        if (state == "ok") require(reason in setOf("probe","ready","eos","token_limit","byte_limit","template_stop"))
        val load = time(); val wall = time(); val first = time()
        val inTokens = count(4096); val outTokens = count(512)
        val length = count(65536)
        val bytes = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(bytes, offset, length - offset)
            require(n > 0) { "Incomplete worker payload" }
            offset += n
        }
        require(input.read() == 10) { "Missing payload terminator" }
        require(bytes.none { it == 0.toByte() })
        // Avoid accepting an incomplete codepoint on byte/token-limit output.
        val payload = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        return Frame(state == "ok", reason, OmniReplyMetrics(load, wall, first, inTokens, outTokens, reason), payload)
    }
}

/** Package-installed, CPU-only experimental worker. No executable/model paths are accepted from model or UI text. */
class OmniWorkerClient private constructor(
    private val worker: WorkerSession,
    private val spec: ModelSpec,
    val isHeavy: Boolean,
    val contextTokens: Int,
    val maxOutputTokens: Int,
    val loadMetrics: OmniReplyMetrics
) : ConservativeContextClient, Closeable {
    // Host uses compact plans/read-only payloads; native tokenizer remains authoritative.
    override val conservativeContextTokens: Int get() = contextTokens
    val modelId: String get() = spec.id
    private val closing = AtomicBoolean(false)
    @Volatile var lastMetrics: OmniReplyMetrics? = null
        private set

    @Synchronized override fun complete(messages: List<ChatMessage>, maxTokens: Int): ChatReply {
        check(!closing.get()) { "Experimental worker closed" }
        require(maxTokens in 1..maxOutputTokens)
        val request = Lcw1.request(messages, maxTokens)
        val response = worker.exchange(request, GENERATION_TIMEOUT_MS) { closing.get() }
        lastMetrics = response.metrics
        if (!response.ok && response.reason=="context_limit") throw io.localcodex.agent.core.ContextBudgetException()
        if (response.ok && response.reason in setOf("token_limit","byte_limit")) throw io.localcodex.agent.core.ModelOutputLimitException()
        check(response.ok && response.reason in setOf("eos","template_stop")) {
            "Worker inference failed or exceeded its output/context budget"
        }
        check(response.metrics.inputTokens + response.metrics.outputTokens <= contextTokens &&
            response.metrics.outputTokens <= maxTokens && response.payload.isNotBlank()) { "Invalid worker inference output" }
        return ChatReply(response.payload, modelId)
    }

    fun isAlive(): Boolean = !closing.get() && worker.isAlive()

    /** Actual fixed synthetic smoke; only passing MiniCPM 2B can authorize a separate heavy trial. */
    @Synchronized fun runSmokeTest(): OmniSmokeEvidence {
        lastMetrics = null
        val answer = runCatching {
            complete(listOf(ChatMessage("user", "Вычисли 17+28. Ответь только числом.")), 48).content.trim()
        }.getOrDefault("")
        val sha = spec.sha256
        val evidence = OmniSmokeEvidence(modelId, sha, answer == "45", elapsedMs(), lastMetrics, answer.take(1000))
        if (spec == ModelCatalog.minicpm2b) synchronized(gateLock) { smokeTicket = evidence.takeIf { it.passed && it.metrics != null } }
        return evidence
    }

    /** Cancellation is terminal: do not automatically restart, no retained raw stderr. */
    fun stop() { close() }
    override fun close() {
        if (closing.compareAndSet(false, true)) worker.close()
    }

    private class WorkerSession(private val process: Process, private val lease: RuntimeLease.Lease) : Closeable {
        private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "omni-worker-io").apply { isDaemon = true } }
        private val input = BufferedInputStream(process.inputStream)
        private val output = BufferedOutputStream(process.outputStream)
        private val closed = AtomicBoolean(false)
        init {
            Thread({
                // Vendor diagnostics can contain prompt fragments. Drain and discard, never persist or report.
                runCatching { process.errorStream.use { stream ->
                    val bytes = ByteArray(4096)
                    while (stream.read(bytes) >= 0) { }
                } }
            }, "omni-worker-stderr").apply { isDaemon = true; start() }
        }
        fun isAlive() = !closed.get() && process.isAlive
        fun exchange(request: ByteArray?, timeoutMs: Long, cancelled: () -> Boolean): Lcw1.Frame =
            timed(timeoutMs, cancelled) {
                if (request != null) { output.write(request); output.flush() }
                Lcw1.response(input)
            }
        fun awaitProbeExit(cancelled: () -> Boolean): Boolean = timed(5_000L, cancelled) {
            // Expected probe outputs one response and exits with zero, no trailing stdout.
            input.read() == -1 && process.waitFor(4, TimeUnit.SECONDS) && process.exitValue() == 0
        }

        private fun <T> timed(timeoutMs: Long, cancelled: () -> Boolean, work: () -> T): T {
            check(!closed.get())
            val future = executor.submit(Callable { work() })
            val deadline = elapsedMs() + timeoutMs
            try {
                while (true) {
                    check(!cancelled() && !closed.get()) { "Worker operation cancelled" }
                    val remaining = deadline - elapsedMs()
                    check(remaining > 0L) { "Worker operation timeout" }
                    try {
                        val result = future.get(minOf(remaining, 200L), TimeUnit.MILLISECONDS)
                        check(!cancelled() && !closed.get()) { "Worker operation cancelled" }
                        return result
                    } catch (_: TimeoutException) { }
                }
            } catch (e: Exception) {
                future.cancel(true)
                close()
                if (e is InterruptedException) Thread.currentThread().interrupt()
                throw IllegalStateException(if (e is ExecutionException) "Worker I/O or protocol failure" else "Worker operation timed out or cancelled")
            }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            executor.shutdownNow()
            terminateAndRelease(process, lease)
        }
    }

    companion object {
        private const val PROBE_TIMEOUT_MS = 15_000L
        private const val LOAD_TIMEOUT_MS = 180_000L
        private const val HEAVY_LOAD_TIMEOUT_MS = 300_000L
        private const val GENERATION_TIMEOUT_MS = 180_000L
        private val gateLock = Any()
        private var probePassed = false
        private var smokeTicket: OmniSmokeEvidence? = null
        private fun elapsedMs() = android.os.SystemClock.elapsedRealtime()

        /** Fail closed across both runtimes until the OS confirms the subprocess has exited. */
        private fun terminateAndRelease(process: Process, lease: RuntimeLease.Lease) {
            runCatching { process.destroy() }
            val exited = runCatching {
                if (!process.waitFor(2, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    process.waitFor(3, TimeUnit.SECONDS)
                } else true
            }.getOrDefault(false)
            fun finish() {
                runCatching { process.inputStream.close() }; runCatching { process.outputStream.close() }
                runCatching { process.errorStream.close() }
                lease.release()
            }
            if (exited) finish()
            else {
                // Refuse either backend until this worker is actually reaped.
                Thread({ runCatching { process.waitFor() }.onSuccess { finish() } }, "omni-worker-reap").apply { isDaemon = true; start() }
            }
        }

        private fun executable(context: Context): File {
            val libDir = File(context.applicationInfo.nativeLibraryDir).canonicalFile
            val file = File(libDir, "liblocalcodex_omni_worker.so")
            check(file.isFile && file.canExecute() && file.canonicalFile.parentFile == libDir) { "Packaged worker missing or not executable" }
            return file
        }
        private fun launch(context: Context, args: List<String>, lease: RuntimeLease.Lease): WorkerSession {
            val process = try {
                ProcessBuilder(listOf(executable(context).absolutePath) + args).redirectErrorStream(false).start()
            } catch (e: Throwable) {
                lease.release()
                throw e
            }
            return try { WorkerSession(process, lease) } catch (e: Throwable) {
                terminateAndRelease(process, lease)
                throw e
            }
        }

        /** Probe proves executable launch + native initialization only, never model inference or acceleration. */
        fun probe(context: Context, cancelled: () -> Boolean = { false }): OmniProbeResult {
            val lease = runCatching { RuntimeLease.acquire("Omni probe") }.getOrNull() ?: return OmniProbeResult(false, "Native runtime already active")
            var session: WorkerSession? = null
            var launchOwnsLease = false
            try {
                check(!cancelled())
                launchOwnsLease = true
                session = launch(context, listOf("--probe"), lease)
                val response = session.exchange(null, PROBE_TIMEOUT_MS, cancelled)
                val success = response.ok && response.reason == "probe" &&
                    response.payload == "cpu-only backend init; fixed Jinja smoke ok" && session.awaitProbeExit(cancelled)
                synchronized(gateLock) { probePassed = success }
                return OmniProbeResult(success, if (success) "Native CPU probe passed; model inference untested" else "Worker probe failed")
            } catch (_: IOException) {
                synchronized(gateLock) { probePassed = false }
                return OmniProbeResult(false, "Packaged worker execution denied or unavailable")
            } catch (_: Exception) {
                synchronized(gateLock) { probePassed = false }
                return OmniProbeResult(false, "Worker unavailable, cancelled, or protocol probe failed")
            } finally { if (session != null) session.close() else if (!launchOwnsLease) lease.release() }
        }

        /**
         * Host must close GenieX first. Heavy mode is explicit experimental trial only, after genuine
         * 2B smoke from this process, no automatic fallback or downgrade to mmap.
         */
        fun open(context: Context, store: ModelStore, spec: ModelSpec, allowHeavyTrial: Boolean = false,
                 smokeEvidence: OmniSmokeEvidence? = null, cancelled: () -> Boolean = { false }): OmniWorkerClient {
            require(spec == ModelCatalog.minicpm2b || spec == ModelCatalog.minicpmLco || spec == ModelCatalog.qwen4b)
            val heavy = spec == ModelCatalog.minicpmLco
            require(!heavy) { "LES CPU backend is blocked until verified" }
            synchronized(gateLock) { require(probePassed) { "Run the native worker probe first" } }
            val lease = RuntimeLease.acquire("Omni inference")
            var session: WorkerSession? = null
            var launchOwnsLease = false
            try {
                check(!cancelled())
                if (heavy) synchronized(gateLock) {
                    val ticket = smokeTicket
                    require(allowHeavyTrial && smokeEvidence != null && ticket != null && smokeEvidence === ticket &&
                        ticket.passed && elapsedMs() - ticket.measuredAtElapsedMs in 0..3_600_000L) { "Explicit fresh 2B smoke gate required" }
                    smokeTicket = null
                }
                val model = store.verifiedModel(spec, cancelled) ?: error("Model not verified")
                val expectedDir = File(context.filesDir, "models").canonicalFile
                val canonicalModel = model.canonicalFile
                require(canonicalModel.parentFile == expectedDir && canonicalModel.name == spec.filename &&
                    canonicalModel.isFile && !java.nio.file.Files.isSymbolicLink(model.toPath()) && canonicalModel.length() == spec.totalBytes) { "Model outside the app-managed model store" }
                val memory = RuntimeRamGuard.read(context)
                require(!memory.lowMemory && (if (heavy) memory.availableBytes >= 5_120_000_000L else RuntimeRamGuard.mayLoad(spec, memory))) { "Insufficient available RAM" }
                val bank = if (heavy) 16 else 0
                val contextSize = if (heavy) 512 else 2048
                val cap = if (heavy) 256 else 512
                check(!cancelled())
                launchOwnsLease = true
                val mode = if (spec == ModelCatalog.qwen4b) "--serve-qwen4b" else "--serve"
                session = launch(context, listOf(mode, canonicalModel.absolutePath, bank.toString(), contextSize.toString(), "4"), lease)
                val ready = session.exchange(null, if (heavy) HEAVY_LOAD_TIMEOUT_MS else LOAD_TIMEOUT_MS, cancelled)
                check(!cancelled())
                check(ready.ok && ready.reason == "ready" && ready.payload == "cpu-only") { "Worker model load failed" }
                return OmniWorkerClient(session, spec, heavy, contextSize, cap, ready.metrics)
            } catch (e: Throwable) {
                if (session != null) session.close() else if (!launchOwnsLease) lease.release()
                if (e is IOException) throw IllegalStateException("Packaged worker execution denied or unavailable")
                throw e
            }
        }
    }
}
