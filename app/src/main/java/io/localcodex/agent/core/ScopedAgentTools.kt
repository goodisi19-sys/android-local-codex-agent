package io.localcodex.agent.core

/**
 * Host-owned capability bound to one explicitly selected repository and development branch.
 * No repository, branch, URL or credential argument is accepted from a model.
 * All reads must be bounded and secrets omitted by the implementation.
 */
interface ScopedAgentTools {
    fun list(): String
    /** Selected branch status summary only; do not return workflow logs or secrets. */
    fun status(): String = "Repository status is unavailable in this adapter."
    fun issues(): String = "Issue metadata unavailable."
    fun pullRequests(): String = "Pull request metadata unavailable."
    fun changes(): String = "Branch comparison unavailable."
    fun buildStatus(): String = "Exact build status unavailable."
    fun read(path: String): String
    fun prepareCommit(path: String, content: String, message: String): ScopedMutation
    fun prepareDispatch(workflow: String): ScopedMutation
}

/** Host must freeze scope/payload, validate stale remote state, and check cancellation immediately before mutation. */
data class ScopedMutation(val preview: String, val commit: (cancelled: () -> Boolean) -> String, val revoke: () -> Unit = {})

internal class ScopedConfirmationGate(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private data class Pending(val mutation: ScopedMutation, val expiresAt: Long)
    private val pending = mutableMapOf<String, Pending>()
    private val random = java.security.SecureRandom()
    @Synchronized fun request(mutation: ScopedMutation, payloadPreview: String): ConfirmationRequest {
        require(mutation.preview.isNotBlank() && mutation.preview.length <= 8000)
        val full = payloadPreview + "\n\nНазначение и предварительная проверка:\n" + mutation.preview
        require(SecretRedactor.redact(full) == full) { "Credential-shaped preview rejected" }
        val expired = pending.filterValues { it.expiresAt <= nowMs() }.keys.toList()
        expired.forEach { key -> pending.remove(key)?.mutation?.let { runCatching { it.revoke() } } }
        require(pending.size < 16) { "Too many confirmations" }
        var token: String
        do {
            val bytes = ByteArray(32).also { random.nextBytes(it) }
            token = "repo-" + bytes.joinToString("") { "%02x".format(it) }
        } while (pending.containsKey(token))
        pending[token] = Pending(mutation, nowMs() + 120_000L)
        val issuedToken = token
        expiryExecutor.schedule({ revoke(issuedToken) }, 120_000L, java.util.concurrent.TimeUnit.MILLISECONDS)
        return ConfirmationRequest(token, full)
    }
    fun confirm(token: String, cancelled: () -> Boolean): String {
        val mutation = synchronized(this) {
            val value = pending.remove(token) ?: throw IllegalArgumentException("Confirmation missing or already used")
            if (value.expiresAt <= nowMs()) {
                runCatching { value.mutation.revoke() }
                throw IllegalArgumentException("Confirmation expired")
            }
            value.mutation
        }
        try {
            check(!cancelled()) { "Operation cancelled" }
            // Once consumed, cancellation must be propagated by host's atomic cancellation predicate;
            // remote operations cannot be undone if submission has already completed.
            return mutation.commit(cancelled)
        } finally { runCatching { mutation.revoke() } }
    }
    @Synchronized fun revoke(token: String) { pending.remove(token)?.mutation?.let { runCatching { it.revoke() } } }
    private companion object {
        val expiryExecutor = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "repo-confirmation-expiry").apply { isDaemon = true }
        }
    }
}
