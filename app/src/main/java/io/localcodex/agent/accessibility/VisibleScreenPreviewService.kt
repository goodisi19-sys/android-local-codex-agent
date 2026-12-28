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

/** A short-lived, read-only snapshot of a manually selected app. No events are stored or streamed. */
data class VisibleScreenPreview(val packageName: String, val lines: List<String>, val capturedAtElapsedMs: Long)

class VisibleScreenPreviewService : AccessibilityService() {
    private val callback = object : AccessibilityButtonController.AccessibilityButtonCallback() {
        override fun onClicked(controller: AccessibilityButtonController) {
            // Only a physical accessibility button press can trigger a read.
            captureSelectedApp()
        }
        override fun onAvailabilityChanged(controller: AccessibilityButtonController, available:Boolean) {
            buttonAvailable=available
            if(!available) clearSelection()
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        // Request the user-triggerable button; avoid interactive window enumeration.
        serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_ACCESSIBILITY_BUTTON }
        accessibilityButtonController.registerAccessibilityButtonCallback(callback)
        connected = true
        buttonAvailable=accessibilityButtonController.isAccessibilityButtonAvailable
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately ignore events. No passive capture, recording, or model dispatch.
    }
    override fun onInterrupt() { clearSelection() }
    override fun onDestroy() {
        runCatching { accessibilityButtonController.unregisterAccessibilityButtonCallback(callback) }
        connected = false
        buttonAvailable=false
        clearSelection()
        super.onDestroy()
    }

    private fun captureSelectedApp() {
        val selected = synchronized(lock) {
            val p = selection?.takeIf { SystemClock.elapsedRealtime() <= it.expiresAt }
            selection = null // consume the one-time authorization even if capture fails
            lastPreview = null
            p
        } ?: return
        if((getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager)?.isKeyguardLocked != false) return
        val root = rootInActiveWindow ?: return
        try {
            val pkg = root.packageName?.toString() ?: return
            if (pkg != selected.packageName || isBlockedPackage(pkg)) return
            val lines = mutableListOf<String>()
            // If there is a password/credential/purchase UI, discard the entire capture, not just its field.
            if (!visit(root, 0, lines, intArrayOf(0))) return
            synchronized(lock) { if (selectionGeneration == selected.generation && SystemClock.elapsedRealtime() <= selected.expiresAt) lastPreview = VisibleScreenPreview(pkg, lines.toList(), SystemClock.elapsedRealtime()) }
        } finally { root.recycle() }
    }

    private fun visit(node: AccessibilityNodeInfo, depth: Int, lines: MutableList<String>, count: IntArray): Boolean {
        if (++count[0] > MAX_NODES || depth > MAX_DEPTH) return false
        if (!node.isVisibleToUser) return true
        val cls = node.className?.toString().orEmpty()
        val text = node.text?.toString().orEmpty()
        val description = node.contentDescription?.toString().orEmpty()
        if (node.isPassword || (Build.VERSION.SDK_INT>=34 && node.isAccessibilityDataSensitive) || sensitive.containsMatchIn("$text $description $cls")) return false
        if (!node.isEditable && !cls.contains("EditText", ignoreCase = true)) {
            listOf(text, description).distinct().filter { it.isNotBlank() }.forEach { label ->
                // Omit token-like strings and redact known credential patterns as a conservative fallback.
                if (!tokenLike.containsMatchIn(label) && !privateData.containsMatchIn(label) && lines.size < MAX_LINES) {
                    lines += label.take(MAX_LINE_CHARS)
                }
            }
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            try { if (!visit(child, depth + 1, lines, count)) return false } finally { child.recycle() }
        }
        return true
    }

    companion object {
        private const val MAX_NODES = 160
        private const val MAX_DEPTH = 20
        private const val MAX_LINES = 30
        private const val MAX_LINE_CHARS = 140
        private val lock = Any()
        private data class Selection(val packageName: String, val expiresAt: Long, val generation: Long)
        private var selectionGeneration: Long = 0
        private var selection: Selection? = null
        private var lastPreview: VisibleScreenPreview? = null
        @Volatile var connected: Boolean = false
            private set
        @Volatile var buttonAvailable:Boolean=false
            private set
        private val sensitive = Regex("(?iu)password|passcode|sign.in|log.in|verification code|one.time|otp|bank|payment|credit card|biometric|unlock|security|permission|authentication|парол|пин.код|код подтверж|вход в аккаунт|оплат|банк|разрешени|безопасност|биометри|разблокир")
        private val tokenLike = Regex("(?i)(bearer|api[_ -]?key|secret|access[_ -]?token)\\s*[:=]?|\\b[A-Za-z0-9_-]{24,}\\b")
        private val privateData = Regex("\\b[0-9]{6,}\\b|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private fun isBlockedPackage(pkg: String): Boolean = !LaunchableApplicationPolicy.packageAllowed(pkg)

        fun openAccessibilitySettings(context: Context) {
            context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }

        /** Only call from direct app UI click after user picks this exact installed package. Expires in 60 sec. */
        fun prepareManualPreview(packageName: String): Boolean = synchronized(lock) {
            if (!connected || !buttonAvailable || !packageName.matches(Regex("[A-Za-z0-9_.]+")) || isBlockedPackage(packageName)) return@synchronized false
            lastPreview = null
            selection = Selection(packageName, SystemClock.elapsedRealtime() + 60_000L, ++selectionGeneration)
            true
        }

        /** UI can retrieve the snapshot once, without persistence, within two minutes. */
        fun consumePreview(): VisibleScreenPreview? = synchronized(lock) {
            val result = lastPreview?.takeIf { SystemClock.elapsedRealtime() - it.capturedAtElapsedMs <= 120_000L }
            lastPreview = null
            result
        }
        fun clearSelection() = synchronized(lock) { ++selectionGeneration; selection = null; lastPreview = null }
    }
}
