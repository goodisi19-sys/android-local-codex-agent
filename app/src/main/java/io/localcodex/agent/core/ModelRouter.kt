package io.localcodex.agent.core

data class BackendOutcome(
    val backendId: String,
    val available: Boolean,
    val validated: Boolean,
    val qualityScore: Double,
    val medianLatencyMs: Long,
    val lastError: String? = null,
    val acceleratorProven: Boolean = false
)

data class RoutingPolicy(val minimumQuality: Double = 0.0, val latencyWeight: Double = 0.15)

/** Picks only from measured, available outcomes; unproven accelerators are never advertised as proven. */
class ModelRouter(private val policy: RoutingPolicy = RoutingPolicy()) {
    fun choose(outcomes: List<BackendOutcome>): BackendOutcome? = outcomes.asSequence()
        .filter { it.available && it.validated && it.qualityScore >= policy.minimumQuality && it.medianLatencyMs >= 0 }
        .maxByOrNull { it.qualityScore - policy.latencyWeight * (it.medianLatencyMs / 1000.0) }
}
