package io.localcodex.agent.github

import io.localcodex.agent.core.Json
import io.localcodex.agent.core.JsonValue
import io.localcodex.agent.core.asObject
import io.localcodex.agent.core.asString
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections

/** Repository-scoped GitHub REST API v3 client. Never logs request headers or bodies. */
class GitHubClient(
    private val tokens: GitHubTokenProvider,
    private val transport: GitHubTransport = UrlConnectionTransport(),
    private val approvals: GitHubApprovalGate = DenyWritesByDefault,
) {
    fun identity(): GitHubUser = getJson("/user").let { j ->
        val o = j.asObject(); GitHubUser(o.requiredString("login"), o.requiredLong("id"), o.optionalString("name"))
    }

    fun repositories(page: Int = 1, perPage: Int = 50): List<GitHubRepo> {
        require(page in 1..10000 && perPage in 1..100) { "Invalid pagination" }
        val data = getJson("/user/repos?sort=updated&per_page=$perPage&page=$page") as? JsonValue.Arr ?: error("Unexpected GitHub response")
        return data.values.map { v -> val o = v.asObject(); val owner = o.getValue("owner").asObject().requiredString("login"); GitHubRepo(owner, o.requiredString("name"), o.requiredString("full_name"), o.requiredString("default_branch"), o.optionalBool("private") ?: false) }
    }

    /** Create a branch in the explicitly selected repository. Requires one-use exact approval. */
    fun createBranch(repo: RepoRef, newBranch: String, fromBranch: String): Unit {
        validateRepo(repo); validateBranch(newBranch); validateBranch(fromBranch)
        approve(ApprovedMutation.CreateBranch(repo, newBranch, fromBranch))
        val base = getJson(repoPath(repo, "/git/ref/heads/${encPath(fromBranch)}"))
        val sha = base.asObject().getValue("object").asObject().requiredString("sha")
        postJson(repoPath(repo, "/git/refs"), Json.obj("ref" to Json.str("refs/heads/$newBranch"), "sha" to Json.str(sha)))
    }

    fun file(repo: RepoRef, path: String, ref: String? = null): GitHubFile {
        validateRepo(repo); require(path.isNotBlank() && !path.startsWith('/') && path.split('/').none { it == ".." || it == "." || it.isEmpty() || it.any { c -> c.isISOControl() || c == '\\' } }) { "Invalid repository path" }
        ref?.let(::validateBranch)
        val suffix = ref?.let { "?ref=${encQuery(it)}" } ?: ""
        val o = getJson(repoPath(repo, "/contents/${path.split('/').joinToString("/") { encPath(it) }}$suffix")).asObject()
        require(o.optionalString("type") == "file") { "Requested path is not a file" }
        require(o.optionalString("encoding") == "base64") { "Unsupported content encoding" }
        val encoded = o.requiredString("content").filterNot(Char::isWhitespace)
        require(encoded.length <= MAX_FILE_B64) { "File exceeds size limit" }
        val bytes = try { java.util.Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { error("Invalid content encoding") }
        return GitHubFile(o.requiredString("path"), o.optionalString("sha") ?: "", bytes)
    }

    fun workflowRuns(repo: RepoRef, page: Int = 1, perPage: Int = 30): List<WorkflowRun> {
        validateRepo(repo); require(page in 1..10000 && perPage in 1..100)
        val o = getJson(repoPath(repo, "/actions/runs?per_page=$perPage&page=$page")).asObject()
        val arr = o["workflow_runs"] as? JsonValue.Arr ?: error("Unexpected GitHub response")
        return arr.values.map { v -> val r = v.asObject(); WorkflowRun(r.requiredLong("id"), r.requiredString("name"), r.optionalString("status") ?: "unknown", r.optionalString("conclusion"), r.requiredString("html_url")) }
    }

    /** Workflow dispatch is a write and requires a one-use approval bound to this exact operation. */
    fun dispatchWorkflow(repo: RepoRef, workflowFile: String, ref: String, inputs: Map<String, String> = emptyMap()) {
        validateRepo(repo); require(workflowFile !in setOf(".", "..") && workflowFile.matches(Regex("[A-Za-z0-9_.-]{1,120}"))) { "Invalid workflow filename" }; validateBranch(ref)
        val frozen = Collections.unmodifiableMap(inputs.toSortedMap())
        require(frozen.size <= 20 && frozen.all { it.key.matches(Regex("[A-Za-z_][A-Za-z0-9_-]{0,49}")) && it.value.length <= 500 }) { "Invalid workflow inputs" }
        approve(ApprovedMutation.DispatchWorkflow(repo, workflowFile, ref, frozen))
        val fields = linkedMapOf<String, JsonValue>("ref" to Json.str(ref))
        if (frozen.isNotEmpty()) fields["inputs"] = JsonValue.Obj(frozen.mapValues { Json.str(it.value) })
        postJson(repoPath(repo, "/actions/workflows/${encPath(workflowFile)}/dispatches"), JsonValue.Obj(fields), expected = setOf(204))
    }

    /** Downloads an Actions artifact by ID. Redirect destinations are allow-listed and never receive the PAT. */
    fun downloadArtifact(repo: RepoRef, artifactId: Long, maxBytes: Int = DEFAULT_ARTIFACT_LIMIT): ByteArray {
        validateRepo(repo); require(artifactId > 0 && maxBytes in 1..MAX_ARTIFACT_LIMIT)
        val path = repoPath(repo, "/actions/artifacts/$artifactId/zip")
        val initial = request("GET", path, null, expected = (200..299).toSet() + REDIRECT_CODES)
        if (initial.status in 200..299) return bounded(initial.body, maxBytes)
        require(initial.status in REDIRECT_CODES) { "GitHub artifact download failed (${initial.status})" }
        val location = initial.header("Location") ?: error("Missing artifact redirect")
        val target = validateDownloadUrl(URL(API_BASE + path), location)
        val downloaded = transport.execute(GitHubRequest("GET", target.toString(), emptyMap(), null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, maxBytes + 1))
        require(downloaded.status in 200..299) { "Artifact download failed (${downloaded.status})" }
        return bounded(downloaded.body, maxBytes)
    }

    private fun getJson(path: String): JsonValue = Json.parse(request("GET", path, null).body.toString(StandardCharsets.UTF_8))
    private fun postJson(path: String, body: JsonValue, expected: Set<Int> = setOf(201)) {
        val response = request("POST", path, Json.stringify(body).toByteArray(StandardCharsets.UTF_8), expected)
        require(response.status in expected) { "GitHub write failed (${response.status})" }
    }
    private fun request(method: String, path: String, body: ByteArray?, expected: Set<Int> = (200..299).toSet()): GitHubResponse {
        require(path.startsWith('/') && !path.startsWith("//"))
        val token = tokens.token() ?: error("GitHub token is not configured")
        require(token.length in 20..512 && token.matches(Regex("[A-Za-z0-9_]+"))) { "Invalid GitHub token" }
        val headers = mutableMapOf("Accept" to "application/vnd.github+json", "X-GitHub-Api-Version" to API_VERSION, "Authorization" to "Bearer $token", "User-Agent" to "LocalCodex-Android")
        if (body != null) headers["Content-Type"] = "application/json; charset=utf-8"
        val response = transport.execute(GitHubRequest(method, API_BASE + path, headers, body, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, MAX_API_BYTES))
        require(response.status in expected) { "GitHub request failed (${response.status})" }
        return response
    }
    private fun approve(mutation: ApprovedMutation) { require(approvals.consume(mutation)) { "Exact approval required for this GitHub action" } }
    private fun repoPath(repo: RepoRef, suffix: String) = "/repos/${encPath(repo.owner)}/${encPath(repo.name)}$suffix"
    private fun validateRepo(repo: RepoRef) { require(repo.owner.matches(NAME) && repo.name.matches(REPO_NAME) && repo.name !in setOf(".", "..")) { "Invalid repository selection" } }

    companion object {
        private const val API_BASE = "https://api.github.com"
        private const val API_VERSION = "2022-11-28"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_API_BYTES = 8 * 1024 * 1024
        private const val MAX_FILE_B64 = 6 * 1024 * 1024
        const val DEFAULT_ARTIFACT_LIMIT = 50 * 1024 * 1024
        const val MAX_ARTIFACT_LIMIT = 200 * 1024 * 1024
        private val REPO_NAME = Regex("[A-Za-z0-9._-]{1,100}")
        private val NAME = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?")
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private fun validateBranch(s: String) { require(s.length in 1..200 && !s.startsWith('-') && !s.startsWith('/') && !s.endsWith('/') && !s.contains("..") && !s.contains("@{") && s.none { it.isWhitespace() || it.isISOControl() || it in "~^:?*[\\\\" }) { "Invalid branch/ref" } }
        private fun encPath(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        private fun encQuery(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun bounded(body: ByteArray, limit: Int): ByteArray { require(body.size <= limit) { "Download exceeds size limit" }; return body }
        private fun validateDownloadUrl(base: URL, location: String): URL {
            val u = URL(base, location)
            require(u.protocol == "https" && u.userInfo == null && u.port in setOf(-1, 443)) { "Unsafe artifact redirect" }
            val h = u.host.lowercase()
            val allowed = h == "github.com" || h == "objects.githubusercontent.com" || h == "release-assets.githubusercontent.com" || h.endsWith(".blob.core.windows.net")
            require(allowed) { "Untrusted artifact redirect host" }
            return u
        }
    }
}

private fun Map<String, JsonValue>.requiredString(key: String) = getValue(key).asString()
private fun Map<String, JsonValue>.optionalString(key: String) = (this[key] as? JsonValue.Str)?.value
private fun Map<String, JsonValue>.optionalBool(key: String) = (this[key] as? JsonValue.Bool)?.value
private fun Map<String, JsonValue>.requiredLong(key: String) = ((this[key] as? JsonValue.Num)?.value ?: error("Missing numeric field $key")).toLong()

data class RepoRef(val owner: String, val name: String)
data class GitHubUser(val login: String, val id: Long, val name: String?)
data class GitHubRepo(val owner: String, val name: String, val fullName: String, val defaultBranch: String, val isPrivate: Boolean)
data class GitHubFile(val path: String, val sha: String, val bytes: ByteArray)
data class WorkflowRun(val id: Long, val name: String, val status: String, val conclusion: String?, val htmlUrl: String)
fun interface GitHubTokenProvider { fun token(): String? }
sealed interface ApprovedMutation {
    val repo: RepoRef
    data class CreateBranch(override val repo: RepoRef, val branch: String, val fromBranch: String) : ApprovedMutation
    data class DispatchWorkflow(override val repo: RepoRef, val workflow: String, val ref: String, val inputs: Map<String, String>) : ApprovedMutation { override fun toString() = "DispatchWorkflow(repo=$repo, workflow=$workflow, ref=$ref, inputs=[redacted])" }
}
fun interface GitHubApprovalGate { /** Consume a single-use approval for the exact displayed action. */ fun consume(action: ApprovedMutation): Boolean }
object DenyWritesByDefault : GitHubApprovalGate { override fun consume(action: ApprovedMutation) = false }
data class GitHubRequest(val method: String, val url: String, val headers: Map<String, String>, val body: ByteArray?, val connectTimeoutMs: Int, val readTimeoutMs: Int, val maxResponseBytes: Int) { override fun toString() = "GitHubRequest(method=$method, URL/headers/body=[redacted])" }
data class GitHubResponse(val status: Int, val headers: Map<String, List<String>>, val body: ByteArray) { fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull(); override fun toString() = "GitHubResponse(status=$status, headers/body=[redacted])" }
fun interface GitHubTransport { fun execute(request: GitHubRequest): GitHubResponse }

/** HTTPS-only transport. Redirects are deliberately disabled; artifact redirects are validated by client first. */
class UrlConnectionTransport : GitHubTransport {
    override fun execute(request: GitHubRequest): GitHubResponse {
        val url = URL(request.url); require(url.protocol == "https" && url.host.isNotBlank() && url.userInfo == null) { "HTTPS required" }
        val c = (url.openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false; connectTimeout = request.connectTimeoutMs; readTimeout = request.readTimeoutMs; requestMethod = request.method; doInput = true }
        try {
        request.headers.forEach { (k, v) -> c.setRequestProperty(k, v) }
        request.body?.let { c.doOutput = true; c.setFixedLengthStreamingMode(it.size); c.outputStream.use { out -> out.write(it) } }
        val status = c.responseCode
        val input = if (status >= 400) c.errorStream else c.inputStream
        val out = ByteArrayOutputStream()
        input?.use { stream -> val buf = ByteArray(8192); while (true) { val n = stream.read(buf); if (n < 0) break; require(out.size() + n <= request.maxResponseBytes) { "Response exceeds size limit" }; out.write(buf, 0, n) } }
        val headers = c.headerFields.filterKeys { it != null }
        return GitHubResponse(status, headers, out.toByteArray())
        } finally { c.disconnect() }
    }
}
