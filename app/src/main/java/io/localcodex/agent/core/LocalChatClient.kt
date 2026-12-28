package io.localcodex.agent.core

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class ChatMessage(val role: String, val content: String, internal val toolOutputPrefix:String?=null)
data class ChatReply(val content: String, val model: String?)
fun interface ChatClient { fun complete(messages: List<ChatMessage>, maxTokens: Int): ChatReply }

/** OpenAI-compatible chat-completions client. Intended for an explicitly configured localhost endpoint. */
class LocalChatClient(
    endpoint: String,
    private val model: String,
    private val bearerToken: String? = null,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 90_000,
    private val maxResponseBytes: Int = 2 * 1024 * 1024
) : ChatClient {
    private val endpointUrl: URL
    private val cancelled = AtomicBoolean(false)
    private val activeConnection = AtomicReference<HttpURLConnection?>(null)

    /** One client belongs to one task (including confirmed continuation).
     * Closing the in-flight localhost connection releases blocking reads. The
     * account of cancellation is local; it does not prove a server stopped decoding.
     */
    fun cancel() {
        cancelled.set(true)
        activeConnection.get()?.let { runCatching { it.disconnect() } }
    }
    private fun checkCancelled() {
        if (cancelled.get()) throw ChatTransportException("Local model request cancelled")
    }
    init {
        val uri = URI(endpoint)
        require(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost", "::1")) { "Only a localhost HTTP endpoint is allowed" }
        require(uri.userInfo == null && uri.fragment == null && uri.query == null && uri.port in -1..65535) { "Invalid endpoint" }
        endpointUrl = uri.toURL()
        require(model.isNotBlank())
    }

    override fun complete(messages: List<ChatMessage>, maxTokens: Int): ChatReply {
        checkCancelled()
        require(messages.isNotEmpty() && maxTokens in 1..4096)
        require(messages.all { it.role in setOf("system", "user", "assistant", "tool") })
        val body = Json.stringify(Json.obj(
            "model" to Json.str(model),
            "messages" to Json.arr(messages.map { Json.obj("role" to Json.str(it.role), "content" to Json.str(it.content)) }),
            "max_tokens" to JsonValue.Num(maxTokens.toDouble()),
            "stream" to JsonValue.Bool(false)
        ))
        val conn = (endpointUrl.openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = connectTimeoutMs; readTimeout = readTimeoutMs
            doOutput = true; instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            setRequestProperty("Accept", "application/json")
            // Credentials are transport-only and never included in messages, errors, or logs.
            bearerToken?.takeIf { it.isNotBlank() }?.let { setRequestProperty("Authorization", "Bearer $it") }
        }
        if (!activeConnection.compareAndSet(null, conn)) {
            conn.disconnect()
            throw ChatTransportException("Local model request already active")
        }
        try {
            checkCancelled()
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            checkCancelled()
            val status = conn.responseCode
            if (status !in 200..299) throw ChatTransportException("Local model HTTP status $status")
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
                while (true) { checkCancelled(); val n = input.read(buf); if (n < 0) break; total += n; if (total > maxResponseBytes) throw ChatTransportException("Model response exceeded size limit"); out.write(buf, 0, n) }
                out.toByteArray()
            }
            checkCancelled()
            val root = Json.parse(String(bytes, StandardCharsets.UTF_8)).asObject()
            val choice = (root["choices"] as? JsonValue.Arr)?.values?.firstOrNull()?.asObject()
                ?: throw ChatTransportException("Malformed model response")
            // A well-formed *partial* JSON string must never turn into a tool plan.
            // Legacy localhost adapters may omit finish_reason; explicit failures are rejected.
            val finish = (choice["finish_reason"] as? JsonValue.Str)?.value
            if (finish == "length") throw ModelOutputLimitException()
            if (finish != null && finish != "stop") throw ChatTransportException("Local model did not complete normally")
            val message = choice["message"]?.asObject() ?: throw ChatTransportException("Malformed model response")
            val content = message["content"]?.asString() ?: throw ChatTransportException("Empty model response")
            return ChatReply(content, (root["model"] as? JsonValue.Str)?.value)
        } catch (e: ModelOutputLimitException) { throw e }
        catch (e: ChatTransportException) { throw e }
        catch (_: Exception) { throw ChatTransportException("Unable to reach or parse local model") }
        finally { activeConnection.compareAndSet(conn, null); conn.disconnect() }
    }
}

class ChatTransportException(message: String) : Exception(message)
