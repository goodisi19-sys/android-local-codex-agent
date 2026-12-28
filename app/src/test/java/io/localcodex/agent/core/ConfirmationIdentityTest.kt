package io.localcodex.agent.core

import org.junit.Assert.*
import org.junit.Test

class ConfirmationIdentityTest {
    @Test fun delayedDialogEventNeverTargetsReplacement() {
        assertTrue(matchesConfirmationIdentity("A", "A", "A", null))
        assertFalse(matchesConfirmationIdentity("A", "B", "B", null))
        assertFalse(matchesConfirmationIdentity("A", "B", null, "B"))
        assertTrue(matchesConfirmationIdentity("B", "B", null, "B"))
        assertFalse(matchesConfirmationIdentity("B", null, null, null))
        assertFalse(matchesConfirmationIdentity("B", "B", null, null))
        assertFalse(matchesConfirmationIdentity("", "", "", null))
    }
}
