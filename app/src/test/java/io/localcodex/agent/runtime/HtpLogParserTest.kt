package io.localcodex.agent.runtime
import org.junit.Assert.*
import org.junit.Test
class HtpLogParserTest {
    @Test fun presenceAndOldLogsAreNotSelectionEvidence() {
        val result=HtpLogParser.parse(sequenceOf(
            "1000.000 42 43 I GenieXSdk: Using 1 device(s): HTP0",
            "1002.000 42 43 I GenieXSdk: Found device: HTP0",
            "1002.500 42 43 I GenieXSdk: Reacquiring HTP sessions before llama.cpp load",
            "1003.000 42 43 I OtherTag: Using 1 device(s): HTP0"
        ),1001000)
        assertTrue(result.readable)
        assertFalse(result.selected)
        assertFalse(result.rejected)
    }
    @Test fun exactSelectionAndRejectionAreDistinctNotHardwareProof() {
        val selected=HtpLogParser.parse(sequenceOf("1002.000 42 43 I GenieXSdk: Using 1 device(s): HTP0"),1001000)
        assertTrue(selected.selected)
        val rejected=HtpLogParser.parse(sequenceOf("1002.000 42 43 W GenieXSdk: Device 'HTP0' not found, skipping"),1001000)
        assertTrue(rejected.rejected)
        assertFalse(rejected.selected)
        val report=HardwareProbe.report(listOf(ProbeRun(ComputeBackend.NPU,null,selected,null)))
        assertTrue(report.contains("htp0_selected_log=true"))
        assertTrue(report.contains("hardware_execution_proven=false"))
    }
}
