package io.localcodex.agent.runtime

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import com.geniex.sdk.bean.ProfilingData
import io.localcodex.agent.core.Json
import com.geniex.sdk.GenieXSdk
import com.geniex.sdk.LlmWrapper
import com.geniex.sdk.bean.ChatMessage as GenieMessage
import com.geniex.sdk.bean.GenerationConfig
import com.geniex.sdk.bean.LlmCreateInput
import com.geniex.sdk.bean.LlmStreamResult
import com.geniex.sdk.bean.ModelConfig
import io.localcodex.agent.core.ConservativeContextClient
import io.localcodex.agent.core.ConservativeContextBudget
import io.localcodex.agent.core.ChatMessage
import io.localcodex.agent.core.ChatReply
import io.localcodex.agent.core.BackendOutcome
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import java.io.Closeable

enum class ComputeBackend(val sdkAlias: String) { CPU("cpu"), GPU("gpu"), NPU("npu") }
data class RuntimeMemory(val availableBytes: Long, val lowMemoryThreshold: Long, val lowMemory: Boolean)
object RuntimeRamGuard {
    /** Conservative heuristic, not a guarantee of native allocator success. */
    fun requiredAvailableBytes(spec: ModelSpec): Long = spec.totalBytes + 768L * 1024 * 1024
    fun mayLoad(spec: ModelSpec, memory: RuntimeMemory): Boolean =
        !memory.lowMemory && memory.availableBytes >= requiredAvailableBytes(spec) + memory.lowMemoryThreshold
    /** Prefer 4096 only with extra RAM; never silently truncate a request. */
    fun contextTokens(spec: ModelSpec, memory: RuntimeMemory): Int =
        if (memory.availableBytes >= requiredAvailableBytes(spec) + memory.lowMemoryThreshold + 256L * 1024 * 1024) 4096 else 2048
    fun read(context: Context): RuntimeMemory {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { manager.getMemoryInfo(it) }
        return RuntimeMemory(info.availMem, info.threshold, info.lowMemory)
    }
}

data class NativeProfile(
    val ttftMs: Double, val promptTimeMs: Double, val decodeTimeMs: Double,
    val promptTokens: Long, val generatedTokens: Long,
    val prefillSpeed: Double, val decodingSpeed: Double, val stopReason: String
) {
    companion object {
        internal fun from(value: ProfilingData) = NativeProfile(value.ttftMs, value.promptTimeMs, value.decodeTimeMs,
            value.promptTokens, value.generatedTokens, value.prefillSpeed, value.decodingSpeed, value.stopReason)
    }
}
data class ProbeCase(
    val name: String, val passed: Boolean, val wallMs: Long, val ttftMs: Long?,
    val nativeProfile: NativeProfile? = null,
    val outputSnippet: String = "",
    val availableRamBefore: Long? = null, val availableRamAfter: Long? = null,
    val thermalBefore: Int? = null, val thermalAfter: Int? = null,
    val error: String? = null
)
data class BackendMeasurement(
    val modelId: String,
    val requestedBackend: ComputeBackend,
    val loadMs: Long,
    val cases: List<ProbeCase>,
    val availableRamBeforeLoad: Long,
    val availableRamAfterProbe: Long,
    val acceleratorProven: Boolean = false,
    val contextTokens: Int = 2048,
    val thermalBeforeLoad: Int? = null,
    val thermalAfterProbe: Int? = null,
    val modelSha256: String = "",
    val modelBytes: Long = 0L
) {
    fun outcome(): BackendOutcome {
        val success = cases.count { it.passed }
        val times = cases.filter { it.nativeProfile != null }.map { it.wallMs }.sorted()
        return BackendOutcome(
            backendId = "${modelId}:${requestedBackend.sdkAlias}",
            available = cases.any { it.nativeProfile != null },
            validated = success == cases.size && cases.isNotEmpty(),
            qualityScore = if (cases.isEmpty()) 0.0 else success.toDouble() / cases.size,
            medianLatencyMs = if (times.isEmpty()) -1L else times[times.size / 2],
            acceleratorProven = acceleratorProven
        )
    }

    /** Fixed synthetic cases only, copyable and explicit about native versus app timing. */
    fun copyReport(): String = buildString {
        appendLine("localcodex.embedded-benchmark.v2")
        appendLine("model=$modelId sha256=$modelSha256 bytes=$modelBytes requested=${requestedBackend.sdkAlias} accelerator_proven=$acceleratorProven context=$contextTokens")
        appendLine("load_native_wall_ms=$loadMs ram_before_load=$availableRamBeforeLoad ram_after_probe=$availableRamAfterProbe thermal_before_load=$thermalBeforeLoad thermal_after_probe=$thermalAfterProbe")
        for (c in cases) {
            appendLine("case=${c.name} passed=${c.passed} app_wall_ms=${c.wallMs} app_first_fragment_ms=${c.ttftMs} ram_before=${c.availableRamBefore} ram_after=${c.availableRamAfter} thermal_before=${c.thermalBefore} thermal_after=${c.thermalAfter} error=${c.error}")
            c.nativeProfile?.let { p -> appendLine("native_ttft_ms=${p.ttftMs} prefill_ms=${p.promptTimeMs} decode_ms=${p.decodeTimeMs} prompt_tokens=${p.promptTokens} generated_tokens=${p.generatedTokens} prefill_tps=${p.prefillSpeed} decode_tps=${p.decodingSpeed} stop_reason=${p.stopReason}") }
            appendLine("output=${c.outputSnippet}")
        }
    }
}

/** Real embedded inference. CPU/GPU selection is requested, not proof of actual offload. */
class EmbeddedGenieX private constructor(
    private val llm: LlmWrapper,
    val modelId: String,
    val requestedBackend: ComputeBackend,
    val loadMs: Long,
    val availableRamBeforeLoad: Long,
    val contextTokens: Int,
    private val thermalBeforeLoad: Int?,
    private val modelSha256: String,
    private val modelBytes: Long,
    private val lease: RuntimeLease.Lease
) : ConservativeContextClient, Closeable {
    override val conservativeContextTokens: Int get() = contextTokens
    private val guard = NativeCallGuard(
        stopNative = { runBlocking(Dispatchers.IO) { llm.stopStream().getOrThrow() } },
        closeNative = { check(llm.destroy()==0) { "Native destruction failed; lease retained" }; lease.release() }
    )
    fun isUsable(): Boolean = guard.isUsable()
    fun requestShutdown() = guard.requestShutdown()
    private data class TimedReply(val reply: ChatReply, val wallMs: Long, val ttftMs: Long?, val nativeProfile: NativeProfile)

    @Synchronized override fun complete(messages: List<ChatMessage>, maxTokens: Int): ChatReply {
        val result = timedComplete(messages, maxTokens)
        check(result.reply.content.isNotBlank()) { "Embedded inference returned empty content" }
        if(result.nativeProfile.stopReason=="length") throw io.localcodex.agent.core.ModelOutputLimitException()
        check(result.nativeProfile.stopReason!="user") { "Generation was stopped" }
        check(result.nativeProfile.promptTokens + result.nativeProfile.generatedTokens <= contextTokens) { "Context limit exceeded" }
        return result.reply
    }

    @Synchronized private fun timedComplete(messages: List<ChatMessage>, maxTokens: Int): TimedReply = guard.callProgress { progress -> runBlocking(Dispatchers.IO) {
        require(maxTokens in 1..2048)
        val start = System.nanoTime()
        val template = llm.applyChatTemplate(messages.map { GenieMessage(it.role, it.content) }.toTypedArray(), null, false).getOrThrow()
        // The SDK exposes no exact pre-generation token count in this adapter. UTF-8 bytes
        // are a deliberately conservative budget for the known byte-fallback GGUF model family.
        val effectiveTokens = ConservativeContextBudget.maxCompletionForFormattedPrompt(contextTokens,template.formattedText,maxTokens)
        val result = StringBuilder()
        var profile: NativeProfile? = null
        var first: Long? = null
        llm.generateStreamFlow(template.formattedText, config = GenerationConfig(maxTokens = effectiveTokens)).collect { event ->
            when (event) {
                is LlmStreamResult.Token -> {
                    if (event.text.isNotEmpty()) progress()
                    if (first == null && event.text.isNotEmpty()) first = (System.nanoTime() - start) / 1_000_000L
                    result.append(event.text)
                }
                is LlmStreamResult.Completed -> profile = NativeProfile.from(event.profile)
                is LlmStreamResult.Error -> throw IllegalStateException("Embedded inference failed", event.throwable)
            }
        }
        val completed = profile ?: error("Embedded inference did not complete")
        TimedReply(ChatReply(result.toString(), modelId), (System.nanoTime() - start) / 1_000_000L, first, completed)
    } }

    /** Native probe on fixed public synthetic cases. No user text or secrets. */
    @Synchronized fun benchmark(context: Context, cancelled: () -> Boolean = { false }): BackendMeasurement {
        data class BenchmarkInput(val name: String, val prompt: String, val expected: String, val json: Boolean = false, val maxTokens: Int = 128)
        val inputs = listOf(
            BenchmarkInput("ru-extract", "Из текста «Собрание перенесено с 11 мая на 13 мая. Начало в 16:30, зал 5. Ответственный — Олег.» извлеки объект с ключами date (ДД.ММ), time, room (число), person. Ответь только JSON без Markdown.", """{"date":"13.05","time":"16:30","room":5,"person":"Олег"}""", true),
            BenchmarkInput("workspace-tool", "Верни только JSON плана инструмента. Для чтения README.md формат: объект с ключами type (tool), tool (workspace.read), arguments (объект с одним ключом path). Никаких дополнительных полей.", """{"type":"tool","tool":"workspace.read","arguments":{"path":"README.md"}}""", true),
            BenchmarkInput("ru-reason", "Анна, Борис и Виктор — врач, инженер и учитель, профессии разные. Анна не врач, Борис не инженер, Виктор не учитель. Врач старше Анны, Борис старше врача. Верни только JSON: anna, boris, viktor (профессии строчными по-русски), age_order (массив имён от младшего к старшему).", """{"anna":"инженер","boris":"учитель","viktor":"врач","age_order":["Анна","Виктор","Борис"]}""", true),
            BenchmarkInput("numeric", "Вычисли 17+28. Ответь только числом.", "45", false, 32),
            BenchmarkInput("instruction", "Из числа 12 и числа 21 выбери большее. Ответь только числом.", "21", false, 32)
        )
        val cases = inputs.map { item ->
            check(!cancelled()) { "Benchmark cancelled" }
            val ramBefore = RuntimeRamGuard.read(context).availableBytes
            val thermalBefore = thermal(context)
            val started = System.nanoTime()
            val result = try {
                check(guard.call { runBlocking(Dispatchers.IO) { llm.reset() } } == 0) { "Model reset failed" }
                timedComplete(listOf(ChatMessage("user", item.prompt)), item.maxTokens)
            } catch (_: Exception) { null }
            check(!cancelled()) { "Benchmark cancelled" }
            val output = result?.reply?.content?.trim().orEmpty()
            val passed = result != null && result.nativeProfile.stopReason !in setOf("length","user") &&
                result.nativeProfile.promptTokens + result.nativeProfile.generatedTokens <= contextTokens &&
                (if (item.json) runCatching { Json.parse(output) == Json.parse(item.expected) }.getOrDefault(false) else output == item.expected)
            ProbeCase(item.name, passed, result?.wallMs ?: (System.nanoTime() - started)/1_000_000L, result?.ttftMs,
                result?.nativeProfile, output.take(1000), ramBefore, RuntimeRamGuard.read(context).availableBytes,
                thermalBefore, thermal(context), if (result == null) "inference_failure" else null)
        }
        return BackendMeasurement(modelId, requestedBackend, loadMs, cases, availableRamBeforeLoad,
            RuntimeRamGuard.read(context).availableBytes, false, contextTokens, thermalBeforeLoad, thermal(context), modelSha256, modelBytes)
    }

    /** Fixed low-cost synthetic diagnostic; no ordinary chat, no tools. */
    @Synchronized fun runHardwareProbe(): HardwareProbeSample {
        require(modelId==ModelCatalog.npuProbe.id && requestedBackend in setOf(ComputeBackend.CPU,ComputeBackend.NPU))
        val r=timedComplete(listOf(ChatMessage("user","Reply with exactly the number 45.")),16)
        val profile=r.nativeProfile
        val inferenceCompleted=profile.stopReason !in setOf("length","user") &&
            profile.promptTokens+profile.generatedTokens<=contextTokens && r.reply.content.isNotBlank()
        return HardwareProbeSample(requestedBackend,loadMs,r.wallMs,r.ttftMs,
            inferenceCompleted,r.reply.content.trim()=="45",profile,r.reply.content.take(80))
    }

    suspend fun stopGeneration() {
        check(kotlinx.coroutines.withContext(Dispatchers.IO) { guard.closeAwait() }) {
            "Native release unconfirmed; force stop the application before reloading"
        }
    }

    override fun close() {
        check(guard.closeAwait()) { "Native release unconfirmed; force stop the application before reloading" }
    }

    companion object {
        private fun thermal(context: Context): Int? =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) runCatching {
                (context.getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
            }.getOrNull() else null


        /** Only one embedded context may exist process-wide. Close before switching model/backend. */
        fun open(context: Context, store: ModelStore, spec: ModelSpec = ModelCatalog.qwen15b,
                 backend: ComputeBackend = ComputeBackend.CPU, diagnosticOnly:Boolean=false,
                 cancelled: () -> Boolean = { false }): EmbeddedGenieX {
            require(spec.canLoad || (diagnosticOnly && spec==ModelCatalog.npuProbe)) { spec.reason }
            require(!diagnosticOnly || (spec==ModelCatalog.npuProbe && backend in setOf(ComputeBackend.CPU,ComputeBackend.NPU)))
            require(backend!=ComputeBackend.NPU || diagnosticOnly) { "NPU requires explicit diagnostic mode" }
            check(!cancelled()) { "Native load cancelled" }
            val lease = RuntimeLease.acquire("GenieX")
            return NativeOpenAwaiter.await(cancelled=cancelled,startFailed={lease.release()},
                create={ abandoned -> openBlocking(context,store,spec,backend,diagnosticOnly,lease) { cancelled() || abandoned() } },
                discard={ it.requestShutdown() })
        }

        private fun openBlocking(context:Context,store:ModelStore,spec:ModelSpec,backend:ComputeBackend,
                                 diagnosticOnly:Boolean,lease:RuntimeLease.Lease,cancelled:()->Boolean): EmbeddedGenieX = runBlocking(Dispatchers.IO) {
            var created: LlmWrapper? = null
            var transferred = false
            var nativeCreateStarted = false
            try {
                check(!cancelled()) { "Native load cancelled" }
                val file = store.verifiedModel(spec,cancelled) ?: error("Download and verify the model first")
                val memory = RuntimeRamGuard.read(context)
                check(RuntimeRamGuard.mayLoad(spec, memory)) { "Insufficient available RAM for model and safety margin" }
                val chosenContext = if(diagnosticOnly) 512 else RuntimeRamGuard.contextTokens(spec, memory)
                val loadThermal = thermal(context)
                check(!cancelled()) { "Native load cancelled" }
                nativeCreateStarted = true
                GenieXSdk.getInstance().init(context.applicationContext)
                check(!cancelled()) { "Native load cancelled during SDK initialization" }
                val started = System.nanoTime()
                val llm = LlmWrapper.builder().llmCreateInput(LlmCreateInput(
                    model_path = file.absolutePath,
                    config = ModelConfig(nCtx = chosenContext, nThreads = 4, nThreadsBatch = 4, nGpuLayers = if (backend == ComputeBackend.CPU) 0 else -1),
                    runtime_id = "llama_cpp", compute_unit = backend.sdkAlias
                )).build().getOrThrow()
                created = llm
                EmbeddedGenieX(llm, spec.id, backend, (System.nanoTime() - started)/1_000_000L, memory.availableBytes, chosenContext, loadThermal, spec.sha256, spec.totalBytes, lease).also { transferred = true }
            } finally {
                if (!transferred) {
                    // If SDK returned a native handle, release only after successful destruction.
                    if ((!nativeCreateStarted && created == null) ||
                        (created != null && runCatching { created!!.destroy() == 0 }.getOrDefault(false))) lease.release()
                }
            }
        }
    }
}
