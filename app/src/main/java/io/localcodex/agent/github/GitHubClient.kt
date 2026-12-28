package io.localcodex.agent.github

import io.localcodex.agent.core.Json
import io.localcodex.agent.core.JsonValue
import io.localcodex.agent.core.SecretRedactor
import io.localcodex.agent.core.asObject
import io.localcodex.agent.core.asString
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.UUID
import java.nio.ByteBuffer
import java.io.File
import java.io.OutputStream
import java.nio.charset.CodingErrorAction

/** Repository-scoped GitHub REST API v3 client. Never logs request headers or bodies. */
class GitHubClient(
    private val tokens: GitHubTokenProvider,
    private val transport: GitHubTransport = UrlConnectionTransport(),
    private val approvals: GitHubApprovalGate = DenyWritesByDefault,
) {
    private val pending = mutableMapOf<String, Pair<Long, GitHubMutationPreview>>()

    /** Reads current repository/file state and creates an immutable review, not a mutation. */
    fun prepareCommit(repo: RepoRef, branch: String, path: String, content: String, message: String): GitHubMutationPreview.Commit {
        validateRepo(repo); validatePath(path); validateBranch(branch)
        require(isModelReadablePath(path) && SecretRedactor.redact(path) == path) { "Sensitive path forbidden" }
        require(content.isNotEmpty() && content.length <= 8000 && reviewable(content)) { "Content is empty or exceeds review limit" }
        require(message.isNotBlank() && message.length <= 300 && reviewable(message) && message.none { it.isISOControl() }) { "Invalid commit message" }
        require(SecretRedactor.redact(content) == content && SecretRedactor.redact(message) == message) { "Credential-shaped content forbidden" }
        requireDevBranch(repo, branch)
        val head = branchSha(repo, branch)
        val url = repoPath(repo, "/contents/${encodedPath(path)}?ref=$head")
        val response = request("GET", url, null, expected = setOf(200, 404))
        val current = if (response.status == 404) null else decodeFile(Json.parse(response.body.toString(Charsets.UTF_8)))
        val old = current?.let { StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(it.bytes)).toString() }
        require(old == null || (old.length <= 8000 && reviewable(old) && SecretRedactor.redact(old) == old)) { "Existing file cannot be fully reviewed" }
        require(old != content) { "No changes" }
        require(current == null || current.path == path) { "Unexpected returned file path" }
        require(content.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8) == content) { "Content is not valid UTF-8" }
        current?.let { require(it.sha.matches(Regex("[0-9a-f]{40}"))) { "Invalid GitHub file SHA" } }
        return issue(GitHubMutationPreview.Commit(UUID.randomUUID().toString(), repo, branch, path, current?.sha, old, content, message, head))
    }

    /** Preview branch creation pinned to the current source commit SHA. */
    fun prepareBranch(repo: RepoRef, branch: String, fromBranch: String): GitHubMutationPreview.Branch {
        validateRepo(repo); requireDevBranch(repo, branch); validateBranch(fromBranch)
        val sha = branchSha(repo, fromBranch)
        return issue(GitHubMutationPreview.Branch(UUID.randomUUID().toString(), repo, branch, fromBranch, sha))
    }

    fun prepareDispatch(repo: RepoRef, workflow: String, branch: String, inputs: Map<String, String> = emptyMap()): GitHubMutationPreview.Dispatch {
        validateRepo(repo); requireDevBranch(repo, branch); validateWorkflow(workflow)
        require("codex_request_id" !in inputs) { "Reserved durable dispatch input" }
        val frozen = freezeInputs(inputs)
        return issue(GitHubMutationPreview.Dispatch(UUID.randomUUID().toString(), repo, branch, workflow, frozen, branchSha(repo, branch)))
    }

    /** Host calls only after the user explicitly accepts the displayed preview. Token is consumed once. */
    fun executeApproved(token: String, cancelled: () -> Boolean = { false }): GitHubMutationResult {
        val preview = synchronized(pending) { pending.remove(token) }?.takeIf { System.nanoTime() - it.first <= 300_000_000_000L }?.second
            ?: error("Review expired or already used")
        check(!cancelled()) { "Operation cancelled" }
        requireDevBranch(preview.repo, preview.branch)
        check(!cancelled()) { "Operation cancelled" }
        return when (preview) {
            is GitHubMutationPreview.Commit -> {
                check(branchSha(preview.repo, preview.branch) == preview.branchHeadSha) { "Branch changed; obtain a fresh preview" }
                val fields = linkedMapOf<String, JsonValue>("message" to Json.str(preview.message), "branch" to Json.str(preview.branch), "content" to Json.str(java.util.Base64.getEncoder().encodeToString(preview.content.toByteArray(Charsets.UTF_8))))
                preview.baseSha?.let { fields["sha"] = Json.str(it) }
                check(!cancelled()) { "Operation cancelled" }
                val result = request("PUT", repoPath(preview.repo, "/contents/${encodedPath(preview.path)}"), Json.stringify(JsonValue.Obj(fields)).toByteArray(Charsets.UTF_8), setOf(200,201,409,422))
                check(result.status in setOf(200,201)) { "GitHub edit conflict or rejected request; obtain a fresh preview" }
                val sha = Json.parse(result.body.toString(Charsets.UTF_8)).asObject().getValue("commit").asObject().requiredString("sha")
                GitHubMutationResult("commit", sha)
            }
            is GitHubMutationPreview.Branch -> {
                check(!cancelled()) { "Operation cancelled" }
                postJson(repoPath(preview.repo, "/git/refs"), Json.obj("ref" to Json.str("refs/heads/${preview.branch}"), "sha" to Json.str(preview.baseSha)))
                GitHubMutationResult("branch", preview.baseSha)
            }
            is GitHubMutationPreview.Dispatch -> {
                check(branchSha(preview.repo, preview.branch) == preview.baseSha) { "Branch changed; obtain a fresh preview" }
                check(!cancelled()) { "Operation cancelled" }
                sendDispatch(preview.repo, preview.workflow, preview.branch, preview.inputs)
                GitHubMutationResult("dispatch", null)
            }
        }
    }

    fun rejectPreview(token: String) { synchronized(pending) { pending.remove(token) } }
    private fun <T : GitHubMutationPreview> issue(preview: T): T {
        synchronized(pending) { pending.clear(); pending[preview.token] = System.nanoTime() to preview }
        return preview
    }
    private fun requireDevBranch(repo: RepoRef, branch: String) {
        validateBranch(branch)
        require(branch.lowercase() !in setOf("main", "master")) { "Protected branch" }
        val default = getJson(repoPath(repo, "")).asObject().requiredString("default_branch")
        require(!branch.equals(default, ignoreCase = true)) { "Default branch is protected" }
    }
    private fun branchSha(repo: RepoRef, branch: String): String {
        validateBranch(branch)
        val result = getJson(repoPath(repo, "/git/ref/heads/${encPath(branch)}")).asObject()
        require(result.requiredString("ref") == "refs/heads/$branch") { "Wrong branch returned" }
        val obj = result.getValue("object").asObject()
        require(obj.requiredString("type") == "commit") { "Branch is not a commit" }
        return obj.requiredString("sha").also { require(it.matches(Regex("[0-9a-f]{40}"))) { "Invalid GitHub branch SHA" } }
    }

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
        require(newBranch.lowercase() !in setOf("main", "master"))
        approve(ApprovedMutation.CreateBranch(repo, newBranch, fromBranch))
        requireDevBranch(repo, newBranch)
        val sha = branchSha(repo, fromBranch)
        postJson(repoPath(repo, "/git/refs"), Json.obj("ref" to Json.str("refs/heads/$newBranch"), "sha" to Json.str(sha)))
    }

    fun file(repo: RepoRef, path: String, ref: String? = null): GitHubFile {
        validateRepo(repo); validatePath(path)
        ref?.let { if (!it.matches(Regex("[0-9a-f]{40}"))) validateBranch(it) }
        val suffix = ref?.let { "?ref=${encQuery(it)}" } ?: ""
        return decodeFile(getJson(repoPath(repo, "/contents/${encodedPath(path)}$suffix")))
    }
    private fun decodeFile(value: JsonValue): GitHubFile {
        val o = value.asObject()
        require(o.optionalString("type") == "file") { "Requested path is not a file" }
        require(o.optionalString("encoding") == "base64") { "Unsupported content encoding" }
        val encoded = o.requiredString("content").filterNot(Char::isWhitespace)
        require(encoded.length <= MAX_FILE_B64) { "File exceeds size limit" }
        val bytes = try { java.util.Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { error("Invalid content encoding") }
        return GitHubFile(o.requiredString("path"), o.optionalString("sha") ?: "", bytes)
    }

    /** Returns regular file paths only at a fixed explicit repo/branch snapshot. */
    fun listFiles(repo: RepoRef, branch: String, limit: Int = 200): GitHubTreeListing {
        validateRepo(repo); validateBranch(branch); require(limit in 1..500) { "Invalid listing limit" }
        val head = branchSha(repo, branch)
        val commit = getJson(repoPath(repo, "/git/commits/$head")).asObject()
        val tree = commit.getValue("tree").asObject().requiredString("sha")
        require(tree.matches(Regex("[0-9a-f]{40}"))) { "Invalid tree SHA" }
        val result = getJson(repoPath(repo, "/git/trees/$tree?recursive=1")).asObject()
        val values = (result["tree"] as? JsonValue.Arr)?.values ?: error("Invalid tree response")
        val files = mutableListOf<GitHubTreeEntry>()
        var capped = false
        for (value in values) {
            val entry = value.asObject()
            if (entry.optionalString("type") != "blob" || entry.optionalString("mode") !in setOf("100644","100755")) continue
            val path = entry.requiredString("path")
            if (!runCatching { validatePath(path); isModelReadablePath(path) }.getOrDefault(false)) continue
            if (files.size == limit) { capped = true; break }
            val sha = entry.requiredString("sha")
            if (!sha.matches(Regex("[0-9a-f]{40}"))) continue
            files += GitHubTreeEntry(path, sha, entry.requiredLong("size"))
        }
        return GitHubTreeListing(head, files.toList(), capped || result.optionalBool("truncated") != false)
    }

    /** Strict bounded snapshot manifest from one immutable commit, without fetching excluded blobs. */
    internal fun snapshotTree(repo:RepoRef,branch:String,limits:SnapshotLimits):SnapshotTree {
        validateRepo(repo);validateBranch(branch)
        val head=branchHeadSha(repo,branch).sha
        val commit=getJson(repoPath(repo,"/git/commits/$head")).asObject()
        require(commit.requiredString("sha")==head){"Unexpected snapshot commit"}
        val tree=commit.getValue("tree").asObject().requiredString("sha")
        require(tree.matches(Regex("[0-9a-f]{40}")))
        val root=getJson(repoPath(repo,"/git/trees/$tree?recursive=1")).asObject()
        require(root.requiredString("sha")==tree && root.optionalBool("truncated")==false){"Incomplete or mismatched snapshot tree"}
        val rows=(root["tree"] as? JsonValue.Arr)?.values ?: error("Invalid tree")
        require(rows.size<=limits.maxTreeEntries){"Snapshot tree exceeds bound"}
        val seen=hashSetOf<String>()
        val regular=mutableListOf<GitHubTreeEntry>()
        var omittedPaths=0;var omittedModes=0;var omittedSizes=0;var bytes=0L
        for(row in rows){
            val e=row.asObject()
            val path=e.requiredString("path")
            require(SnapshotPaths.structural(path) && seen.add(path.lowercase(java.util.Locale.ROOT))){"Unsafe or duplicate snapshot path"}
            val type=e.requiredString("type")
            val mode=e.requiredString("mode")
            val blob=e.requiredString("sha")
            require(blob.matches(Regex("[0-9a-f]{40}"))){"Invalid tree object SHA"}
            if(type=="tree" && mode=="040000")continue
            if(type=="blob" && mode=="120000" || type=="commit" && mode=="160000") { omittedModes++; continue }
            require(type=="blob" && mode in setOf("100644","100755")){"Unsupported tree object mode"}
            if(!SnapshotPaths.allowed(path)){omittedPaths++;continue}
            val size=exactCount(e,"size")
            if(size>limits.maxFileBytes){omittedSizes++;continue}
            require(regular.size<limits.maxFiles && size<=limits.maxTotalBytes-bytes){"Snapshot file count or byte budget exceeded"}
            bytes+=size
            regular+=GitHubTreeEntry(path,blob,size)
        }
        // A regular file cannot also be a parent directory.
        val imported=regular.mapTo(hashSetOf()){it.path.lowercase(java.util.Locale.ROOT)}
        for(path in imported){var parent=path.substringBeforeLast('/',"");while(parent.isNotEmpty()){
            require(parent !in imported){"Snapshot path conflict"};parent=parent.substringBeforeLast('/',"")
        }}
        return SnapshotTree(head,regular.sortedBy{it.path},omittedPaths,omittedModes,omittedSizes)
    }

    /** Safe issue metadata for one explicitly selected repository. Bodies are never returned. */
    fun issues(repo: RepoRef, page: Int = 1, perPage: Int = 30): List<GitHubIssueSummary> {
        validateRepo(repo); require(page in 1..10000 && perPage in 1..100)
        val root = (getJson(repoPath(repo, "/issues?state=all&per_page=$perPage&page=$page")) as? JsonValue.Arr ?: error("Invalid issue page"))
        require(root.values.size <= perPage) { "Issue response exceeds requested page" }
        return root.values.mapNotNull { value ->
            val item = value.asObject()
            if (item.containsKey("pull_request")) return@mapNotNull null
            val number = exactCount(item,"number"); require(validId(number))
            val title = safeMetadata(item.requiredString("title"), 240)
            val state = item.requiredString("state"); require(state in setOf("open", "closed"))
            val url="https://github.com/${repo.owner}/${repo.name}/issues/$number"
            require(item.requiredString("html_url").equals(url,ignoreCase=true)) { "Issue belongs to another repository" }
            GitHubIssueSummary(number, title, state, url)
        }
    }

    /** Safe PR metadata for one explicitly selected repository. No descriptions/comments are exposed. */
    fun pullRequests(repo: RepoRef, page: Int = 1, perPage: Int = 30): List<GitHubPullRequestSummary> {
        validateRepo(repo); require(page in 1..10000 && perPage in 1..100)
        val root = (getJson(repoPath(repo, "/pulls?state=all&per_page=$perPage&page=$page")) as? JsonValue.Arr ?: error("Invalid PR page"))
        require(root.values.size <= perPage) { "PR response exceeds requested page" }
        return root.values.map { value -> val item=value.asObject(); val number=exactCount(item,"number"); require(validId(number))
            val state=item.requiredString("state"); require(state in setOf("open","closed"))
            require(item.requiredString("html_url").equals("https://github.com/${repo.owner}/${repo.name}/pull/$number",ignoreCase=true))
            val baseRepo=item.getValue("base").asObject().getValue("repo").asObject().requiredString("full_name")
            require(baseRepo.equals("${repo.owner}/${repo.name}",ignoreCase=true))
            GitHubPullRequestSummary(number,safeMetadata(item.requiredString("title"),240),state,item.optionalString("merged_at")!=null,
                item.getValue("head").asObject().requiredString("ref").let{safeMetadata(it,128)}, item.getValue("base").asObject().requiredString("ref").let{safeMetadata(it,128)}) }
    }

    /** Compare two explicit branches; returns names/status only, never patch bodies. */
    fun compareBranches(repo: RepoRef, base: String, head: String, limit: Int = 100): GitHubBranchComparison {
        validateRepo(repo); validateBranch(base); validateBranch(head); require(base != head && limit in 1..100)
        val baseSha=branchSha(repo,base); val headSha=branchSha(repo,head)
        val root=getJson(repoPath(repo,"/compare/$baseSha...$headSha")).asObject()
        require(root.getValue("base_commit").asObject().requiredString("sha")==baseSha) { "Unexpected comparison base" }
        val status=root.requiredString("status"); require(status in setOf("ahead","behind","diverged","identical"))
        val values=(root["files"] as? JsonValue.Arr)?.values ?: error("Missing changed files")
        val rows=values.take(limit).mapNotNull { v ->
            val f=v.asObject(); val fileStatus=f.requiredString("status")
            require(fileStatus in setOf("added","removed","modified","renamed","copied","changed","unchanged"))
            val path=f.requiredString("filename")
            if (!runCatching { validatePath(path); isModelReadablePath(path) && SecretRedactor.redact(path)==path && safeMetadata(path,512)==path }.getOrDefault(false)) null
            else GitHubChangedFile(path,fileStatus)
        }
        return GitHubBranchComparison(status,exactCount(root,"ahead_by"),exactCount(root,"behind_by"),rows,values.size>limit || values.size>=300 || rows.size<minOf(values.size,limit))
    }

    private fun safeMetadata(raw: String, max: Int): String {
        require(raw.length <= max && raw.none { it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069 })
        return SecretRedactor.redact(raw)
    }
    private fun exactCount(fields: Map<String,JsonValue>, key: String): Long {
        val n=(fields[key] as? JsonValue.Num)?.value ?: error("Missing numeric field")
        require(n.isFinite() && n in 0.0..9_007_199_254_740_991.0 && n==n.toLong().toDouble())
        return n.toLong()
    }

    fun workflowRuns(repo: RepoRef, page: Int = 1, perPage: Int = 30): List<WorkflowRun> {
        validateRepo(repo); require(page in 1..10000 && perPage in 1..100)
        val o = getJson(repoPath(repo, "/actions/runs?per_page=$perPage&page=$page")).asObject()
        val arr = o["workflow_runs"] as? JsonValue.Arr ?: error("Unexpected GitHub response")
        return arr.values.map { v -> val r = v.asObject(); WorkflowRun(r.requiredLong("id"), r.requiredString("name"), r.optionalString("status") ?: "unknown", r.optionalString("conclusion"), r.requiredString("html_url")) }
    }

    /** Latest workflow run for exactly this repository's selected branch, never a fork head. */
    fun latestBranchRun(repo: RepoRef, branch: String): BranchWorkflowRun? {
        validateRepo(repo); validateBranch(branch)
        val root = getJson(repoPath(repo, "/actions/runs?branch=${encQuery(branch)}&per_page=10&page=1")).asObject()
        val runs = (root["workflow_runs"] as? JsonValue.Arr)?.values ?: error("Unexpected GitHub workflow response")
        for (value in runs.take(10)) {
            val r = value.asObject()
            if (r.optionalString("head_branch") != branch) continue
            val headRepo = (r["head_repository"] as? JsonValue.Obj)?.fields?.optionalString("full_name") ?: continue
            if (!headRepo.equals("${repo.owner}/${repo.name}", ignoreCase = true)) continue
            val id = r.requiredLong("id")
            require(validId(id)) { "Invalid workflow run ID" }
            return BranchWorkflowRun(id, diagnosticLabel(r.requiredString("name")), diagnosticStatus(r.optionalString("status")),
                r.optionalString("conclusion")?.let(::diagnosticStatus))
        }
        return null
    }

    /** Read-only exact branch head, with the requested ref echoed and validated by GitHub. */
    fun branchHeadSha(repo: RepoRef, branch: String): BranchHeadSha {
        validateRepo(repo); validateBranch(branch)
        val result = getJson(repoPath(repo, "/git/ref/heads/${encPath(branch)}")).asObject()
        require(result.requiredString("ref") == "refs/heads/$branch") { "Wrong branch returned" }
        val obj = result.getValue("object").asObject()
        require(obj.requiredString("type") == "commit") { "Branch is not a commit" }
        val sha = obj.requiredString("sha")
        require(sha.matches(Regex("[0-9a-f]{40}"))) { "Invalid GitHub branch SHA" }
        return BranchHeadSha(repo, branch, sha)
    }

    /** A correlated workflow opts in using a narrow canonical YAML header. No arbitrary YAML interpretation. */
    fun inspectCorrelatedDispatch(repo:RepoRef, workflow:String, branch:String):BuildRunScope {
        validateRepo(repo);validateWorkflow(workflow);requireDevBranch(repo,branch)
        val head=branchHeadSha(repo,branch)
        val path=".github/workflows/$workflow"
        validateWorkflowPath(path)
        require(supportsDurableDispatch(repo,path,head.sha)){"Workflow does not opt in to exact correlation"}
        val probe=BuildRunScope(repo,branch,head.sha,path,"workflow_dispatch",java.time.Instant.EPOCH)
        val prior=exactWorkflowRuns(probe)
        require(!prior.truncated){"Prior runs listing incomplete"}
        return probe.copy(priorRunIds=prior.runs.mapTo(linkedSetOf()){it.id})
    }

    private fun supportsDurableDispatch(repo:RepoRef,path:String,sha:String):Boolean {
        val src=file(repo,path,sha)
        require(src.path==path && src.bytes.size<=65536)
        return DurableWorkflowProfile.supports(Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(src.bytes)).toString())
    }

    /** The caller must have made the durable claim after an exact user confirmation. */
    internal fun postClaimedDispatch(permit:BuildDispatchPermit,cancelled:()->Boolean):DispatchOutcome {
        var started=false
        return try{
            val scope=permit.takeScope()
            val nonce=requireNotNull(scope.correlationId)
            require(scope.event=="workflow_dispatch" && nonce==permit.taskId.toString())
            requireDevBranch(scope.repo,scope.branch)
            check(!cancelled())
            require(branchSha(scope.repo,scope.branch)==scope.headSha)
            check(!cancelled())
            // Even the selected ref can change after this GET; reconciliation checks actual run SHA.
            val payload=Json.obj("ref" to Json.str(scope.branch),"inputs" to Json.obj("codex_request_id" to Json.str(nonce)))
            started=true
            val response=request("POST",repoPath(scope.repo,"/actions/workflows/${encPath(scope.workflow.substringAfterLast('/'))}/dispatches"),
                Json.stringify(payload).toByteArray(Charsets.UTF_8),expected=(100..599).toSet())
            when(response.status){204->DispatchOutcome.ACCEPTED;in setOf(400,401,403,404,405,410,422)->DispatchOutcome.REJECTED;else->DispatchOutcome.UNCERTAIN}
        }catch(_:Exception){if(started)DispatchOutcome.UNCERTAIN else DispatchOutcome.REJECTED}
    }

    /**
     * Bounded, read-only exact workflow run listing. Filters are sent to the Actions endpoint, then
     * every candidate is checked again locally; mismatching/fork rows are discarded, never trusted.
     * A truncated listing is reported and must not be interpreted as a complete search.
     */
    fun exactWorkflowRuns(scope: BuildRunScope, maxPages: Int = 3, perPage: Int = 50): ExactWorkflowRunListing {
        validateRepo(scope.repo); validateBranch(scope.branch); validateWorkflowPath(scope.workflow)
        require(scope.headSha.matches(Regex("[0-9a-f]{40}"))) { "Invalid expected head SHA" }
        require(scope.event.matches(Regex("[a-z_]{1,32}"))) { "Invalid workflow event" }
        require(maxPages in 1..5 && perPage in 1..100) { "Pagination exceeds safe bound" }
        val all = mutableListOf<ExactWorkflowRun>()
        var page = 1
        var mayHaveMore = false
        while (page <= maxPages) {
            val query = "/actions/workflows/${encPath(scope.workflow.substringAfterLast('/'))}/runs" +
                "?branch=${encQuery(scope.branch)}&head_sha=${encQuery(scope.headSha)}&event=${encQuery(scope.event)}&per_page=$perPage&page=$page"
            val root = getJson(repoPath(scope.repo, query)).asObject()
            val values = root["workflow_runs"] as? JsonValue.Arr ?: error("Invalid workflow run page")
            require(values.values.size <= perPage) { "Workflow run page exceeds requested bound" }
            values.values.forEach { raw ->
                val r = raw.asObject()
                val rawHeadRepo = (r["head_repository"] as? JsonValue.Obj)?.fields?.optionalString("full_name") ?: return@forEach
                val rawBaseRepo = (r["repository"] as? JsonValue.Obj)?.fields?.optionalString("full_name") ?: return@forEach
                val rawPath = r.optionalString("path") ?: return@forEach
                if (!rawHeadRepo.equals(scope.repo.fullName(),ignoreCase=true) || !rawBaseRepo.equals(scope.repo.fullName(),ignoreCase=true) ||
                    r.optionalString("head_branch")!=scope.branch || r.optionalString("head_sha")!=scope.headSha ||
                    r.optionalString("event")!=scope.event || !workflowPathMatches(rawPath,scope.workflow,scope.branch)) return@forEach
                val id = exactInteger(r, "id"); require(validId(id)) { "Invalid workflow run ID" }
                val attempt = exactInteger(r, "run_attempt"); require(attempt in 1..1000000) { "Invalid workflow run attempt" }
                val created = r.requiredString("created_at").also { java.time.Instant.parse(it) }
                val updated = r.requiredString("updated_at").also { java.time.Instant.parse(it) }
                require(!java.time.Instant.parse(updated).isBefore(java.time.Instant.parse(created))) { "Workflow update precedes creation" }
                val headRepo = r.getValue("head_repository").asObject().requiredString("full_name")
                val baseRepo = r.getValue("repository").asObject().requiredString("full_name")
                val path = r.requiredString("path")
                val candidate = ExactWorkflowRun(
                    repo = scope.repo,
                    id = id,
                    attempt = attempt,
                    branch = r.requiredString("head_branch"),
                    headSha = r.requiredString("head_sha"),
                    workflowPath = path,
                    event = r.requiredString("event"),
                    status = r.optionalString("status") ?: "unknown",
                    conclusion = r.optionalString("conclusion"),
                    createdAt = created,
                    updatedAt = updated,
                    headRepository = headRepo,
                    displayTitle = r.optionalString("display_title")?.takeIf { it.matches(Regex("[0-9a-f-]{36}")) },
                )
                val baseMatches = baseRepo.equals(scope.repo.fullName(), ignoreCase = true)
                val workflowMatches = workflowPathMatches(path, scope.workflow, scope.branch)
                if (headRepo.equals(scope.repo.fullName(), ignoreCase = true) && baseMatches &&
                    candidate.branch == scope.branch && candidate.headSha == scope.headSha &&
                    candidate.event == scope.event && workflowMatches &&
                    !java.time.Instant.parse(created).isBefore(scope.notBefore)) {
                    all += candidate
                }
            }
            val total = exactInteger(root, "total_count")
            val seen = (page - 1L) * perPage + values.values.size
            mayHaveMore = total > seen || values.values.size == perPage
            if (!mayHaveMore) break
            page++
        }
        return ExactWorkflowRunListing(all.toList(), truncated = page > maxPages && mayHaveMore)
    }

    private fun validateWorkflowPath(path: String) {
        require(path.matches(Regex("\\.github/workflows/[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.ya?ml"))) {
            "Expected one workflow file under .github/workflows"
        }
    }

    private fun workflowPathMatches(actual: String, workflow: String, branch: String): Boolean =
        actual == workflow || actual == "$workflow@refs/heads/$branch" || actual == "$workflow@$branch"

    private fun exactInteger(fields: Map<String, JsonValue>, key: String): Long {
        val n = (fields[key] as? JsonValue.Num)?.value ?: error("Missing numeric field $key")
        require(n.isFinite() && n >= 0.0 && n <= 9_007_199_254_740_991.0 && n == n.toLong().toDouble()) { "Invalid integral field $key" }
        return n.toLong()
    }

    /** Read-only Actions diagnostics for an explicitly selected repository/run, latest attempt. */
    fun workflowJobs(repo: RepoRef, runId: Long, page: Int = 1, perPage: Int = 30): WorkflowJobPage {
        validateRepo(repo)
        require(validId(runId) && page in 1..100 && perPage in 1..100) { "Invalid workflow run selection" }
        val root = getJson(repoPath(repo, "/actions/runs/$runId/jobs?filter=latest&per_page=$perPage&page=$page")).asObject()
        val values = (root["jobs"] as? JsonValue.Arr)?.values ?: error("Unexpected GitHub jobs response")
        val total = root.requiredLong("total_count").also { require(it >= 0) }
        val jobs = values.take(perPage).map { raw ->
            val j = raw.asObject()
            val id = j.requiredLong("id")
            require(validId(id) && j.requiredLong("run_id") == runId) { "Job is not from selected run" }
            val rawSteps = (j["steps"] as? JsonValue.Arr)?.values.orEmpty()
            val steps = rawSteps.take(MAX_JOB_STEPS).map { value ->
                val step = value.asObject()
                val number = step.requiredLong("number")
                require(number in 1..1000000) { "Invalid workflow step number" }
                WorkflowStep(number.toInt(), diagnosticLabel(step.requiredString("name")), diagnosticStatus(step.optionalString("status")), step.optionalString("conclusion")?.let(::diagnosticStatus))
            }
            WorkflowJob(repo, runId, id, diagnosticLabel(j.requiredString("name")), diagnosticStatus(j.optionalString("status")),
                j.optionalString("conclusion")?.let(::diagnosticStatus), steps, rawSteps.size > MAX_JOB_STEPS)
        }
        return WorkflowJobPage(repo, runId, page, total, jobs, values.size > perPage || total > (page - 1L) * perPage + jobs.size)
    }

    /**
     * Explicit user-only diagnostic. Never auto-call or expose logs to the model. GitHub log text
     * may contain arbitrary secrets: masking is best effort, not a proof of safety.
     */
    fun jobLog(repo: RepoRef, runId: Long, jobId: Long): WorkflowJobLog {
        validateRepo(repo); require(validId(runId) && validId(jobId)) { "Invalid job selection" }
        var found = false
        for (page in 1..5) {
            val result = workflowJobs(repo, runId, page, 100)
            if (result.jobs.any { it.id == jobId }) { found = true; break }
            if (!result.hasMore) break
        }
        require(found) { "Job not present in bounded selected-run listing" }
        val path = repoPath(repo, "/actions/jobs/$jobId/logs")
        val first = request("GET", path, null, expected = setOf(200, 302), responseLimit = MAX_JOB_LOG_BYTES)
        val data = if (first.status == 200) first.body else {
            val location = first.header("Location") ?: error("Missing job log redirect")
            val target = validateLogUrl(URL(API_BASE + path), location)
            val redirected = transport.execute(GitHubRequest("GET", target.toString(), emptyMap(), null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, MAX_JOB_LOG_BYTES))
            require(redirected.status == 200) { "Job log download failed" }
            redirected.body
        }
        require(data.size <= MAX_JOB_LOG_BYTES) { "Job log too large; use GitHub directly" }
        val raw = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString()
        require(!raw.contains('\u0000')) { "Binary job log is unsupported" }
        // Strip common ANSI escape sequences and invisible control characters before masking secrets.
        val clean = raw.replace(Regex("\u001B\\[[0-?]*[ -/]*[@-~]"), "")
            .filter { c -> reviewable(c.toString()) }
        val safe = SecretRedactor.redact(clean)
        val tail = safe.takeLast(MAX_JOB_LOG_CHARS)
        return WorkflowJobLog(repo, runId, jobId, tail, safe.length > MAX_JOB_LOG_CHARS)
    }

    /** Workflow dispatch is a write and requires a one-use approval bound to this exact operation. */
    fun dispatchWorkflow(repo: RepoRef, workflowFile: String, ref: String, inputs: Map<String, String> = emptyMap()) {
        validateRepo(repo); validateWorkflow(workflowFile); validateBranch(ref)
        require("codex_request_id" !in inputs) { "Reserved durable dispatch input" }
        val frozen = freezeInputs(inputs)
        approve(ApprovedMutation.DispatchWorkflow(repo, workflowFile, ref, frozen))
        requireDevBranch(repo, ref)
        branchSha(repo, ref)
        sendDispatch(repo, workflowFile, ref, frozen)
    }
    private fun sendDispatch(repo: RepoRef, workflowFile: String, ref: String, frozen: Map<String,String>) {
        val fields = linkedMapOf<String, JsonValue>("ref" to Json.str(ref))
        if (frozen.isNotEmpty()) fields["inputs"] = JsonValue.Obj(frozen.mapValues { Json.str(it.value) })
        postJson(repoPath(repo, "/actions/workflows/${encPath(workflowFile)}/dispatches"), JsonValue.Obj(fields), expected = setOf(204))
    }

    fun artifacts(repo: RepoRef, runId: Long, page: Int = 1, perPage: Int = 50): List<WorkflowArtifact> {
        validateRepo(repo); require(runId > 0 && page in 1..10000 && perPage in 1..100)
        val values = getJson(repoPath(repo, "/actions/runs/$runId/artifacts?per_page=$perPage&page=$page")).asObject()["artifacts"] as? JsonValue.Arr ?: error("Unexpected GitHub response")
        return values.values.map {
            val a = it.asObject()
            WorkflowArtifact(repo, runId, a.requiredLong("id"), a.requiredString("name"), a.requiredLong("size_in_bytes"), a.optionalBool("expired") ?: true)
        }
    }

    fun downloadRunArtifact(repo: RepoRef, runId: Long, artifactId: Long, maxBytes: Int = DEFAULT_ARTIFACT_LIMIT): ByteArray {
        requireRunArtifact(repo, runId, artifactId, maxBytes)
        return downloadArtifact(repo, artifactId, maxBytes)
    }

    /** Stream to a new file under the host's app-private directory. Never unzip or open it automatically. */
    fun downloadRunArtifactToFile(repo: RepoRef, runId: Long, artifactId: Long, privateDirectory: File, target: File, maxBytes: Int = MAX_ARTIFACT_LIMIT): File {
        requireRunArtifact(repo, runId, artifactId, maxBytes)
        val root = privateDirectory.canonicalFile
        val output = target.canonicalFile
        require(root.isDirectory && output.path.startsWith(root.path + File.separator) && !output.exists() && output.parentFile?.isDirectory == true) { "Artifact destination must be a new app-private file" }
        val path = repoPath(repo, "/actions/artifacts/$artifactId/zip")
        val response = request("GET", path, null, expected = (200..299).toSet() + REDIRECT_CODES)
        val temp = File.createTempFile("artifact-", ".part", output.parentFile)
        try {
            temp.outputStream().use { out ->
                if (response.status in 200..299) out.write(bounded(response.body, maxBytes))
                else {
                    val destination = validateDownloadUrl(URL(API_BASE + path), response.header("Location") ?: error("Missing redirect"))
                    val req = GitHubRequest("GET", destination.toString(), emptyMap(), null, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, maxBytes)
                    transport.download(req, out)
                }
            }
            require(temp.length() <= maxBytes && temp.length() > 0) { "Invalid artifact size" }
            java.nio.file.Files.move(temp.toPath(), output.toPath())
            return output
        } finally { temp.delete() }
    }

    private fun requireRunArtifact(repo: RepoRef, runId: Long, artifactId: Long, maxBytes: Int) {
        require(artifactId > 0 && maxBytes in 1..MAX_ARTIFACT_LIMIT)
        var found: WorkflowArtifact? = null
        for (page in 1..20) {
            val rows = artifacts(repo, runId, page, 100)
            found = rows.firstOrNull { it.id == artifactId }
            if (found != null || rows.size < 100) break
        }
        require(found != null && !found.expired && found.sizeBytes in 0..maxBytes.toLong()) { "Artifact not available for selected run" }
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
    private fun request(method: String, path: String, body: ByteArray?, expected: Set<Int> = (200..299).toSet(), responseLimit: Int = MAX_API_BYTES): GitHubResponse {
        require(path.startsWith('/') && !path.startsWith("//"))
        val token = tokens.token() ?: error("GitHub token is not configured")
        GitHubTokenFormat.requireSafe(token)
        val headers = mutableMapOf("Accept" to "application/vnd.github+json", "X-GitHub-Api-Version" to API_VERSION, "Authorization" to "Bearer $token", "User-Agent" to "LocalCodex-Android")
        if (body != null) headers["Content-Type"] = "application/json; charset=utf-8"
        val response = transport.execute(GitHubRequest(method, API_BASE + path, headers, body, CONNECT_TIMEOUT_MS, READ_TIMEOUT_MS, responseLimit))
        require(response.status in expected) { "GitHub request failed (${response.status})" }
        return response
    }
    private fun approve(mutation: ApprovedMutation) { require(approvals.consume(mutation)) { "Exact approval required for this GitHub action" } }
    private fun repoPath(repo: RepoRef, suffix: String) = "/repos/${encPath(repo.owner)}/${encPath(repo.name)}$suffix"
    private fun validateRepo(repo: RepoRef) { require(repo.owner.matches(NAME) && repo.name.matches(REPO_NAME) && repo.name !in setOf(".", "..")) { "Invalid repository selection" } }

    private fun validatePath(path: String) {
        require(path.isNotBlank() && path.length <= 1024 && !path.startsWith('/') &&
            path.split('/').none { it == "." || it == ".." || it.isEmpty() || it.any { c -> c.isISOControl() || c == '\\' || !reviewable(c.toString()) } }) { "Invalid repository path" }
    }
    private fun encodedPath(path: String) = path.split('/').joinToString("/") { encPath(it) }
    private fun validateWorkflow(workflow: String) {
        require(workflow !in setOf(".", "..") && workflow.matches(Regex("[A-Za-z0-9_.-]{1,120}"))) { "Invalid workflow filename" }
    }
    private fun freezeInputs(inputs: Map<String,String>): Map<String,String> {
        val frozen = Collections.unmodifiableMap(inputs.toSortedMap())
        require(frozen.size <= 20 && frozen.all { it.key.matches(Regex("[A-Za-z_][A-Za-z0-9_-]{0,49}")) && it.value.length <= 500 && reviewable(it.value) && SecretRedactor.redact(it.value) == it.value && SecretRedactor.redact("${it.key}=${it.value}") == "${it.key}=${it.value}" }) { "Invalid workflow inputs" }
        return frozen
    }

    companion object {
        private const val API_BASE = "https://api.github.com"
        private const val API_VERSION = "2022-11-28"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val MAX_API_BYTES = 8 * 1024 * 1024
        private const val MAX_JOB_STEPS = 100
        private const val MAX_JOB_LOG_BYTES = 256 * 1024
        private const val MAX_JOB_LOG_CHARS = 12_000
        private const val MAX_FILE_B64 = 6 * 1024 * 1024
        const val DEFAULT_ARTIFACT_LIMIT = 50 * 1024 * 1024
        const val MAX_ARTIFACT_LIMIT = 200 * 1024 * 1024
        private val REPO_NAME = Regex("[A-Za-z0-9._-]{1,100}")
        private val NAME = Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?")
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private fun reviewable(text: String): Boolean = text.all { c ->
            (c.code >= 32 || c == '\n' || c == '\r' || c == '\t') &&
                c.code !in 0x7f..0x9f && c.code !in 0x202a..0x202e && c.code !in 0x2066..0x2069 &&
                c.code !in setOf(0x200b, 0x200c, 0x200d, 0xfeff)
        }
        private fun validateBranch(s: String) {
            require(s.length in 1..200 && !s.startsWith('-') && !s.startsWith("refs/", ignoreCase = true) &&
                !s.matches(Regex("[0-9a-fA-F]{40}")) && s != "@" && !s.contains("..") && !s.contains("@{") &&
                !s.endsWith('.') && reviewable(s) && s.split('/').none { it.isEmpty() || it.startsWith('.') || it.endsWith(".lock", ignoreCase = true) } &&
                s.none { it.isWhitespace() || it.isISOControl() || it in "~^:?*[\\" }) { "Invalid branch/ref" }
        }
        private fun encPath(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
        private fun encQuery(s: String) = URLEncoder.encode(s, "UTF-8")
        private fun bounded(body: ByteArray, limit: Int): ByteArray { require(body.size <= limit) { "Download exceeds size limit" }; return body }
        private fun validId(id: Long): Boolean = id in 1..9_007_199_254_740_991L
        private fun diagnosticLabel(raw: String): String = SecretRedactor.redact(raw.filter { c ->
            reviewable(c.toString()) && !c.isISOControl()
        }).take(180).ifBlank { "(без названия)" }
        private fun diagnosticStatus(raw: String?): String =
            raw?.takeIf { it.matches(Regex("[a-z_]{1,32}")) } ?: "unknown"
        private fun validateLogUrl(base: URL, location: String): URL {
            val u = URL(base, location)
            require(u.protocol == "https" && u.userInfo == null && u.port in setOf(-1,443) && u.ref == null) { "Unsafe log redirect" }
            val host = u.host.lowercase()
            require(host == "objects.githubusercontent.com" || host == "pipelines.actions.githubusercontent.com" ||
                host.endsWith(".actions.githubusercontent.com") || host.endsWith(".blob.core.windows.net")) { "Untrusted log redirect host" }
            return u
        }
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

sealed interface GitHubMutationPreview {
    val token: String
    val repo: RepoRef
    val branch: String
    data class Commit(override val token: String, override val repo: RepoRef, override val branch: String, val path: String, val baseSha: String?, val oldContent: String?, val content: String, val message: String, val branchHeadSha: String) : GitHubMutationPreview {
        override fun toString() = "CommitPreview(repo=$repo, branch=$branch, contents=[redacted])"
    }
    data class Branch(override val token: String, override val repo: RepoRef, override val branch: String, val fromBranch: String, val baseSha: String) : GitHubMutationPreview {
        override fun toString() = "BranchPreview(repo=$repo, branch=$branch)"
    }
    data class Dispatch(override val token: String, override val repo: RepoRef, override val branch: String, val workflow: String, val inputs: Map<String,String>, val baseSha: String) : GitHubMutationPreview {
        override fun toString() = "DispatchPreview(repo=$repo, branch=$branch, inputs=[redacted])"
    }
}
data class GitHubMutationResult(val operation: String, val commitSha: String?)
data class WorkflowArtifact(val repo: RepoRef, val runId: Long, val id: Long, val name: String, val sizeBytes: Long, val expired: Boolean)

data class RepoRef(val owner: String, val name: String)
data class GitHubUser(val login: String, val id: Long, val name: String?)
data class GitHubRepo(val owner: String, val name: String, val fullName: String, val defaultBranch: String, val isPrivate: Boolean)
data class GitHubTreeEntry(val path: String, val sha: String, val sizeBytes: Long)
data class GitHubTreeListing(val headSha: String, val files: List<GitHubTreeEntry>, val truncated: Boolean)

/** Conservative path filter for model-facing source tools; direct trusted UI reads remain separate. */
internal fun isModelReadablePath(path: String): Boolean {
    val components = path.split('/')
    return components.none { segment ->
        val name = segment.lowercase()
        name in setOf(".", "..", ".git", ".ssh", ".aws", ".gnupg", ".npmrc", ".pypirc", "credentials", "credentials.json", "secrets", "secrets.json", "local.properties", "keystore.properties") ||
            name.startsWith(".env") || name.endsWith(".pem") || name.endsWith(".key") || name.endsWith(".p12") || name.endsWith(".jks") || name.endsWith(".keystore") || name.startsWith("id_rsa") || name.startsWith("id_ed25519")
    }
}

data class GitHubFile(val path: String, val sha: String, val bytes: ByteArray)
data class BranchWorkflowRun(val id: Long, val name: String, val status: String, val conclusion: String?)
data class WorkflowStep(val number: Int, val name: String, val status: String, val conclusion: String?)
data class WorkflowJob(val repo: RepoRef, val runId: Long, val id: Long, val name: String, val status: String, val conclusion: String?,
                       val steps: List<WorkflowStep>, val stepsTruncated: Boolean) {
    val failedSteps: List<WorkflowStep> get() = steps.filter { it.conclusion in setOf("failure", "timed_out", "action_required", "startup_failure") }
    override fun toString() = "WorkflowJob(id=$id,status=$status,conclusion=$conclusion,steps=${steps.size})"
}
data class WorkflowJobPage(val repo: RepoRef, val runId: Long, val page: Int, val totalCount: Long, val jobs: List<WorkflowJob>, val hasMore: Boolean)
data class WorkflowJobLog(val repo: RepoRef, val runId: Long, val jobId: Long, val text: String, val truncated: Boolean) {
    override fun toString() = "WorkflowJobLog(jobId=$jobId,text=[redacted],truncated=$truncated)"
}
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
fun interface GitHubTransport {
    fun execute(request: GitHubRequest): GitHubResponse
    fun download(request: GitHubRequest, output: OutputStream) {
        val response = execute(request)
        require(response.status in 200..299 && response.body.size <= request.maxResponseBytes) { "Download failed" }
        output.write(response.body)
    }
}

/** HTTPS-only transport. Redirects are deliberately disabled; artifact redirects are validated by client first. */
class UrlConnectionTransport : GitHubTransport {
    override fun download(request: GitHubRequest, output: OutputStream) {
        val url = URL(request.url)
        require(url.protocol == "https" && url.userInfo == null && url.port in setOf(-1,443) && request.headers.isEmpty() && request.method == "GET") { "Unsafe artifact request" }
        val c = (url.openConnection() as HttpURLConnection).apply { instanceFollowRedirects = false; connectTimeout = request.connectTimeoutMs; readTimeout = request.readTimeoutMs }
        try {
            require(c.responseCode in 200..299) { "Artifact download failed" }
            c.inputStream.use { stream ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = stream.read(buffer); if (n < 0) break
                    total += n
                    require(total <= request.maxResponseBytes) { "Artifact exceeds limit" }
                    output.write(buffer,0,n)
                }
            }
        } finally { c.disconnect() }
    }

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


data class GitHubIssueSummary(val number: Long, val title: String, val state: String, val url: String?)
data class GitHubPullRequestSummary(val number: Long, val title: String, val state: String, val merged: Boolean, val headBranch: String, val baseBranch: String)
data class GitHubChangedFile(val path: String, val status: String)
data class GitHubBranchComparison(val status: String, val aheadBy: Long, val behindBy: Long, val files: List<GitHubChangedFile>, val truncated: Boolean)
