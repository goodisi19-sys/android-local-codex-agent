package io.localcodex.agent.runtime

import android.content.Context
import android.os.Build
import org.json.JSONObject

/** Device-local evidence for one exact model file and requested compute unit.
 * A successful GPU-requested run does not prove GPU offload.
 */
data class MeasuredRouteEvidence(
    val modelId: String,
    val modelSha256: String,
    val modelBytes: Long,
    val requestedBackend: ComputeBackend,
    val measuredAtMs: Long,
    val contextTokens: Int,
    val loadMs: Long,
    val medianWallMs: Long,
    val qualityScore: Double,
    val passedCases: Int,
    val completedCases: Int,
    val totalCases: Int,
    val acceleratorProven: Boolean = false
) {
    val validated: Boolean get() = totalCases == REQUIRED_SUITE.size && completedCases == totalCases &&
        passedCases == totalCases && qualityScore == 1.0 && medianWallMs >= 0L && contextTokens in setOf(2048, 4096)

    companion object {
        internal val REQUIRED_SUITE = setOf("ru-extract", "workspace-tool", "ru-reason", "numeric", "instruction")

        /** Accept measured complete and failed cases; only complete passes are eligible for routing. */
        fun from(spec: ModelSpec, measurement: BackendMeasurement, measuredAtMs: Long = System.currentTimeMillis()): MeasuredRouteEvidence? {
            if (spec !in ModelCatalog.models || !spec.canLoad || measurement.requestedBackend==ComputeBackend.NPU || measurement.modelId != spec.id ||
                measurement.modelSha256 != spec.sha256 || measurement.modelBytes != spec.totalBytes ||
                measurement.cases.size != REQUIRED_SUITE.size || measurement.cases.map { it.name }.toSet() != REQUIRED_SUITE ||
                measurement.contextTokens !in setOf(2048, 4096) || measurement.loadMs < 0 || measuredAtMs <= 0) return null
            val completed = measurement.cases.filter { c ->
                val p = c.nativeProfile
                p != null && c.wallMs >= 0 && p.promptTokens >= 0 && p.generatedTokens >= 0 &&
                    p.ttftMs.isFinite() && p.promptTimeMs.isFinite() && p.decodeTimeMs.isFinite()
            }
            val passed = completed.count { it.passed }
            val times = completed.map { it.wallMs }.sorted()
            return MeasuredRouteEvidence(spec.id, spec.sha256, spec.totalBytes, measurement.requestedBackend,
                measuredAtMs, measurement.contextTokens, measurement.loadMs, if (times.isEmpty()) -1L else times[times.size / 2],
                passed.toDouble() / measurement.cases.size, passed, completed.size, measurement.cases.size,
                acceleratorProven = false) // this SDK measurement does not prove native GPU/HTP use
        }
    }
}

/** App-private preference storage. Stores measurement summaries only, never prompts or API secrets.
 * Scope by runtime+benchmark suite and device build so stale firmware/runtime evidence is not reused.
 */
class MeasuredRouteStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("measured-routing-v2", Context.MODE_PRIVATE)

    @Synchronized fun record(spec: ModelSpec, measurement: BackendMeasurement): MeasuredRouteEvidence? {
        val evidence = MeasuredRouteEvidence.from(spec, measurement) ?: return null
        val json = JSONObject().apply {
            put("deviceBuild", Build.FINGERPRINT)
            put("runtime", RUNTIME_VERSION); put("suite", SUITE_VERSION)
            put("id", evidence.modelId); put("sha", evidence.modelSha256); put("bytes", evidence.modelBytes)
            put("backend", evidence.requestedBackend.name); put("timestamp", evidence.measuredAtMs)
            put("context", evidence.contextTokens); put("load", evidence.loadMs); put("latency", evidence.medianWallMs)
            put("quality", evidence.qualityScore); put("pass", evidence.passedCases)
            put("complete", evidence.completedCases); put("total", evidence.totalCases)
        }
        check(prefs.edit().putString(key(evidence.modelId, evidence.modelSha256, evidence.requestedBackend), json.toString()).commit()) {
            "Measured routing preferences could not be saved"
        }
        return evidence
    }

    @Synchronized fun records(): List<MeasuredRouteEvidence> =
        ModelCatalog.models.filter { it.canLoad }.flatMap { spec ->
            ComputeBackend.entries.filter{it!=ComputeBackend.NPU}.mapNotNull { backend ->
                val raw = prefs.getString(key(spec.id, spec.sha256, backend), null) ?: return@mapNotNull null
                runCatching {
                    val o = JSONObject(raw)
                    require(o.getString("deviceBuild") == Build.FINGERPRINT && o.getString("runtime") == RUNTIME_VERSION &&
                        o.getString("suite") == SUITE_VERSION && o.getString("id") == spec.id &&
                        o.getString("sha") == spec.sha256 && o.getLong("bytes") == spec.totalBytes &&
                        o.getString("backend") == backend.name)
                    MeasuredRouteEvidence(spec.id, spec.sha256, spec.totalBytes, backend,
                        o.getLong("timestamp"), o.getInt("context"), o.getLong("load"), o.getLong("latency"),
                        o.getDouble("quality"), o.getInt("pass"), o.getInt("complete"), o.getInt("total"), false)
                }.getOrNull()
            }
        }

    private fun key(id: String, sha: String, backend: ComputeBackend) = "${id}:${sha}:${backend.name}"

    private companion object {
        const val RUNTIME_VERSION = "geniex-android:0.10.0"
        const val SUITE_VERSION = "localcodex.embedded-benchmark.v2"
    }
}

enum class RequestComplexity { BASIC, COMPLEX }

data class RouteDecision(
    val spec: ModelSpec,
    val backend: ComputeBackend,
    val evidence: MeasuredRouteEvidence,
    val complexity: RequestComplexity,
    val reason: String
)

/** Pure selection. The host supplies exact installed, hash-verified assets; nothing is downloaded or loaded here. */
object MeasuredModelSelector {
    private val advanced = Regex(
        "\\b(gradle|ndk|jni|c\\+\\+|cxx|cmake|rust|kotlin|architecture|refactor|migration|debug|concurrency|deadlock|race condition|build.gradle|androidmanifest)\\b|c\\+\\+|архитектур|рефактор|миграци|отлад|сборк|параллел|многопоточ|разработ|реализ|декомпил|проектир",
        RegexOption.IGNORE_CASE
    )
    fun classify(request: String): RequestComplexity =
        if (request.length >= 1000 || request.lines().size >= 12 || advanced.containsMatchIn(request)) RequestComplexity.COMPLEX else RequestComplexity.BASIC

    /** First choice; null means there is no evidence-backed automatic candidate. */
    fun choose(request: String, installedVerifiedSpecs: List<ModelSpec>, records: List<MeasuredRouteEvidence>): RouteDecision? =
        ranked(request, installedVerifiedSpecs, records).firstOrNull()

    /** At most two sequential attempts (initial route and one evidence-backed fallback).
     * Host must close the first loaded model before loading fallback. A failed submitted mutation must NEVER be retried.
     */
    fun ranked(request: String, installedVerifiedSpecs: List<ModelSpec>, records: List<MeasuredRouteEvidence>): List<RouteDecision> {
        val complexity = classify(request)
        // Estimate only the user request; the actual chat/system/history fit guard belongs to EmbeddedGenieX.
        val requestBytes = request.toByteArray(Charsets.UTF_8).size
        val candidates = installedVerifiedSpecs.distinctBy { it.id }.filter { it.canLoad && it in ModelCatalog.models }
            .flatMap { spec -> records.filter { e ->
                e.modelId == spec.id && e.modelSha256 == spec.sha256 && e.modelBytes == spec.totalBytes
            }.sortedByDescending { it.measuredAtMs }.distinctBy { it.requestedBackend }
                .filter { e -> e.requestedBackend!=ComputeBackend.NPU && e.validated && e.contextTokens >= requestBytes + 768L }.map { e ->
                RouteDecision(spec, e.requestedBackend, e, complexity, if (complexity == RequestComplexity.BASIC)
                    "Самый быстрый из проверенных вариантов по медиане тестов"
                else "Проверенное качество; сложная задача, при равном результате предпочтение 4B")
            } }
        val ordered = if (complexity == RequestComplexity.BASIC)
            candidates.sortedWith(compareBy<RouteDecision> { it.evidence.medianWallMs }.thenByDescending { it.evidence.qualityScore })
        else candidates.sortedWith(compareByDescending<RouteDecision> { it.evidence.qualityScore }
            .thenByDescending { it.spec.id == ModelCatalog.qwen4b.id }.thenBy { it.evidence.medianWallMs })
        return ordered.take(2)
    }
}
