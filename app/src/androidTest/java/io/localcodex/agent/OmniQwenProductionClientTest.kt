package io.localcodex.agent

import android.os.Process as AndroidProcess
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.localcodex.agent.core.ChatMessage
import io.localcodex.agent.core.AgentTurn
import io.localcodex.agent.core.BoundedAgentLoop
import io.localcodex.agent.core.WorkspaceTools
import io.localcodex.agent.runtime.RuntimeLease
import io.localcodex.agent.runtime.ModelCatalog
import io.localcodex.agent.runtime.ModelStore
import io.localcodex.agent.runtime.OmniWorkerClient
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Experiment only: real packaged x86_64 Android NDK subprocess, no JNI, no external server. */
class OmniQwenProductionClientTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun worker():File {
        require(InstrumentationRegistry.getArguments().getString("omniQwenProduction")=="true")
        assertTrue("Only isolated emulator package",context.packageName.endsWith(".smoke"))
        assertTrue(AndroidProcess.is64Bit())
        val dir=File(context.applicationInfo.nativeLibraryDir).canonicalFile
        val executable=File(dir,"liblocalcodex_omni_worker.so")
        assertTrue("Package-installed executable required",executable.isFile && executable.canExecute() && executable.canonicalFile.parentFile==dir)
        val header=ByteArray(20).also { b -> java.io.DataInputStream(executable.inputStream()).use{it.readFully(b)} }
        assertArrayEquals(byteArrayOf(0x7f,0x45,0x4c,0x46),header.copyOfRange(0,4))
        assertEquals(2,header[4].toInt());assertEquals(1,header[5].toInt())
        assertEquals("x86-64 ELF e_machine",62,(header[18].toInt() and 255) or ((header[19].toInt() and 255) shl 8))
        return executable
    }
    @Test fun packageProbe() {
        worker()
        val result=OmniWorkerClient.probe(context)
        Log.i("OmniQwenProduction","packaged_worker_probe=${result.available} status=${result.status}")
        assertTrue(result.status,result.available)
    }
    @Test fun realQwen4b() {
        worker()
        val spec=ModelCatalog.qwen4b
        assertEquals(1886997600L,spec.totalBytes)
        assertEquals("0ce20058cc0ed6b6c9213bb383589327e458c12ffce0842fc96867042d669c75",spec.sha256)
        val store=ModelStore(File(context.filesDir,"models"))
        assertTrue("Real package probe required",OmniWorkerClient.probe(context).available)
        val client=OmniWorkerClient.open(context,store,spec)
        val executor=Executors.newSingleThreadExecutor()
        try {
            assertEquals(spec.id,client.modelId)
            assertFalse(client.isHeavy)
            assertEquals(2048,client.contextTokens)
            assertEquals(512,client.maxOutputTokens)
            assertTrue(client.isAlive())
            assertTrue(RuntimeLease.isOccupied())
            val evidence=client.runSmokeTest()
            Log.i("OmniQwenProduction",evidence.copyReport())
            assertTrue("Native CPU model must really answer 45",evidence.passed)
            assertEquals("45",evidence.answer)
            assertEquals(spec.id,evidence.modelId)
            assertEquals(spec.sha256,evidence.modelSha256)
            val metrics=evidence.metrics ?: error("No real native metrics")
            assertTrue(metrics.inputTokens>0 && metrics.outputTokens>0 && metrics.inputTokens+metrics.outputTokens<=2048)
            assertTrue(metrics.stopReason in setOf("eos","template_stop"))
            // Exercise the production complete() path under active cancellation, not direct process access.
            val entered=CountDownLatch(1)
            val pending=executor.submit(Callable {
                entered.countDown()
                runCatching { client.complete(listOf(ChatMessage("user","Перечисли все числа от 1 до 500 через пробел.")),512) }.isFailure
            })
            assertTrue(entered.await(5,TimeUnit.SECONDS))
            Thread.sleep(400)
            assertFalse("Expected active inference before stop",pending.isDone)
            val before=android.os.SystemClock.elapsedRealtime()
            client.stop()
            assertTrue("Active call must terminate",pending.get(10,TimeUnit.SECONDS))
            assertFalse(client.isAlive())
            assertFalse("The native process must be reaped before releasing lease",RuntimeLease.isOccupied())
            Log.i("OmniQwenProduction","cancelled_active=true stop_ms=${android.os.SystemClock.elapsedRealtime()-before}")
            assertTrue("New probe after confirmed teardown",OmniWorkerClient.probe(context).available)
        } finally { client.close(); executor.shutdownNow() }
    }

    /** Separate real-model quality test: a failed plan must not erase the arithmetic evidence. */
    @Test fun realAgentWorkspace() {
        worker()
        assertTrue("Real package probe required",OmniWorkerClient.probe(context).available)
        val store=ModelStore(File(context.filesDir,"models"))
        val workspace=java.nio.file.Files.createTempDirectory(context.filesDir.toPath(),"omni-qwen-test").toFile()
        try {
            OmniWorkerClient.open(context,store,ModelCatalog.qwen4b).use { client ->
                val loop=BoundedAgentLoop(client,WorkspaceTools(workspace),maxTokensPerStep=512)
                val target=File(workspace,"note.txt")
                val content="Hello from Local Codex"
                val started=android.os.SystemClock.elapsedRealtime()
                val proposal=loop.run("Создай файл note.txt с точным текстом «$content» без кавычек и без новой строки.")
                Log.i("OmniQwenProduction","agent_proposal=${proposal.kind} proposal_ms=${android.os.SystemClock.elapsedRealtime()-started}")
                assertFalse("No unconfirmed writes",target.exists())
                assertEquals(proposal.text,AgentTurn.Kind.NEEDS_CONFIRMATION,proposal.kind)
                val token=proposal.confirmation?.token ?: error("No real confirmation")
                val committed=loop.confirm(token)
                assertEquals(committed.text,AgentTurn.Kind.FINAL,committed.kind)
                assertArrayEquals(content.toByteArray(Charsets.UTF_8),target.readBytes())
                assertEquals(AgentTurn.Kind.ERROR,loop.confirm(token).kind)
                Log.i("OmniQwenProduction","agent_write_verified=true replay_denied=true")
                // Fresh random fixture never included in the user prompt: proves actual read, not guessing.
                val hidden="marker-"+java.util.UUID.randomUUID().toString().take(8)
                File(workspace,"hidden.txt").writeText(hidden)
                val read=loop.run("Прочитай файл hidden.txt и выведи его точное содержимое без пояснений.")
                assertEquals(AgentTurn.Kind.FINAL,read.kind)
                assertEquals(hidden,read.text)
                Log.i("OmniQwenProduction","agent_hidden_read_verified=true")
            }
        } finally { workspace.deleteRecursively() }
    }
}
