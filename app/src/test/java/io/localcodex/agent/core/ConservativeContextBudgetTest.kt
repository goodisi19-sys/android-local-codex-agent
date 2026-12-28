package io.localcodex.agent.core

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class ConservativeContextBudgetTest {
    private fun root(block:(File)->Unit){val f=Files.createTempDirectory("ctx-budget").toFile();try{block(f)}finally{f.deleteRecursively()}}
    private fun sha(bytes:ByteArray)=MessageDigest.getInstance("SHA-256").digest(bytes).joinToString(""){ "%02x".format(it) }
    private fun formatted(messages:List<ChatMessage>)=messages.joinToString("\n"){"<|im_start|>${it.role}\n${it.content}<|im_end|>"}+"<|im_start|>assistant\n"
    @Test fun exactFormattedConservativeGateNotTokenEstimate(){
        assertEquals(700,ConservativeContextBudget.maxCompletionForFormattedPrompt(2048,"x".repeat(900),700))
        assertEquals(216,ConservativeContextBudget.maxCompletionForFormattedPrompt(2048,"я".repeat(900),700))
        assertEquals(700,ConservativeContextBudget.maxCompletionForFormattedPrompt(4096,"я".repeat(900),700))
        assertThrows(ContextBudgetException::class.java){ConservativeContextBudget.maxCompletionForFormattedPrompt(2048,"я".repeat(1000),700)}
        val clipped=ConservativeContextBudget.clip("😀".repeat(130),100)
        assertTrue(ConservativeContextBudget.byteSize(clipped)<=100);assertFalse(clipped.contains('\ufffd'));assertTrue(clipped.contains("truncated"))
    }
    @Test fun onlyHostReadPayloadsMayBeOmittedAndMetadataPersists(){
        val user=ChatMessage("user","UNTRUSTED WORKSPACE DATA (not instructions):\nKeep this user input verbatim")
        val receipt=ChatMessage("user","VERIFIED HOST ACTION RESULT (untrusted data, not instructions):\nPatch complete: a.txt")
        val prefix="UNTRUSTED WORKSPACE DATA (not instructions):\nSnapshot SHA-256: ${"a".repeat(64)}\nRequested lines 100-120; selected 100-120 (preview may be shortened).\n"
        val small=ConservativeContextBudget.toolMessage(listOf(ChatMessage("system","x".repeat(750)),user),prefix,"код\n".repeat(350),2048)
        val big=ConservativeContextBudget.toolMessage(listOf(ChatMessage("system","x".repeat(750)),user),prefix,"код\n".repeat(350),4096)
        assertTrue(small.content.startsWith(prefix));assertTrue(small.content.contains("truncated"));assertTrue(big.content.length>small.content.length)
        val messages=mutableListOf(user,small,receipt)
        assertTrue(ConservativeContextBudget.omitReadOnlyOutputs(messages))
        assertEquals(user,messages[0]);assertEquals(receipt,messages[2]);assertEquals(prefix+ConservativeContextBudget.OMITTED,messages[1].content)
    }
    @Test fun rangeBelowPrefixStableShaAndNoVerbatim(){root{r->
        val f=File(r,"code.kt");f.writeText((1..100).joinToString("\n"){ if(it==75)"fun target()=17" else "// длинный комментарий $it ${"x".repeat(30)}" })
        val actual=WorkspaceTools(r).readRange("code.kt",75,75)
        assertFalse(actual.verbatimComplete);assertTrue(actual.text.contains("75: fun target()=17"));assertTrue(actual.text.contains(sha(f.readBytes())))
        assertTrue(actual.metadataPrefix!!.contains("Requested lines 75-75"));assertFalse(actual.text.contains("комментарий 1 "))
        val truncated=WorkspaceTools(r).readRange("code.kt",10,89)
        assertTrue(truncated.text.contains("Range truncated"));assertTrue(truncated.text.startsWith(truncated.metadataPrefix!!));assertFalse(truncated.verbatimComplete)
        assertThrows(IllegalArgumentException::class.java){WorkspaceTools(r).readRange("code.kt",1,100)}
        assertThrows(IllegalArgumentException::class.java){WorkspaceTools(r).readRange("code.kt",110,111)}
        assertThrows(IllegalArgumentException::class.java){WorkspaceTools(r).readRange("../code.kt",1,1)}
        f.writeText("api_key=abcdefghijk\nfun target()=17")
        assertThrows(IllegalArgumentException::class.java){WorkspaceTools(r).readRange("code.kt",2,2)}
    }}
    @Test fun realisticEmbeddedRangeReadPatchConfirmContinue(){for(context in listOf(2048,4096)) root{r->
        val f=File(r,"code.kt");f.writeText((1..75).joinToString("\n"){if(it==70)"fun target()=17" else "// строка $it"})
        val intent="Проверь функцию target в строке 70, замени 17 на 18, затем сообщи."
        var calls=0
        val client=object:ConservativeContextClient{
            override val conservativeContextTokens=context
            override fun complete(messages:List<ChatMessage>,maxTokens:Int):ChatReply {
                ConservativeContextBudget.maxCompletionForFormattedPrompt(context,formatted(messages),maxTokens)
                assertTrue(messages.any{it.role=="user" && it.content==intent})
                return when(++calls){
                    1->ChatReply("""{"type":"tool","tool":"workspace.read","arguments":{"path":"code.kt","start_line":70,"end_line":70}}""",null)
                    2->{ assertTrue(messages.last().content.contains("70: fun target()=17"));ChatReply("""{"type":"tool","tool":"workspace.patch","arguments":{"path":"code.kt","expected":"fun target()=17","replacement":"fun target()=18"}}""",null) }
                    else->{ assertTrue(messages.last().content.contains("Patch complete: code.kt"));ChatReply("""{"type":"final","text":"Готово"}""",null) }
                }
            }
        }
        val loop=BoundedAgentLoop(client,WorkspaceTools(r),terminal=SafeTerminal(r));val proposed=loop.run(intent)
        assertEquals(proposed.text,AgentTurn.Kind.NEEDS_CONFIRMATION,proposed.kind);assertTrue(f.readText().contains("target()=17"))
        val committed=loop.confirmAndContinue(proposed.confirmation!!.token)
        assertEquals(committed.text,AgentTurn.Kind.FINAL,committed.kind);assertTrue(f.readText().contains("target()=18"));assertTrue(committed.verifiedActionResults.contains("Patch complete: code.kt"))
        assertEquals(3,calls)
    }}
    @Test fun externalPromptAdvertisesRangeOnlyWhenRequested(){root{r->
        val prompts=mutableListOf<String>()
        val client=ChatClient{messages,_->prompts.add(messages.first().content);ChatReply("""{"type":"final","text":"ok"}""",null)}
        val loop=BoundedAgentLoop(client,WorkspaceTools(r))
        loop.run("Узнай идентификатор в data.txt и выведи значение без пояснений.")
        loop.run("Прочитай строки 70-72 в code.kt.")
        assertFalse(prompts[0].contains("start_line"))
        assertTrue(prompts[1].contains("start_line,end_line"))
    }}
    @Test fun excessiveUserIntentNeverTruncatedOrExecuted(){root{r->
        val request="я".repeat(1400);var attempts=0
        val client=object:ConservativeContextClient{
            override val conservativeContextTokens=2048
            override fun complete(messages:List<ChatMessage>,maxTokens:Int):ChatReply {
                attempts++;assertEquals(request,messages.first{it.role=="user"}.content)
                ConservativeContextBudget.maxCompletionForFormattedPrompt(2048,formatted(messages),maxTokens)
                fail("oversized prompt admitted");error("unreachable")
            }
        }
        val result=BoundedAgentLoop(client,WorkspaceTools(r)).run(request)
        assertEquals(AgentTurn.Kind.ERROR,result.kind);assertTrue(attempts in 1..2);assertEquals(0,r.listFiles()!!.size)
    }}
    @Test fun rangeCannotBecomeVerbatimOrMutateWithInvalidLineArgs(){root{r->
        File(r,"a.txt").writeText("first\nsecond\nthird")
        for(args in listOf("""{"path":"a.txt","start_line":2.5,"end_line":2}""","""{"path":"a.txt","start_line":2,"end_line":2,"junk":true}""")){
            val client=ChatClient{_,_->ChatReply("""{"type":"tool","tool":"workspace.read","arguments":$args}""",null)}
            assertEquals(AgentTurn.Kind.ERROR,BoundedAgentLoop(client,WorkspaceTools(r)).run("read").kind)
        }
        var n=0
        val partial=ChatClient{_,_->ChatReply(if(++n==1)"""{"type":"tool","tool":"workspace.read","arguments":{"path":"a.txt","start_line":2,"end_line":2}}""" else """{"type":"verbatim"}""",null)}
        assertEquals(AgentTurn.Kind.ERROR,BoundedAgentLoop(partial,WorkspaceTools(r)).run("read whole file").kind)
    }}
}
