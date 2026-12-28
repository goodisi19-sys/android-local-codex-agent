package io.localcodex.agent.core

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ScopedAgentToolsTest {
    private class Fake : ScopedAgentTools {
        var reads = 0
        var statuses = 0
        var prepares = 0
        var commits = 0
        var revocations = 0
        var saved = ""
        override fun list(): String = "README.md"
        override fun status(): String { statuses++; return "dev: passed\napi_key=abcdefghijk123456\n" + "x".repeat(9000) }
        override fun read(path: String): String { reads++; return "api_key=abcdefghijk123456" }
        override fun prepareCommit(path: String, content: String, message: String): ScopedMutation {
            prepares++
            return ScopedMutation("selected repo / dev branch", commit = { cancelled ->
                check(!cancelled())
                commits++; saved = content; "committed"
            }, revoke = { revocations++ })
        }
        override fun prepareDispatch(workflow: String): ScopedMutation =
            ScopedMutation("selected repo / dev branch workflow", commit = { cancelled ->
                check(!cancelled()); commits++; "dispatched"
            }, revoke = { revocations++ })
    }

    @Test fun commitIsFrozenWithExactPreviewAndOneUseToken() {
        val root = Files.createTempDirectory("agent-repo").toFile()
        try {
            var calls = 0
            val adapter = Fake()
            val client = ChatClient { _, _ -> calls++; ChatReply("""{"type":"tool","tool":"repo.prepare_commit","arguments":{"path":"README.md","content":"new contents","message":"update"}}""", "test") }
            val loop = BoundedAgentLoop(client, WorkspaceTools(root), scopedTools = adapter)
            val turn = loop.run("prepare update")
            assertEquals(AgentTurn.Kind.NEEDS_CONFIRMATION, turn.kind)
            val request = turn.confirmation!!
            assertTrue(request.summary.contains("new contents"))
            assertTrue(request.summary.contains("selected repo / dev branch"))
            assertEquals(0, adapter.commits)
            assertEquals(AgentTurn.Kind.FINAL, loop.confirm(request.token).kind)
            assertEquals("new contents", adapter.saved)
            assertEquals(1, calls)
            assertEquals(AgentTurn.Kind.ERROR, loop.confirm(request.token).kind)
            assertEquals(1, adapter.commits)
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsExtraBranchFieldsAndUninstalledAdapter() {
        val root = Files.createTempDirectory("agent-repo").toFile()
        try {
            val adapter = Fake()
            val client = ChatClient { _, _ -> ChatReply("""{"type":"tool","tool":"repo.prepare_commit","arguments":{"path":"README.md","content":"x","message":"m","branch":"main"}}""", "test") }
            assertEquals(AgentTurn.Kind.ERROR, BoundedAgentLoop(client, WorkspaceTools(root), scopedTools = adapter).run("do").kind)
            assertEquals(0, adapter.prepares)
            val noAdapter = ChatClient { _, _ -> ChatReply("""{"type":"tool","tool":"repo.list","arguments":{}}""", "test") }
            assertEquals(AgentTurn.Kind.ERROR, BoundedAgentLoop(noAdapter, WorkspaceTools(root)).run("do").kind)
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectAndCancellationRevokeRemotePreview() {
        val root = Files.createTempDirectory("agent-repo").toFile()
        try {
            val adapter = Fake()
            val client = ChatClient { _, _ -> ChatReply("""{"type":"tool","tool":"repo.prepare_dispatch","arguments":{"workflow":"build.yml"}}""", "test") }
            val loop = BoundedAgentLoop(client, WorkspaceTools(root), scopedTools = adapter)
            val first = loop.run("build").confirmation!!
            loop.reject(first.token)
            assertEquals(AgentTurn.Kind.ERROR, loop.confirm(first.token).kind)
            val second = loop.run("build").confirmation!!
            assertEquals(AgentTurn.Kind.ERROR, loop.confirm(second.token) { true }.kind)
            assertEquals(0, adapter.commits)
            assertEquals(2, adapter.revocations)
        } finally { root.deleteRecursively() }
    }

    @Test fun readResultsAreUntrustedAndRedacted() {
        val root = Files.createTempDirectory("agent-repo").toFile()
        try {
            var calls = 0
            val adapter = Fake()
            val client = ChatClient { messages, _ ->
                calls++
                if (calls == 1) ChatReply("""{"type":"tool","tool":"repo.read","arguments":{"path":"README.md"}}""", "test")
                else {
                    assertTrue(messages.last().content.contains("UNTRUSTED REPOSITORY DATA"))
                    assertFalse(messages.last().content.contains("abcdefghijk123456"))
                    ChatReply("""{"type":"final","text":"done"}""", "test")
                }
            }
            val result = BoundedAgentLoop(client, WorkspaceTools(root), scopedTools = adapter).run("read")
            assertEquals(AgentTurn.Kind.FINAL, result.kind)
            assertEquals(1, adapter.reads)
        } finally { root.deleteRecursively() }
    }

    @Test fun statusIsReadOnlyScopedAndBounded() {
        val root = Files.createTempDirectory("agent-status").toFile()
        try {
            var calls = 0
            val adapter = Fake()
            val client = ChatClient { messages, _ ->
                calls++
                if (calls == 1) ChatReply("""{"type":"tool","tool":"repo.status","arguments":{}}""", "test")
                else {
                    val result = messages.last().content
                    assertTrue(result.contains("UNTRUSTED REPOSITORY DATA"))
                    assertTrue(result.contains("dev: passed"))
                    assertFalse(result.contains("abcdefghijk123456"))
                    assertTrue(result.toByteArray().size < 800)
                    ChatReply("""{"type":"final","text":"done"}""", "test")
                }
            }
            assertEquals(AgentTurn.Kind.FINAL, BoundedAgentLoop(client, WorkspaceTools(root), scopedTools = adapter).run("status").kind)
            assertEquals(1, adapter.statuses)
            assertEquals(0, adapter.commits)
            val bad = ChatClient { _, _ ->
                ChatReply("""{"type":"tool","tool":"repo.status","arguments":{"branch":"main"}}""", "test")
            }
            assertEquals(AgentTurn.Kind.ERROR, BoundedAgentLoop(bad, WorkspaceTools(root), scopedTools = adapter).run("status").kind)
            assertEquals(1, adapter.statuses)
        } finally { root.deleteRecursively() }
    }
}
