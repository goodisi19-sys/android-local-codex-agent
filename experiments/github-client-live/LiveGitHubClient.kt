package io.localcodex.agent.github

import io.localcodex.agent.core.Json
import io.localcodex.agent.core.JsonValue
import io.localcodex.agent.core.ScopedConfirmationGate
import io.localcodex.agent.core.asObject
import io.localcodex.agent.core.asString
import java.net.URI
import java.time.Instant
import java.util.Base64
import java.util.zip.ZipInputStream
import java.io.ByteArrayInputStream
import java.security.MessageDigest

/** Only CI fixtures; no model, user requests, PAT, logs or credentials persisted. */
object LiveGitHubClient {
    private val repo=RepoRef("goodisi19-sys","android-local-codex-agent")
    private const val apiScope="/repos/goodisi19-sys/android-local-codex-agent"
    private const val fixture="local-codex-live-fixture\n"
    private fun env(name:String)=checkNotNull(System.getenv(name))
    private fun sha(s:String)=s.also{require(it.matches(Regex("[0-9a-f]{40}")))}
    private var stage="startup"
    private var wirePhase="not-entered"
    private var wireKind="none"
    private var wireStatus:Int?=null
    private fun safeReason(t:Throwable):String {
        val message=t.message.orEmpty()
        val known=mapOf(
            "Invalid GitHub token" to "invalid-token-validation",
            "Wrong branch returned" to "wrong-branch",
            "Branch is not a commit" to "branch-not-commit",
            "Invalid GitHub branch SHA" to "invalid-branch-sha",
            "Invalid workflow run page" to "invalid-workflow-run-page",
            "Workflow run page exceeds requested bound" to "workflow-page-limit",
            "Invalid workflow run ID" to "invalid-workflow-run-id",
            "Invalid workflow run attempt" to "invalid-workflow-attempt",
            "Invalid tree response" to "invalid-tree-response",
            "Failed requirement." to "requirement-failed",
            "Check failed." to "check-failed"
        )
        known[message]?.let{return it}
        // Never echo raw strings, exception class names, URLs, response content or token properties.
        val code=Regex("^GitHub request failed \\(([1-5][0-9]{2})\\)$").matchEntire(message)?.groupValues?.get(1)
        if(code!=null)return "github-http-$code"
        return when(t){
            is javax.net.ssl.SSLException->"tls-error"
            is java.net.UnknownHostException->"dns-error"
            is java.net.SocketTimeoutException->"socket-timeout"
            is java.net.ConnectException->"connection-error"
            is java.net.URISyntaxException->"uri-error"
            is java.net.MalformedURLException->"url-error"
            is java.io.IOException->"io-error"
            is IllegalArgumentException->"illegal-argument"
            is IllegalStateException->"illegal-state"
            is NoSuchElementException->"missing-expected-element"
            else->"other"
        }
    }
    private fun wireEndpoint(url:URI):String=when{
        url.host!="api.github.com"->"artifact-download"
        url.path==apiScope->"repository"
        url.path.startsWith("$apiScope/git/ref/heads/")->"branch-ref"
        url.path.startsWith("$apiScope/git/commits/")->"commit-tree"
        url.path.startsWith("$apiScope/git/trees/")->"file-tree"
        url.path.startsWith("$apiScope/contents/")->"contents"
        url.path.endsWith("/runs")->"workflow-runs"
        url.path.endsWith("/jobs")->"workflow-jobs"
        url.path.contains("/artifacts")->"artifact-metadata"
        url.path== "$apiScope/git/refs"->"create-branch"
        url.path.startsWith("$apiScope/compare/")->"compare"
        else->"other-approved-endpoint"
    }
    private fun mark(label:String){stage=label;wirePhase="not-entered";wireKind="none";wireStatus=null}
    private fun pass(){println("PASS $stage")}
    private fun eqString(fields:Map<String,JsonValue>,key:String,value:String)=check(fields.getValue(key).asString()==value)
    private fun gitBlob(bytes:ByteArray):String{
        val digest=MessageDigest.getInstance("SHA-1")
        digest.update("blob ${bytes.size}\u0000".toByteArray())
        return digest.digest(bytes).joinToString(""){"%02x".format(it)}
    }
    /** Independent deny-by-default transport policy, checking each wire mutation's exact body. */
    private class SandboxTransport(private val token:String,private val branch:String,private val base:String,
        private val path:String,private val content:String,private val write:Boolean,
        private val real:GitHubTransport=UrlConnectionTransport()):GitHubTransport {
        var branchPosts=0; private set
        var filePuts=0; private set
        override fun execute(request:GitHubRequest):GitHubResponse{
            wirePhase="guard";wireKind="unparsed";wireStatus=null
            val url=URI(request.url)
            wireKind=wireEndpoint(url)
            require(url.scheme=="https" && url.rawUserInfo==null && url.port in setOf(-1,443) && url.rawFragment==null)
            require(!request.url.contains(token))
            if(url.host=="api.github.com"){
                require(url.path.startsWith("$apiScope/") || url.path==apiScope)
                require(request.headers["Authorization"]=="Bearer $token")
                when(request.method){
                    "GET"->require(request.body==null)
                    "POST"->{
                        require(write && branchPosts==0 && url.path=="$apiScope/git/refs" && url.rawQuery==null)
                        val fields=Json.parse(requireNotNull(request.body).decodeToString()).asObject()
                        require(fields.keys==setOf("ref","sha"))
                        eqString(fields,"ref","refs/heads/$branch");eqString(fields,"sha",base)
                        branchPosts++
                    }
                    "PUT"->{
                        require(write && branchPosts==1 && filePuts==0 && url.path=="$apiScope/contents/$path" && url.rawQuery==null)
                        val fields=Json.parse(requireNotNull(request.body).decodeToString()).asObject()
                        require(fields.keys==setOf("branch","message","content"))
                        eqString(fields,"branch",branch);eqString(fields,"message","CI isolated client fixture")
                        eqString(fields,"content",Base64.getEncoder().encodeToString(content.toByteArray()))
                        filePuts++
                    }
                    else->error("Forbidden mutation")
                }
            }else{
                require(!write && request.method=="GET" && request.headers.isEmpty() && request.body==null)
                val host=url.host.lowercase()
                require(host in setOf("github.com","objects.githubusercontent.com","release-assets.githubusercontent.com") || host.endsWith(".blob.core.windows.net"))
            }
            wirePhase="network"
            return real.execute(request).also { response ->
                wirePhase="response"
                wireStatus=response.status.takeIf{it in 100..599}
            }
        }
    }

    private fun guardSelfTest(){
        val token="fake-local-test-value-not-a-secret"
        val target="dev/ci-sandbox/1"
        val base="a".repeat(40)
        val path="experiments/ci-sandbox/live-1.txt"
        val content="known fixture"
        var calls=0
        val fake=object:GitHubTransport { override fun execute(request:GitHubRequest):GitHubResponse {calls++;return GitHubResponse(201,emptyMap(),byteArrayOf())} }
        fun request(method:String,path:String,body:JsonValue?=null)=GitHubRequest(method,"https://api.github.com$apiScope/$path",mapOf("Authorization" to "Bearer $token"),body?.let{Json.stringify(it).toByteArray()},1000,1000,4096)
        val guard=SandboxTransport(token,target,base,path,content,true,fake)
        fun denied(request:GitHubRequest){check(runCatching{guard.execute(request)}.isFailure)}
        denied(request("DELETE","git/refs/heads/main"))
        denied(request("PATCH","git/refs/heads/main",Json.obj("force" to JsonValue.Bool(true))))
        denied(request("POST","git/refs",Json.obj("ref" to Json.str("refs/heads/main"),"sha" to Json.str(base))))
        denied(request("POST","actions/workflows/android.yml/dispatches",Json.obj("ref" to Json.str(target))))
        check(calls==0)
        val create=request("POST","git/refs",Json.obj("ref" to Json.str("refs/heads/$target"),"sha" to Json.str(base)))
        val write=request("PUT","contents/$path",Json.obj("branch" to Json.str(target),"message" to Json.str("CI isolated client fixture"),"content" to Json.str(Base64.getEncoder().encodeToString(content.toByteArray()))))
        guard.execute(create);denied(create)
        guard.execute(write);denied(write)
        check(calls==2)
        val readOnly=SandboxTransport(token,target,base,path,content,false,fake)
        check(runCatching{readOnly.execute(create)}.isFailure && calls==2)
        println("PASS sandbox transport self-test (no network)")
    }

    @JvmStatic fun main(args:Array<String>){
        try {
            if(args.contentEquals(arrayOf("selftest"))){guardSelfTest();return}
            require(args.size==1 && args[0] in setOf("write","read"))
            val write=args[0]=="write"
            require(env("GITHUB_REPOSITORY")=="${repo.owner}/${repo.name}")
            require(env("GITHUB_EVENT_NAME")=="push")
            require(env("GITHUB_RUN_ATTEMPT")=="1")
            val source=env("GITHUB_REF_NAME").also{require(it.matches(Regex("dev/github-live-ci/[A-Za-z0-9._-]{1,80}")))}
            require(env("GITHUB_REF")=="refs/heads/$source")
            val runId=env("GITHUB_RUN_ID").also{require(it.matches(Regex("[1-9][0-9]{0,15}")))}
            val base=sha(env("GITHUB_SHA"))
            val branch="dev/ci-sandbox/$runId"
            val path="experiments/ci-sandbox/live-$runId.txt"
            val content="Isolated Local Codex CI fixture for run $runId.\n"
            val token=env("LOCAL_CODEX_CI_TOKEN")
            GitHubTokenFormat.requireSafe(token)
            val transport=SandboxTransport(token,branch,base,path,content,write)
            val client=GitHubClient(GitHubTokenProvider{token},transport)
            if(write){
                mark("read main baseline ref")
                val mainBefore=client.branchHeadSha(repo,"main").sha
                pass()
                mark("read exact source branch ref")
                check(client.branchHeadSha(repo,source).sha==base)
                pass()
                mark("list exact source tree snapshot")
                val original=client.listFiles(repo,source,500)
                check(original.headSha==base && !original.truncated && original.files.none{it.path==path})
                pass()
                mark("prepare branch exact one-use approval")
                val preview=client.prepareBranch(repo,branch,source)
                check(preview.repo==repo && preview.branch==branch && preview.fromBranch==source && preview.baseSha==base)
                check(transport.branchPosts==0)
                val result=client.executeApproved(preview.token)
                check(result.operation=="branch" && result.commitSha==base)
                check(runCatching{client.executeApproved(preview.token)}.isFailure)
                check(transport.branchPosts==1 && client.branchHeadSha(repo,branch).sha==base)
                pass()
                mark("scoped preview rejection then exact approved commit")
                val scoped=GitHubScopedTools(client,repo,branch,source)
                val gate=ScopedConfirmationGate()
                val rejected=gate.request(scoped.prepareCommit(path,content,"CI isolated client fixture"),"Create $path\n$content")
                gate.revoke(rejected.token)
                check(runCatching{gate.confirm(rejected.token){false}}.isFailure && transport.filePuts==0)
                val approved=gate.request(scoped.prepareCommit(path,content,"CI isolated client fixture"),"Create $path\n$content")
                check(approved.summary.contains(branch) && approved.summary.contains(base) && approved.summary.contains(path) && approved.summary.contains(content))
                check(transport.filePuts==0)
                val receipt=gate.confirm(approved.token){false}
                check(runCatching{gate.confirm(approved.token){false}}.isFailure && transport.filePuts==1)
                val committed=sha(client.branchHeadSha(repo,branch).sha)
                check(committed!=base && receipt.contains(committed))
                pass()
                mark("actual list read blob and commit SHA")
                val listing=client.listFiles(repo,branch,500)
                check(listing.headSha==committed && !listing.truncated)
                val entry=listing.files.single{it.path==path}
                val file=client.file(repo,path,committed)
                check(file.path==path && file.sha==entry.sha && file.sha==gitBlob(content.toByteArray()) && file.bytes.decodeToString()==content)
                check(scoped.list().contains(path) && scoped.read(path)==content)
                pass()
                mark("nonforce one-commit comparison and main unchanged")
                val delta=client.compareBranches(repo,source,branch)
                check(delta.status=="ahead" && delta.aheadBy==1L && delta.behindBy==0L && !delta.truncated)
                check(delta.files==listOf(GitHubChangedFile(path,"added")))
                check(scoped.changes().contains(path))
                check(client.branchHeadSha(repo,source).sha==base && client.branchHeadSha(repo,"main").sha==mainBefore)
                pass()
            }else{
                mark("read-only exact workflow run listing")
                val scope=BuildRunScope(repo,source,base,".github/workflows/github-client-live.yml","push",Instant.EPOCH)
                // No guess at success: current run is still in progress.
                val listing=client.exactWorkflowRuns(scope)
                check(!listing.truncated)
                val run=listing.runs.single{it.id==runId.toLong()}
                check(run.attempt==1L && run.headSha==base && run.branch==source)
                pass()
                mark("read-only exact run jobs")
                val jobs=client.workflowJobs(repo,run.id)
                check(jobs.jobs.isNotEmpty())
                pass()
                mark("live scoped durable dispatch refuses non-opt-in workflow")
                val workflow="github-client-live.yml"
                val workflowFile=client.file(repo,".github/workflows/$workflow",base)
                check(!DurableWorkflowProfile.supports(workflowFile.bytes.decodeToString()))
                val tmp=java.nio.file.Files.createTempDirectory("live-readonly-intent").toFile()
                val coordinator=BuildCoordinator(FileBuildCoordinatorStore(tmp.resolve("intent.bin")))
                val dispatcher=DurableBuildDispatcher(coordinator,client)
                val tools=GitHubScopedTools(client,repo,source,selectedWorkflow=workflow,dispatcher=dispatcher)
                val refusal=runCatching{tools.prepareDispatch(workflow)}.exceptionOrNull()
                check(refusal is IllegalArgumentException && refusal.message=="Workflow does not opt in to exact correlation")
                check(coordinator.current()==null && transport.branchPosts==0 && transport.filePuts==0)
                pass()
                mark("actual read-only Actions artifact fixture")
                val artifact=client.artifacts(repo,run.id).single{it.name=="local-codex-live-fixture-$runId"}
                check(!artifact.expired)
                val zip=client.downloadRunArtifact(repo,run.id,artifact.id,1024*1024)
                ZipInputStream(ByteArrayInputStream(zip)).use { z->
                    val e=checkNotNull(z.nextEntry)
                    check(e.name=="fixture.txt" && !e.isDirectory)
                    val bytes=z.readNBytes(1024)
                    check(bytes.decodeToString()==fixture && z.nextEntry==null)
                }
                check(transport.branchPosts==0 && transport.filePuts==0)
                pass()
            }
            println("VERIFIED LIVE CLIENT ${if(write)"WRITE" else "READ"}")
        }catch(t:Throwable){
            // Only fixed stage/phase/endpoint labels, a whitelisted category and numeric HTTP status.
            System.err.println("FAILED safe stage: $stage; reason=${safeReason(t)}; wire-phase=$wirePhase; endpoint=$wireKind; http=${wireStatus ?: "none"}")
            kotlin.system.exitProcess(1)
        }
    }
}
