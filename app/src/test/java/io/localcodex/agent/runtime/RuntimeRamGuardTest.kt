package io.localcodex.agent.runtime

import org.junit.Assert.*
import org.junit.Test

/**
 * Replays the available-memory values actually recorded by the owner's SM8750.
 * The Android low-memory threshold was not recorded; the tested thresholds are
 * scenarios, not measurements of the phone. This tests policy, not acceleration.
 */
class RuntimeRamGuardTest {
    private val mib = 1024L * 1024
    private val primary = ModelCatalog.qwen4b

    @Test fun exactLoadAndContextBoundaries() {
        val threshold = 512 * mib
        val minimum = RuntimeRamGuard.requiredAvailableBytes(primary) + threshold
        assertFalse(RuntimeRamGuard.mayLoad(primary, RuntimeMemory(minimum - 1, threshold, false)))
        assertTrue(RuntimeRamGuard.mayLoad(primary, RuntimeMemory(minimum, threshold, false)))
        assertEquals(2048, RuntimeRamGuard.contextTokens(primary, RuntimeMemory(minimum, threshold, false)))
        assertEquals(2048, RuntimeRamGuard.contextTokens(primary, RuntimeMemory(minimum + 256*mib - 1, threshold, false)))
        assertEquals(4096, RuntimeRamGuard.contextTokens(primary, RuntimeMemory(minimum + 256*mib, threshold, false)))
        assertFalse(RuntimeRamGuard.mayLoad(primary, RuntimeMemory(minimum + 1024*mib, threshold, true)))
    }

    @Test fun replayObservedAvailableRamWithExplicitThresholdScenarios() {
        // Device diagnostics from December 25, 2026; 12 GB nominal, 11,661,385,728 B total.
        val observed = listOf(3276910592L, 3440222208L, 3619397632L, 3944595456L)
        val thresholds = listOf(256L, 512L, 768L).map { it * mib }
        for (available in observed) for (threshold in thresholds) {
            val memory = RuntimeMemory(available, threshold, false)
            val freeAfterWeights = available - primary.totalBytes
            val canLoad = freeAfterWeights >= 768*mib + threshold
            assertEquals("available=$available, threshold=$threshold", canLoad,
                RuntimeRamGuard.mayLoad(primary, memory))
            if (canLoad) {
                val expected = if (freeAfterWeights >= 1024*mib + threshold) 4096 else 2048
                assertEquals(expected, RuntimeRamGuard.contextTokens(primary, memory))
            }
            assertFalse(RuntimeRamGuard.mayLoad(primary, memory.copy(lowMemory=true)))
            assertFalse(RuntimeRamGuard.mayLoad(ModelCatalog.minicpm15b, memory))
            assertFalse(RuntimeRamGuard.mayLoad(ModelCatalog.qwen4moe, memory))
        }
    }

    @Test fun availableRamIsReevaluatedAfterAndroidReclaimsMemory() {
        val threshold = 512*mib
        val underPressure = RuntimeMemory(3_000_000_000L, threshold, true)
        val recovered = RuntimeMemory(8*mib*1024, threshold, false)
        val nearFull = RuntimeMemory(10*mib*1024 + 512*mib, threshold, false)
        assertFalse(RuntimeRamGuard.mayLoad(primary, underPressure))
        assertTrue(RuntimeRamGuard.mayLoad(primary, recovered))
        assertEquals(4096, RuntimeRamGuard.contextTokens(primary, recovered))
        // Resource fit and runtime compatibility are separate. Do not mark an
        // unsupported model runnable merely because a high-memory profile fits.
        assertFalse(RuntimeRamGuard.mayLoad(ModelCatalog.minicpm15b, recovered))
        assertTrue(RuntimeRamGuard.mayLoad(ModelCatalog.minicpm15b, nearFull))
        assertFalse(ModelCatalog.minicpm15b.canLoad)
        assertFalse(RuntimeRamGuard.mayLoad(ModelCatalog.qwen4moe, nearFull))
    }

    @Test fun smallerFallbackCanFitWhenPrimaryCannot() {
        val memory = RuntimeMemory(2684354560L, 512*mib, false)
        assertFalse(RuntimeRamGuard.mayLoad(primary, memory))
        assertTrue(RuntimeRamGuard.mayLoad(ModelCatalog.qwen15b, memory))
        assertFalse(RuntimeRamGuard.mayLoad(ModelCatalog.qwen15b, memory.copy(lowMemory=true)))
    }
}
