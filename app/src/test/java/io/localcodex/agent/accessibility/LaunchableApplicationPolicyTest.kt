package io.localcodex.agent.accessibility
import org.junit.Assert.*
import org.junit.Test
class LaunchableApplicationPolicyTest {
    private fun app(pkg:String,label:String="Notes",name:String="$pkg.MainActivity")=LaunchableApplication(pkg,name,label)
    @Test fun normalAndSensitive() {
        val own="io.localcodex.agent"
        assertTrue(LaunchableApplicationPolicy.allowed(app("com.example.notes"),own))
        assertTrue(LaunchableApplicationPolicy.allowed(app("com.android.chrome","Chrome"),own))
        for(pkg in listOf("android","com.android.settings","com.example.wallet","com.example.bank",own,"invalid;package"))
            assertFalse(pkg,LaunchableApplicationPolicy.allowed(app(pkg),own))
        assertFalse(LaunchableApplicationPolicy.allowed(app("com.example.notes","Оплата"),own))
        assertFalse(LaunchableApplicationPolicy.allowed(app("com.example.notes","Notes\u202e"),own))
    }
    @Test fun identityIsExactAndNoDuplicatesOrUnknownSelection() {
        val a=app("com.example.notes")
        val b=app("com.example.notes",name="com.example.notes.Second")
        val result=LaunchableApplicationPolicy.filtered(listOf(a,b,a),"io.localcodex.agent")
        assertEquals(2,result.size)
        assertEquals(a,LaunchableApplicationPolicy.reselect(a,result,"io.localcodex.agent"))
        assertNull(LaunchableApplicationPolicy.reselect(a.copy(label="renamed"),result,"io.localcodex.agent"))
        assertNull(LaunchableApplicationPolicy.reselect(a,listOf(b),"io.localcodex.agent"))
    }
}
