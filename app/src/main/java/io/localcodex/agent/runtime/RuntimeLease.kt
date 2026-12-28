package io.localcodex.agent.runtime

/**
 * One process-wide slot shared by all native inference runtimes, including probes.
 * A lease is an identity-bearing capability: an old teardown cannot unlock a newer runtime.
 * Owners release only after a successful native close or confirmed process exit.
 */
internal object RuntimeLease {
    private val lock = Any()
    private var active: Lease? = null

    internal class Lease internal constructor(val owner: String) {
        /** Call only when no native resources remain. Idempotent and identity checked. */
        fun release() = synchronized(lock) {
            if (active === this) active = null
        }
    }

    fun acquire(owner: String): Lease = synchronized(lock) {
        require(owner.isNotBlank())
        check(active == null) { "A native runtime is active or teardown was not confirmed" }
        Lease(owner).also { active = it }
    }

    fun isOccupied(): Boolean = synchronized(lock) { active != null }
}
