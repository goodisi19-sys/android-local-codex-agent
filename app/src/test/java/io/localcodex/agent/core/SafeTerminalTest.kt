package io.localcodex.agent.core

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SafeTerminalTest {
    @get:Rule val temp = TemporaryFolder()

    private class FakeRunner(private val result: SafeTerminal.ProcessResult) : SafeTerminal.Runner {
        var argv: List<String>? = null
        var timeout: Long? = null
        override fun run(argv: List<String>, cwd: File, input: ByteArray, timeoutMs: Long, cancelled: () -> Boolean): SafeTerminal.ProcessResult {
            this.argv = argv; timeout = timeoutMs
            assertEquals(tempRoot, cwd)
            assertArrayEquals("hello\nworld\n".toByteArray(), input)
            return result
        }
        companion object { var tempRoot: File? = null }
    }

    private fun fixture(output: String, exit: Int = 0, timedOut: Boolean = false, cancelled: Boolean = false): Pair<SafeTerminal, FakeRunner> {
        val root = temp.newFolder()
        FakeRunner.tempRoot = root.canonicalFile
        File(root, "note.txt").writeText("hello\nworld\n")
        val fake = FakeRunner(SafeTerminal.ProcessResult(exit, output, timedOut, cancelled))
        return SafeTerminal(root, fake) to fake
    }

    @Test fun sha256UsesOnlyFixedToyboxAndHidesPath() {
        val (terminal, runner) = fixture("${"a".repeat(64)}  -\n")
        val result = terminal.execute(SafeTerminal.Request(SafeTerminal.Operation.SHA256, "note.txt"))
        assertTrue(result.ok)
        assertEquals("SHA-256: ${"a".repeat(64)}", result.output)
        assertEquals(listOf(SafeTerminal.TOYBOX, "sha256sum"), runner.argv)
        assertFalse(result.output.contains("/private"))
    }

    @Test fun wcCountReturnsOnlyNumberAndUsesFixedAppletArgs() {
        val (terminal, runner) = fixture("      2\n")
        val result = terminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_LINES, "note.txt"))
        assertEquals("Lines: 2", result.output)
        assertEquals(listOf(SafeTerminal.TOYBOX, "wc", "-l"), runner.argv)
    }

    @Test fun byteCountReturnsOnlyNumber() {
        val (terminal, runner) = fixture("     12\n")
        val result = terminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_BYTES, "note.txt"))
        assertEquals("Bytes: 12", result.output)
        assertEquals(listOf(SafeTerminal.TOYBOX, "wc", "-c"), runner.argv)
    }

    @Test fun rejectsTraversalAbsoluteHiddenSecretAndBackslashPathsBeforeRunner() {
        val (terminal, runner) = fixture("1\n")
        listOf("../note.txt", "/etc/passwd", ".hidden", "secrets.txt", "sub\\note.txt", "a//b").forEach { path ->
            val r = terminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_BYTES, path))
            assertFalse(path, r.ok); assertEquals(SafeTerminal.Error.INVALID_PATH, r.error)
        }
        assertNull(runner.argv)
    }

    @Test fun rejectsSymlinkDirectoryAndOversizedFile() {
        val (terminal, runner) = fixture("12\n")
        val root = FakeRunner.tempRoot!!
        val target = File(root, "note.txt")
        File(root, "subdir").mkdir()
        val link = File(root, "linked.txt")
        try { java.nio.file.Files.createSymbolicLink(link.toPath(), target.toPath()) } catch (_: Exception) { return }
        assertEquals(SafeTerminal.Error.INVALID_PATH, terminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_BYTES, "linked.txt")).error)
        assertEquals(SafeTerminal.Error.UNSAFE_FILE, terminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_BYTES, "subdir")).error)
        val oversized = SafeTerminal(root, runner, maxFileBytes = 2)
        assertEquals(SafeTerminal.Error.TOO_LARGE, oversized.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_BYTES, "note.txt")).error)
    }

    @Test fun timeoutCancellationNonzeroAndMalformedOutputAreExplicit() {
        val (timeoutTerminal) = fixture("", timedOut = true)
        assertEquals(SafeTerminal.Error.TIMEOUT, timeoutTerminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_LINES, "note.txt")).error)
        val (cancelTerminal) = fixture("", cancelled = true)
        assertEquals(SafeTerminal.Error.CANCELLED, cancelTerminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_LINES, "note.txt")).error)
        val (exitTerminal) = fixture("", exit = 127)
        assertEquals(SafeTerminal.Error.PROCESS_FAILED, exitTerminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_LINES, "note.txt")).error)
        val (badTerminal) = fixture("path and leaked contents")
        val bad = badTerminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_LINES, "note.txt"))
        assertEquals(SafeTerminal.Error.INVALID_OUTPUT, bad.error)
        assertFalse(bad.output.contains("leaked"))
        for (invalid in listOf("13\n", "1\n2\n", "2 /private/path\n")) {
            val (invalidTerminal) = fixture(invalid)
            assertEquals(SafeTerminal.Error.INVALID_OUTPUT, invalidTerminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_LINES, "note.txt")).error)
        }
    }

    @Test fun callerCancellationStopsBeforeRunner() {
        val (terminal, runner) = fixture("1")
        val result = terminal.execute(SafeTerminal.Request(SafeTerminal.Operation.COUNT_BYTES, "note.txt")) { true }
        assertEquals(SafeTerminal.Error.CANCELLED, result.error)
        assertNull(runner.argv)
    }
}
