package io.localcodex.agent.github

import io.localcodex.agent.core.SecretRedactor
import org.junit.Assert.*
import org.junit.Test

class GitHubTokenFormatTest {
    private val synthetic="ghs_"+"7".repeat(4)+"_"+"a".repeat(35)+"."+"b".repeat(400)+"."+"c-D_".repeat(35)
    @Test fun opaqueStatelessTokenAcceptedBeyondLegacyCap() {
        assertTrue(synthetic.length>512)
        assertTrue(GitHubTokenFormat.isTransportSafe(synthetic))
        assertTrue(GitHubTokenFormat.isTransportSafe("ghs_"+"a".repeat(36)))
        assertTrue(GitHubTokenFormat.isTransportSafe("ghp_"+"b".repeat(36)))
    }
    @Test fun whitespaceControlsAndNonGithubDottedTokenRejectedBeforeTransport() {
        val invalid=listOf(" "+synthetic,synthetic+" ",synthetic+"\r\nX-Test: bad",
            synthetic+"\n",synthetic+"\t",synthetic+"\u0000",synthetic+"é",
            synthetic+"+".repeat(2),"ghp_"+"z".repeat(30)+".bad","ghs_"+"x".repeat(4096))
        for (value in invalid) {
            assertFalse(GitHubTokenFormat.isTransportSafe(value))
            var calls=0
            val transport=object:GitHubTransport{
                override fun execute(request:GitHubRequest):GitHubResponse {calls++;error("must not reach")}
            }
            val client=GitHubClient(GitHubTokenProvider{value},transport)
            assertThrows(IllegalArgumentException::class.java){client.branchHeadSha(RepoRef("owner","repo"),"dev")}
            assertEquals(0,calls)
        }
    }
    @Test fun syntheticTokenPassedUnchangedInAuthorizationOnly() {
        var calls=0
        val transport=object:GitHubTransport{
            override fun execute(request:GitHubRequest):GitHubResponse{
                calls++
                assertTrue(request.headers["Authorization"]=="Bearer $synthetic")
                assertFalse(request.url.contains(synthetic))
                assertNull(request.body)
                return GitHubResponse(200,emptyMap(),"""{"ref":"refs/heads/dev","object":{"type":"commit","sha":"${"a".repeat(40)}"}}""".toByteArray())
            }
        }
        assertEquals("a".repeat(40),GitHubClient(GitHubTokenProvider{synthetic},transport).branchHeadSha(RepoRef("owner","repo"),"dev").sha)
        assertEquals(1,calls)
    }
    @Test fun redactorMasksEntireOpaqueTokenNotOnlyFirstSegment() {
        assertEquals("prefix [REDACTED_TOKEN] suffix",SecretRedactor.redact("prefix $synthetic suffix"))
        assertEquals("Bearer [REDACTED]",SecretRedactor.redact("Bearer $synthetic"))
        assertFalse(SecretRedactor.redact("Authorization: Bearer $synthetic").contains("c-D_"))
        assertEquals("([REDACTED_TOKEN])",SecretRedactor.redact("($synthetic)"))
    }
}
