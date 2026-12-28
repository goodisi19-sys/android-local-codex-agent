package io.localcodex.agent.session

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class SessionStoreTest {
    @Rule @JvmField val folder = TemporaryFolder()

    @Test fun restoreInterruptedDoesNotReconstructPendingAction() {
        val path = folder.newFolder()
        val first = SessionStore(path)
        first.appendChat(SessionRole.USER, "edit test file")
        first.checkpoint(TaskPhase.AWAITING_CONFIRMATION)
        val restarted = SessionStore(path)
        val restored = restarted.restore()
        assertTrue(restored.recovered)
        assertEquals(TaskPhase.INTERRUPTED, restored.taskPhase)
        assertEquals("edit test file", restored.messages.single().text)
        assertFalse(restarted.restore().recovered)
        assertEquals(TaskPhase.INTERRUPTED, restarted.restore().taskPhase)
    }

    @Test fun redactsCredentialBeforeWritingAndExport() {
        val path = folder.newFolder()
        val store = SessionStore(path)
        val secret = "ghp_abcdefghijklmnopqrstuvwxyz123456"
        val response = store.appendChat(SessionRole.USER, "token = $secret")
        assertFalse(response.text.contains(secret))
        assertFalse(path.resolve("session-v1.bin").readBytes().toString(Charsets.UTF_8).contains(secret))
        assertFalse(store.context().single().content.contains(secret))
    }

    @Test fun boundsHistoryAndContextAndPreservesOrder() {
        val store = SessionStore(folder.newFolder())
        repeat(110) { i -> store.appendChat(if (i % 2 == 0) SessionRole.USER else SessionRole.ASSISTANT, "entry-$i") }
        val saved = store.restore()
        assertEquals(100, saved.messages.size)
        assertEquals("entry-109", saved.messages.last().text)
        val context = store.context(maxChars = 30, maxMessages = 3)
        assertEquals(listOf("entry-108", "entry-109"), context.map { it.content })
        assertEquals(listOf("user", "assistant"), context.map { it.role })
    }

    @Test fun clearRemovesHistoryAndMarker() {
        val path = folder.newFolder()
        val store = SessionStore(path)
        store.appendChat(SessionRole.ASSISTANT, "old text")
        store.checkpoint(TaskPhase.RUNNING)
        store.clear()
        val next = SessionStore(path).restore()
        assertTrue(next.messages.isEmpty())
        assertEquals(TaskPhase.IDLE, next.taskPhase)
    }

    @Test fun corruptFileFailsClosed() {
        val path = folder.newFolder()
        path.resolve("session-v1.bin").writeText("invalid")
        val snapshot = SessionStore(path).restore()
        assertTrue(snapshot.messages.isEmpty())
        assertEquals(TaskPhase.INTERRUPTED, snapshot.taskPhase)
        assertTrue(snapshot.recovered)
    }
}
