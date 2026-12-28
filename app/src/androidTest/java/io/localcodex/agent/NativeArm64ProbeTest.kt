package io.localcodex.agent

import android.os.Build
import android.os.Process
import android.util.Log
import androidx.test.platform.app.InstrumentationRegistry
import com.geniex.sdk.GenieXSdk
import io.localcodex.agent.runtime.ComputeBackend
import io.localcodex.agent.runtime.EmbeddedGenieX
import io.localcodex.agent.runtime.ModelCatalog
import io.localcodex.agent.runtime.ModelStore
import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.json.JSONObject

/** Actual packaged AArch64 GenieX JNI in Android, possibly translated by the official NDK bridge.
 * No host inference, no mock, no claim of Snapdragon CPU/GPU/NPU performance. */
class NativeArm64ProbeTest {
    private val context get()=InstrumentationRegistry.getInstrumentation().targetContext
    private fun assertArm64Libs() {
        require(InstrumentationRegistry.getArguments().getString("nativeArm64Probe") == "true")
        assertEquals("io.localcodex.agent",context.packageName)
        assertTrue("Expected 64-bit Android process",Process.is64Bit())
        assertTrue("Guest must support arm64-v8a",Build.SUPPORTED_64_BIT_ABIS.contains("arm64-v8a"))
        val dir=File(context.applicationInfo.nativeLibraryDir)
        for (name in listOf("libnpu_jni.so","libgeniex_plugin_llama_cpp.so","libggml-cpu.so")) {
            val f=File(dir,name); assertTrue("Expected installed ARM64 library $name",f.isFile)
            val header=ByteArray(20).also { b -> java.io.DataInputStream(f.inputStream()).use{it.readFully(b)} }
            assertEquals(20,header.size)
            assertArrayEquals(byteArrayOf(0x7f,0x45,0x4c,0x46),header.copyOfRange(0,4))
            assertEquals("ELFCLASS64",2,header[4].toInt())
            assertEquals("Little-endian",1,header[5].toInt())
            assertEquals("AArch64 ELF e_machine",183,(header[18].toInt() and 255) or ((header[19].toInt() and 255) shl 8))
        }
        Log.i("NativeArm64Probe","process64=true installed_elf=AArch64 sdk=${Build.VERSION.SDK_INT} guest_primary_abi=${Build.SUPPORTED_ABIS.firstOrNull()}")
    }
    @Test fun jniPreflight() {
        assertArm64Libs()
        val sdk=GenieXSdk.getInstance() // JNI System.loadLibrary here; may fail on native bridge, intentionally not caught.
        val version=sdk.getSdkVersion()
        assertTrue("Native JNI version must be nonempty",version.isNotBlank())
        sdk.init(context.applicationContext)
        val plugin=sdk.getPluginVersion(GenieXSdk.PLUGIN_ID_LLAMA_CPP)
        Log.i("NativeArm64Probe","jni_sdk_version=$version llama_cpp_plugin_version=$plugin")
        assertTrue("Required CPU plugin must register",plugin.isNotBlank() && !plugin.contains("error",true) && !plugin.contains("not found",true))
    }
    @Test fun diagnosticCpuInference() {
        assertArm64Libs()
        val spec=ModelCatalog.npuProbe
        val store=ModelStore(File(context.filesDir,"models"))
        val verified=store.verifiedModel(spec)
        assertNotNull("Exact catalog size and SHA must verify before inference",verified)
        Log.i("NativeArm64Probe","model_id=${spec.id} model_bytes=${spec.totalBytes} sha256=${spec.sha256} requested=CPU context=512")
        val result=EmbeddedGenieX.open(context,store,spec,ComputeBackend.CPU,diagnosticOnly=true).use{it.runHardwareProbe()}
        Log.i("NativeArm64Probe",JSONObject().apply{
            put("requested",result.requested.name);put("load_ms",result.loadMs);put("inference_ms",result.inferenceMs)
            put("first_fragment_ms",result.firstFragmentMs);put("completed",result.completed);put("exact_answer",result.exactAnswer)
            put("output",result.output);put("native_prompt_tokens",result.profile.promptTokens);put("native_generated_tokens",result.profile.generatedTokens)
            put("native_ttft_ms",result.profile.ttftMs);put("native_decode_ms",result.profile.decodeTimeMs)
            put("native_decode_tps",result.profile.decodingSpeed);put("stop_reason",result.profile.stopReason)
            put("physical_snapdragon_verified",false);put("gpu_npu_verified",false)
        }.toString())
        assertEquals(ComputeBackend.CPU,result.requested)
        assertTrue("Native generation completed",result.completed)
        assertTrue("Real native token profiling",result.profile.generatedTokens>0 && result.profile.promptTokens>0)
        assertTrue("Expected fixed synthetic output 45, observed ${result.output}",result.exactAnswer)
    }
}
