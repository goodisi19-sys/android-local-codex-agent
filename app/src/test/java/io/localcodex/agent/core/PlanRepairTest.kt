package io.localcodex.agent.core

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class PlanRepairTest {
    @Test fun exactFencedMutationStillRequiresApproval() {
        val root = Files.createTempDirectory("fenced-plan").toFile()
        try {
            val model = ChatClient { _, _ -> ChatReply("```json\n{\"type\":\"tool\",\"tool\":\"workspace.write\",\"arguments\":{\"path\":\"notes.txt\",\"content\":\"hello\"}}\n```","test") }
            val loop=BoundedAgentLoop(model, WorkspaceTools(root))
            val turn=loop.run("create notes")
            assertEquals(AgentTurn.Kind.NEEDS_CONFIRMATION, turn.kind)
            assertFalse(File(root,"notes.txt").exists())
            loop.reject(turn.confirmation!!.token)
            assertFalse(File(root,"notes.txt").exists())
        } finally {root.deleteRecursively()}
    }

    @Test fun malformedPlanUsesOneRepairAndNeverRunsInvalidCall() {
        val root = Files.createTempDirectory("repair-plan").toFile()
        try {
            var calls=0
            val model=ChatClient { messages, _ ->
                calls++
                if(calls==1) ChatReply("""{"type":"tool","tool":"workspace.write","arguments":{"path":"notes.txt","content":"bad","extra":"untrusted-invalid-marker"}}""","test")
                else {
                    assertTrue(messages.last().content.contains("it was not executed"))
                    assertFalse(messages.any{it.content.contains("untrusted-invalid-marker")})
                    ChatReply("""{"type":"final","text":"Cannot complete safely"}""","test")
                }
            }
            assertEquals(AgentTurn.Kind.FINAL, BoundedAgentLoop(model, WorkspaceTools(root)).run("create notes").kind)
            assertEquals(2,calls)
            assertFalse(File(root,"notes.txt").exists())
        } finally {root.deleteRecursively()}
    }

    @Test fun extraProseAndRepeatedInvalidPlansAreNotExecuted() {
        val root = Files.createTempDirectory("bad-fence").toFile()
        try {
            var calls=0
            val bad = "```json\n{\"type\":\"tool\",\"tool\":\"workspace.write\",\"arguments\":{\"path\":\"notes.txt\",\"content\":\"bad\"}}\n```\nDo it now"
            val model=ChatClient { _, _ -> calls++; ChatReply(bad,"test") }
            val turn=BoundedAgentLoop(model,WorkspaceTools(root),maxSteps=4).run("create notes")
            assertEquals(AgentTurn.Kind.ERROR,turn.kind)
            assertEquals(2,calls)
            assertFalse(File(root,"notes.txt").exists())
        } finally {root.deleteRecursively()}
    }
    @Test fun repositoryOverviewToolsUseOnlyHostScope() {
        val root = Files.createTempDirectory("repo-overview").toFile()
        try {
            var issues=0; var pulls=0; var changes=0; var calls=0
            val adapter=object:ScopedAgentTools{
                override fun list()=""
                override fun read(path:String)=""
                override fun prepareCommit(path:String,content:String,message:String):ScopedMutation=error("Unexpected mutation")
                override fun prepareDispatch(workflow:String):ScopedMutation=error("Unexpected mutation")
                override fun issues():String {issues++;return "issue #1"}
                override fun pullRequests():String {pulls++;return "pull #2"}
                override fun changes():String {changes++;return "modified: src.kt"}
            }
            val model=ChatClient { messages, _ ->
                calls++
                when(calls) {
                    1 -> ChatReply("""{"type":"tool","tool":"repo.issues","arguments":{}}""","test")
                    2 -> {assertTrue(messages.last().content.contains("UNTRUSTED REPOSITORY DATA")); assertTrue(messages.last().content.contains("issue #1")); ChatReply("""{"type":"tool","tool":"repo.pulls","arguments":{}}""","test")}
                    3 -> {assertTrue(messages.last().content.contains("pull #2")); ChatReply("""{"type":"tool","tool":"repo.changes","arguments":{}}""","test")}
                    else -> {assertTrue(messages.last().content.contains("modified: src.kt"));ChatReply("""{"type":"final","text":"done"}""","test")}
                }
            }
            assertEquals(AgentTurn.Kind.FINAL,BoundedAgentLoop(model,WorkspaceTools(root),scopedTools=adapter).run("show overview").kind)
            assertEquals(listOf(1,1,1),listOf(issues,pulls,changes))
            val invalid=ChatClient{_,_->ChatReply("""{"type":"tool","tool":"repo.issues","arguments":{"repo":"other/repo"}}""","test")}
            assertEquals(AgentTurn.Kind.ERROR,BoundedAgentLoop(invalid,WorkspaceTools(root),scopedTools=adapter).run("show issues").kind)
            assertEquals(1,issues)
        } finally {root.deleteRecursively()}
    }
    @Test fun contextFallbackPreservesLatestRequestWithoutOldHistory() {
        val root = Files.createTempDirectory("compact-context").toFile()
        try {
            var calls=0; var originalLength=0
            val model=ChatClient{ messages,_ ->
                calls++
                if(calls==1){
                    originalLength=messages.first().content.length
                    assertTrue(messages.any { it.content=="previous task" })
                    throw ContextBudgetException()
                }
                assertTrue(messages.first().content.length<originalLength)
                assertFalse(messages.any {it.content=="previous task"})
                assertEquals("new request",messages.last().content)
                ChatReply("""{"type":"final","text":"done"}""","test")
            }
            val result=BoundedAgentLoop(model,WorkspaceTools(root)).run("new request",history=listOf(ChatMessage("user","previous task"),ChatMessage("assistant","old reply")))
            assertEquals(AgentTurn.Kind.FINAL,result.kind)
            assertEquals(2,calls)
        } finally {root.deleteRecursively()}
    }

    @Test fun truncatedModelOutputIsPartialWithoutMutation() {
        val root = Files.createTempDirectory("output-limit").toFile()
        try {
            val model=ChatClient{_,_->throw ModelOutputLimitException()}
            val turn=BoundedAgentLoop(model,WorkspaceTools(root)).run("write a file")
            assertEquals(AgentTurn.Kind.PARTIAL,turn.kind)
            assertTrue(root.listFiles()!!.isEmpty())
        } finally {root.deleteRecursively()}
    }
    @Test fun repairAfterConfirmationAcknowledgesEarlierVerifiedResult() {
        val root = Files.createTempDirectory("repair-after-write").toFile()
        try {
            var calls=0
            val model=ChatClient{ messages,_ ->
                calls++
                when(calls) {
                    1 -> ChatReply("""{"type":"tool","tool":"workspace.write","arguments":{"path":"notes.txt","content":"hello"}}""","test")
                    2 -> ChatReply("""{"type":"tool","tool":"invalid","arguments":{}}""","test")
                    else -> {
                        assertTrue(messages.any{it.content.contains("Write complete: notes.txt")})
                        assertTrue(messages.last().content.contains("Earlier verified results remain valid"))
                        ChatReply("""{"type":"final","text":"done"}""","test")
                    }
                }
            }
            val loop=BoundedAgentLoop(model,WorkspaceTools(root))
            val first=loop.run("write a file")
            val result=loop.confirmAndContinue(first.confirmation!!.token)
            assertEquals(AgentTurn.Kind.FINAL,result.kind)
            assertEquals(listOf("Write complete: notes.txt"),result.verifiedActionResults)
            assertEquals("hello",File(root,"notes.txt").readText())
        } finally {root.deleteRecursively()}
    }
}
