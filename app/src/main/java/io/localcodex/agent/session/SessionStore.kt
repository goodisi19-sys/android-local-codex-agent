package io.localcodex.agent.session

import io.localcodex.agent.core.ChatMessage
import io.localcodex.agent.core.SecretRedactor
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Durable chat text is not an authorization or executable agent plan. */
enum class SessionRole { USER, ASSISTANT }
enum class TaskPhase { IDLE, RUNNING, AWAITING_CONFIRMATION, COMPLETED, FAILED, INTERRUPTED }
data class SessionMessage(val id: String, val role: SessionRole, val text: String)
data class SessionSnapshot(val messages: List<SessionMessage>, val taskPhase: TaskPhase, val recovered: Boolean = false)

/**
 * Store only user/assistant chat text and a coarse task lifecycle marker, never tool payloads,
 * confirmation tokens, credential settings, or accessibility previews. Pass an app-private
 * noBackupFilesDir child. This is intentionally not an encrypted vault: do not store secrets here.
 * No pending action is reconstructed or executable on restore.
 * Keep one store instance per application scope; callers serialize writes off the main thread.
 */
class SessionStore(private val directory: File) {
    private val file = File(directory, "session-v1.bin")

    @Synchronized fun restore(): SessionSnapshot {
        removeAbandonedTemps()
        val saved = read()
        if (saved.recovered) {
            write(saved)
            return saved
        }
        if (saved.taskPhase != TaskPhase.RUNNING && saved.taskPhase != TaskPhase.AWAITING_CONFIRMATION) return saved
        val safe = saved.copy(taskPhase = TaskPhase.INTERRUPTED, recovered = true)
        write(safe)
        return safe
    }

    /** Explicit normal chat input only. Never call this with a screen preview, PAT or tool output. */
    @Synchronized fun appendChat(role: SessionRole, text: String): SessionMessage {
        val message = SessionMessage(UUID.randomUUID().toString(), role, sanitize(text))
        val before = read()
        write(before.copy(messages = bounded(before.messages + message)))
        return message
    }

    @Synchronized fun checkpoint(phase: TaskPhase) {
        write(read().copy(taskPhase = phase))
    }

    /** Clear chat and task marker; no future action can be reconstructed from this file. */
    @Synchronized fun clear() {
        write(SessionSnapshot(emptyList(), TaskPhase.IDLE))
        removeAbandonedTemps()
    }

    private fun removeAbandonedTemps() {
        directory.listFiles()?.filter { it.name.startsWith("session-") && it.name.endsWith(".tmp") }
            ?.forEach { check(it.delete() || !it.exists()) { "Session cleanup failed" } }
    }

    /**
     * Return a bounded, chronological text-only history. The caller must additionally cap actual
     * model tokens, keep a separate system prompt and append the current request once.
     * Always redact again before crossing the model boundary.
     */
    @Synchronized fun context(maxChars: Int = 6000, maxMessages: Int = 12): List<ChatMessage> {
        require(maxChars in 0..MAX_HISTORY_CHARS && maxMessages in 0..MAX_MESSAGES)
        var remaining = maxChars
        val recent = mutableListOf<ChatMessage>()
        for (msg in read().messages.asReversed().take(maxMessages)) {
            if (remaining <= 0) break
            val clean = sanitize(msg.text)
            if (clean.length > remaining) break // never send incomplete older turn as if complete
            recent += ChatMessage(if (msg.role == SessionRole.USER) "user" else "assistant", clean)
            remaining -= clean.length
        }
        // Avoid assistant-first history after dropping older turns.
        return recent.asReversed().dropWhile { it.role != "user" }
    }

    private fun sanitize(text: String): String {
        // Never truncate before redaction; that could turn a secret into a partial recognizable value.
        val redacted = SecretRedactor.redact(text)
        val capped = redacted.take(MAX_MESSAGE_CHARS)
        return if (capped.lastOrNull()?.isHighSurrogate() == true) capped.dropLast(1) else capped
    }

    private fun bounded(values: List<SessionMessage>): List<SessionMessage> {
        var chars = 0
        val latest = mutableListOf<SessionMessage>()
        for (msg in values.asReversed().take(MAX_MESSAGES)) {
            val clean = sanitize(msg.text)
            if (chars + clean.length > MAX_HISTORY_CHARS) break
            latest += msg.copy(text = clean)
            chars += clean.length
        }
        return latest.asReversed()
    }

    private fun read(): SessionSnapshot {
        if (!file.exists()) return SessionSnapshot(emptyList(), TaskPhase.IDLE)
        // Fail closed on corruption: no replay, no arbitrary deserialization, no unbounded allocations.
        return runCatching {
            require(file.isFile && file.length() in 1..MAX_FILE_BYTES)
            DataInputStream(FileInputStream(file).buffered()).use { input ->
                require(input.readInt() == FORMAT_MAGIC)
                val phase = TaskPhase.valueOf(input.readUTF())
                val count = input.readInt()
                require(count in 0..MAX_MESSAGES)
                val messages = List(count) {
                    val id = input.readUTF()
                    require(id.length <= 64)
                    val role = SessionRole.valueOf(input.readUTF())
                    SessionMessage(id, role, sanitize(input.readUTF()))
                }
                require(input.read() == -1)
                SessionSnapshot(bounded(messages), phase)
            }
        }.getOrElse { SessionSnapshot(emptyList(), TaskPhase.INTERRUPTED, recovered = true) }
    }

    private fun write(snapshot: SessionSnapshot) {
        check(directory.exists() || directory.mkdirs()) { "Session directory unavailable" }
        val safe = bounded(snapshot.messages)
        val temp = File.createTempFile("session-", ".tmp", directory)
        try {
            FileOutputStream(temp).use { raw ->
                val out = DataOutputStream(raw.buffered())
                out.writeInt(FORMAT_MAGIC)
                out.writeUTF(snapshot.taskPhase.name)
                out.writeInt(safe.size)
                safe.forEach { msg ->
                    out.writeUTF(msg.id)
                    out.writeUTF(msg.role.name)
                    out.writeUTF(msg.text)
                }
                out.flush()
                raw.fd.sync()
            }
            // Same-directory rename: don't replace the prior snapshot if an atomic move is unavailable.
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private companion object {
        const val FORMAT_MAGIC = 0x4C435331
        const val MAX_MESSAGES = 100
        const val MAX_MESSAGE_CHARS = 4000
        const val MAX_HISTORY_CHARS = 65536
        const val MAX_FILE_BYTES = 400000L
    }
}
