package io.localcodex.agent

import android.os.Process as AndroidProcess
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import io.localcodex.agent.core.ChatMessage
import io.localcodex.agent.runtime.Lcw1
import io.localcodex.agent.runtime.ModelCatalog
import io.localcodex.agent.runtime.ModelStore
import io.localcodex.agent.runtime.OmniWorkerClient
import java.io.BufferedInputStream
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Experiment only: real packaged AArch64 Android NDK subprocess under native bridge, no JNI, no external server. */
class OmniQwenAndroidExperimentTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun worker():File {
        require(InstrumentationRegistry.getArguments().getString("omniQwenExperiment")=="true")
        assertEquals("Isolated native bridge test package", "io.localcodex.agent",context.packageName)
        assertTrue(AndroidProcess.is64Bit())
        val dir=File(context.applicationInfo.nativeLibraryDir).canonicalFile
        val executable=File(dir,"liblocalcodex_omni_worker.so")
        assertTrue("Package-installed executable required",executable.isFile && executable.canExecute() && executable.canonicalFile.parentFile==dir)
        val header=ByteArray(20).also { b -> java.io.DataInputStream(executable.inputStream()).use{it.readFully(b)} }
        assertArrayEquals(byteArrayOf(0x7f,0x45,0x4c,0x46),header.copyOfRange(0,4))
        assertEquals(2,header[4].toInt());assertEquals(1,header[5].toInt())
        assertEquals("AArch64 ELF e_machine",183,(header[18].toInt() and 255) or ((header[19].toInt() and 255) shl 8))
        return executable
    }
    @Test fun packageProbe() {
        worker()
        val result=OmniWorkerClient.probe(context)
        Log.i("OmniQwenExperiment","packaged_worker_probe=${result.available} status=${result.status}")
        assertTrue(result.status,result.available)
    }
    @Test fun realQwen4b() {
        val executable=worker()
        val spec=ModelCatalog.qwen4b
        assertEquals(1886997600L,spec.totalBytes)
        assertEquals("0ce20058cc0ed6b6c9213bb383589327e458c12ffce0842fc96867042d669c75",spec.sha256)
        val models=File(context.filesDir,"models").canonicalFile
        val model=ModelStore(models).verifiedModel(spec) ?: error("Exact catalog model not verified")
        assertEquals(models,model.canonicalFile.parentFile)
        assertEquals("Qwen3-4B-Instruct-2507-Q3_K_S.gguf",model.name)
        assertFalse(java.nio.file.Files.isSymbolicLink(model.toPath()))
        assertEquals(spec.totalBytes,model.length())
        // Fixed launch args only, always inside package native lib directory. App-private data is never executable.
        val process=ProcessBuilder(executable.absolutePath,"--serve-qwen4b",model.canonicalPath,"0","2048","4").redirectErrorStream(false).start()
        val executor=Executors.newSingleThreadExecutor()
        val stderr=java.io.ByteArrayOutputStream()
        val drainer=Thread {
            runCatching { process.errorStream.use{ input ->
                val b=ByteArray(4096)
                while(true){val n=input.read(b);if(n<0)break;if(stderr.size()<64*1024)stderr.write(b,0,minOf(n,64*1024-stderr.size()))}
            }}
        }.apply{isDaemon=true;start()}
        var failed=true
        try {
            val input=BufferedInputStream(process.inputStream)
            val ready=executor.submit(Callable{Lcw1.response(input)}).get(180,TimeUnit.SECONDS)
            assertTrue("Actual model load failed: ${ready.reason}",ready.ok && ready.reason=="ready" && ready.payload=="cpu-only")
            val response=executor.submit(Callable{
                process.outputStream.write(Lcw1.request(listOf(ChatMessage("user","Вычисли 17+28. Ответь только числом.")),48))
                process.outputStream.flush()
                Lcw1.response(input)
            }).get(180,TimeUnit.SECONDS)
            Log.i("OmniQwenExperiment","actual_android_cpu=true translated_arm64=true model=${spec.id} sha=${spec.sha256} answer=${response.payload.take(80)} metrics=${response.metrics}")
            assertTrue("Native worker inference not completed: ${response.reason}",response.ok && response.reason in setOf("eos","template_stop"))
            assertTrue(response.metrics.inputTokens>0 && response.metrics.outputTokens>0 && response.metrics.inputTokens+response.metrics.outputTokens<=2048)
            assertEquals("45",response.payload.trim())
            process.outputStream.close()
            assertTrue("Worker must exit on EOF",process.waitFor(10,TimeUnit.SECONDS));assertEquals(0,process.exitValue())
            failed=false
        } finally {
            executor.shutdownNow();process.destroy();if(!process.waitFor(3,TimeUnit.SECONDS)){process.destroyForcibly();process.waitFor(5,TimeUnit.SECONDS)}
            drainer.join(1000)
            // Fixed public test prompt only; capped diagnostic evidence, not production user logs.
            if(failed) Log.e("OmniQwenExperiment",stderr.toString("UTF-8").takeLast(3000))
        }
    }
}
