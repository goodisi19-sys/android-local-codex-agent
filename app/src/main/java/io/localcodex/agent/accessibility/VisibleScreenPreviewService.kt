package io.localcodex.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityButtonController
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.os.SystemClock
import android.os.Build
import android.app.KeyguardManager
import android.graphics.Rect

/** A short-lived manually captured app snapshot. Never persisted or sent to a model. */
data class VisibleScreenPreview(
    val packageName: String,val lines: List<String>,val capturedAtElapsedMs: Long,
    val reviewId: String="",val clickTargets: List<ManualClickTarget> = emptyList()
)

class VisibleScreenPreviewService : AccessibilityService() {
    private val callback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
        override fun onClicked(controller: AccessibilityButtonController) {
            // Only the Android accessibility button callback can reach ACTION_CLICK.
            val action = synchronized(lock) { clickGate.take()?.let { it to selectionGeneration } }
            if (action != null) performSelectedClick(action.first,action.second)
            else captureSelectedApp()
        }
        override fun onAvailabilityChanged(controller: AccessibilityButtonController, available:Boolean) {
            buttonAvailable=available
            if(!available) clearSelection()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceInfo=serviceInfo.apply {
            flags=flags or AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
        }
        accessibilityButtonController.registerAccessibilityButtonCallback(callback)
        connected=true
        buttonAvailable=accessibilityButtonController.isAccessibilityButtonAvailable
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No passive capture, recording, model dispatch, or background action.
    }
    override fun onInterrupt(){ clearSelection() }
    override fun onDestroy(){
        runCatching { accessibilityButtonController.unregisterAccessibilityButtonCallback(callback) }
        connected=false; buttonAvailable=false
        clearSelection()
        super.onDestroy()
    }
    private fun unlocked() = (getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked == false

    private fun captureSelectedApp() {
        val selected = synchronized(lock) {
            val p=selection?.takeIf { SystemClock.elapsedRealtime()<it.expiresAt }
            selection=null; lastPreview=null
            p
        } ?: return
        if(!unlocked()) return
        val root=rootInActiveWindow ?: return
        try {
            val snapshot=scan(root, selected.packageName)?.first ?: return
            synchronized(lock) {
                if(selectionGeneration==selected.generation && SystemClock.elapsedRealtime()<selected.expiresAt)
                    lastPreview=Captured(snapshot,SystemClock.elapsedRealtime())
            }
        } finally { root.recycle() }
    }
    private fun performSelectedClick(permit: ClickPermit,generation: Long) {
        // Authorization was consumed before reading or acting; failed verification also consumes it.
        var outcome=false
        try {
            if(!unlocked()) return
            val root=rootInActiveWindow ?: return
            try {
                val (fresh,nodes)=scan(root,permit.snapshot.packageName) ?: return
                if(!clickGate.accepts(permit,fresh)) return
                val expected=nodes.singleOrNull { it.path==permit.target.id } ?: return
                val target=nodeAtPath(root,expected.path) ?: return
                try {
                    // Refresh the specific target before use, not the old preview node object.
                    if(!target.refresh() || describe(target,expected.path)!=expected || !unlocked()) return
                    synchronized(lock) {
                        if(connected && buttonAvailable && selectionGeneration==generation &&
                            clickGate.accepts(permit,fresh)) {
                            outcome=target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                        }
                    }
                } finally { target.recycle() }
            } finally { root.recycle() }
        } finally {
            synchronized(lock) {
                if(selectionGeneration==generation) lastClickResult=outcome
            }
        }
    }

    private fun scan(root: AccessibilityNodeInfo,pkg:String): Pair<ScreenSnapshot,List<ScreenNode>>? {
        if(root.packageName?.toString()!=pkg || pkg==packageName ||
            !LaunchableApplicationPolicy.packageAllowed(pkg)) return null
        val nodes=mutableListOf<ScreenNode>()
        if(!visit(root,"root",0,nodes)) return null
        return (ManualScreenPolicy.build(pkg,root.windowId,nodes) ?: return null) to nodes
    }
    private fun describe(n:AccessibilityNodeInfo,path:String): ScreenNode {
        val b=Rect(); n.getBoundsInScreen(b)
        return ScreenNode(path,n.windowId,n.packageName?.toString().orEmpty(),n.className?.toString().orEmpty(),
            n.viewIdResourceName.orEmpty(),n.text?.toString().orEmpty(),n.contentDescription?.toString().orEmpty(),
            ScreenBounds(b.left,b.top,b.right,b.bottom),n.isVisibleToUser,n.isClickable,n.isEnabled,n.isEditable,
            n.isPassword,Build.VERSION.SDK_INT>=34 && n.isAccessibilityDataSensitive,n.isSelected,n.isChecked,n.childCount)
    }
    private fun visit(n:AccessibilityNodeInfo,path:String,depth:Int,nodes:MutableList<ScreenNode>):Boolean {
        if(nodes.size>=160 || depth>20) return false
        nodes+=describe(n,path)
        for(i in 0 until n.childCount){
            val child=n.getChild(i) ?: return false
            try { if(!visit(child,"$path.$i",depth+1,nodes)) return false } finally { child.recycle() }
        }
        return true
    }
    private fun nodeAtPath(root: AccessibilityNodeInfo,path:String): AccessibilityNodeInfo? {
        var current=AccessibilityNodeInfo.obtain(root)
        for(part in path.removePrefix("root").trimStart('.').split('.').filter { it.isNotEmpty() }){
            val index=part.toIntOrNull() ?: run { current.recycle(); return null }
            val child=current.getChild(index)
            current.recycle()
            current=child ?: return null
        }
        return current
    }

    companion object {
        private val lock=Any()
        private data class Selection(val packageName:String,val expiresAt:Long,val generation:Long)
        private data class Captured(val snapshot:ScreenSnapshot,val at:Long)
        private var selectionGeneration=0L
        private var selection:Selection?=null
        private var lastPreview:Captured?=null
        private val clickGate=ManualClickGate(SystemClock::elapsedRealtime)
        private var lastClickResult:Boolean?=null
        @Volatile var connected:Boolean=false
            private set
        @Volatile var buttonAvailable:Boolean=false
            private set

        fun openAccessibilitySettings(context:Context) {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        fun prepareManualPreview(packageName:String):Boolean=synchronized(lock){
            clearSelection()
            if(!connected || !buttonAvailable || !LaunchableApplicationPolicy.packageAllowed(packageName)) return@synchronized false
            selection=Selection(packageName,SystemClock.elapsedRealtime()+60_000L,selectionGeneration)
            true
        }
        /** One read, review expiry starts at original capture time (not after returning to our UI). */
        fun consumePreview():VisibleScreenPreview?=synchronized(lock){
            val captured=lastPreview
            lastPreview=null
            if(captured==null || SystemClock.elapsedRealtime()-captured.at>=120_000L) return@synchronized null
            val id=clickGate.review(captured.snapshot,captured.at+120_000L)
            VisibleScreenPreview(captured.snapshot.packageName,captured.snapshot.lines,captured.at,id,captured.snapshot.targets)
        }
        /** Call ONLY from the direct UI confirmation for an exact currently selected target.
         * Arming never reads the window or clicks. User must return and physically press
         * the Android accessibility button before expiry. */
        fun armManualClick(packageName:String,reviewId:String,targetId:String):Boolean=synchronized(lock){
            ++selectionGeneration; selection=null; lastPreview=null; lastClickResult=null
            if(!connected || !buttonAvailable || !LaunchableApplicationPolicy.packageAllowed(packageName)){
                clickGate.clear(); return@synchronized false
            }
            clickGate.arm(packageName,reviewId,targetId)
        }
        /** One-use result: null = no result / expired; true = Android accepted ACTION_CLICK. */
        fun consumeClickResult():Boolean?=synchronized(lock){ lastClickResult.also { lastClickResult=null } }
        fun clearSelection()=synchronized(lock){
            ++selectionGeneration; selection=null; lastPreview=null; clickGate.clear(); lastClickResult=null
        }
    }
}
