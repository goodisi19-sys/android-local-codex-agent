package io.localcodex.agent.core

import java.io.File
import java.security.MessageDigest

sealed interface WorkspaceAction {
    val relativePath: String
    data class Read(override val relativePath: String) : WorkspaceAction
    data class Write(override val relativePath: String, val content: String) : WorkspaceAction
    data class Patch(override val relativePath: String, val expected: String, val replacement: String) : WorkspaceAction
}

data class ConfirmationRequest(val token: String, val summary: String)

/** Confirmation is a capability to commit one immutable action and nothing else. */
class ConfirmationGate(
    private val ttlMs: Long = 120_000L,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    internal data class Pending(val action: WorkspaceAction, val priorState: String?, val workspaceId: String, val expiresAt: Long)
    private val pending = mutableMapOf<String, Pending>()
    private val random = java.security.SecureRandom()
    init { require(ttlMs > 0) }

    @Synchronized internal fun request(action: WorkspaceAction, priorState: String?, workspaceId: String): ConfirmationRequest {
        pending.entries.removeAll { it.value.expiresAt <= nowMs() }
        require(pending.size < 32) { "Too many pending confirmations" }
        var token: String
        do {
            val bytes = ByteArray(32).also { random.nextBytes(it) }
            token = bytes.joinToString("") { "%02x".format(it) }
        } while (pending.containsKey(token))
        pending[token] = Pending(action, priorState, workspaceId, nowMs() + ttlMs)
        return ConfirmationRequest(token, when (action) {
            is WorkspaceAction.Read -> "Прочитать ${action.relativePath}"
            is WorkspaceAction.Write -> "Записать ${action.relativePath} (символов: ${action.content.length}):\n${action.content}"
            is WorkspaceAction.Patch -> "Изменить ${action.relativePath}:\nБыло:\n${action.expected}\nСтанет:\n${action.replacement}"
        })
    }

    @Synchronized internal fun consume(token: String): Pending {
        val value = pending.remove(token) ?: throw IllegalArgumentException("Confirmation missing or already used")
        require(value.expiresAt > nowMs()) { "Confirmation expired" }
        return value
    }

    @Synchronized internal fun revoke(token: String) { pending.remove(token) }
}

sealed interface ToolResult {
    data class Text(val text: String, val verbatimComplete:Boolean=false, internal val metadataPrefix:String?=null) : ToolResult
    data class NeedsConfirmation(val request: ConfirmationRequest) : ToolResult
}

/** Workspace lock serializes validation, confirmation and revocation. A committed write is final;
 * a revocation acquired before confirmation prevents it. Cancellation is checked immediately
 * before commit while the same lock is held. */
class WorkspaceTools(private val root: File, private val gate: ConfirmationGate = ConfirmationGate(), private val maxFileBytes: Long = 1_000_000) {
    private val canonicalRoot = root.canonicalFile
    init { require(canonicalRoot.exists() && canonicalRoot.isDirectory) { "Workspace directory must exist" } }

    private val discovery = WorkspaceDiscovery(canonicalRoot)

    @Synchronized fun list(directory: String = "", cancelled: () -> Boolean = { false }): ToolResult.Text =
        ToolResult.Text(discovery.list(directory, cancelled))

    @Synchronized fun search(directory: String, query: String, cancelled: () -> Boolean = { false }): ToolResult.Text =
        ToolResult.Text(discovery.search(directory, query, cancelled))

    /** One-based inclusive line range, safe text only. Snapshot SHA covers bytes actually read.
     * Range payload is bounded; no raw credential-redacted text is exposed. */
    @Synchronized fun readRange(path:String,startLine:Int,endLine:Int,cancelled:()->Boolean={false}):ToolResult.Text {
        require(startLine in 1..500_000 && endLine in startLine..500_000 && endLine-startLine<80){"Invalid bounded line range"}
        val target=validate(WorkspaceAction.Read(path))
        val (text,sha)=SafeTextPolicy.readRangeSnapshot(target,maxFileBytes,cancelled)
        val lines=text.lineSequence().iterator()
        var line=0; var actualEnd=startLine-1; var used=0; var clipped=false
        val out=StringBuilder()
        while(lines.hasNext()){
            check(!cancelled() && !Thread.currentThread().isInterrupted){"Read cancelled"}
            val value=lines.next();line++
            if(line<startLine) continue
            if(line>endLine) break
            val row="$line: $value\n"; val n=ConservativeContextBudget.byteSize(row)
            if(n>1024-used){
                // Show even a single long line as an explicitly clipped preview, never fake its completeness.
                if(actualEnd<startLine){out.append(ConservativeContextBudget.utf8Prefix(row,1024));actualEnd=line}
                clipped=true;break
            }
            out.append(row);used+=n;actualEnd=line
        }
        require(actualEnd>=startLine){"Range starts after end of file"}
        val metadata="Snapshot SHA-256: $sha\nRequested lines $startLine-$endLine; selected $startLine-$actualEnd (preview may be shortened; line separators normalized).\n"
        return ToolResult.Text(metadata+out+if(clipped)"[Range truncated; request fewer lines]" else "",metadataPrefix=metadata)
    }

    @Synchronized fun execute(action: WorkspaceAction): ToolResult {
        val target = validate(action)
        return if (action is WorkspaceAction.Read) {
            SafeTextPolicy.readResult(target,maxFileBytes).let{ToolResult.Text(it.text,it.unchanged)}
        } else {
            ToolResult.NeedsConfirmation(gate.request(action, state(target), canonicalRoot.path))
        }
    }

    /** Direct commit of frozen action. No model is consulted. Token is consumed on any attempt. */
    @Synchronized fun confirm(token: String, cancelled: () -> Boolean = { false }): ToolResult.Text {
        val pending = gate.consume(token)
        require(pending.workspaceId == canonicalRoot.path) { "Confirmation belongs to another workspace" }
        val action = pending.action
        val target = validate(action)
        require(state(target) == pending.priorState) { "Workspace changed; request a new confirmation" }
        check(!cancelled()) { "Operation cancelled" }
        return when (action) {
            is WorkspaceAction.Read -> error("Read is not a confirmation action")
            is WorkspaceAction.Write -> {
                target.parentFile?.mkdirs()
                val checked = resolve(action.relativePath, true)
                check(!cancelled()) { "Operation cancelled" }
                atomicReplace(checked, action.content, pending.priorState, cancelled)
                ToolResult.Text("Write complete: ${action.relativePath}")
            }
            is WorkspaceAction.Patch -> {
                val updated = patchedText(target, action)
                check(!cancelled()) { "Operation cancelled" }
                atomicReplace(target, updated, pending.priorState, cancelled)
                ToolResult.Text("Patch complete: ${action.relativePath}")
            }
        }
    }

    @Synchronized fun revoke(token: String) { gate.revoke(token) }

    private fun atomicReplace(target: File, content: String, prior: String?, cancelled: () -> Boolean) {
        val temp = File.createTempFile("agent-write-", ".tmp", target.parentFile)
        try {
            temp.writeText(content, Charsets.UTF_8)
            require(state(target) == prior) { "Workspace changed; request a new confirmation" }
            check(!cancelled()) { "Operation cancelled" }
            java.nio.file.Files.move(temp.toPath(), target.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally { temp.delete() }
    }

    private fun validate(action: WorkspaceAction): File {
        val target = resolve(action.relativePath, action !is WorkspaceAction.Read)
        when (action) {
            is WorkspaceAction.Read -> {
                require(target.isFile && target.length() <= maxFileBytes) { "File missing or exceeds read limit" }
            }
            is WorkspaceAction.Write -> {
                require(reviewable(action.content)) { "Unreviewable control characters" }
                require(action.content.length <= 8000 && action.content.toByteArray(Charsets.UTF_8).size <= maxFileBytes) { "Write exceeds reviewable preview limit" }
                require(SecretRedactor.redact(action.content) == action.content) { "Credential-shaped content cannot be written" }
                require(!target.exists() || (target.isFile && target.length() <= maxFileBytes)) { "Invalid write target" }
                if (target.exists()) requireUnchangedText(target)
            }
            is WorkspaceAction.Patch -> {
                require(reviewable(action.expected) && reviewable(action.replacement)) { "Unreviewable control characters" }
                require(action.expected.length <= 4000 && action.replacement.length <= 4000) { "Patch exceeds reviewable preview limit" }
                require(SecretRedactor.redact(action.expected) == action.expected && SecretRedactor.redact(action.replacement) == action.replacement) { "Credential-shaped content cannot be patched" }
                patchedText(target, action)
            }
        }
        return target
    }

    private fun reviewable(text: String): Boolean = Charsets.UTF_8.newEncoder().canEncode(text) && text.all { c ->
        (c.code >= 32 || c == '\n' || c == '\r' || c == '\t') &&
            c.code !in 0x7f..0x9f && c.code !in 0x202a..0x202e && c.code !in 0x2066..0x2069
    }

    private fun patchedText(target: File, action: WorkspaceAction.Patch): String {
        require(target.isFile && target.length() <= maxFileBytes) { "Patch target missing or too large" }
        val original = requireUnchangedText(target)
        val first = original.indexOf(action.expected)
        require(action.expected.isNotEmpty() && first >= 0 && original.indexOf(action.expected, first + action.expected.length) < 0) { "Patch context must occur exactly once" }
        val updated = original.replaceRange(first, first + action.expected.length, action.replacement)
        require(reviewable(updated) && SafeTextPolicy.sanitize(updated) == updated) { "Patched text is not safe for exact review" }
        require(updated.toByteArray(Charsets.UTF_8).size <= maxFileBytes) { "Patched file exceeds size limit" }
        return updated
    }

    private fun requireUnchangedText(target: File): String {
        val read = SafeTextPolicy.readResult(target,maxFileBytes)
        require(read.unchanged && reviewable(read.text)) { "Existing file contains protected or unreviewable data" }
        return read.text
    }

    private fun state(target: File): String? {
        if (!target.exists()) return null
        require(target.isFile && target.length() <= maxFileBytes)
        val digest = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val bytes = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                total += n
                require(total <= maxFileBytes)
                digest.update(bytes, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun resolve(relative: String, forWrite: Boolean): File {
        require(relative.isNotBlank() && !File(relative).isAbsolute && relative.length <= 512) { "Path must be relative to workspace" }
        val rawParts = relative.split('/')
        require(rawParts.all { WorkspacePathPolicy.allowedPart(it) }) { "Invalid, hidden or credential workspace path" }
        var candidate = canonicalRoot
        for (part in rawParts) {
            candidate = File(candidate, part)
            require(!java.nio.file.Files.isSymbolicLink(candidate.toPath())) { "Symbolic links forbidden" }
        }
        val checked = candidate.canonicalFile
        val rootPath = canonicalRoot.path + File.separator
        require(checked.path.startsWith(rootPath)) { "Path escapes workspace" }
        if (!forWrite) require(checked.exists()) { "File does not exist" }
        return checked
    }
}

/** Best-effort masking for common credential-shaped values before file data reaches the model/UI. */
internal object SecretRedactor {
    private val assignments = Regex("(?i)([\\\"']?(?:api[_-]?key|access[_-]?token|refresh[_-]?token|password|passwd|secret|authorization)[\\\"']?\\s*[:=]\\s*)(?:bearer\\s+)?(?:\\\"[^\\\"]*\\\"|'[^']*'|[^\\s,;]+)")
    private val bearer = Regex("(?i)bearer\\s+[A-Za-z0-9._~+/-]{12,}={0,2}")
    // A dotted ghs_ installation token must be masked as a whole, before legacy token patterns.
    private val githubInstallation = Regex("(?i)ghs_[A-Za-z0-9_.-]+")
    private val knownTokenShapes = Regex("(?i)\\b(?:sk-[A-Za-z0-9_-]{20,}|gh[pousr]_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}|AIza[A-Za-z0-9_-]{30,})\\b")
    private val privateKey = Regex("-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|\\z)", setOf(RegexOption.IGNORE_CASE,RegexOption.DOT_MATCHES_ALL))
    fun redact(text: String): String = text.replace(privateKey, "[REDACTED_PRIVATE_KEY]").replace(assignments, "$1[REDACTED]").replace(bearer, "Bearer [REDACTED]").replace(githubInstallation, "[REDACTED_TOKEN]").replace(knownTokenShapes, "[REDACTED_TOKEN]")
}
