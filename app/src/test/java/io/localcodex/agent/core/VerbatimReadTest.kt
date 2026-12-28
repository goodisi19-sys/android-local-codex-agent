package io.localcodex.agent.core

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class VerbatimReadTest {
    private val read="""{"type":"tool","tool":"workspace.read","arguments":{"path":"value.txt"}}"""
    private val verbatim="""{"type":"verbatim"}"""
    private fun run(content:String?,vararg outputs:String):AgentTurn {
        val root=Files.createTempDirectory("verbatim-read-test").toFile()
        try {
            if(content!=null)root.resolve("value.txt").writeText(content)
            val replies=outputs.iterator()
            val agent=BoundedAgentLoop(ChatClient{_,_->ChatReply(replies.next(),null)},WorkspaceTools(root))
            return agent.run("Read the exact value without recomposing it")
        }finally{root.deleteRecursively()}
    }
    @Test fun exactValuePreservesPrefixesPunctuationAndCase(){
        val literal="CHECK_Aa_9f-7: X\n"
        val result=run(literal,read,verbatim)
        assertEquals(AgentTurn.Kind.FINAL,result.kind)
        assertEquals(literal,result.text)
    }
    @Test fun noReadOrFailedReadCannotInventLiteral(){
        assertEquals(AgentTurn.Kind.ERROR,run(null,verbatim).kind)
        assertEquals(AgentTurn.Kind.ERROR,run(null,read,verbatim).kind)
    }
    @Test fun transformedOrOverlongDataCannotPretendToBeVerbatim(){
        for(content in listOf("password=abc","A\u202EB","X".repeat(1001))){
            assertEquals(AgentTurn.Kind.ERROR,run(content,read,verbatim).kind)
        }
    }
    @Test fun nextNonReadClearsReference(){
        val list="""{"type":"tool","tool":"workspace.list","arguments":{"path":""}}"""
        assertEquals(AgentTurn.Kind.ERROR,run("marker",read,list,verbatim).kind)
    }
}
