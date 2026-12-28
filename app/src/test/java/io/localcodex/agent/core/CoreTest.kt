package io.localcodex.agent.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    @Test fun jsonRoundTripEscapesAndParses() {
        val value = Json.obj("s" to Json.str("a\n\"b"), "n" to JsonValue.Num(4.0))
        val parsed = Json.parse(Json.stringify(value)).asObject()
        assertEquals("a\n\"b", parsed.getValue("s").asString())
    }

    @Test fun excessiveJsonNestingFailsClosedWithoutMutation() {
        val nested="[".repeat(9000)+"]".repeat(9000)
        assertThrows(IllegalArgumentException::class.java){Json.parse(nested)}
        assertThrows(IllegalArgumentException::class.java){Json.parse("{\"a\":".repeat(100)+"0"+"}".repeat(100))}
        val root=Files.createTempDirectory("deep-plan").toFile()
        try {
            val model=ChatClient{_,_->ChatReply(nested,null)}
            val result=BoundedAgentLoop(model,WorkspaceTools(root)).run("write file")
            assertEquals(AgentTurn.Kind.ERROR,result.kind)
            assertTrue(root.listFiles()!!.isEmpty())
        } finally {root.deleteRecursively()}
    }

    @Test fun routerUsesOnlyValidatedAvailableMeasuredBackends() {
        val result = ModelRouter(RoutingPolicy(minimumQuality = .7)).choose(listOf(
            BackendOutcome("cpu", true, true, .8, 2_000),
            BackendOutcome("gpu-unvalidated", true, false, 1.0, 1),
            BackendOutcome("offline", false, true, .99, 1)
        ))
        assertEquals("cpu", result?.backendId)
    }

    @Test fun workspaceBlocksTraversalAndRequiresExactWriteApproval() {
        val root = Files.createTempDirectory("agent-ws").toFile()
        try {
            File(root, "a.txt").writeText("safe")
            val tools = WorkspaceTools(root)
            assertEquals("safe", (tools.execute(WorkspaceAction.Read("a.txt")) as ToolResult.Text).text)
            assertThrows(IllegalArgumentException::class.java) { tools.execute(WorkspaceAction.Read("../secret")) }
            val action = WorkspaceAction.Write("a.txt", "updated")
            val pending = tools.execute(action) as ToolResult.NeedsConfirmation
            assertTrue(tools.confirm(pending.request.token) is ToolResult.Text)
            assertEquals("updated", File(root, "a.txt").readText())
            assertThrows(IllegalArgumentException::class.java) { tools.confirm(pending.request.token) }
        } finally { root.deleteRecursively() }
    }

    @Test fun patchRequiresUniqueContextAndApproval() {
        val root = Files.createTempDirectory("agent-patch").toFile()
        try {
            val f = File(root, "a.txt"); f.writeText("one two one")
            val tools = WorkspaceTools(root)
            val duplicate = WorkspaceAction.Patch("a.txt", "one", "x")
            assertThrows(IllegalArgumentException::class.java) { tools.execute(duplicate) }
            val exact = WorkspaceAction.Patch("a.txt", "two", "three")
            val request = tools.execute(exact) as ToolResult.NeedsConfirmation
            tools.confirm(request.request.token)
            assertEquals("one three one", f.readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun agentStopsAtConfiguredStepLimit() {
        val root = Files.createTempDirectory("agent-loop").toFile()
        try {
            var calls = 0
            val client = ChatClient { _, _ -> calls++; ChatReply("{\"type\":\"tool\",\"tool\":\"workspace.read\",\"arguments\":{\"path\":\"a.txt\"}}", "test") }
            File(root, "a.txt").writeText("data")
            val result = BoundedAgentLoop(client, WorkspaceTools(root), maxSteps = 2).run("read")
            assertEquals(2, calls)
            assertEquals(AgentTurn.Kind.PARTIAL, result.kind)
        } finally { root.deleteRecursively() }
    }

    @Test fun localhostClientRejectsRemoteEndpoint() {
        assertThrows(IllegalArgumentException::class.java) { LocalChatClient("https://example.com/v1/chat/completions", "model") }
    }

    @Test fun commonCredentialsAreMaskedFromWorkspaceOutput() {
        val masked = SecretRedactor.redact("api_key=abcdefghijk123456 Authorization: Bearer abcdefghijklmnopqrstuvwxyz")
        assertFalse(masked.contains("abcdefghijk123456"))
        assertFalse(masked.contains("abcdefghijklmnopqrstuvwxyz"))
    }

    @Test fun approvalsAreOpaqueIndependentAndRevocable() {
        val root = Files.createTempDirectory("agent-opaque").toFile()
        try {
            var now = 100L
            val tools = WorkspaceTools(root, ConfirmationGate(ttlMs = 10L, nowMs = { now }))
            val action = WorkspaceAction.Write("a.txt", "abc")
            val a = (tools.execute(action) as ToolResult.NeedsConfirmation).request
            val b = (tools.execute(action) as ToolResult.NeedsConfirmation).request
            assertNotEquals(a.token, b.token)
            tools.revoke(a.token)
            assertThrows(IllegalArgumentException::class.java) { tools.confirm(a.token) }
            tools.confirm(b.token)
            val expired = (tools.execute(action) as ToolResult.NeedsConfirmation).request
            now = 111L
            assertThrows(IllegalArgumentException::class.java) { tools.confirm(expired.token) }
        } finally { root.deleteRecursively() }
    }

    @Test fun confirmationNeverRerunsModelAndCancellationPreventsWrite() {
        val root = Files.createTempDirectory("agent-confirm").toFile()
        try {
            var calls = 0
            val client = ChatClient { _, _ ->
                calls++
                ChatReply("""{"type":"tool","tool":"workspace.write","arguments":{"path":"a.txt","content":"approved payload"}}""", "test")
            }
            val loop = BoundedAgentLoop(client, WorkspaceTools(root))
            val first = loop.run("write").confirmation!!
            assertTrue(first.summary.contains("approved payload"))
            assertEquals(AgentTurn.Kind.ERROR, loop.confirm(first.token) { true }.kind)
            assertFalse(File(root, "a.txt").exists())
            val second = loop.run("write").confirmation!!
            assertEquals(AgentTurn.Kind.FINAL, loop.confirm(second.token).kind)
            assertEquals(2, calls)
            assertEquals("approved payload", File(root, "a.txt").readText())
        } finally { root.deleteRecursively() }
    }

    @Test fun validatesBeforeApprovalAndFailsOnChangedWorkspace() {
        val root = Files.createTempDirectory("agent-stale").toFile()
        try {
            val f = File(root, "a.txt").apply { writeText("old") }
            val tools = WorkspaceTools(root)
            assertThrows(IllegalArgumentException::class.java) { tools.execute(WorkspaceAction.Write(".git/config", "x")) }
            assertThrows(IllegalArgumentException::class.java) { tools.execute(WorkspaceAction.Write("../x", "x")) }
            val request = (tools.execute(WorkspaceAction.Write("a.txt", "approved")) as ToolResult.NeedsConfirmation).request
            f.writeText("modified after proposal")
            assertThrows(IllegalArgumentException::class.java) { tools.confirm(request.token) }
            assertEquals("modified after proposal", f.readText())
        } finally { root.deleteRecursively() }
    }
}
