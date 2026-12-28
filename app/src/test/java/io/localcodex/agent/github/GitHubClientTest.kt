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
        val t = FakeTransport(response(204))
        val repo = RepoRef("owner", "repo")
        val action = ApprovedMutation.DispatchWorkflow(repo, "build.yml", "main", emptyMap())
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t, GitHubApprovalGate { it == action })
        client.dispatchWorkflow(repo, "build.yml", "main")
        assertEquals("POST", t.requests.single().method)
        assertTrue(t.requests.single().url.endsWith("/actions/workflows/build.yml/dispatches"))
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
        val t = FakeTransport(response(204))
        val inputs = mutableMapOf("mode" to "approved")
        val client = GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, t, GitHubApprovalGate { action ->
            assertEquals(mapOf("mode" to "approved"), (action as ApprovedMutation.DispatchWorkflow).inputs)
            inputs["mode"] = "denied"
            true
        })
        client.dispatchWorkflow(RepoRef("owner", "repo"), "build.yml", "main", inputs)
        val sent = t.requests.single()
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
}
