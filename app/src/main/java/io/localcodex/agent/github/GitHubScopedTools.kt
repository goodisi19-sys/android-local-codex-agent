package io.localcodex.agent.github

import io.localcodex.agent.core.ScopedAgentTools
import io.localcodex.agent.core.ScopedMutation
import io.localcodex.agent.core.SecretRedactor
import io.localcodex.agent.core.SafeTextPolicy

/**
 * Trusted host capability: one fixed repo and development branch, with no model-facing credential,
 * URL, branch, repo, or approval token parameter. Mutations freeze on the client and are executed
 * only when the core's independent confirmation gate calls the captured callback.
 */
class GitHubScopedTools(
    private val client: GitHubClient,
    private val repo: RepoRef,
    private val branch: String,
    private val baseBranch: String? = null,
    private val selectedWorkflow:String? = null,
    private val dispatcher: DurableBuildDispatcher? = null,
) : ScopedAgentTools {
    init { require(branch.isNotBlank() && branch.lowercase() !in setOf("main","master")) }

    override fun list(): String {
        val listing = client.listFiles(repo, branch, 500)
        val rows = listing.files.joinToString("\n") { "${it.path} (${it.sizeBytes} B)" }
        return SecretRedactor.redact(rows).take(7600) +
            if (listing.truncated || rows.length > 7600) "\n[Listing limited; more files may exist]" else ""
    }

    /** Bounded metadata only, fixed repository and development branch; no log content/URL. */
    override fun status(): String {
        val run = client.latestBranchRun(repo, branch) ?: return "No recent workflow run for selected branch."
        val jobs = client.workflowJobs(repo, run.id, page = 1, perPage = 20)
        val lines = mutableListOf("Run: ${run.name} | ${run.status}/${run.conclusion ?: "pending"}")
        val prioritized = jobs.jobs.sortedBy { if (it.failedSteps.isNotEmpty() || it.conclusion == "failure") 0 else 1 }
        for (job in prioritized) {
            val detail = "${job.name}: ${job.status}/${job.conclusion ?: "pending"}"
            lines += detail
            job.failedSteps.take(3).forEach { lines += "Failed step ${it.number}: ${it.name} (${it.conclusion})" }
            if (job.stepsTruncated || job.failedSteps.size > 3) lines += "[More steps omitted]"
        }
        if (jobs.hasMore) lines += "[More jobs omitted]"
        return boundedStatus(SecretRedactor.redact(lines.joinToString("\n")))
    }

    private fun boundedStatus(text: String): String {
        val budget = 600
        if (text.toByteArray(Charsets.UTF_8).size <= budget) return text
        val suffix = "\n[Limited]"
        val limit = budget - suffix.toByteArray(Charsets.UTF_8).size
        val result = StringBuilder()
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val count = Character.charCount(text.codePointAt(i))
            val part = text.substring(i, i + count)
            val size = part.toByteArray(Charsets.UTF_8).size
            if (bytes + size > limit) break
            result.append(part); bytes += size; i += count
        }
        return result.toString() + suffix
    }

    override fun issues(): String {
        val rows=client.issues(repo, page=1, perPage=10)
        return boundedStatus("Issues (first page, up to 10):\n" + rows.joinToString("\n") { "#${it.number} [${it.state}] ${it.title}" })
    }
    override fun pullRequests(): String {
        val rows=client.pullRequests(repo, page=1, perPage=10)
        return boundedStatus("Pull requests (first page, up to 10):\n" + rows.joinToString("\n") { "#${it.number} [${if(it.merged) "merged" else it.state}] ${it.title}" })
    }
    override fun changes(): String {
        val base=baseBranch ?: return "Branch comparison unavailable: base not selected."
        if(base==branch) return "Branch comparison unavailable: select separate branches."
        val result=client.compareBranches(repo,base,branch,limit=30)
        val rows=result.files.joinToString("\n") { "${it.status}: ${it.path}" }
        return boundedStatus("Selected branch vs selected base: ${result.status}; ahead ${result.aheadBy}, behind ${result.behindBy}\n"+
            rows + if(result.truncated) "\n[Some files omitted]" else "")
    }
    /** Exact push-run for a user-selected workflow and current development HEAD; no dispatch. */
    override fun buildStatus():String {
        val workflow=selectedWorkflow?.trim()?.takeIf{it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.ya?ml"))}
            ?: return "Select a workflow file (such as android.yml) first."
        val durable=dispatcher
        val tracked=durable?.current()
        if(durable!=null && tracked!=null && tracked.scope.event=="workflow_dispatch" &&
            tracked.scope.repo==repo && tracked.scope.branch==branch && tracked.scope.workflow==".github/workflows/$workflow") {
            val result=durable.reconcile(tracked.taskId)
            val current=client.branchHeadSha(repo,branch)
            return boundedStatus("Confirmed dispatch observation: $workflow\nSHA: ${result.scope.headSha}\nState: ${result.state}" +
                (result.bound?.let{"\nRun #${it.id}, attempt ${it.attempt}"} ?: "") +
                (if(current.sha!=result.scope.headSha) "\nBranch has moved; result is for earlier SHA." else "") +
                "\nObservation only; never retry uncertain dispatch.")
        }
        val head=client.branchHeadSha(repo,branch)
        val scope=BuildRunScope(repo,branch,head.sha,".github/workflows/$workflow","push",java.time.Instant.EPOCH)
        val result=ExactBuildCorrelator.select(scope,client.exactWorkflowRuns(scope))
        val label=when(result){
            is BuildCorrelation.Queued -> "Run #${result.run.id}, attempt ${result.run.attempt}: queued"
            is BuildCorrelation.Waiting -> "Run #${result.run.id}, attempt ${result.run.attempt}: waiting"
            is BuildCorrelation.InProgress -> "Run #${result.run.id}, attempt ${result.run.attempt}: in progress"
            is BuildCorrelation.Succeeded -> "Run #${result.run.id}, attempt ${result.run.attempt}: completed successfully"
            is BuildCorrelation.Failed -> "Run #${result.run.id}, attempt ${result.run.attempt}: completed without success"
            is BuildCorrelation.UnknownOrIncomplete -> "Run #${result.run.id}, attempt ${result.run.attempt}: unknown or incomplete"
            is BuildCorrelation.Awaiting -> if(result.truncated) "Search incomplete, no confirmed matching run." else "No matching push run yet."
            is BuildCorrelation.Ambiguous -> "Multiple or incomplete run matches; do not assume a result."
        }
        // The branch may have moved during polling. Report which SHA was checked regardless.
        val current=client.branchHeadSha(repo,branch)
        return boundedStatus("Selected workflow: $workflow\nChecked SHA: ${head.sha}\n$label"+
            if(current.sha!=head.sha) "\nBranch has moved; result is for earlier SHA." else "")
    }
    override fun read(path: String): String {
        checkPath(path, mutation = false)
        val listing = client.listFiles(repo, branch, 500)
        val entry = listing.files.firstOrNull { it.path == path } ?: error("File is outside bounded regular-file listing")
        require(entry.sizeBytes in 0..65536) { "File too large for model read" }
        val file = client.file(repo, path, listing.headSha)
        require(file.path == path && file.sha == entry.sha && file.bytes.size.toLong() == entry.sizeBytes) { "File changed from listed snapshot" }
        val safe = SafeTextPolicy.fromBytes(file.bytes)
        return safe.take(7800) + if (safe.length > 7800) "\n[File read truncated]" else ""
    }

    override fun prepareCommit(path: String, content: String, message: String): ScopedMutation {
        checkPath(path, mutation = true)
        require(content.length <= 8000 && message.length in 1..160 && reviewable(content) && reviewable(message))
        require(SecretRedactor.redact(content) == content && SecretRedactor.redact(message) == message)
        val listing = client.listFiles(repo, branch, 500)
        val entry = listing.files.firstOrNull { it.path == path }
        val preview = client.prepareCommit(repo, branch, path, content, message)
        try {
            // Refuse ambiguous existing non-regular file or absent entry in a truncated listing.
            require(preview.branchHeadSha == listing.headSha && (if (entry != null) preview.baseSha == entry.sha else preview.baseSha == null && !listing.truncated)) { "File not a reviewed regular entry or branch changed" }
            val old = preview.oldContent
            require(old == null || reviewable(old) && SecretRedactor.redact(old) == old) { "Existing content is not safe to review" }
            // Core already shows complete new text and commit message. This supplies exact target and old contents.
            val text = "Репозиторий: ${repo.owner}/${repo.name}\nВетка: $branch\nSHA ветки: ${preview.branchHeadSha}\nПуть: $path\nSHA файла: ${preview.baseSha ?: "новый файл"}\nДо изменения:\n${old ?: "[не существует]"}"
            require(text.length <= 8000 && SecretRedactor.redact(text) == text)
            return ScopedMutation(text, commit = { cancelled -> execute(preview, cancelled) }, revoke = { client.rejectPreview(preview.token) })
        } catch (e: Exception) {
            client.rejectPreview(preview.token); throw e
        }
    }

    override fun prepareDispatch(workflow: String): ScopedMutation {
        require(workflow.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,119}")) && (workflow.endsWith(".yml") || workflow.endsWith(".yaml")))
        val durable=dispatcher
        if(durable!=null) {
            require(workflow==selectedWorkflow?.trim()){"Workflow must match the user-selected workflow"}
            val intent=durable.prepare(repo,workflow,branch)
            try {
                val text="Репозиторий: ${repo.owner}/${repo.name}\nВетка: $branch\nSHA: ${intent.scope.headSha}\nWorkflow: $workflow\nИдентификатор запуска: ${intent.taskId}\nЗапуск требует точного результата по SHA; повтор неизвестного запроса запрещён."
                require(SecretRedactor.redact(text)==text)
                return ScopedMutation(text,commit={ cancelled ->
                    val result=durable.submit(intent,cancelled)
                    check(result.post==DispatchOutcome.ACCEPTED){"Dispatch status uncertain or rejected; reconcile without repeating"}
                    "GitHub API принял запрос запуска $workflow для SHA ${intent.scope.headSha}. Результат сборки ещё не подтверждён; проверяйте repo.build_status."
                },revoke={runCatching{durable.cancel(intent)}})
            } catch(e:Exception) {
                runCatching{durable.cancel(intent)};throw e
            }
        }
        val preview = client.prepareDispatch(repo, workflow, branch)
        val text = "Репозиторий: ${repo.owner}/${repo.name}\nВетка: $branch\nSHA: ${preview.baseSha}\nWorkflow: $workflow\nВходные параметры: отсутствуют"
        return ScopedMutation(text, commit = { cancelled -> execute(preview, cancelled) }, revoke = { client.rejectPreview(preview.token) })
    }

    private fun execute(preview: GitHubMutationPreview, cancelled: () -> Boolean): String {
        if (cancelled()) {
            client.rejectPreview(preview.token)
            error("Operation cancelled")
        }
        val result = client.executeApproved(preview.token, cancelled)
        val target=when(preview){
            is GitHubMutationPreview.Branch -> "ветка ${preview.branch}"
            is GitHubMutationPreview.Commit -> "ветка ${preview.branch}, файл ${preview.path}"
            is GitHubMutationPreview.Dispatch -> "ветка ${preview.branch}, workflow ${preview.workflow}"
        }
        return "GitHub API подтвердил ${result.operation}: ${repo.owner}/${repo.name}, $target" + (result.commitSha?.let { ", SHA: $it" } ?: "")
    }

    private fun checkPath(path: String, mutation: Boolean) {
        require(path.length in 1..512 && reviewable(path) && path.none { it.isISOControl() || it == '\\' || it == ':' })
        require(path.split('/').none { it.isBlank() || it == "." || it == ".." })
        require(isModelReadablePath(path) && SecretRedactor.redact(path) == path) { "Sensitive path forbidden" }
        if (mutation) require(path.split('/').none { it.startsWith(".") }) { "Hidden paths cannot be edited" }
    }
    private fun reviewable(text: String): Boolean = text.all { c ->
        (c.code >= 32 || c == '\n' || c == '\r' || c == '\t') &&
            c.code !in 0x7f..0x9f && c.code !in 0x202a..0x202e && c.code !in 0x2066..0x2069
    }
}
