package io.localcodex.agent.runtime

import android.app.ActivityManager
import android.content.Context
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage as GenieMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import io.localcodex.agent.core.ChatClient
import io.localcodex.agent.core.ChatMessage
import io.localcodex.agent.core.ChatReply
import io.localcodex.agent.core.BackendOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import java.io.Closeable

enum class ComputeBackend(val sdkAlias: String) { CPU("cpu"), GPU("gpu") }
data class RuntimeMemory(val availableBytes: Long, val lowMemoryThreshold: Long, val lowMemory: Boolean)
object RuntimeRamGuard {
    /** Conservative heuristic, not a guarantee of native allocator success. */
    fun requiredAvailableBytes(spec: ModelSpec): Long = spec.expectedBytes + 768L * 1024 * 1024
    fun mayLoad(spec: ModelSpec, memory: RuntimeMemory): Boolean =
        !memory.lowMemory && memory.availableBytes >= requiredAvailableBytes(spec) + memory.lowMemoryThreshold
    fun read(context: Context): RuntimeMemory {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        return RuntimeMemory(info.availMem, info.threshold, info.lowMemory)
    }
}

data class ProbeCase(val name: String, val passed: Boolean, val wallMs: Long, val ttftMs: Long?)
data class BackendMeasurement(
    val modelId: String,
    val requestedBackend: ComputeBackend,
    val loadMs: Long,
    val cases: List<ProbeCase>,
    val availableRamBeforeLoad: Long,
    val availableRamAfterProbe: Long,
    val acceleratorProven: Boolean = false
) {
    fun outcome(): BackendOutcome {
        val success = cases.count { it.passed }
        val times = cases.map { it.wallMs }.sorted()
        return BackendOutcome(
            backendId = "${modelId}:${requestedBackend.sdkAlias}",
            available = cases.isNotEmpty(),
            validated = success == cases.size && cases.isNotEmpty(),
            qualityScore = if (cases.isEmpty()) 0.0 else success.toDouble() / cases.size,
            medianLatencyMs = if (times.isEmpty()) -1L else times[times.size / 2],
            acceleratorProven = acceleratorProven
        )
    }
}

/** Real embedded inference. CPU/GPU selection is requested, not proof of actual offload. */
class EmbeddedGenieX private constructor(
    private val llm: LlmWrapper,
    val modelId: String,
    val requestedBackend: ComputeBackend,
    val loadMs: Long,
    val availableRamBeforeLoad: Long
) : ChatClient, Closeable {
    private var closed = false
    private data class TimedReply(val reply: ChatReply, val wallMs: Long, val ttftMs: Long?)

    @Synchronized override fun complete(messages: List<ChatMessage>, maxTokens: Int): ChatReply = timedComplete(messages, maxTokens).reply

    @Synchronized private fun timedComplete(messages: List<ChatMessage>, maxTokens: Int): TimedReply = runBlocking(Dispatchers.IO) {
        check(!closed) { "Model closed" }
        require(maxTokens in 1..2048)
        val start = System.nanoTime()
        val template = llm.applyChatTemplate(messages.map { GenieMessage(it.role, it.content) }.toTypedArray(), null, false).getOrThrow()
        val result = StringBuilder()
        var completed = false
        var first: Long? = null
        llm.generateStreamFlow(template.formattedText, config = GenerationConfig(maxTokens = maxTokens)).collect { event ->
            when (event) {
                is LlmStreamResult.Token -> {
                    if (first == null && event.text.isNotEmpty()) first = (System.nanoTime() - start) / 1_000_000L
                    result.append(event.text)
                }
                is LlmStreamResult.Completed -> completed = true
                is LlmStreamResult.Error -> throw IllegalStateException("Embedded inference failed", event.throwable)
            }
        }
        check(completed && result.isNotBlank()) { "Embedded inference did not complete" }
        TimedReply(ChatReply(result.toString(), modelId), (System.nanoTime() - start) / 1_000_000L, first)
    }

    /** Native probe on fixed public synthetic cases. No user text or secrets. */
    @Synchronized fun benchmark(context: Context, cancelled: () -> Boolean = { false }): BackendMeasurement {
        val inputs = listOf(
            Triple("ru-format", "Ответь ровно одним словом латиницей: OK.", "OK"),
            Triple("numeric", "Вычисли 17+28. Ответь только числом.", "45"),
            Triple("instruction", "Из числа 12 и числа 21 выбери большее. Ответь только числом.", "21")
        )
        val cases = inputs.map { (id, prompt, expected) ->
            check(!cancelled()) { "Benchmark cancelled" }
            val result = timedComplete(listOf(ChatMessage("user", prompt)), 64)
            check(!cancelled()) { "Benchmark cancelled" }
            ProbeCase(id, result.reply.content.trim().equals(expected, ignoreCase = true), result.wallMs, result.ttftMs)
        }
        return BackendMeasurement(modelId, requestedBackend, loadMs, cases, availableRamBeforeLoad,
            RuntimeRamGuard.read(context).availableBytes)
    }

    suspend fun stopGeneration() { llm.stopStream().getOrThrow() }

    @Synchronized override fun close() {
        if (closed) return
        llm.close()
        closed = true
        synchronized(activeLock) { if (active === this) active = null }
    }

    companion object {
        private val activeLock = Any()
        private var active: EmbeddedGenieX? = null
        private var opening = false

        /** Only one embedded context may exist process-wide. Close before switching model/backend. */
        fun open(context: Context, store: ModelStore, spec: ModelSpec = ModelCatalog.qwen15b,
                 backend: ComputeBackend = ComputeBackend.CPU): EmbeddedGenieX = runBlocking(Dispatchers.IO) {
            require(spec.canLoad) { spec.reason }
            synchronized(activeLock) {
                check(active == null && !opening) { "Close the previous embedded model first" }
                opening = true
            }
            try {
                val file = store.verifiedModel(spec) ?: error("Download and verify the model first")
                val memory = RuntimeRamGuard.read(context)
                check(RuntimeRamGuard.mayLoad(spec, memory)) { "Insufficient available RAM for model and safety margin" }
                GenieXSdk.getInstance().init(context.applicationContext)
                val started = System.nanoTime()
                val llm = LlmWrapper.builder().llmCreateInput(LlmCreateInput(
                    model_path = file.absolutePath,
                    config = ModelConfig(nCtx = 2048, nThreads = 4, nThreadsBatch = 4, nGpuLayers = if (backend == ComputeBackend.CPU) 0 else -1),
                    runtime_id = "llama_cpp", compute_unit = backend.sdkAlias
                )).build().getOrThrow()
                EmbeddedGenieX(llm, spec.id, backend, (System.nanoTime() - started)/1_000_000L, memory.availableBytes).also { synchronized(activeLock) { active = it } }
            } finally { synchronized(activeLock) { opening = false } }
        }
    }
}
