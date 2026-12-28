package io.localcodex.agent.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class WorkspaceDiscoveryTest {
    @Test fun listShowsExactRelativePathsButNotHiddenCredentialsOrLinks() {
        val root = Files.createTempDirectory("discovery-list").toFile()
        val outside = Files.createTempFile("discovery-secret", ".txt")
        try {
            File(root,"src").mkdir()
            File(root,"src/тест.kt").writeText("code")
            File(root,"credentials.json").writeText("private")
            File(root,"local.properties").writeText("private")
            File(root,".hidden").writeText("private")
            Files.createSymbolicLink(File(root, "outside.txt").toPath(), outside)
            val tools = WorkspaceTools(root)
            val rootList = tools.list("").text
            assertTrue(rootList.contains("src/"))
            assertFalse(rootList.contains("credential"))
            assertFalse(rootList.contains("local.properties"))
            assertFalse(rootList.contains(".hidden"))
            assertFalse(rootList.contains("outside.txt"))
            assertTrue(tools.list("src").text.contains("src/тест.kt"))
        } finally { root.deleteRecursively(); Files.deleteIfExists(outside) }
    }

    @Test fun searchIsLiteralAndRedactsBeforeMatching() {
        val root = Files.createTempDirectory("discovery-search").toFile()
        try {
            File(root,"src").mkdir()
            File(root,"src/a.txt").writeText("first\nvalue [x] api_key=abcdefghijk123456\nlast")
            File(root,"src/b.txt").writeText("x no brackets")
            File(root,"credentials.json").writeText("value [x] private")
            File(root,"broken.txt").writeBytes(byteArrayOf(91, 120, 93, -1))
            val tools = WorkspaceTools(root)
            val result = tools.search("", "[x]").text
            assertTrue(result.contains("src/a.txt:2:"))
            assertTrue(result.contains("[x]"))
            assertTrue(result.contains("[REDACTED]"))
            assertFalse(result.contains("abcdefghijk123456"))
            assertFalse(result.contains("src/b.txt"))
            assertFalse(result.contains("credentials.json"))
            assertFalse(result.contains("broken.txt"))
            assertFalse(tools.search("", "abcdefghijk123456").text.contains("src/a.txt"))
        } finally { root.deleteRecursively() }
    }

    @Test fun traversalCredentialDirectoriesAndCancellationAreRejected() {
        val root = Files.createTempDirectory("discovery-path").toFile()
        try {
            File(root,"credentials").mkdir()
            val tools = WorkspaceTools(root)
            for (path in listOf("../", "/etc", "a/../", ".git", "credentials", "a\\\\b", "C:")) {
                assertThrows(IllegalArgumentException::class.java) { tools.list(path) }
                assertThrows(IllegalArgumentException::class.java) { tools.search(path, "x") }
            }
            assertThrows(IllegalStateException::class.java) { tools.list("", cancelled = { true }) }
            assertThrows(IllegalStateException::class.java) { tools.search("", "x") { true } }
            File(root, "safe.txt").writeText("x".repeat(8192))
            var checks = 0
            assertThrows(IllegalStateException::class.java) { tools.search("", "x") { ++checks >= 4 } }
        } finally { root.deleteRecursively() }
    }

    @Test fun discoveryLimitsOutputBytesAndPreservesCompletePaths() {
        val root = Files.createTempDirectory("discovery-bounds").toFile()
        try {
            repeat(80) { n -> File(root, "file-${n}-${"б".repeat(12)}.txt").writeText("needle") }
            val tools = WorkspaceTools(root)
            val listed = tools.list("").text
            val searched = tools.search("", "needle").text
            assertTrue(listed.contains("[Partial results:"))
            assertTrue(searched.contains("[Partial results:"))
            assertTrue(listed.toByteArray().size <= 650)
            assertTrue(searched.toByteArray().size <= 650)
            assertTrue(listed.lineSequence().filterNot { it.startsWith("[") }.all { File(root, it).exists() })
            assertTrue(searched.lineSequence().filterNot { it.startsWith("[") }.all { File(root, it.substringBefore(':')).exists() })
        } finally { root.deleteRecursively() }
    }

    @Test fun loopSchemaIsStrictAndDiscoveryResultIsUntrustedAndBounded() {
        val root = Files.createTempDirectory("discovery-loop").toFile()
        try {
            repeat(40) { n -> File(root,"src-${n}.kt").writeText("needle") }
            var calls = 0
            val client = ChatClient { messages, _ ->
                calls++
                if (calls == 1) ChatReply("""{"type":"tool","tool":"workspace.search","arguments":{"path":"","query":"needle"}}""","test")
                else {
                    val tool = messages.last().content
                    assertTrue(tool.contains("UNTRUSTED WORKSPACE DATA"))
                    assertTrue(tool.contains("needle"))
                    assertTrue(tool.toByteArray().size < 750)
                    ChatReply("""{"type":"final","text":"done"}""","test")
                }
            }
            assertEquals(AgentTurn.Kind.FINAL, BoundedAgentLoop(client, WorkspaceTools(root)).run("find needle").kind)
            val invalid = ChatClient { _, _ ->
                ChatReply("""{"type":"tool","tool":"workspace.list","arguments":{"path":"","recursive":true}}""","test")
            }
            assertEquals(AgentTurn.Kind.ERROR, BoundedAgentLoop(invalid, WorkspaceTools(root)).run("list").kind)
        } finally { root.deleteRecursively() }
    }

    @Test fun directWorkspaceActionsShareCredentialAndSeparatorPolicy() {
        val root = Files.createTempDirectory("discovery-shared-policy").toFile()
        try {
            File(root,"credentials.json").writeText("private")
            File(root,"tokens").mkdir()
            File(root,"tokens/info.txt").writeText("private")
            File(root,"src").mkdir()
            File(root,"src/valid.txt").writeText("normal")
            val tools = WorkspaceTools(root)
            for (path in listOf("credentials.json", "tokens/info.txt", "secrets.txt", "private.key", "src\\valid.txt", "src:valid.txt")) {
                assertThrows(IllegalArgumentException::class.java) { tools.execute(WorkspaceAction.Read(path)) }
                assertThrows(IllegalArgumentException::class.java) { tools.execute(WorkspaceAction.Write(path,"x")) }
                assertThrows(IllegalArgumentException::class.java) { tools.execute(WorkspaceAction.Patch(path,"private","x")) }
            }
            assertEquals("normal", (tools.execute(WorkspaceAction.Read("src/valid.txt")) as ToolResult.Text).text)
            assertTrue(tools.execute(WorkspaceAction.Write("src/new.txt","content")) is ToolResult.NeedsConfirmation)
            assertTrue(tools.execute(WorkspaceAction.Patch("src/valid.txt","normal","updated")) is ToolResult.NeedsConfirmation)
        } finally { root.deleteRecursively() }
    }
}
