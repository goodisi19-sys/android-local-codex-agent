package io.localcodex.agent.core

import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.nio.charset.StandardCharsets

data class ChatMessage(val role: String, val content: String)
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
    init {
        val uri = URI(endpoint)
        require(uri.scheme == "http" && uri.host in setOf("127.0.0.1", "localhost", "::1")) { "Only a localhost HTTP endpoint is allowed" }
        require(uri.userInfo == null && uri.fragment == null && uri.query == null && uri.port in -1..65535) { "Invalid endpoint" }
        endpointUrl = uri.toURL()
        require(model.isNotBlank())
    }

    override fun complete(messages: List<ChatMessage>, maxTokens: Int): ChatReply {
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
        try {
            conn.outputStream.use { it.write(body.toByteArray(StandardCharsets.UTF_8)) }
            val status = conn.responseCode
            if (status !in 200..299) throw ChatTransportException("Local model HTTP status $status")
            val bytes = conn.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream(); val buf = ByteArray(8192); var total = 0
                while (true) { val n = input.read(buf); if (n < 0) break; total += n; if (total > maxResponseBytes) throw ChatTransportException("Model response exceeded size limit"); out.write(buf, 0, n) }
                out.toByteArray()
            }
            val root = Json.parse(String(bytes, StandardCharsets.UTF_8)).asObject()
            val choice = (root["choices"] as? JsonValue.Arr)?.values?.firstOrNull()?.asObject()
                ?: throw ChatTransportException("Malformed model response")
            val message = choice["message"]?.asObject() ?: throw ChatTransportException("Malformed model response")
            val content = message["content"]?.asString() ?: throw ChatTransportException("Empty model response")
            return ChatReply(content, (root["model"] as? JsonValue.Str)?.value)
        } catch (e: ChatTransportException) { throw e }
        catch (_: Exception) { throw ChatTransportException("Unable to reach or parse local model") }
        finally { conn.disconnect() }
    }
}

class ChatTransportException(message: String) : Exception(message)
