package io.localcodex.agent.core
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class SafeTextPolicyTest {
    @Test fun arbitraryFileNameDoesNotExposePrivateKeyToModel() {
        val root=Files.createTempDirectory("private-key-test").toFile()
        try {
            File(root,"notes.txt").writeText("-----BEGIN PRIVATE KEY-----\nPRIVATE_PAYLOAD\n-----END PRIVATE KEY-----")
            var calls=0
            val model=ChatClient{msgs,_ ->
                calls++
                if(calls==1) ChatReply("""{"type":"tool","tool":"workspace.read","arguments":{"path":"notes.txt"}}""","test")
                else {
                    assertFalse(msgs.any{it.content.contains("PRIVATE_PAYLOAD")})
                    assertTrue(msgs.last().content.contains("Protected key document"))
                    ChatReply("""{"type":"final","text":"protected"}""","test")
                }
            }
            assertEquals(AgentTurn.Kind.FINAL,BoundedAgentLoop(model,WorkspaceTools(root)).run("read notes.txt").kind)
            assertEquals(2,calls)
        } finally {root.deleteRecursively()}
    }
    @Test fun rejectsBinaryAndMasksCredentials() {
        assertThrows(IllegalArgumentException::class.java){SafeTextPolicy.fromBytes(byteArrayOf(0,1,2))}
        assertThrows(java.nio.charset.CharacterCodingException::class.java){SafeTextPolicy.fromBytes(byteArrayOf(0xff.toByte()))}
        assertEquals("api_key=[REDACTED]",SafeTextPolicy.fromBytes("api_key=abcdefghijk".toByteArray()))
        assertFalse(SecretRedactor.redact("-----BEGIN OPENSSH PRIVATE KEY-----\nPAYLOAD").contains("PAYLOAD"))
    }
    @Test fun invalidExistingBytesOrProtectedTextNeverMutated() {
        val root=Files.createTempDirectory("strict-patch-test").toFile()
        try {
            val file=File(root,"sample.bin")
            val tools=WorkspaceTools(root)
            for(bytes in listOf(byteArrayOf(0xff.toByte(),65,66,67), "ABC\u0000".toByteArray(), "ABC\napi_key=abcdefghijk".toByteArray(), "ABC\n-----BEGIN PRIVATE KEY-----\nsecret".toByteArray())) {
                file.writeBytes(bytes)
                assertTrue(runCatching{tools.execute(WorkspaceAction.Patch("sample.bin","ABC","XYZ"))}.isFailure)
                assertTrue(runCatching{tools.execute(WorkspaceAction.Write("sample.bin","XYZ"))}.isFailure)
                assertArrayEquals(bytes,file.readBytes())
            }
            file.writeText("ABC\r\nРусский😀")
            assertTrue(runCatching{tools.execute(WorkspaceAction.Patch("sample.bin","ABC","\ud800"))}.isFailure)
            assertTrue(runCatching{tools.execute(WorkspaceAction.Write("new.txt","\ud800"))}.isFailure)
            val proposal=tools.execute(WorkspaceAction.Patch("sample.bin","ABC","XYZ")) as ToolResult.NeedsConfirmation
            tools.confirm(proposal.request.token)
            assertArrayEquals("XYZ\r\nРусский😀".toByteArray(),file.readBytes())
        } finally {root.deleteRecursively()}
    }
}
