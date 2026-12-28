package io.localcodex.agent.core
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test
class AgentContinuationTest {
 private val write = """{"type":"tool","tool":"workspace.write","arguments":{"path":"notes.txt","content":"first"}}"""
 private val patch = """{"type":"tool","tool":"workspace.patch","arguments":{"path":"notes.txt","expected":"first","replacement":"second"}}"""
 @Test fun continuationFrozenAndBounded() {
  val root=Files.createTempDirectory("continue").toFile()
  try { var calls=0
   val client=ChatClient { messages,_ -> calls++; when(calls){1->ChatReply(write,"test");2->{assertEquals(1,messages.count{it.role=="user"&&it.content=="do both"});assertEquals(write,messages[messages.size-2].content);assertTrue(messages.last().content.contains("Write complete: notes.txt"));ChatReply(patch,"test")};else->error("budget exceeded")} }
   val loop=BoundedAgentLoop(client,WorkspaceTools(root),maxSteps=2)
   val first=loop.run("do both").confirmation!!
   val next=loop.confirmAndContinue(first.token)
   assertEquals(AgentTurn.Kind.NEEDS_CONFIRMATION,next.kind);assertEquals(listOf("Write complete: notes.txt"),next.verifiedActionResults)
   val second=next.confirmation!!;assertNotEquals(first.token,second.token);assertEquals("first",File(root,"notes.txt").readText());assertEquals(AgentTurn.Kind.ERROR,loop.confirmAndContinue(first.token).kind)
   val final=loop.confirmAndContinue(second.token);assertEquals(AgentTurn.Kind.PARTIAL,final.kind);assertEquals("second",File(root,"notes.txt").readText());assertEquals(listOf("Patch complete: notes.txt"),final.verifiedActionResults);assertEquals(2,calls)
  } finally {root.deleteRecursively()}
 }
 @Test fun committedResultSurvivesFailureOrCancellation(){
  val root=Files.createTempDirectory("continue-error").toFile()
  try {var calls=0;val client=ChatClient{_,_->if(++calls==1)ChatReply(write,"test") else throw ContextBudgetException()};val loop=BoundedAgentLoop(client,WorkspaceTools(root));val token=loop.run("write").confirmation!!.token;val result=loop.confirmAndContinue(token);assertEquals(AgentTurn.Kind.ERROR,result.kind);assertEquals(listOf("Write complete: notes.txt"),result.verifiedActionResults);assertEquals("first",File(root,"notes.txt").readText());File(root,"notes.txt").delete();calls=0;val second=loop.run("write").confirmation!!.token;val cancelled=loop.confirmAndContinue(second,cancelled={File(root,"notes.txt").exists()});assertEquals(AgentTurn.Kind.ERROR,cancelled.kind);assertEquals(listOf("Write complete: notes.txt"),cancelled.verifiedActionResults);assertEquals(1,calls)
  }finally{root.deleteRecursively()}
 }
 @Test fun expiryRejectAndNewTaskRevokeOldAction(){val root=Files.createTempDirectory("stale").toFile();try{var now=100L;val loop=BoundedAgentLoop(ChatClient{_,_->ChatReply(write,"test")},WorkspaceTools(root),continuationTtlMs=10L,continuationNowMs={now});val expired=loop.run("write").confirmation!!;now=111L;assertEquals(AgentTurn.Kind.ERROR,loop.confirmAndContinue(expired.token).kind);val rejected=loop.run("write").confirmation!!;loop.reject(rejected.token);assertEquals(AgentTurn.Kind.ERROR,loop.confirmAndContinue(rejected.token).kind);val old=loop.run("write").confirmation!!;val current=loop.run("new task").confirmation!!;assertEquals(AgentTurn.Kind.ERROR,loop.confirmAndContinue(old.token).kind);assertFalse(File(root,"notes.txt").exists());loop.reject(current.token)}finally{root.deleteRecursively()}}
 @Test fun scopedContinuationFreshApproval(){val root=Files.createTempDirectory("scoped-continue").toFile();try{var commits=0;var dispatches=0;var calls=0;val adapter=object:ScopedAgentTools{override fun list()="";override fun read(path:String)="";override fun prepareCommit(path:String,content:String,message:String)=ScopedMutation("selected repo dev SHA fixed",commit={check(!it());commits++;"Commit verified SHA abc"});override fun prepareDispatch(workflow:String)=ScopedMutation("selected repo dev workflow",commit={check(!it());dispatches++;"Dispatch accepted"})};val client=ChatClient{messages,_->calls++;when(calls){1->ChatReply("""{"type":"tool","tool":"repo.prepare_commit","arguments":{"path":"README.md","content":"x","message":"update"}}""","test");2->{assertTrue(messages.last().content.contains("Commit verified SHA abc"));ChatReply("""{"type":"tool","tool":"repo.prepare_dispatch","arguments":{"workflow":"build.yml"}}""","test")};else->{assertTrue(messages.last().content.contains("Dispatch accepted"));ChatReply("""{"type":"final","text":"done"}""","test")}}};val loop=BoundedAgentLoop(client,WorkspaceTools(root),scopedTools=adapter);val first=loop.run("commit and build").confirmation!!;val next=loop.confirmAndContinue(first.token);assertEquals(listOf("Commit verified SHA abc"),next.verifiedActionResults);assertEquals(1,commits);assertEquals(0,dispatches);val final=loop.confirmAndContinue(next.confirmation!!.token);assertEquals(AgentTurn.Kind.FINAL,final.kind);assertEquals(listOf("Dispatch accepted"),final.verifiedActionResults);assertEquals(1,dispatches)}finally{root.deleteRecursively()}}
}
