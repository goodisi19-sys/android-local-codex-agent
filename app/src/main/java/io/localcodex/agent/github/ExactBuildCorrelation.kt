package io.localcodex.agent.github

import java.time.Instant

/** A branch SHA is a point-in-time identity, not a mutable branch name. */
data class BranchHeadSha(val repo: RepoRef, val branch: String, val sha: String)

/** Frozen identity of the build whose result may be correlated. */
data class BuildRunScope(
    val repo: RepoRef,
    val branch: String,
    val headSha: String,
    val workflow: String,
    val event: String,
    val notBefore: Instant,
    val priorRunIds: Set<Long> = emptySet(),
    val correlationId: String? = null,
)

/** Only metadata needed for exact correlation; no workflow logs or user content are carried. */
data class ExactWorkflowRun(
    val repo: RepoRef,
    val id: Long,
    val attempt: Long,
    val branch: String,
    val headSha: String,
    val workflowPath: String,
    val event: String,
    val status: String,
    val conclusion: String?,
    val createdAt: String,
    val updatedAt: String,
    val headRepository: String,
    val displayTitle: String? = null,
)

data class ExactWorkflowRunListing(val runs: List<ExactWorkflowRun>, val truncated: Boolean)

sealed interface BuildCorrelation {
    data class Queued(val run: ExactWorkflowRun) : BuildCorrelation
    data class Waiting(val run: ExactWorkflowRun) : BuildCorrelation
    data class InProgress(val run: ExactWorkflowRun) : BuildCorrelation
    data class Succeeded(val run: ExactWorkflowRun) : BuildCorrelation
    data class Failed(val run: ExactWorkflowRun) : BuildCorrelation
    data class UnknownOrIncomplete(val run: ExactWorkflowRun) : BuildCorrelation
    data class Awaiting(val truncated: Boolean) : BuildCorrelation
    /** Multiple distinct exact candidates, or duplicate representations: never guess. */
    data class Ambiguous(val runIds: List<Long>) : BuildCorrelation
}

/**
 * Pure selector. It intentionally does not choose a run when the API returns duplicates or more
 * than one exact run. A prior run id is excluded even when its branch/SHA are otherwise identical.
 */
object ExactBuildCorrelator {
    fun select(scope: BuildRunScope, listing: ExactWorkflowRunListing): BuildCorrelation {
        val exact = listing.runs.filter { run ->
            run.repo == scope.repo && run.headRepository.equals(scope.repo.fullName(), ignoreCase = true) &&
                run.branch == scope.branch && run.headSha == scope.headSha &&
                run.workflowPath in setOf(scope.workflow, "${scope.workflow}@refs/heads/${scope.branch}", "${scope.workflow}@${scope.branch}") &&
                run.event == scope.event &&
                (scope.event != "workflow_dispatch" || scope.correlationId != null && run.displayTitle == scope.correlationId) &&
                run.createdAt.let { runCatching { !Instant.parse(it).isBefore(scope.notBefore) }.getOrDefault(false) } &&
                run.id > 0 && run.attempt > 0 && run.id !in scope.priorRunIds
        }
        if (exact.isEmpty()) return BuildCorrelation.Awaiting(listing.truncated)
        // Even repeated copies of one ID or a truncated search are ambiguous: unseen runs may match.
        if (exact.size != 1 || listing.truncated) return BuildCorrelation.Ambiguous(exact.map { it.id }.distinct().sorted())
        val run = exact.single()
        return when (run.status) {
            "queued" -> BuildCorrelation.Queued(run)
            "waiting", "pending", "requested" -> BuildCorrelation.Waiting(run)
            "in_progress" -> BuildCorrelation.InProgress(run)
            "completed" -> when (run.conclusion) {
                "success" -> BuildCorrelation.Succeeded(run)
                "failure","cancelled","timed_out","action_required","startup_failure","stale","skipped","neutral" -> BuildCorrelation.Failed(run)
                else -> BuildCorrelation.UnknownOrIncomplete(run)
            }
            else -> BuildCorrelation.UnknownOrIncomplete(run)
        }
    }
}

internal fun RepoRef.fullName(): String = "$owner/$name"
