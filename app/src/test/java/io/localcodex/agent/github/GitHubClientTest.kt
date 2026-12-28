package io.localcodex.agent.github

import org.junit.Assert.*
import org.junit.Test
import java.nio.charset.StandardCharsets

class GitHubClientTest {
    private class FakeTransport(vararg responses: GitHubResponse) : GitHubTransport {
        val requests = mutableListOf<GitHubRequest>()
        private val queue = ArrayDeque(responses.toList())
        override fun execute(request: GitHubRequest): GitHubResponse {
            requests += request
            return queue.removeFirst()
        }
    }
    private fun response(status: Int, body: String = "", headers: Map<String, List<String>> = emptyMap()) = GitHubResponse(status, headers, body.toByteArray(StandardCharsets.UTF_8))

    private fun branchResponse(branch: String = "dev", sha: String = "b".repeat(40)) = response(200, """{"ref":"refs/heads/$branch","object":{"type":"commit","sha":"$sha"}}""")

    @Test fun readApisAreFixedOriginAndSendBearer() {
        val transport = FakeTransport(
            response(200, "{\"login\":\"hudson\",\"id\":42}"),
            response(200, "[{\"owner\":{\"login\":\"goodisi19-sys\"},\"name\":\"app\",\"full_name\":\"goodisi19-sys/app\",\"default_branch\":\"main\",\"private\":true}]")
        )
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, transport)
        assertEquals("hudson", client.identity().login)
        assertEquals("goodisi19-sys", client.repositories().single().owner)
        assertTrue(transport.requests.all { it.url.startsWith("https://api.github.com/") })
        assertTrue(transport.requests.all { it.headers["Authorization"]!!.startsWith("Bearer ") })
    }

    @Test fun exactApprovalNeededForBranchCreation() {
        val transport = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse("main"), response(201, "{}"))
        val repo = RepoRef("owner", "repo")
        val denied = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, transport)
        try { denied.createBranch(repo, "feature/x", "main"); fail("approval required") } catch (_: IllegalArgumentException) {}
        assertTrue(transport.requests.isEmpty())
        val approvedAction = ApprovedMutation.CreateBranch(repo, "feature/x", "main")
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, transport, GitHubApprovalGate { it == approvedAction })
        client.createBranch(repo, "feature/x", "main")
        assertEquals(3, transport.requests.size)
        assertEquals("POST", transport.requests[2].method)
    }

    @Test fun artifactRedirectDoesNotLeakAuthorizationAndRejectsBadHost() {
        val transport = FakeTransport(response(302, headers = mapOf("Location" to listOf("https://evil.example/file.zip"))))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, transport)
        try { client.downloadArtifact(RepoRef("owner", "repo"), 7); fail("untrusted host") } catch (_: IllegalArgumentException) {}
        assertEquals(1, transport.requests.size)
        assertTrue(transport.requests.single().headers.containsKey("Authorization"))
    }

    @Test fun artifactAllowlistedRedirectUsesNoBearer() {
        val transport = FakeTransport(
            response(302, headers = mapOf("Location" to listOf("https://objects.githubusercontent.com/artifact.zip?sig=ok"))),
            response(200, "zipbytes")
        )
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, transport)
        assertArrayEquals("zipbytes".toByteArray(), client.downloadArtifact(RepoRef("owner", "repo"), 8))
        assertFalse(transport.requests[1].headers.containsKey("Authorization"))
    }

    @Test fun workflowDispatchRequiresExactApproval() {
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse(), response(204))
        val repo = RepoRef("owner", "repo")
        val action = ApprovedMutation.DispatchWorkflow(repo, "build.yml", "dev", emptyMap())
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t, GitHubApprovalGate { it == action })
        client.dispatchWorkflow(repo, "build.yml", "dev")
        assertEquals("POST", t.requests.last().method)
        assertTrue(t.requests.last().url.endsWith("/actions/workflows/build.yml/dispatches"))
    }

    @Test fun dotPathSegmentsCannotEscapeSelectedRepository() {
        val t = FakeTransport()
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t, GitHubApprovalGate { true })
        val repo = RepoRef("owner", "repo")
        val invalid = listOf<() -> Unit>(
            { client.file(RepoRef("owner", "."), "README.md") },
            { client.file(RepoRef("owner", ".."), "README.md") },
            { client.file(repo, "./README.md") },
            { client.file(repo, "foo/../README.md") },
            { client.dispatchWorkflow(repo, ".", "main") },
            { client.dispatchWorkflow(repo, "..", "main") }
        )
        invalid.forEach { action ->
            try { action(); fail("invalid path accepted") } catch (_: IllegalArgumentException) {}
        }
        assertTrue(t.requests.isEmpty())
    }

    @Test fun workflowDispatchUsesFrozenApprovedInputsAndJsonContentType() {
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse(), response(204))
        val inputs = mutableMapOf("mode" to "approved")
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t, GitHubApprovalGate { action ->
            assertEquals(mapOf("mode" to "approved"), (action as ApprovedMutation.DispatchWorkflow).inputs)
            inputs["mode"] = "denied"
            true
        })
        client.dispatchWorkflow(RepoRef("owner", "repo"), "build.yml", "dev", inputs)
        val sent = t.requests.last()
        assertTrue(sent.body!!.toString(Charsets.UTF_8).contains("approved"))
        assertFalse(sent.body!!.toString(Charsets.UTF_8).contains("denied"))
        assertEquals("application/json; charset=utf-8", sent.headers["Content-Type"])
    }

    @Test fun requestAndResponseToStringHideSensitiveDetails() {
        val request = GitHubRequest("GET", "https://example.com/?sig=private-url", mapOf("Authorization" to "Bearer private-pat"), "private-body".toByteArray(), 100, 100, 1024)
        val response = response(302, "private-response", mapOf("Location" to listOf("private-url")))
        assertFalse(request.toString().contains("private"))
        assertFalse(response.toString().contains("private"))
        val action = ApprovedMutation.DispatchWorkflow(RepoRef("owner", "repo"), "build.yml", "main", mapOf("value" to "private-input"))
        assertFalse(action.toString().contains("private-input"))
    }

    @Test fun commitPreviewBindsShaAndBranchAndConsumesOnlyOnce() {
        val hash = "a".repeat(40)
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse(),
            response(200, "{\"type\":\"file\",\"encoding\":\"base64\",\"path\":\"test.txt\",\"sha\":\"$hash\",\"content\":\"b2xk\"}"),
            response(200, "{\"default_branch\":\"main\"}"), branchResponse(), response(200, "{\"commit\":{\"sha\":\"new-sha\"}}"))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val prep = client.prepareCommit(RepoRef("owner","repo"), "dev", "test.txt", "new", "Update")
        assertEquals("old", prep.oldContent)
        assertEquals(hash, prep.baseSha)
        assertEquals("new-sha", client.executeApproved(prep.token).commitSha)
        assertEquals("PUT", t.requests.last().method)
        val body = t.requests.last().body!!.toString(Charsets.UTF_8)
        assertTrue(body.contains(hash)); assertTrue(body.contains("dev"))
        try { client.executeApproved(prep.token); fail("Reused approval") } catch (_: IllegalStateException) {}
        assertEquals(6, t.requests.size)
    }

    @Test fun commitConflictNeverRetriesOrChangesBranch() {
        val hash = "a".repeat(40)
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse(),
            response(200, "{\"type\":\"file\",\"encoding\":\"base64\",\"path\":\"test.txt\",\"sha\":\"$hash\",\"content\":\"b2xk\"}"),
            response(200, "{\"default_branch\":\"main\"}"), branchResponse(), response(409))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val prep = client.prepareCommit(RepoRef("owner","repo"), "dev", "test.txt", "new", "Update")
        try { client.executeApproved(prep.token); fail("Conflict accepted") } catch (_: IllegalStateException) {}
        try { client.executeApproved(prep.token); fail("Reused approval") } catch (_: IllegalStateException) {}
        assertEquals(1, t.requests.count { it.method == "PUT" })
    }

    @Test fun rejectsDefaultBranchAndArtifactFromOtherRun() {
        val t = FakeTransport(response(200, "{\"default_branch\":\"trunk\"}"),
            response(200, "{\"artifacts\": [{\"id\": 8, \"name\":\"build\", \"size_in_bytes\": 123, \"expired\":false}]}"))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val repo = RepoRef("owner","repo")
        try { client.prepareCommit(repo, "trunk", "test.txt", "new", "Update"); fail("Default accepted") } catch (_: IllegalArgumentException) {}
        try { client.downloadRunArtifact(repo, 42, 9); fail("Artifact accepted") } catch (_: IllegalArgumentException) {}
        assertTrue(t.requests.last().url.contains("/actions/runs/42/artifacts"))
        assertTrue(t.requests.none { it.url.endsWith("/zip") })
    }

    @Test fun listFilesIsBoundToBranchTreeAndExcludesUnsafePaths() {
        val head = "a".repeat(40)
        val tree = "b".repeat(40)
        val blob = "c".repeat(40)
        val t = FakeTransport(
            branchResponse("feature/x", head),
            response(200, "{\"tree\":{\"sha\":\"$tree\"}}"),
            response(200, """{"truncated":false,"tree":[
                {"type":"blob","mode":"100644","path":"src/main.kt","sha":"$blob","size":10},
                {"type":"blob","mode":"100644","path":"../escape","sha":"$blob","size":1},
                {"type":"blob","mode":"100644","path":".env","sha":"$blob","size":1},
                {"type":"blob","mode":"120000","path":"link","sha":"$blob","size":1},
                {"type":"blob","mode":"100644","path":"README.md","sha":"$blob","size":1}
            ]}"""))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val result = client.listFiles(RepoRef("owner", "repo"), "feature/x", 1)
        assertEquals(head, result.headSha)
        assertEquals(listOf("src/main.kt"), result.files.map { it.path })
        assertTrue(result.truncated)
        assertTrue(t.requests[0].url.endsWith("/git/ref/heads/feature%2Fx"))
        assertTrue(t.requests[1].url.endsWith("/git/commits/$head"))
        assertTrue(t.requests[2].url.endsWith("/git/trees/$tree?recursive=1"))
    }

    @Test fun rejectsAmbiguousBranchNamesAndUnsafePreviewBeforeNetwork() {
        val t = FakeTransport()
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val repo = RepoRef("owner", "repo")
        for (branch in listOf("refs/heads/main", "dev//x", "dev/.hidden", "dev/end.lock", "dev/.", "dev/..", "dev.", "@", "a".repeat(40))) {
            try { client.prepareCommit(repo,branch,"test.txt","new","Update"); fail("Bad branch accepted") } catch (_: IllegalArgumentException) {}
        }
        try { client.prepareCommit(repo,"dev","test.txt","token=ghp_abcdefghijklmnopqrstuvwxyz123456","Update"); fail("Secret accepted") } catch (_: IllegalArgumentException) {}
        try { client.prepareCommit(repo,"dev","test.txt","new\u202e","Update"); fail("Bidi control accepted") } catch (_: IllegalArgumentException) {}
        assertTrue(t.requests.isEmpty())
    }

    @Test fun movingBranchInvalidatesReviewedWrite() {
        val hash = "a".repeat(40)
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse(),
            response(200, """{"type":"file","encoding":"base64","path":"test.txt","sha":"$hash","content":"b2xk"}"""),
            response(200, "{\"default_branch\":\"main\"}"), branchResponse(sha = "c".repeat(40)))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val preview = client.prepareCommit(RepoRef("owner","repo"),"dev","test.txt","new","Update")
        assertEquals("b".repeat(40), preview.branchHeadSha)
        assertTrue(t.requests[2].url.endsWith("?ref=" + preview.branchHeadSha))
        try { client.executeApproved(preview.token); fail("Moved branch accepted") } catch (_: IllegalStateException) {}
        assertTrue(t.requests.none { it.method == "PUT" })
    }

    @Test fun wrongRefAndExistingSecretAreRejected() {
        val repo = RepoRef("owner","repo")
        val tokenProvider = GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }
        val mismatch = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse("other"))
        try { GitHubClient(tokenProvider,mismatch).prepareCommit(repo,"dev","test.txt","new","Update"); fail("Wrong ref returned") } catch (_: IllegalArgumentException) {}
        val encoded = java.util.Base64.getEncoder().encodeToString("ghp_abcdefghijklmnopqrstuvwxyz123456".toByteArray())
        val hash = "a".repeat(40)
        val secret = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), branchResponse(),
            response(200, """{"type":"file","encoding":"base64","path":"test.txt","sha":"$hash","content":"$encoded"}"""))
        try { GitHubClient(tokenProvider,secret).prepareCommit(repo,"dev","test.txt","new","Update"); fail("Existing secret accepted") } catch (_: IllegalArgumentException) {}
    }

    private fun jobJson(runId: Long = 42, jobId: Long = 7) = """{
        "total_count":1,"jobs":[{"id":$jobId,"run_id":$runId,"name":"Build",
        "status":"completed","conclusion":"failure","steps":[
        {"number":1,"name":"Checkout","status":"completed","conclusion":"success"},
        {"number":2,"name":"Build ghp_abcdefghijklmnopqrstuvwxyz123456","status":"completed","conclusion":"failure"}]}]}"""

    @Test fun workflowJobsReadSelectedRunAndExposeNamedFailedSteps() {
        val t = FakeTransport(response(200,jobJson()))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" },t)
        val result = client.workflowJobs(RepoRef("owner","repo"),42)
        assertEquals(1L,result.totalCount)
        val job = result.jobs.single()
        assertEquals("failure",job.conclusion)
        assertEquals(2,job.failedSteps.single().number)
        assertTrue(job.failedSteps.single().name.contains("REDACTED"))
        assertFalse(job.failedSteps.single().name.contains("ghp_"))
        assertFalse(result.hasMore)
        assertEquals("GET", t.requests.single().method)
        assertTrue(t.requests.single().url.contains("/repos/owner/repo/actions/runs/42/jobs?filter=latest"))
    }

    @Test fun workflowLogMustBelongToSelectedRun() {
        val t = FakeTransport(response(200,jobJson()))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" },t)
        try { client.jobLog(RepoRef("owner","repo"),42,99); fail("Other run job accepted") } catch (_: IllegalArgumentException) {}
        assertEquals(1,t.requests.size)
        val t2 = FakeTransport(response(200,jobJson(runId=44)))
        try { GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" },t2).workflowJobs(RepoRef("owner","repo"),42); fail("Mismatched run accepted") } catch (_: IllegalArgumentException) {}
    }

    @Test fun workflowLogRedactsAndNeverForwardsPatAcrossRedirect() {
        val t = FakeTransport(response(200,jobJson()),
            response(302,headers=mapOf("Location" to listOf("https://pipelines.actions.githubusercontent.com/log?id=private-signature"))),
            response(200,"log \u001b[31mghp_abcdefghijklmnopqrstuvwxyz123456\u001b[0m"))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" },t)
        val result = client.jobLog(RepoRef("owner","repo"),42,7)
        assertEquals("log [REDACTED_TOKEN]",result.text)
        assertFalse(result.toString().contains(result.text))
        assertEquals(3,t.requests.size)
        assertTrue(t.requests[1].url.endsWith("/actions/jobs/7/logs"))
        assertTrue(t.requests[1].headers.containsKey("Authorization"))
        assertTrue(t.requests[2].headers.isEmpty())
        assertEquals(256*1024,t.requests[2].maxResponseBytes)
    }

    @Test fun workflowLogRejectsUntrustedRedirectAndOversize() {
        val repo = RepoRef("owner","repo")
        val provider = GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }
        val bad = FakeTransport(response(200,jobJson()),response(302,headers=mapOf("Location" to listOf("https://evil.example/log"))))
        try { GitHubClient(provider,bad).jobLog(repo,42,7); fail("Untrusted redirect accepted") } catch (_: IllegalArgumentException) {}
        assertEquals(2,bad.requests.size)
        val large = FakeTransport(response(200,jobJson()),response(200,"x".repeat(256*1024+1)))
        try { GitHubClient(provider,large).jobLog(repo,42,7); fail("Oversize accepted") } catch (_: IllegalArgumentException) {}
    }

    @Test fun reviewMetadataIsScopedAndBodyFree() {
        val repo=RepoRef("owner","app")
        val t=FakeTransport(
            response(200, """[{"number":12,"title":"Fix api_key=secretvalue","state":"open","html_url":"https://github.com/owner/app/issues/12","body":"PRIVATE BODY"},{"pull_request":{},"number":13}]"""),
            response(200, """[{"number":13,"title":"Fix bug","state":"closed","html_url":"https://github.com/owner/app/pull/13","body":"PRIVATE BODY","merged_at":"2026-01-01","head":{"ref":"dev/test"},"base":{"ref":"main","repo":{"full_name":"owner/app"}}}]"""),
            branchResponse("main","a".repeat(40)),branchResponse("dev","b".repeat(40)),
            response(200, """{"status":"ahead","base_commit":{"sha":"${"a".repeat(40)}"},"ahead_by":1,"behind_by":0,"files":[{"filename":"README.md","status":"modified","patch":"PRIVATE BODY"},{"filename":".env","status":"added"}]}""")
        )
        val c=GitHubClient(GitHubTokenProvider{"ghp_abcdefghijklmnopqrstuvwxyz123456"},t)
        val issue=c.issues(repo).single()
        assertTrue(issue.title.contains("[REDACTED]"))
        assertFalse(issue.toString().contains("PRIVATE BODY"))
        val pr=c.pullRequests(repo).single()
        assertTrue(pr.merged); assertEquals("main",pr.baseBranch)
        val cmp=c.compareBranches(repo,"main","dev")
        assertEquals(listOf(GitHubChangedFile("README.md","modified")),cmp.files)
        assertTrue(cmp.truncated)
        assertTrue(t.requests.all{it.method=="GET" && it.url.startsWith("https://api.github.com/repos/owner/app/")})
        assertTrue(t.requests.last().url.endsWith("/compare/${"a".repeat(40)}...${"b".repeat(40)}"))
    }

    @Test fun reviewRejectsInvalidIdsAndCrossRepoMetadataBeforeExposure() {
        val repo=RepoRef("owner","app")
        val t=FakeTransport(
            response(200, """[{"number":1.5,"title":"bad","state":"open","html_url":"https://github.com/owner/app/issues/1"}]"""),
            response(200, """[{"number":1,"title":"bad","state":"open","html_url":"https://github.com/other/app/pull/1","head":{"ref":"dev"},"base":{"ref":"main","repo":{"full_name":"other/app"}}}]"""),
            branchResponse("main","a".repeat(40)),branchResponse("dev","b".repeat(40)),
            response(200, """{"status":"ahead","base_commit":{"sha":"${"a".repeat(40)}"},"ahead_by":1.2,"behind_by":0,"files":[]}""")
        )
        val c=GitHubClient(GitHubTokenProvider{"ghp_abcdefghijklmnopqrstuvwxyz123456"},t)
        assertTrue(runCatching{c.issues(repo,page=0)}.isFailure)
        assertTrue(runCatching{c.issues(repo)}.isFailure)
        assertTrue(runCatching{c.pullRequests(repo)}.isFailure)
        assertTrue(runCatching{c.compareBranches(repo,"main","dev")}.isFailure)
    }

    private fun exactRunJson(
        id: Long = 501, attempt: Long = 1, branch: String = "dev", sha: String = "b".repeat(40),
        path: String = ".github/workflows/android.yml@refs/heads/dev", event: String = "push",
        headRepo: String = "owner/app", status: String = "queued", conclusion: String? = null,
        created: String = "2026-12-28T10:00:00Z", updated: String = "2026-12-28T10:00:02Z",
    ) = """{"total_count":1,"workflow_runs":[{"id":$id,"run_attempt":$attempt,"head_branch":"$branch","head_sha":"$sha","path":"$path","event":"$event","head_repository":{"full_name":"$headRepo"},"repository":{"full_name":"owner/app"},"status":"$status","conclusion":${conclusion?.let { "\"$it\"" } ?: "null"},"created_at":"$created","updated_at":"$updated"}]}"""

    private fun exactScope(prior: Set<Long> = emptySet()) = BuildRunScope(
        RepoRef("owner", "app"), "dev", "b".repeat(40), ".github/workflows/android.yml", "push",
        java.time.Instant.parse("2026-12-28T09:59:59Z"), prior
    )

    @Test fun exactRunListingPinsBranchShaWorkflowAndEventInReadOnlyRequest() {
        val repo = RepoRef("owner", "app")
        val t = FakeTransport(branchResponse("dev", "b".repeat(40)), response(200, exactRunJson()))
        val c = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val head = c.branchHeadSha(repo, "dev")
        assertEquals("b".repeat(40), head.sha)
        val listing = c.exactWorkflowRuns(exactScope())
        assertFalse(listing.truncated)
        assertEquals(BuildCorrelation.Queued(listing.runs.single()), ExactBuildCorrelator.select(exactScope(), listing))
        val request = t.requests.last()
        assertEquals("GET", request.method)
        assertTrue(request.url.contains("/actions/workflows/android.yml/runs?"))
        assertTrue(request.url.contains("branch=dev"))
        assertTrue(request.url.contains("head_sha=${"b".repeat(40)}"))
        assertTrue(request.url.contains("event=push"))
        assertNull(request.body)
    }

    @Test fun exactCorrelatorRejectsStaleShaForkWrongWorkflowAndPriorRun() {
        val scope = exactScope(prior = setOf(501))
        for (row in listOf(
            exactRunJson(sha = "c".repeat(40)),
            exactRunJson(headRepo = "fork/app"),
            exactRunJson(path = ".github/workflows/other.yml@refs/heads/dev"),
            exactRunJson(event = "workflow_dispatch"),
        )) {
            val c = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, row)))
            assertTrue(ExactBuildCorrelator.select(scope, c.exactWorkflowRuns(scope)) is BuildCorrelation.Awaiting)
        }
        val prior = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, exactRunJson())))
        assertTrue(ExactBuildCorrelator.select(scope, prior.exactWorkflowRuns(scope)) is BuildCorrelation.Awaiting)
    }

    @Test fun exactCorrelatorRefusesDuplicatesAndDoesNotTreatUnknownOrIncompleteAsSuccess() {
        val scope = exactScope()
        val row = exactRunJson().substringAfter("\"workflow_runs\":[").substringBeforeLast("]}")
        val duplicatePage = """{"total_count":2,"workflow_runs":[$row,$row]}"""
        val duplicateClient = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, duplicatePage)))
        assertTrue(ExactBuildCorrelator.select(scope, duplicateClient.exactWorkflowRuns(scope)) is BuildCorrelation.Ambiguous)

        val unknownClient = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, exactRunJson(status = "mystery", conclusion = "success"))))
        assertTrue(ExactBuildCorrelator.select(scope, unknownClient.exactWorkflowRuns(scope)) is BuildCorrelation.UnknownOrIncomplete)
        val incompleteClient = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, exactRunJson(status = "completed"))))
        assertTrue(ExactBuildCorrelator.select(scope, incompleteClient.exactWorkflowRuns(scope)) is BuildCorrelation.UnknownOrIncomplete)
        val waitingClient = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, exactRunJson(status = "waiting"))))
        assertTrue(ExactBuildCorrelator.select(scope, waitingClient.exactWorkflowRuns(scope)) is BuildCorrelation.Waiting)
        val runningClient = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, exactRunJson(status = "in_progress"))))
        assertTrue(ExactBuildCorrelator.select(scope, runningClient.exactWorkflowRuns(scope)) is BuildCorrelation.InProgress)
        val completedClient = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, exactRunJson(status = "completed", conclusion = "success"))))
        assertTrue(ExactBuildCorrelator.select(scope, completedClient.exactWorkflowRuns(scope)) is BuildCorrelation.Succeeded)
    }

    @Test fun exactRunApiRejectsFractionalIdentityAndReportsBoundedListing() {
        val scope = exactScope()
        val fractional = exactRunJson().replace("\"id\":501", "\"id\":501.5")
        val bad = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(response(200, fractional)))
        assertTrue(runCatching { bad.exactWorkflowRuns(scope) }.isFailure)

        val runPage = exactRunJson().replace("\"total_count\":1", "\"total_count\":9")
        val bounded = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, FakeTransport(
            response(200, runPage), response(200, runPage)
        )).exactWorkflowRuns(scope, maxPages = 2, perPage = 1)
        assertTrue(bounded.truncated)
    }
    @Test fun exactRunAcceptsCanonicalBranchSuffixAndRejectsUnknownConclusion() {
        val scope=exactScope()
        val path=".github/workflows/android.yml@dev"
        val client=GitHubClient(GitHubTokenProvider{"ghp_abcdefghijklmnopqrstuvwxyz123456"},FakeTransport(
            response(200,exactRunJson(path=path,status="completed",conclusion="success")),
            response(200,exactRunJson(path=path,status="completed",conclusion="mystery"))
        ))
        assertTrue(ExactBuildCorrelator.select(scope,client.exactWorkflowRuns(scope)) is BuildCorrelation.Succeeded)
        assertTrue(ExactBuildCorrelator.select(scope,client.exactWorkflowRuns(scope)) is BuildCorrelation.UnknownOrIncomplete)
    }
}
