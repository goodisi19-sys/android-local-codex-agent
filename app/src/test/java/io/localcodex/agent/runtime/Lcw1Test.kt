package io.localcodex.agent.runtime

import io.localcodex.agent.core.ChatMessage
import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class Lcw1Test {
    @Test fun requestCountsUtf8BytesNotCharacters() {
        val request = Lcw1.request(listOf(ChatMessage("user", "Привет")), 48)
        assertEquals("LCW1\n1\n48\nuser\n12\nПривет\n", request.toString(Charsets.UTF_8))
    }
    @Test fun readsExactMultilinePayloadAndMetrics() {
        val frame = Lcw1.response(ByteArrayInputStream("LCW1\nok\neos\n1\n2\n3\n4\n5\n3\na\nb\n".toByteArray()))
        assertEquals("a\nb", frame.payload)
        assertEquals(2L, frame.metrics.wallMs ?: -1L)
        assertEquals(3L, frame.metrics.internalFirstTokenMs ?: -1L)
        assertEquals(5, frame.metrics.outputTokens)
    }
    @Test fun rejectsMalformedAndOversizedFrames() {
        fun bad(s: String) = assertThrows(Exception::class.java) { Lcw1.response(ByteArrayInputStream(s.toByteArray())) }
        bad("junk\n")
        bad("LCW1\nok\neos\n1\n2\n3\n4\n5\n65537\n")
        bad("LCW1\nok\neos\n1\n2\n3\n4\n5\n2\nx\n")
        bad("LCW1\nok\nunknown\n1\n2\n3\n4\n5\n0\n\n")
        bad("LCW1\nok\neos\n1\n2\n3\n4\n5\n1\n\u0000\n")
    }
    @Test fun rejectsInvalidRequestRolesAndLimits() {
        assertThrows(IllegalArgumentException::class.java) { Lcw1.request(listOf(ChatMessage("tool", "x")), 32) }
        assertThrows(IllegalArgumentException::class.java) { Lcw1.request(listOf(ChatMessage("user", "x")), 513) }
        assertThrows(IllegalArgumentException::class.java) { Lcw1.request(listOf(ChatMessage("user", "x".repeat(16385))), 32) }
        assertThrows(IllegalArgumentException::class.java) { Lcw1.request(listOf(ChatMessage("user", "\u0000")), 32) }
    }
}
