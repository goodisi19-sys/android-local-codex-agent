package io.localcodex.agent.github

import org.junit.Assert.*
import org.junit.Test

class GitHubScopedToolsTest {
    private val head = "a".repeat(40)
    private val tree = "b".repeat(40)
    private val blob = "c".repeat(40)
    private class Fake(vararg val responses: String) : GitHubTransport {
        val requests = mutableListOf<GitHubRequest>()
        override fun execute(request: GitHubRequest): GitHubResponse {
            requests += request
            return GitHubResponse(200, emptyMap(), responses[requests.size - 1].toByteArray())
        }
    }
    private fun tool(fake: Fake) = GitHubScopedTools(GitHubClient(GitHubTokenProvider { "ghp_abcdefghijklmnopqrstuvwxyz123456" }, fake), RepoRef("owner", "repo"), "dev")
    @Test fun traversalAndSensitivePathsRejectedBeforeNetwork() {
        val fake = Fake()
        val adapter = tool(fake)
        for (path in listOf("../x", "x/../y", "x/./y", "x\\y", "/x", ".env.local", "src/id_rsa", "secret.pem")) {
            try { adapter.read(path); fail("Invalid path accepted") } catch (_: IllegalArgumentException) {}
        }
        try { adapter.prepareCommit(".github/workflows/build.yml", "x", "msg"); fail("Hidden mutation accepted") } catch (_: IllegalArgumentException) {}
        assertTrue(fake.requests.isEmpty())
    }

    @Test fun readUsesFixedScopeAndPinnedSnapshotAndMasksToken() {
        val token = "ghp_abcdefghijklmnopqrstuvwxyz123456"
        val data = "val token = \"$token\""
        val bytes = data.toByteArray()
        val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
        val fake = Fake(
            """{"ref":"refs/heads/dev","object":{"type":"commit","sha":"$head"}}""",
            """{"tree":{"sha":"$tree"}}""",
            """{"truncated":false,"tree":[{"type":"blob","mode":"100644","path":"src.kt","sha":"$blob","size":${bytes.size}}]}""",
            """{"type":"file","encoding":"base64","path":"src.kt","sha":"$blob","content":"$encoded"}"""
        )
        val result = tool(fake).read("src.kt")
        assertFalse(result.contains(token))
        assertTrue(result.contains("REDACTED"))
        assertTrue(fake.requests.all { it.url.startsWith("https://api.github.com/repos/owner/repo/") })
        assertTrue(fake.requests.first().url.endsWith("/git/ref/heads/dev"))
        assertTrue(fake.requests.last().url.endsWith("/contents/src.kt?ref=$head"))
    }

    @Test fun statusUsesExactDevBranchAndOwnRepositoryOnly() {
        val fake = Fake(
            """{"workflow_runs":[
                {"id":99,"name":"Other branch","head_branch":"main","head_repository":{"full_name":"owner/repo"},"status":"completed","conclusion":"success"},
                {"id":98,"name":"Fork","head_branch":"dev","head_repository":{"full_name":"other/repo"},"status":"completed","conclusion":"success"},
                {"id":42,"name":"Build","head_branch":"dev","head_repository":{"full_name":"owner/repo"},"status":"completed","conclusion":"failure"}
            ]}""",
            """{"total_count":1,"jobs":[{"id":7,"run_id":42,"name":"Android","status":"completed","conclusion":"failure","steps":[{"number":2,"name":"Compile","status":"completed","conclusion":"failure"}]}]}"""
        )
        val result = tool(fake).status()
        assertTrue(result.contains("Compile"))
        assertTrue(result.contains("failure"))
        assertEquals(2,fake.requests.size)
        assertTrue(fake.requests[0].url.endsWith("/actions/runs?branch=dev&per_page=10&page=1"))
        assertTrue(fake.requests[1].url.contains("/actions/runs/42/jobs"))
        assertTrue(fake.requests.none { it.url.contains("/logs") || it.url.contains("/99/") || it.url.contains("/98/") })
    }

    @Test fun statusDoesNotFetchJobsForWrongBranchAndCapsUtf8() {
        val wrong = Fake("""{"workflow_runs":[{"id":99,"name":"Other branch","head_branch":"main","head_repository":{"full_name":"owner/repo"},"status":"completed","conclusion":"failure"}]}""")
        assertTrue(tool(wrong).status().contains("No recent"))
        assertEquals(1,wrong.requests.size)
        val label = "Проверка".repeat(22)
        val jobs = (1..10).joinToString(",") { n ->
            """{"id":$n,"run_id":42,"name":"$label","status":"completed","conclusion":"failure","steps":[{"number":2,"name":"ghp_abcdefghijklmnopqrstuvwxyz123456","status":"completed","conclusion":"failure"}]}"""
        }
        val bounded = Fake(
            """{"workflow_runs":[{"id":42,"name":"Build","head_branch":"dev","head_repository":{"full_name":"owner/repo"},"status":"completed","conclusion":"failure"}]}""",
            """{"total_count":10,"jobs":[$jobs]}"""
        )
        val result = tool(bounded).status()
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 600)
        assertFalse(result.contains("ghp_"))
        assertTrue(result.endsWith("[Limited]"))
    }
    @Test fun modelReadRejectsDisguisedPrivateKey() {
        val bytes="-----BEGIN PRIVATE KEY-----\nSENSITIVE_PAYLOAD\n-----END PRIVATE KEY-----".toByteArray()
        val encoded=java.util.Base64.getEncoder().encodeToString(bytes)
        val fake=Fake(
            """{"ref":"refs/heads/dev","object":{"type":"commit","sha":"$head"}}""",
            """{"tree":{"sha":"$tree"}}""",
            """{"truncated":false,"tree":[{"type":"blob","mode":"100644","path":"notes.txt","sha":"$blob","size":${bytes.size}}]}""",
            """{"type":"file","encoding":"base64","path":"notes.txt","sha":"$blob","content":"$encoded"}"""
        )
        assertThrows(IllegalArgumentException::class.java){tool(fake).read("notes.txt")}
    }
}
