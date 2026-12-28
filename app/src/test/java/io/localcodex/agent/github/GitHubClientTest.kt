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
        val transport = FakeTransport(response(200, "{\"object\":{\"sha\":\"abc\"}}"), response(201, "{}"))
        val repo = RepoRef("owner", "repo")
        val denied = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, transport)
        try { denied.createBranch(repo, "feature/x", "main"); fail("approval required") } catch (_: IllegalArgumentException) {}
        assertTrue(transport.requests.isEmpty())
        val approvedAction = ApprovedMutation.CreateBranch(repo, "feature/x", "main")
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, transport, GitHubApprovalGate { it == approvedAction })
        client.createBranch(repo, "feature/x", "main")
        assertEquals(2, transport.requests.size)
        assertEquals("POST", transport.requests[1].method)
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
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), response(204))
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
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"), response(204))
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
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"),
            response(200, "{\"type\":\"file\",\"encoding\":\"base64\",\"path\":\"test.txt\",\"sha\":\"$hash\",\"content\":\"b2xk\"}"),
            response(200, "{\"default_branch\":\"main\"}"), response(200, "{\"commit\":{\"sha\":\"new-sha\"}}"))
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t)
        val prep = client.prepareCommit(RepoRef("owner","repo"), "dev", "test.txt", "new", "Update")
        assertEquals("old", prep.oldContent)
        assertEquals(hash, prep.baseSha)
        assertEquals("new-sha", client.executeApproved(prep.token).commitSha)
        assertEquals("PUT", t.requests.last().method)
        val body = t.requests.last().body!!.toString(Charsets.UTF_8)
        assertTrue(body.contains(hash)); assertTrue(body.contains("dev"))
        try { client.executeApproved(prep.token); fail("Reused approval") } catch (_: IllegalStateException) {}
        assertEquals(4, t.requests.size)
    }

    @Test fun commitConflictNeverRetriesOrChangesBranch() {
        val hash = "a".repeat(40)
        val t = FakeTransport(response(200, "{\"default_branch\":\"main\"}"),
            response(200, "{\"type\":\"file\",\"encoding\":\"base64\",\"path\":\"test.txt\",\"sha\":\"$hash\",\"content\":\"b2xk\"}"),
            response(200, "{\"default_branch\":\"main\"}"), response(409))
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
            response(200, "{\"object\":{\"sha\":\"$head\"}}"),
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
}
