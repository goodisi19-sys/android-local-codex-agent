package io.localcodex.agent

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.graphics.Rect
import android.graphics.Bitmap
import java.io.File
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import androidx.test.platform.app.InstrumentationRegistry
import io.localcodex.agent.accessibility.VisibleScreenPreview
import io.localcodex.agent.accessibility.VisibleScreenPreviewService as Service
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/**
 * Isolated .smoke AVD only. Test code invokes the same UI-facing prepare/arm methods;
 * the only way to actuate the production callback is a coordinate tap on the real
 * SystemUI accessibility button. No call to performAction in test code.
 */
class AccessibilityActionTest {
    private val instrumentation=InstrumentationRegistry.getInstrumentation()
    private val fixture="io.localcodex.agent.smoke.test"
    private val component="$fixture/io.localcodex.agent.fixture.AccessibilityFixtureActivity"
    private val serviceComponent="io.localcodex.agent.smoke/io.localcodex.agent.accessibility.VisibleScreenPreviewService"
    private lateinit var automation:UiAutomation
    companion object { private var navigationRecoveryAttempted=false }

    @Before fun init(){
        check(instrumentation.targetContext.packageName=="io.localcodex.agent.smoke")
        check(instrumentation.context.packageName==fixture)
        check(InstrumentationRegistry.getArguments().getString("accessibilitySmoke")=="true")
        automation=checkNotNull(instrumentation.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES))
        automation.serviceInfo=automation.serviceInfo.apply {
            flags=flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        check(shell("getprop ro.kernel.qemu").trim()=="1")
        check(shell("getprop ro.product.cpu.abi").trim()=="x86_64")
        // Starting instrumentation force-stops the target package and killed the
        // earlier bound service in the first CI run. Enable it from the test
        // process only after UiAutomation is attached without suppression.
        bringAgent()
        if(!Service.connected) configureService()
        await("service onServiceConnected",20_000){Service.connected}
        val dump=shell("dumpsys accessibility")
        val bound=dump.substringAfter("Bound services:{","").substringBefore("Enabled services:")
        // API 35 dumps the bound connection's label/capabilities, not its component.
        // Confirm exact enabled component and shortcut in parallel with our own
        // onServiceConnected signal and the actual bound-service record.
        val enabled=dump.substringAfter("Enabled services:{","").substringBefore("Binding services:")
        assertEquals(serviceComponent,shell("settings get secure enabled_accessibility_services").trim())
        assertEquals(serviceComponent,shell("settings get secure accessibility_button_targets").trim())
        assertTrue("Wrong enabled component:\n$dump",enabled.contains(serviceComponent))
        assertTrue("Service not bound:\n$dump",bound.contains("Service[label=Local Codex,") && bound.contains("requestA11yBtn=true"))
        // The API documents availability as dependent on current foreground UI.
        // Check with the actual test fixture foreground, not Local Codex.
        bringFixture("reset")
        try {
            await("button available in fixture",7_000){Service.buttonAvailable}
        } catch (_: AssertionError) {
            if(navigationRecoveryAttempted) {
                snapshotDiagnostics("unavailable")
                throw AssertionError("System button unavailable after the one suite-level recovery attempt")
            }
            navigationRecoveryAttempted=true
            snapshotDiagnostics("before-nav-transition")
            // One ordinary fixture-owned navigation visibility transition to ask
            // SystemUI to render its bar afresh. No AppOps/permission adjustment,
            // no accessibility callback simulation. If unavailable, fail.
            bringFixture("navhide")
            SystemClock.sleep(700)
            bringFixture("navshow")
        }
        try {
            await("system accessibility button available in fixture",20_000){Service.buttonAvailable}
            await("real SystemUI button visible",15_000){a11yBounds()!=null}
        } catch (e:AssertionError) {
            snapshotDiagnostics("unavailable")
            throw e
        }
    }

    @After fun cleanup(){ Service.clearSelection() }

    private fun configureService(){
        // Isolated AVD only; package, instrumentation arg and qemu checked above.
        // Force a real OFF -> ON transition to clear stale Android binding state.
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure accessibility_enabled 0")
        await("previous accessibility binding cleared",15_000) {
            val state=shell("dumpsys accessibility")
            val enabled=state.substringAfter("Enabled services:{","").substringBefore("Binding services:")
            val binding=state.substringAfter("Binding services:{","").substringBefore("Crashed services:")
            !enabled.contains("VisibleScreenPreviewService") && !binding.contains("VisibleScreenPreviewService") && !Service.connected
        }
        shell("settings put secure accessibility_button_mode 0")
        shell("settings put secure accessibility_button_targets $serviceComponent")
        shell("settings put secure accessibility_button_target_component $serviceComponent")
        shell("settings put secure enabled_accessibility_services $serviceComponent")
        shell("settings put secure accessibility_enabled 1")
        assertEquals(serviceComponent,shell("settings get secure enabled_accessibility_services").trim())
        assertEquals(serviceComponent,shell("settings get secure accessibility_button_targets").trim())
        android.util.Log.i("A11yFixture","Enabled service after instrumentation + UiAutomation setup")
    }

    private fun snapshotDiagnostics(stage:String) {
        runCatching { liveDiagnostics(stage) }.onFailure { android.util.Log.w("A11yFixture","Live diagnostic collection failed: $stage",it) }
    }
    private fun liveDiagnostics(stage:String) {
        // Only captured in the isolated .smoke fixture before test teardown.
        val dir=instrumentation.targetContext.filesDir
        val report=buildString {
            appendLine("stage=$stage connected=${Service.connected} available=${Service.buttonAvailable} foreground=${foreground()}")
            appendLine("a11yBounds=${runCatching{a11yBounds()}.getOrNull()}")
            appendLine("navigation_mode=${shell("settings get secure navigation_mode").trim()}")
            appendLine("accessibility_button_mode=${shell("settings get secure accessibility_button_mode").trim()}")
            appendLine("button_targets=${shell("settings get secure accessibility_button_targets").trim()}")
            appendLine("enabled_services=${shell("settings get secure enabled_accessibility_services").trim()}")
            appendLine("READ ONLY AppOps: ${shell("cmd appops get io.localcodex.agent.smoke BIND_ACCESSIBILITY_SERVICE")}")
            val windows=automation.windows.orEmpty()
            try {
                for(w in windows) {
                    val root=w.root
                    try {
                        val b=Rect();w.getBoundsInScreen(b)
                        appendLine("window ${w.id} type=${w.type} bounds=$b package=${root?.packageName} title=${w.title}")
                        if(root?.packageName?.toString()=="com.android.systemui") {
                            val nodes=root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/accessibility_button")
                            try { nodes.forEach { appendLine("actual button visible=${it.isVisibleToUser} enabled=${it.isEnabled} clickable=${it.isClickable}") } }
                            finally { nodes.forEach{it.recycle()} }
                        }
                    }finally {root?.recycle()}
                }
            }finally {windows.forEach{it.recycle()}}
            appendLine(shell("dumpsys accessibility"))
        }
        File(dir,"a11y-live-$stage.txt").writeText(report)
        automation.takeScreenshot()?.let { bitmap ->
            try { File(dir,"a11y-live-$stage.png").outputStream().use {bitmap.compress(Bitmap.CompressFormat.PNG,100,it)} }
            finally {bitmap.recycle()}
        }
        android.util.Log.i("A11yFixture","Live diagnostic stage=$stage connected=${Service.connected} available=${Service.buttonAvailable}")
    }

    private fun shell(cmd:String):String =
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(cmd)).bufferedReader().use { it.readText() }
    private fun await(what:String,ms:Long=8_000,condition:()->Boolean){
        val deadline=SystemClock.elapsedRealtime()+ms
        while(SystemClock.elapsedRealtime()<deadline){
            if(condition())return
            SystemClock.sleep(100)
        }
        fail("Timeout: $what")
    }
    private fun bringFixture(mode:String?=null){
        val extra=mode?.let {" --es mode $it"}.orEmpty()
        val out=shell("am start -W -f 0x30000000 -n $component$extra")
        assertFalse(out,out.contains("Error:"))
        await("fixture foreground"){ foreground()==fixture }
        SystemClock.sleep(500)
        val label=when(mode){"reset"->"Details";"changed"->"Overview";"sensitive"->"Enter password";else->null}
        if(label!=null) await("fixture $label"){ hasText(label) }
    }
    private fun bringAgent(){
        val pkg=instrumentation.targetContext.packageName
        val out=shell("am start -W -f 0x30000000 -n $pkg/io.localcodex.agent.MainActivity")
        assertFalse(out,out.contains("Error:"))
        await("agent foreground"){ foreground()==pkg }
    }
    private fun foreground():String?{
        val n=automation.rootInActiveWindow ?: return null
        return try { n.packageName?.toString() } finally { n.recycle() }
    }
    private fun hasText(text:String):Boolean{
        val root=automation.rootInActiveWindow ?: return false
        return try {
            if(root.packageName?.toString()!=fixture)return false
            val matches=root.findAccessibilityNodeInfosByText(text)
            try { matches.any{it.text?.toString()==text && it.isVisibleToUser} } finally { matches.forEach{it.recycle()} }
        }finally { root.recycle() }
    }

    private fun a11yBounds():Rect?{
        val results=linkedSetOf<Rect>()
        val windows=automation.windows ?: return null
        try {
            for(w in windows){
                val root=w.root ?: continue
                try {
                    if(root.packageName?.toString()!="com.android.systemui")continue
                    val nodes=root.findAccessibilityNodeInfosByViewId("com.android.systemui:id/accessibility_button")
                    try {
                        nodes.filter{it.isVisibleToUser && it.isEnabled && it.isClickable}.forEach{
                            val b=Rect();it.getBoundsInScreen(b)
                            if(!b.isEmpty)results.add(b)
                        }
                    }finally { nodes.forEach{it.recycle()} }
                }finally { root.recycle() }
            }
        }finally { windows.forEach{it.recycle()} }
        return results.singleOrNull()
    }
    private fun tapA11y(){
        var bounds:Rect?=null
        await("unique visible real SystemUI accessibility button",10_000){ a11yBounds().also{bounds=it}!=null }
        val b=checkNotNull(bounds)
        val out=shell("input tap ${b.centerX()} ${b.centerY()}")
        assertFalse(out,out.contains("Error"))
    }
    private fun preview():VisibleScreenPreview{
        assertEquals(fixture,foreground())
        assertTrue(Service.prepareManualPreview(fixture))
        tapA11y()
        var review:VisibleScreenPreview?=null
        await("fresh real service preview"){ Service.consumePreview().also{review=it}!=null }
        return checkNotNull(review).also { assertEquals(fixture,it.packageName) }
    }
    private fun arm(p:VisibleScreenPreview){
        val target=p.clickTargets.single{it.label=="Details"}
        assertTrue("exact selected fixture node",Service.armManualClick(fixture,p.reviewId,target.id))
    }
    private fun result():Boolean{
        var value:Boolean?=null
        await("one-shot service outcome"){Service.consumeClickResult().also{value=it}!=null}
        return checkNotNull(value)
    }

    @Test fun physicalButtonClicksExactlyOnce(){
        val p=preview()
        arm(p)
        // Armed, but no actual system button activation yet.
        assertTrue(hasText("Fixture taps: 0"))
        tapA11y()
        assertTrue("Android accepted the service's ACTION_CLICK",result())
        await("fixture received exactly one click"){hasText("Fixture taps: 1")}
        tapA11y()
        SystemClock.sleep(500)
        assertNull(Service.consumeClickResult())
        assertTrue(hasText("Fixture taps: 1"))
    }
    @Test fun appSwitchAndReturnMustStillBeSameWindow(){
        val p=preview()
        bringAgent()
        arm(p)
        bringFixture()
        // Strict policy may reject regenerated Android window identities. This test
        // is deliberately a release gate: navigation is the actual user workflow.
        tapA11y()
        assertTrue("normal app return must preserve exact window or safely redesign flow",result())
        await("fixture received exactly one click after return"){hasText("Fixture taps: 1")}
    }
    @Test fun changedLabelFailsAndCannotReplay(){
        val p=preview();arm(p)
        bringFixture("changed");tapA11y()
        assertFalse("changed tree rejected",result())
        assertTrue(hasText("Fixture taps: 0"))
        bringFixture("reset");tapA11y()
        SystemClock.sleep(500)
        assertNull(Service.consumeClickResult())
        assertTrue(hasText("Fixture taps: 0"))
    }
    @Test fun revokedOrSensitiveCannotClick(){
        arm(preview());Service.clearSelection();tapA11y()
        SystemClock.sleep(500)
        assertNull(Service.consumeClickResult())
        assertTrue(hasText("Fixture taps: 0"))
        bringFixture("sensitive")
        assertTrue(Service.prepareManualPreview(fixture))
        tapA11y()
        SystemClock.sleep(1_000)
        assertNull(Service.consumePreview())
        assertTrue(hasText("Fixture taps: 0"))
    }
}
