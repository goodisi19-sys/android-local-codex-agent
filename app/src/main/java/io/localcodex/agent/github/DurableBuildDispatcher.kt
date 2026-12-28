package io.localcodex.agent.github

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/** Explicit opt-in; all top-level structure is canonical, and unsupported or ambiguous YAML is denied.
 * Jobs remain arbitrary indented YAML; they cannot supply or override top-level keys.
 */
object DurableWorkflowProfile {
    private val header=listOf(
        "run-name: \${{ inputs.codex_request_id }}",
        "on:",
        "  workflow_dispatch:",
        "    inputs:",
        "      codex_request_id:",
        "        type: string",
        "        required: true",
        "jobs:"
    )
    fun supports(text:String):Boolean {
        if(text.length>65536 || text.any{(it.isISOControl() && it!='\n')||it=='\u2028'||it=='\u2029'||it=='\uFEFF'})return false
        val lines=text.split('\n').filter{it.isNotBlank()}
        val start=if(lines.firstOrNull()?.matches(Regex("name: [A-Za-z0-9 _.-]{1,80}"))==true)1 else 0
        if(lines.drop(start).take(header.size)!=header)return false
        val jobs=lines.drop(start+header.size)
        return jobs.isNotEmpty() && jobs.all{it.startsWith("  ") && it.trimStart().isNotBlank()}
    }
}

/** UI-owned flow: prepare read-only; show returned exact scope; submit only after user approved
 * taskId and scope. No generic/manual dispatch or model capability takes this path. */
class DurableBuildDispatcher(private val coordinator:BuildCoordinator,private val client:GitHubClient,
                             private val now:()->Instant=Instant::now) {
    fun prepare(repo:RepoRef,workflow:String,branch:String):BuildIntent {
        val inspected=client.inspectCorrelatedDispatch(repo,workflow,branch)
        val id=UUID.randomUUID()
        val time=now()
        val frozen=inspected.copy(correlationId=id.toString(),notBefore=time.truncatedTo(ChronoUnit.SECONDS))
        return coordinator.prepareDispatch(frozen,time.plusSeconds(120),id)
    }
    fun submit(approved:BuildIntent,cancelled:()->Boolean={false}):BuildIntent {
        require(approved.scope.correlationId==approved.taskId.toString())
        check(!cancelled())
        val permit=coordinator.claimDispatch(approved.taskId,approved.scope)
        val outcome=client.postClaimedDispatch(permit,cancelled)
        return coordinator.recordPost(approved.taskId,outcome)
    }
    fun cancel(approved:BuildIntent):BuildIntent=coordinator.cancelPreparedDispatch(approved.taskId)
    fun current():BuildIntent?=coordinator.current()
    fun reconcile(taskId:UUID):BuildIntent {
        val intent=checkNotNull(coordinator.current())
        check(intent.taskId==taskId && intent.scope.event=="workflow_dispatch")
        return coordinator.reconcile(taskId,client.exactWorkflowRuns(intent.scope))
    }
}
