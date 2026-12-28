package io.localcodex.agent.github

/**
 * Transport-safety checks only; GitHub authenticates the opaque value.
 * GitHub installation tokens (including Actions GITHUB_TOKEN) moved to a variable-length
 * ghs_APPID_JWT format in 2026. Do not decode JWT or assume the old 40/512 character bounds.
 * 4096 is a local defensive cap, not a documented GitHub maximum.
 */
internal object GitHubTokenFormat {
    private val legacy = Regex("[A-Za-z0-9_]+")
    private val installation = Regex("ghs_[A-Za-z0-9_.-]+")
    fun isTransportSafe(token: String): Boolean =
        if (token.startsWith("ghs_")) token.length in 20..4096 && installation.matches(token)
        else token.length in 20..512 && legacy.matches(token)
    fun requireSafe(token:String) { require(isTransportSafe(token)) { "Invalid GitHub token" } }
}
