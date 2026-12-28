package io.localcodex.agent.core

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class DirectReadToolsTest {
    @Test fun recognizesOnlyExactReadOnlyRequests() {
        assertEquals(DirectReadTools.Operation.LIST_WORKSPACE, DirectReadTools.recognize("Покажи список файлов рабочей папки")?.operation)
        assertEquals(DirectReadTools.Operation.READ_FILE, DirectReadTools.recognize("прочитай файл README.md")?.operation)
        assertEquals("README.md", DirectReadTools.recognize("Read file README.md.")?.path)
        assertNull(DirectReadTools.recognize("покажи список файлов и затем удали старые"))
        assertNull(DirectReadTools.recognize("прочитай файл README.md и исправь его"))
        assertNull(DirectReadTools.recognize("прочитай файл ../README.md"))
        assertNull(DirectReadTools.recognize("выполни команду ls"))
    }

    @Test fun executesListAndReadWithoutModelOrConfirmation() {
        val root = Files.createTempDirectory("direct-read").toFile()
        try {
            java.io.File(root, "README.md").writeText("hello\napi_key=abcdefghijk123456")
            java.io.File(root, "src").mkdir()
            java.io.File(root, "src/Main.kt").writeText("code")
            val tools = WorkspaceTools(root)
            val list = DirectReadTools.run("Покажи список файлов рабочей папки", tools)!!
            assertEquals(DirectReadTools.Operation.LIST_WORKSPACE, list.operation)
            assertTrue(list.text.contains("README.md"))
            assertTrue(list.text.contains("src/"))
            val read = DirectReadTools.run("прочитай файл README.md", tools)!!
            assertEquals("hello\napi_key=[REDACTED]", read.text)
            assertNull(DirectReadTools.run("создай файл notes.txt", tools))
        } finally { root.deleteRecursively() }
    }

    @Test fun rejectsCredentialsAndHonorsCancellation() {
        val root = Files.createTempDirectory("direct-read-safe").toFile()
        try {
            java.io.File(root, "credentials.json").writeText("secret")
            val tools = WorkspaceTools(root)
            val result = DirectReadTools.run("read file credentials.json", tools)!!
            assertEquals("Не удалось безопасно прочитать запрошенный файл.", result.text)
            assertFalse(result.success)
            assertThrows(IllegalStateException::class.java) {
                DirectReadTools.run("list files in workspace", tools) { true }
            }
        } finally { root.deleteRecursively() }
    }
    @Test fun boundedTextAndPrivateKeyContent() {
        val root = Files.createTempDirectory("direct-read-bounded").toFile()
        try {
            java.io.File(root, "large.txt").writeText("a".repeat(9000))
            java.io.File(root, "innocent.txt").writeText("-----BEGIN PRIVATE KEY-----\nsecretmaterial\n-----END PRIVATE KEY-----")
            val tools = WorkspaceTools(root)
            val long = DirectReadTools.run("read file large.txt",tools)!!
            assertTrue(long.text.length < 8050)
            assertTrue(long.text.contains("Показана только первая часть"))
            val secret = DirectReadTools.run("read file innocent.txt",tools)!!
            assertFalse(secret.success)
            assertFalse(secret.text.contains("secretmaterial"))
        } finally { root.deleteRecursively() }
    }
    @Test fun exactTerminalRequestWithoutArbitraryShell() {
        val root = Files.createTempDirectory("direct-diag").toFile()
        try {
            java.io.File(root,"a.txt").writeText("a\nb")
            val runner=object: SafeTerminal.Runner{
                override fun run(argv:List<String>,cwd:java.io.File,input:ByteArray,timeoutMs:Long,cancelled:()->Boolean):SafeTerminal.ProcessResult{
                    assertEquals(listOf(SafeTerminal.TOYBOX,"wc","-c"),argv)
                    assertArrayEquals("a\nb".toByteArray(),input)
                    return SafeTerminal.ProcessResult(0,"3\n")
                }
            }
            val result=DirectReadTools.run("wc -c a.txt",WorkspaceTools(root),SafeTerminal(root,runner))!!
            assertEquals("Bytes: 3",result.text)
            assertTrue(result.success)
            assertNull(DirectReadTools.recognize("wc -c a.txt; rm a.txt"))
            assertNull(DirectReadTools.recognize("python a.py"))
        } finally {root.deleteRecursively()}
    }
}
