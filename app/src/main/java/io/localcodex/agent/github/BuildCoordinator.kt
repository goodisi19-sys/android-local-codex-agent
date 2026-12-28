package io.localcodex.agent.github

import java.time.Instant
import java.util.UUID
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

enum class BuildIntentState { PREPARED, AWAITING_RUN, RUNNING, SUCCEEDED, FAILED, AMBIGUOUS, UNKNOWN, ABANDONED }
enum class DispatchOutcome { NOT_CLAIMED, CLAIMED, ACCEPTED, REJECTED, UNCERTAIN }
data class BoundBuildRun(val id:Long,val attempt:Long){init{require(id in 1..9007199254740991L && attempt in 1..1_000_000L)}}
data class BuildIntent(val taskId:UUID,val scope:BuildRunScope,val createdAt:Instant,val expiresAt:Instant,
                       val state:BuildIntentState,val post:DispatchOutcome=DispatchOutcome.NOT_CLAIMED,val bound:BoundBuildRun?=null) {
    init {validateBuildIntent(this)}
}
internal fun validateBuildIntent(i:BuildIntent){
    val s=i.scope
    require(s.repo.owner.matches(Regex("[A-Za-z0-9][A-Za-z0-9-]{0,38}")) && s.repo.name.matches(Regex("[A-Za-z0-9_.-]{1,100}")) && s.repo.name !in setOf(".",".."))
    require(s.branch.length in 1..255 && s.branch.matches(Regex("[A-Za-z0-9_./-]+")) && s.branch.split('/').none{it.isBlank()||it in setOf(".","..")} && !s.branch.contains("..") && s.branch.lowercase() !in setOf("main","master","head"))
    require(s.headSha.matches(Regex("[0-9a-f]{40}")) && s.workflow.matches(Regex("\\.github/workflows/[A-Za-z0-9][A-Za-z0-9._-]{0,127}\\.ya?ml")))
    require(s.event in setOf("push","workflow_dispatch") && s.priorRunIds.size<=1024 && s.priorRunIds.all{it in 1..9007199254740991L})
    require(s.correlationId == null || s.event == "workflow_dispatch" && s.correlationId == i.taskId.toString())
    require(!s.notBefore.isAfter(i.createdAt) && i.expiresAt.isAfter(i.createdAt) && !i.expiresAt.isAfter(i.createdAt.plusSeconds(86400)))
    require(i.bound?.id !in s.priorRunIds)
    if(s.event=="push") require(i.post==DispatchOutcome.NOT_CLAIMED && i.state!=BuildIntentState.PREPARED)
    if(i.state==BuildIntentState.PREPARED)require(s.event=="workflow_dispatch" && i.post==DispatchOutcome.NOT_CLAIMED && i.bound==null)
    if(i.state==BuildIntentState.AWAITING_RUN)require(i.bound==null)
    if(i.state in setOf(BuildIntentState.RUNNING,BuildIntentState.SUCCEEDED))require(i.bound!=null)
    if(i.state==BuildIntentState.FAILED)require(i.bound!=null || i.post==DispatchOutcome.REJECTED)
    if(s.event=="workflow_dispatch" && (i.bound!=null || i.state==BuildIntentState.AWAITING_RUN)) require(i.post!=DispatchOutcome.NOT_CLAIMED)
    if(i.state==BuildIntentState.ABANDONED)require(s.event=="push" || i.post==DispatchOutcome.NOT_CLAIMED) // never erase a possibly submitted dispatch
}
interface BuildCoordinatorStore {
    fun load():BuildIntent?
    fun compareAndSet(expected:BuildIntent?,replacement:BuildIntent):Boolean
}
/** One-use in-memory capability; only issued after durable claim. Not exposed to model. */
class BuildDispatchPermit internal constructor(val taskId:UUID,private val frozen:BuildRunScope){
    private val used=AtomicBoolean(false)
    internal fun takeScope():BuildRunScope {check(used.compareAndSet(false,true)){"Permit already consumed"};return frozen}
}

/** Pure host coordinator. No network operations, polling loop, or automatic POST. */
class BuildCoordinator(private val store:BuildCoordinatorStore,private val now:()->Instant=Instant::now) {
    private var preparedLocally:UUID?=null
    @Synchronized fun current():BuildIntent?=store.load()
    @Synchronized fun beginPush(scope:BuildRunScope,expiresAt:Instant):BuildIntent {
        require(scope.event=="push")
        val created=begin(scope,expiresAt,BuildIntentState.AWAITING_RUN)
        preparedLocally=null
        return created
    }
    @Synchronized fun prepareDispatch(scope:BuildRunScope,expiresAt:Instant,taskId:UUID=UUID.randomUUID()):BuildIntent {
        require(scope.event=="workflow_dispatch")
        val created=begin(scope,expiresAt,BuildIntentState.PREPARED,taskId)
        preparedLocally=created.taskId
        return created
    }
    private fun begin(scope:BuildRunScope,expires:Instant,state:BuildIntentState,taskId:UUID=UUID.randomUUID()):BuildIntent {
        var previous=store.load()
        if(previous!=null && previous.scope.event=="workflow_dispatch" && previous.post==DispatchOutcome.NOT_CLAIMED && previous.state in setOf(BuildIntentState.PREPARED,BuildIntentState.UNKNOWN) && (preparedLocally!=previous.taskId || !now().isBefore(previous.expiresAt))) { previous=update(previous,previous.copy(state=BuildIntentState.ABANDONED)); preparedLocally=null }
        check(previous==null || previous.state in setOf(BuildIntentState.SUCCEEDED,BuildIntentState.FAILED,BuildIntentState.ABANDONED)){"Unresolved intent; reconcile first"}
        val frozen=scope.copy(priorRunIds=Collections.unmodifiableSet(LinkedHashSet(scope.priorRunIds)))
        val next=BuildIntent(taskId,frozen,now(),expires,state)
        check(store.compareAndSet(previous,next)){"Build intent changed"}
        return next
    }
    @Synchronized fun claimDispatch(id:UUID,approvedScope:BuildRunScope):BuildDispatchPermit {
        val old=requireCurrent(id)
        check(old.scope.event=="workflow_dispatch" && old.scope==approvedScope && old.state==BuildIntentState.PREPARED && old.post==DispatchOutcome.NOT_CLAIMED && preparedLocally==id){"Fresh exact approval is required"}
        preparedLocally=null
        if(!now().isBefore(old.expiresAt)){update(old,old.copy(state=BuildIntentState.UNKNOWN));error("Intent expired")}
        val next=update(old,old.copy(state=BuildIntentState.AWAITING_RUN,post=DispatchOutcome.CLAIMED))
        return BuildDispatchPermit(id,next.scope)
    }
    @Synchronized fun cancelPreparedDispatch(id:UUID):BuildIntent {
        val old=requireCurrent(id)
        check(old.scope.event=="workflow_dispatch" && old.post==DispatchOutcome.NOT_CLAIMED && old.state==BuildIntentState.PREPARED)
        preparedLocally=null
        return update(old,old.copy(state=BuildIntentState.ABANDONED))
    }
    @Synchronized fun recordPost(id:UUID,outcome:DispatchOutcome):BuildIntent {
        require(outcome in setOf(DispatchOutcome.ACCEPTED,DispatchOutcome.REJECTED,DispatchOutcome.UNCERTAIN))
        val old=requireCurrent(id)
        check(old.scope.event=="workflow_dispatch" && old.post==DispatchOutcome.CLAIMED && old.state==BuildIntentState.AWAITING_RUN){"No claimed POST"}
        return update(old,old.copy(post=outcome,state=when(outcome){
            DispatchOutcome.ACCEPTED->BuildIntentState.AWAITING_RUN
            DispatchOutcome.REJECTED->BuildIntentState.FAILED
            else->BuildIntentState.UNKNOWN
        }))
    }
    @Synchronized fun abandonPush(id:UUID):BuildIntent {
        val old=requireCurrent(id)
        require(old.scope.event=="push")
        return update(old,old.copy(state=BuildIntentState.ABANDONED))
    }
    @Synchronized fun reconcile(id:UUID,listing:ExactWorkflowRunListing):BuildIntent {
        val old=requireCurrent(id)
        if(old.state in setOf(BuildIntentState.ABANDONED,BuildIntentState.AMBIGUOUS) || old.post==DispatchOutcome.REJECTED)return old
        if(old.scope.event=="workflow_dispatch" && old.post==DispatchOutcome.NOT_CLAIMED){
            if(!now().isBefore(old.expiresAt)){preparedLocally=null;return update(old,old.copy(state=BuildIntentState.UNKNOWN))}
            return old
        }
        // Exclude newly-created runs outside the observation window from unbound discovery.
        val eligible=if(old.bound==null) ExactWorkflowRunListing(listing.runs.filter{r->runCatching{!Instant.parse(r.createdAt).isAfter(old.expiresAt)}.getOrDefault(false)},listing.truncated) else listing
        if(old.bound!=null && eligible.runs.any{it.id==old.bound.id && it.attempt!=old.bound.attempt})
            return update(old,old.copy(state=BuildIntentState.AMBIGUOUS))
        return when(val c=ExactBuildCorrelator.select(old.scope,eligible)){
            is BuildCorrelation.Ambiguous -> update(old,old.copy(state=BuildIntentState.AMBIGUOUS))
            is BuildCorrelation.Awaiting -> if(old.state in setOf(BuildIntentState.SUCCEEDED,BuildIntentState.FAILED)) old
                else if(c.truncated || old.bound!=null || !now().isBefore(old.expiresAt))update(old,old.copy(state=BuildIntentState.UNKNOWN))else old
            is BuildCorrelation.Queued -> bind(old,c.run,BuildIntentState.RUNNING)
            is BuildCorrelation.Waiting -> bind(old,c.run,BuildIntentState.RUNNING)
            is BuildCorrelation.InProgress -> bind(old,c.run,BuildIntentState.RUNNING)
            is BuildCorrelation.Succeeded -> bind(old,c.run,BuildIntentState.SUCCEEDED)
            is BuildCorrelation.Failed -> bind(old,c.run,BuildIntentState.FAILED)
            is BuildCorrelation.UnknownOrIncomplete -> bind(old,c.run,BuildIntentState.UNKNOWN)
        }
    }
    private fun bind(old:BuildIntent,run:ExactWorkflowRun,state:BuildIntentState):BuildIntent {
        val bound=BoundBuildRun(run.id,run.attempt)
        if(old.bound!=null && old.bound!=bound || old.state in setOf(BuildIntentState.SUCCEEDED,BuildIntentState.FAILED) && old.state!=state)
            return update(old,old.copy(state=BuildIntentState.AMBIGUOUS))
        return update(old,old.copy(state=state,bound=bound))
    }
    private fun requireCurrent(id:UUID):BuildIntent=checkNotNull(store.load()).also{check(it.taskId==id){"Stale build task"}}
    private fun update(old:BuildIntent,next:BuildIntent):BuildIntent {
        if(old!=next)check(store.compareAndSet(old,next)){"Build intent changed"}
        return next
    }
}
