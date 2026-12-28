package io.localcodex.agent.github
import java.time.Instant
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
class BuildCoordinatorTest {
    private val now=Instant.parse("2026-12-28T12:00:00Z")
    private val repo=RepoRef("owner","repo")
    private val workflow=".github/workflows/android.yml"
    private val nonce=java.util.UUID.fromString("12345678-1234-1234-1234-123456789abc")
    private val sha="a".repeat(40)
    private fun scope(event:String="workflow_dispatch",prior:Set<Long> =emptySet())=BuildRunScope(repo,"dev/build",sha,workflow,event,now,prior,if(event=="workflow_dispatch")nonce.toString() else null)
    private fun run(event:String="workflow_dispatch",id:Long=42,attempt:Long=1,status:String="in_progress",conclusion:String?=null,commit:String=sha)=ExactWorkflowRun(repo,id,attempt,"dev/build",commit,workflow,event,status,conclusion,now.plusSeconds(1).toString(),now.plusSeconds(1).toString(),"owner/repo",if(event=="workflow_dispatch")nonce.toString() else null)
    private fun listing(vararg runs:ExactWorkflowRun)=ExactWorkflowRunListing(runs.toList(),false)
    private class Mem:BuildCoordinatorStore{
        var item:BuildIntent?=null
        override fun load()=item
        override fun compareAndSet(expected:BuildIntent?,replacement:BuildIntent):Boolean {if(expected!=item)return false;item=replacement;return true}
    }
    @Test fun durableClaimAndSingleUsePermit(){
        val store=Mem();val c=BuildCoordinator(store){now}
        val s=scope();val p=c.prepareDispatch(s,now.plusSeconds(60),nonce)
        assertThrows(IllegalStateException::class.java){c.claimDispatch(p.taskId,s.copy(headSha="b".repeat(40)))}
        val permit=c.claimDispatch(p.taskId,s)
        assertEquals(DispatchOutcome.CLAIMED,store.load()!!.post)
        assertEquals(s,permit.takeScope())
        assertThrows(IllegalStateException::class.java){permit.takeScope()}
        assertThrows(IllegalStateException::class.java){c.claimDispatch(p.taskId,s)}
    }
    @Test fun preparedBeforeRestartCannotPost(){
        val store=Mem();val p=BuildCoordinator(store){now}.prepareDispatch(scope(),now.plusSeconds(60),nonce)
        val r=BuildCoordinator(store){now}
        assertThrows(IllegalStateException::class.java){r.claimDispatch(p.taskId,p.scope)}
        assertEquals(BuildIntentState.PREPARED,r.reconcile(p.taskId,listing(run())).state)
    }
    @Test fun uncertainPostReconcilesWithoutRetry(){
        val store=Mem();val c=BuildCoordinator(store){now};val p=c.prepareDispatch(scope(),now.plusSeconds(60),nonce)
        c.claimDispatch(p.taskId,p.scope)
        assertEquals(BuildIntentState.UNKNOWN,c.recordPost(p.taskId,DispatchOutcome.UNCERTAIN).state)
        val r=BuildCoordinator(store){now}
        assertThrows(IllegalStateException::class.java){r.claimDispatch(p.taskId,p.scope)}
        assertEquals(BuildIntentState.RUNNING,r.reconcile(p.taskId,listing(run())).state)
        assertEquals(BuildIntentState.SUCCEEDED,r.reconcile(p.taskId,listing(run(status="completed",conclusion="success"))).state)
    }
    @Test fun pushObservationCannotDispatchAndAbandonIsExplicit(){
        val c=BuildCoordinator(Mem()){now}
        val s=scope("push");val p=c.beginPush(s,now.plusSeconds(60))
        assertThrows(IllegalStateException::class.java){c.claimDispatch(p.taskId,s)}
        assertEquals(BuildIntentState.AWAITING_RUN,c.reconcile(p.taskId,listing(run(commit="b".repeat(40)))).state)
        assertEquals(BuildIntentState.RUNNING,c.reconcile(p.taskId,listing(run(event="push"))).state)
        assertEquals(BuildIntentState.ABANDONED,c.abandonPush(p.taskId).state)
        val p2=c.beginPush(s,now.plusSeconds(60));assertNotEquals(p.taskId,p2.taskId)
        assertThrows(IllegalStateException::class.java){c.reconcile(p.taskId,listing(run(event="push")))}
    }
    @Test fun duplicateAndAttemptChangeFailClosed(){
        val c=BuildCoordinator(Mem()){now};val p=c.beginPush(scope("push"),now.plusSeconds(60))
        c.reconcile(p.taskId,listing(run(event="push")))
        assertEquals(BuildIntentState.AMBIGUOUS,c.reconcile(p.taskId,listing(run(event="push",attempt=2,status="completed",conclusion="success"))).state)
        assertEquals(BuildIntentState.AMBIGUOUS,c.reconcile(p.taskId,listing(run(event="push"))).state)
        val other=BuildCoordinator(Mem()){now};val q=other.beginPush(scope("push"),now.plusSeconds(60))
        assertEquals(BuildIntentState.AMBIGUOUS,other.reconcile(q.taskId,listing(run(event="push"),run(event="push",id=43))).state)
    }
    @Test fun expiryDoesNotPermitNewDispatch(){
        var clock=now;val c=BuildCoordinator(Mem()){clock};val p=c.prepareDispatch(scope(),now.plusSeconds(1),nonce)
        clock=now.plusSeconds(2)
        assertThrows(IllegalStateException::class.java){c.claimDispatch(p.taskId,p.scope)}
        assertEquals(BuildIntentState.UNKNOWN,c.current()!!.state)
        assertEquals(BuildIntentState.PREPARED,c.prepareDispatch(scope(),clock.plusSeconds(100),nonce).state)
    }
    @Test fun fileRoundTripAndCorruptionFailClosed(){
        val dir=Files.createTempDirectory("build-task").toFile()
        try{
            val target=dir.resolve("intent.bin")
            val c=BuildCoordinator(FileBuildCoordinatorStore(target)){now}
            val p=c.prepareDispatch(scope(prior=setOf(8)),now.plusSeconds(60),nonce)
            c.claimDispatch(p.taskId,p.scope)
            val r=BuildCoordinator(FileBuildCoordinatorStore(target)){now}
            assertEquals(DispatchOutcome.CLAIMED,r.current()!!.post)
            assertThrows(IllegalStateException::class.java){r.claimDispatch(p.taskId,p.scope)}
            assertEquals(BuildIntentState.RUNNING,r.reconcile(p.taskId,listing(run())).state)
            target.writeBytes(byteArrayOf(1,2,3))
            assertThrows(BuildStateQuarantinedException::class.java){r.current()}
            assertThrows(BuildStateQuarantinedException::class.java){r.prepareDispatch(scope(),now.plusSeconds(60),nonce)}
        }finally{dir.deleteRecursively()}
    }
}
