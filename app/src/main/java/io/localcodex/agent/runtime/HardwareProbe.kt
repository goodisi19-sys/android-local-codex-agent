package io.localcodex.agent.runtime

import android.content.Context
import java.util.concurrent.TimeUnit

data class HardwareProbeSample(
    val requested:ComputeBackend,
    val loadMs:Long,
    val inferenceMs:Long,
    val firstFragmentMs:Long?,
    val completed:Boolean,
    val exactAnswer:Boolean,
    val profile:NativeProfile,
    val output:String
)

data class HtpLogEvidence(val readable:Boolean,val selected:Boolean,val rejected:Boolean)

/** A device enumeration/selection message is not proof every (or any) tensor executed on HTP. */
internal object HtpLogParser {
    fun parse(lines:Sequence<String>,startMillis:Long):HtpLogEvidence {
        var selected=false;var rejected=false;var readable=false
        lines.take(300).forEach { line ->
            val seconds=line.trimStart().substringBefore(' ').toDoubleOrNull() ?: return@forEach
            if(!seconds.isFinite() || seconds*1000 < startMillis) return@forEach
            if(!line.contains("GenieXSdk")) return@forEach
            readable=true
            if(Regex("Using [1-9][0-9]* device\\(s\\): HTP0(?:\\s|$)").containsMatchIn(line)) selected=true
            if(line.contains("Device 'HTP0' not found") || line.contains("No valid devices found in 'HTP0'")) rejected=true
        }
        return HtpLogEvidence(readable,selected,rejected)
    }
}
/** Fixed program, own PID, native tag, recent lines only. No raw log is retained, shown, or sent.
 * If Android restricts logcat or format differs, simply report no evidence. */
internal object OwnGenieLog {
    fun read(startMillis:Long):HtpLogEvidence {
        var process:Process?=null
        return try {
            val child=ProcessBuilder("/system/bin/logcat","--pid",android.os.Process.myPid().toString(),"-d","-t","300","-v","epoch","-s","GenieXSdk:V","*:S")
                .redirectErrorStream(true).start()
            process=child
            val out=java.io.ByteArrayOutputStream()
            val worker=Thread {
                runCatching { child.inputStream.use { input ->
                    val buf=ByteArray(1024)
                    while(true){val n=input.read(buf);if(n<0)break;if(out.size()+n<=64*1024)out.write(buf,0,n)}
                } }
            }.apply {isDaemon=true;start()}
            if(!child.waitFor(1500,TimeUnit.MILLISECONDS)){child.destroyForcibly();return HtpLogEvidence(false,false,false)}
            worker.join(300)
            if(worker.isAlive || child.exitValue()!=0) HtpLogEvidence(false,false,false)
            else HtpLogParser.parse(out.toString("UTF-8").lineSequence(),startMillis)
        } catch (_:Exception){HtpLogEvidence(false,false,false)}
        finally{runCatching{process?.destroy()}}
    }
}

data class ProbeRun(val requested:ComputeBackend,val sample:HardwareProbeSample?,val log:HtpLogEvidence?,val error:String?)

object HardwareProbe {
    /** Loads and closes exactly one small diagnostic runtime at a time; no automatic routing. */
    fun run(context:Context,store:ModelStore,cancelled:()->Boolean,active:(EmbeddedGenieX?)->Unit):List<ProbeRun> {
        val reports=mutableListOf<ProbeRun>()
        for(backend in listOf(ComputeBackend.CPU,ComputeBackend.NPU)){
            if(cancelled())break
            val start=System.currentTimeMillis()
            var runtime:EmbeddedGenieX?=null
            var sample:HardwareProbeSample?=null
            var error:String?=null
            try {
                runtime=EmbeddedGenieX.open(context,store,ModelCatalog.npuProbe,backend,diagnosticOnly=true,cancelled=cancelled)
                active(runtime)
                if(!cancelled()) sample=runtime.runHardwareProbe()
                if(cancelled()) error="cancelled"
            } catch(_:Exception){error=if(cancelled())"cancelled" else "load_or_inference_failed"}
            finally{
                active(null)
                val closed=runCatching{runtime?.close()}.isSuccess
                if(!closed) error="runtime_close_failed"
            }
            val log=if(backend==ComputeBackend.NPU) OwnGenieLog.read(start) else null
            reports+=ProbeRun(backend,sample,log,error)
            if(error=="runtime_close_failed")break
        }
        return reports
    }

    fun report(runs:List<ProbeRun>):String=buildString {
        appendLine("localcodex.hardware-probe.v1")
        appendLine("model=${ModelCatalog.npuProbe.id} bytes=${ModelCatalog.npuProbe.totalBytes} sha256=${ModelCatalog.npuProbe.sha256}")
        for(r in runs){
            appendLine("requested=${r.requested.name} error=${r.error ?: "none"} hardware_execution_proven=false")
            r.sample?.let{s ->
                appendLine("completed=${s.completed} exact_answer=${s.exactAnswer} output=${s.output}")
                appendLine("load_ms=${s.loadMs} inference_ms=${s.inferenceMs} first_fragment_ms=${s.firstFragmentMs} native_ttft_ms=${s.profile.ttftMs} prefill_tps=${s.profile.prefillSpeed} decode_tps=${s.profile.decodingSpeed}")
            }
            r.log?.let{appendLine("own_log_readable=${it.readable} htp0_selected_log=${it.selected} htp0_rejected_log=${it.rejected}")}
        }
        appendLine("Запрос NPU и сообщение о выборе HTP0 не доказывают выполнение вычислений на NPU; отсутствие логов также не доказывает fallback.")
    }
}
