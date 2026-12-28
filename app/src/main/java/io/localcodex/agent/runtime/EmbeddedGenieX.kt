package io.localcodex.agent.runtime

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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import java.io.Closeable

/** Embedded native llama.cpp inference via Qualcomm's published SDK, no localhost server required. */
class EmbeddedGenieX private constructor(private val llm: LlmWrapper, private val modelId: String) : ChatClient, Closeable {
    @Synchronized override fun complete(messages: List<ChatMessage>, maxTokens: Int): ChatReply = runBlocking(Dispatchers.IO) {
        require(maxTokens in 1..2048)
        val template = llm.applyChatTemplate(messages.map { GenieMessage(it.role, it.content) }.toTypedArray(), null, false).getOrThrow()
        val result = StringBuilder()
        var completed = false
        llm.generateStreamFlow(template.formattedText, config = GenerationConfig(maxTokens = maxTokens)).collect { event ->
            when (event) {
                is LlmStreamResult.Token -> result.append(event.text)
                is LlmStreamResult.Completed -> completed = true
                is LlmStreamResult.Error -> throw IllegalStateException("Embedded inference failed", event.throwable)
            }
        }
        check(completed && result.isNotBlank()) { "Embedded inference did not complete" }
        ChatReply(result.toString(), modelId)
    }
    suspend fun stopGeneration() { llm.stopStream().getOrThrow() }
    @Synchronized override fun close() { llm.close() }

    companion object {
        /** Call on IO worker. Explicit CPU backend; accelerator claims require separate measurements. */
        fun open(context: Context, store: ModelStore, spec: ModelSpec = ModelCatalog.qwen15b): EmbeddedGenieX = runBlocking(Dispatchers.IO) {
            val file = store.verifiedModel(spec) ?: error("Download and verify the model first")
            GenieXSdk.getInstance().init(context.applicationContext)
            val llm = LlmWrapper.builder().llmCreateInput(LlmCreateInput(
                model_path = file.absolutePath,
                config = ModelConfig(nCtx = 4096, nThreads = 4, nThreadsBatch = 4, nGpuLayers = 0),
                runtime_id = "llama_cpp", compute_unit = "cpu"
            )).build().getOrThrow()
            EmbeddedGenieX(llm, spec.id)
        }
    }
}
