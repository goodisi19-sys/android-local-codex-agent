package io.localcodex.agent.runtime

import org.junit.Assert.*
import org.junit.Test

class MeasuredModelSelectorTest {
    private val small = ModelCatalog.qwen15b
    private val large = ModelCatalog.qwen4b
    private fun evidence(spec: ModelSpec, backend: ComputeBackend, latency: Long, time: Long = 1L, valid: Boolean = true) =
        MeasuredRouteEvidence(spec.id, spec.sha256, spec.totalBytes, backend, time, 4096,
            500L, latency, if (valid) 1.0 else .8, if (valid) 5 else 4, 5, 5, false)

    @Test fun basicUsesFastestMeasuredComplexPrefersFourB() {
        val records = listOf(evidence(small, ComputeBackend.CPU, 1000), evidence(large, ComputeBackend.GPU, 4000))
        assertEquals(small, MeasuredModelSelector.choose("Привет", listOf(small, large), records)?.spec)
        val complex = MeasuredModelSelector.choose("Проверь Gradle и архитектуру JNI", listOf(small, large), records)
        assertEquals(large, complex?.spec)
        assertEquals(ComputeBackend.GPU, complex?.backend)
        assertFalse(complex!!.evidence.acceleratorProven)
    }

    @Test fun excludesUninstalledUnvalidatedMismatchedAndDisabled() {
        val records = listOf(evidence(small, ComputeBackend.CPU, 1, valid = false),
            evidence(large, ComputeBackend.GPU, 1), evidence(ModelCatalog.minicpm15b, ComputeBackend.CPU, 1),
            evidence(small, ComputeBackend.GPU, 1).copy(modelSha256 = "wrong"))
        assertNull(MeasuredModelSelector.choose("hi", listOf(small, ModelCatalog.minicpm15b), records))
    }

    @Test fun latestFailureInvalidatesOlderSuccessAndLimitsAttempts() {
        val records = listOf(evidence(small, ComputeBackend.CPU, 5, time = 2L, valid = false),
            evidence(small, ComputeBackend.CPU, 2, time = 1L),
            evidence(small, ComputeBackend.GPU, 10), evidence(large, ComputeBackend.CPU, 20),
            evidence(large, ComputeBackend.GPU, 30))
        val choices = MeasuredModelSelector.ranked("hello", listOf(small, large), records)
        assertEquals(2, choices.size)
        assertEquals(ComputeBackend.GPU, choices.first().backend)
        assertFalse(choices.any { it.spec == small && it.backend == ComputeBackend.CPU })
    }

    @Test fun rejectsIncompleteOrWrongBenchmarkIdentity() {
        val profile = NativeProfile(1.0, 2.0, 3.0, 10, 5, 5.0, 1.0, "eos")
        val cases = listOf("ru-extract", "workspace-tool", "ru-reason", "numeric", "instruction")
            .map { ProbeCase(it, true, 10L, 1L, profile) }
        val measured = BackendMeasurement(small.id, ComputeBackend.CPU, 10L, cases, 1, 1,
            contextTokens = 2048, modelSha256 = small.sha256, modelBytes = small.totalBytes)
        assertTrue(MeasuredRouteEvidence.from(small, measured)!!.validated)
        assertNull(MeasuredRouteEvidence.from(large, measured))
        assertNull(MeasuredRouteEvidence.from(small, measured.copy(cases = cases.dropLast(1))))
        val failed = measured.copy(cases = cases.map { it.copy(passed = false, nativeProfile = null) })
        assertFalse(MeasuredRouteEvidence.from(small, failed)!!.validated)
    }
    @Test fun diagnosticModelAndRequestedNpuNeverEnterAutomaticRouting() {
        val records=listOf(evidence(small,ComputeBackend.NPU,1),evidence(ModelCatalog.npuProbe,ComputeBackend.CPU,1))
        assertNull(MeasuredModelSelector.choose("hello",listOf(small,ModelCatalog.npuProbe),records))
        assertFalse(ModelCatalog.npuProbe.canLoad)
    }
}
