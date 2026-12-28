package io.localcodex.agent.github

import java.time.Instant
import java.nio.file.Files
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class DurableBuildDispatcherTest {
    private val now=Instant.parse("2026-12-28T12:00:00Z")
    private val repo=RepoRef("owner","repo")
    private val sha="a".repeat(40)
    private val yaml="run-name: \${{ inputs.codex_request_id }}\non:\n  workflow_dispatch:\n    inputs:\n      codex_request_id:\n        type: string\n        required: true\njobs:\n  test:\n    runs-on: ubuntu-latest"
    private fun response(status:Int,body:String="")=GitHubResponse(status,emptyMap(),body.toByteArray())
    private inner class Transport(val status:Int=204,val changed:Boolean=false,val noProfile:Boolean=false,val timeout:Boolean=false):GitHubTransport {
        var posts=0;var reads=0;var requestBody="";var displayTitle:String?=null
        override fun execute(r:GitHubRequest):GitHubResponse {
            if(r.method=="POST"){posts++;requestBody=r.body!!.decodeToString();if(timeout)throw java.io.IOException("timeout");return response(status)}
            reads++
            return when {
                r.url.endsWith("/repos/owner/repo")->response(200,"""{"default_branch":"main"}""")
                r.url.contains("/git/ref/heads/")->response(200,"""{"ref":"refs/heads/dev","object":{"type":"commit","sha":"${if(changed && reads>4)"b".repeat(40) else sha}"}}""")
                r.url.contains("/contents/")->response(200,"""{"type":"file","encoding":"base64","path":".github/workflows/build.yml","content":"${Base64.getEncoder().encodeToString((if(noProfile)"on: push" else yaml).toByteArray())}"}""")
                r.url.contains("/runs?")->response(200,if(displayTitle==null)"""{"total_count":0,"workflow_runs":[]}""" else """{"total_count":1,"workflow_runs":[{"id":42,"run_attempt":1,"head_sha":"$sha","head_branch":"dev","event":"workflow_dispatch","path":".github/workflows/build.yml","status":"completed","conclusion":"success","created_at":"2026-12-28T12:00:01Z","updated_at":"2026-12-28T12:00:02Z","display_title":"$displayTitle","head_repository":{"full_name":"owner/repo"},"repository":{"full_name":"owner/repo"}}]}""")
                else->error("unexpected")
            }
        }
    }
    private fun exercise(t:Transport,block:(DurableBuildDispatcher,BuildCoordinator)->Unit){
        val dir=Files.createTempDirectory("durable").toFile()
        try{
            val store=FileBuildCoordinatorStore(dir.resolve("intent.bin"))
            val c=BuildCoordinator(store){now}
            val d=DurableBuildDispatcher(c,GitHubClient(GitHubTokenProvider{"ghp_abcdefghijklmnopqrstuvwxyz123456"},t)){now}
            block(d,c)
        }finally{dir.deleteRecursively()}
    }
    @Test fun exactProfile(){assertTrue(DurableWorkflowProfile.supports(yaml));assertFalse(DurableWorkflowProfile.supports(yaml+"\non: push"));assertFalse(DurableWorkflowProfile.supports(yaml.replace("required: true","required: false")));assertFalse(DurableWorkflowProfile.supports(yaml.replace("run-name:","name:")))}
    @Test fun accepted204AndNonceMismatch(){
        val t=Transport()
        exercise(t){d,_->
            val p=d.prepare(repo,"build.yml","dev")
            assertEquals(0,t.posts)
            assertEquals(DispatchOutcome.ACCEPTED,d.submit(p).post)
            assertEquals(1,t.posts)
            assertTrue(t.requestBody.contains(p.taskId.toString()))
            t.displayTitle="12345678-1234-1234-1234-123456789abc"
            assertEquals(BuildIntentState.AWAITING_RUN,d.reconcile(p.taskId).state)
            t.displayTitle=p.taskId.toString()
            assertEquals(BuildIntentState.SUCCEEDED,d.reconcile(p.taskId).state)
            assertThrows(IllegalStateException::class.java){d.submit(p)}
            assertEquals(1,t.posts)
        }
    }
    @Test fun timeoutNeverReposts(){
        val t=Transport(timeout=true)
        exercise(t){d,_->
            val p=d.prepare(repo,"build.yml","dev")
            assertEquals(DispatchOutcome.UNCERTAIN,d.submit(p).post)
            assertThrows(IllegalStateException::class.java){d.submit(p)}
            t.displayTitle=p.taskId.toString()
            assertEquals(BuildIntentState.SUCCEEDED,d.reconcile(p.taskId).state)
            assertEquals(1,t.posts)
        }
    }
    @Test fun branchChangedOrUnsupportedNeverPosts(){
        val changed=Transport(changed=true)
        exercise(changed){d,_->assertEquals(DispatchOutcome.REJECTED,d.submit(d.prepare(repo,"build.yml","dev")).post);assertEquals(0,changed.posts)}
        val unsupported=Transport(noProfile=true)
        exercise(unsupported){d,_->assertThrows(IllegalArgumentException::class.java){d.prepare(repo,"build.yml","dev")};assertEquals(0,unsupported.posts)}
    }
}
