package io.localcodex.agent.runtime

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RuntimeLeaseTest {
    @Test fun runtimeOwnershipIsExclusiveUntilRelease() {
        val geniex = RuntimeLease.acquire("GenieX")
        try {
            assertTrue(RuntimeLease.isOccupied())
            try { RuntimeLease.acquire("Omni"); fail("Second owner acquired") } catch (_: IllegalStateException) {}
        } finally { geniex.release() }
        val omni = RuntimeLease.acquire("Omni")
        try { assertTrue(RuntimeLease.isOccupied()) } finally { omni.release() }
        assertFalse(RuntimeLease.isOccupied())
    }

    @Test fun staleOwnerCannotReleaseNewLease() {
        val old = RuntimeLease.acquire("Omni")
        old.release()
        val current = RuntimeLease.acquire("GenieX")
        try {
            old.release()
            assertTrue(RuntimeLease.isOccupied())
            try { RuntimeLease.acquire("Omni probe"); fail("Stale release reopened slot") } catch (_: IllegalStateException) {}
        } finally { current.release() }
    }

    @Test fun racingBackendStartsPermitOneOwner() {
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        val first = pool.submit<RuntimeLease.Lease?> { start.await(); runCatching { RuntimeLease.acquire("GenieX") }.getOrNull() }
        val second = pool.submit<RuntimeLease.Lease?> { start.await(); runCatching { RuntimeLease.acquire("Omni") }.getOrNull() }
        var leases = emptyList<RuntimeLease.Lease>()
        try {
            start.countDown()
            leases = listOfNotNull(first.get(5,TimeUnit.SECONDS), second.get(5,TimeUnit.SECONDS))
            assertEquals(1, leases.size)
        } finally { leases.forEach { it.release() }; pool.shutdownNow() }
    }
}
