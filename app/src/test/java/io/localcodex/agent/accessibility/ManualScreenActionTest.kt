package io.localcodex.agent.accessibility

import org.junit.Assert.*
import org.junit.Test

class ManualScreenActionTest {
    private val pkg="com.example.reader"
    private fun node(path:String="root",label:String="",visible:Boolean=true,clickable:Boolean=false)=
        ScreenNode(path,7,pkg,"android.widget.Button","id",label,"",ScreenBounds(0,0,20,20),
            visible,clickable,true,false,false,false,false,false,0)
    private fun root()=node().copy(childCount=1)
    private fun target()=node("root.0","Details",clickable=true)
    private fun snapshot(vararg n:ScreenNode)=ManualScreenPolicy.build(pkg,7,n.toList())
    @Test fun oneShotReviewArmAndConsumeOnlyOnce(){
        var now=100L
        val gate=ManualClickGate{now}
        val screen=snapshot(root(),target())!!
        assertEquals(listOf(ManualClickTarget("root.0","Details")),screen.targets)
        val id=gate.review(screen)
        assertTrue(gate.arm(pkg,id,"root.0"))
        val p=gate.take()!!
        assertTrue(gate.accepts(p,snapshot(root(),target())))
        assertNull(gate.take())
        assertFalse(gate.arm(pkg,id,"root.0"))
    }
    @Test fun staleReviewAndPermitCannotClick(){
        var now=100L
        val gate=ManualClickGate{now}
        val screen=snapshot(root(),target())!!
        val id=gate.review(screen,now+10)
        now+=10
        assertFalse(gate.arm(pkg,id,"root.0"))
        val fresh=gate.review(screen)
        assertTrue(gate.arm(pkg,fresh,"root.0"))
        val p=gate.take()!!
        now+=30_000
        assertFalse(gate.accepts(p,screen))
    }
    @Test fun mismatchWrongTargetCannotBeRetried(){
        val gate=ManualClickGate{100L}
        val screen=snapshot(root(),target())!!
        val id=gate.review(screen)
        assertFalse(gate.arm("com.other.app",id,"root.0"))
        assertFalse(gate.arm(pkg,id,"root.0"))
        val next=gate.review(screen)
        assertFalse(gate.arm(pkg,next,"root.1"))
        assertNull(gate.take())
    }
    @Test fun entireTreeAndWindowIdentityMustMatch(){
        val gate=ManualClickGate{100L}
        val screen=snapshot(root(),target())!!
        assertTrue(gate.arm(pkg,gate.review(screen),"root.0"))
        val p=gate.take()!!
        assertFalse(gate.accepts(p,snapshot(root().copy(selected=true),target())))
        assertFalse(gate.accepts(p,snapshot(root(),target().copy(bounds=ScreenBounds(1,0,20,20)))))
        assertFalse(gate.accepts(p,snapshot(root(),target().copy(text="Changed"))))
        val moved=ManualScreenPolicy.build(pkg,8,listOf(root().copy(windowId=8),target().copy(windowId=8)))
        assertFalse(gate.accepts(p,moved))
        assertTrue(gate.accepts(p,screen))
    }
    @Test fun sensitiveIncludingInvisibleRejectsWholeTree(){
        assertNull(snapshot(root(),target().copy(password=true,visible=false)))
        assertNull(snapshot(root(),target().copy(sensitive=true)))
        assertNull(snapshot(root(),target().copy(text="Enter password")))
        assertNull(snapshot(root(),target().copy(packageName="com.other.app")))
    }
    @Test fun unlabelledRedactedDangerousOrEditableNeverEligible(){
        for(t in listOf(target().copy(text=""),target().copy(text="Delete"),
            target().copy(text="secret: abc"),target().copy(text="123456789"),target().copy(editable=true),
            target().copy(text="safe",description="user@example.com"),target().copy(enabled=false),
            target().copy(visible=false),target().copy(bounds=ScreenBounds(0,0,0,10)))) {
            assertTrue(snapshot(root(),t)!!.targets.isEmpty())
        }
        val s=snapshot(root(),target().copy(text="123456789"))!!
        assertTrue(s.lines.none { it.contains("123456789") })
    }
    @Test fun revokeClearsPendingClick(){
        val gate=ManualClickGate{100L}
        val screen=snapshot(root(),target())!!
        assertTrue(gate.arm(pkg,gate.review(screen),"root.0"))
        gate.clear()
        assertNull(gate.take())
    }
}
