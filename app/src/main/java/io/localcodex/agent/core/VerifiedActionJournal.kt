package io.localcodex.agent.core

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

data class VerifiedActionReceipt(val taskId: String, val actionId: String, val result: String, val atEpochMs: Long)

internal object ReceiptPayload {
    fun validTaskId(value: String) = value.matches(Regex("[A-Za-z0-9._-]{1,128}"))
    fun opaqueActionId(token: String): String = MessageDigest.getInstance("SHA-256")
        .digest(("receipt-v1:" + token).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    fun safeResult(raw: String): String {
        val safe = SecretRedactor.redact(raw).map {
            if ((it.isISOControl() && it !in setOf('\n','\t')) || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069) ' ' else it
        }.joinToString("")
        val max = if(safe.toByteArray(Charsets.UTF_8).size > 1024) 1000 else 1024
        val out = StringBuilder(); var bytes = 0
        for (cp in safe.codePoints().toArray()) {
            val text = String(Character.toChars(cp)); val n = text.toByteArray(Charsets.UTF_8).size
            if (bytes + n > max) return out.toString() + "\n[Receipt shortened]"
            out.append(text); bytes += n
        }
        return out.toString().ifBlank { "Verified action completed; no textual receipt." }
    }
}

/** App-private receipt ledger only. Never executes, confirms, or replays actions. */
class VerifiedActionJournal(private val file: File) {
    fun readAll(): List<VerifiedActionReceipt> = synchronized(lock) { readLocked() }
    fun record(receipt: VerifiedActionReceipt) = synchronized(lock) {
        val safe = normalize(receipt)
        val previous = readLocked()
        val existing = previous.firstOrNull { it.taskId == safe.taskId && it.actionId == safe.actionId }
        if (existing != null) {
            require(existing.result == safe.result) { "Receipt id conflicts" }
            return@synchronized
        }
        val next = (previous + safe).takeLast(MAX_RECEIPTS)
        val json = Json.stringify(Json.obj("version" to JsonValue.Num(1.0), "receipts" to Json.arr(next.map { item -> Json.obj(
            "taskId" to Json.str(item.taskId), "actionId" to Json.str(item.actionId), "result" to Json.str(item.result), "atEpochMs" to JsonValue.Num(item.atEpochMs.toDouble())) })))
        val bytes = json.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_FILE_BYTES) { "Receipt journal limit" }
        val parent = file.absoluteFile.parentFile ?: error("Invalid journal path")
        check(parent.exists() || parent.mkdirs()) { "Receipt directory unavailable" }
        require(parent.isDirectory && !Files.isSymbolicLink(file.toPath())) { "Invalid journal destination" }
        val temp = File.createTempFile("receipt-", ".tmp", parent)
        try {
            FileOutputStream(temp).use { it.write(bytes); it.fd.sync() }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } finally { temp.delete() }
    }
    private fun normalize(r: VerifiedActionReceipt): VerifiedActionReceipt {
        require(ReceiptPayload.validTaskId(r.taskId) && r.actionId.matches(Regex("[0-9a-f]{64}")) && r.atEpochMs in 1..8_000_000_000_000L) { "Invalid receipt identity" }
        return r.copy(result = ReceiptPayload.safeResult(r.result))
    }
    private fun readLocked(): List<VerifiedActionReceipt> {
        require(!Files.isSymbolicLink(file.toPath())) { "Invalid journal path" }
        if (!file.exists()) return emptyList()
        require(file.isFile && file.length() in 1..MAX_FILE_BYTES.toLong()) { "Invalid journal size" }
        val raw = file.inputStream().use { input -> val bytes = ByteArray(MAX_FILE_BYTES + 1); var used = 0; while (used < bytes.size) { val n = input.read(bytes,used,bytes.size-used); if(n<0)break; used += n }; require(used <= MAX_FILE_BYTES); String(bytes,0,used,Charsets.UTF_8) }
        val root = Json.parse(raw).asObject()
        require(root.keys == setOf("version","receipts") && root["version"] == JsonValue.Num(1.0))
        val values = (root["receipts"] as? JsonValue.Arr)?.values ?: error("Invalid receipts")
        require(values.size <= MAX_RECEIPTS)
        val receipts = values.map { v -> val m=v.asObject(); require(m.keys==setOf("taskId","actionId","result","atEpochMs")); val ts=(m.getValue("atEpochMs") as? JsonValue.Num)?.value ?: error("Invalid receipt time"); require(ts.isFinite()&&ts==ts.toLong().toDouble()); normalize(VerifiedActionReceipt(m.getValue("taskId").asString(),m.getValue("actionId").asString(),m.getValue("result").asString(),ts.toLong())) }
        require(receipts.distinctBy { it.taskId to it.actionId }.size == receipts.size)
        return receipts
    }
    private companion object { val lock=Any(); const val MAX_RECEIPTS=128; const val MAX_FILE_BYTES=512*1024 }
}
