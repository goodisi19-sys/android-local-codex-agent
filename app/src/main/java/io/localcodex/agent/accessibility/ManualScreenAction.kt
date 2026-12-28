package io.localcodex.agent.accessibility

import java.security.MessageDigest
import java.util.UUID

/** Public UI-only metadata. It is not a model tool, and contains no unredacted private node text. */
data class ManualClickTarget(val id: String, val label: String)
data class ScreenBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val valid get() = right > left && bottom > top
}
internal data class ScreenNode(
    val path: String, val windowId: Int, val packageName: String, val className: String,
    val resourceId: String, val text: String, val description: String, val bounds: ScreenBounds,
    val visible: Boolean, val clickable: Boolean, val enabled: Boolean, val editable: Boolean,
    val password: Boolean, val sensitive: Boolean, val selected: Boolean, val checked: Boolean,
    val childCount: Int
)
internal data class ScreenSnapshot(
    val packageName: String, val windowId: Int, val digest: String,
    val lines: List<String>, val targets: List<ManualClickTarget>
)
internal object ManualScreenPolicy {
    private val sensitive = Regex("(?iu)password|passcode|sign.in|log.in|verification code|one.time|otp|bank|payment|credit card|biometric|unlock|security|permission|authentication|парол|пин.код|код подтверж|вход в аккаунт|оплат|банк|разрешени|безопасност|биометри|разблокир")
    private val tokenLike = Regex("(?i)(bearer|api[_ -]?key|secret|access[_ -]?token)\\s*[:=]?|\\b[A-Za-z0-9_-]{24,}\\b")
    private val privateData = Regex("\\b[0-9]{6,}\\b|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val dangerous = Regex("(?iu)delete|remove|erase|reset|purchase|buy|checkout|transfer|send|submit|confirm|install|uninstall|grant|accept|agree|sign|publish|share|закрыть аккаунт|удал|стереть|сброс|купить|перевод|отправ|подтверд|установ|разреш|соглас|опубликов|подел")
    private fun safe(s: String) = s.isNotBlank() && s.length <= 140 && !tokenLike.containsMatchIn(s) &&
        !privateData.containsMatchIn(s) && s.none { it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069 }
    private fun target(n: ScreenNode): ManualClickTarget? {
        if (!n.visible || !n.clickable || !n.enabled || n.editable || !n.bounds.valid || n.className.contains("EditText", true)) return null
        val labels = listOf(n.text,n.description).filter { it.isNotBlank() }.distinct()
        if (labels.isEmpty() || labels.any { !safe(it) || dangerous.containsMatchIn(it) }) return null
        return ManualClickTarget(n.path, labels.joinToString(" / "))
    }
    fun build(pkg: String, windowId: Int, nodes: List<ScreenNode>): ScreenSnapshot? {
        if (!LaunchableApplicationPolicy.packageAllowed(pkg) || windowId < 0 || nodes.isEmpty() || nodes.size > 160) return null
        if (nodes.first().path != "root" || nodes.map { it.path }.toSet().size != nodes.size) return null
        if (nodes.any { it.packageName != pkg || it.windowId != windowId || it.password || it.sensitive ||
                    sensitive.containsMatchIn("${it.text} ${it.description} ${it.className} ${it.resourceId}") ||
                    it.text.length > 4096 || it.description.length > 4096 }) return null
        val md = MessageDigest.getInstance("SHA-256")
        fun add(s: String) {
            val b=s.toByteArray(Charsets.UTF_8)
            md.update(java.nio.ByteBuffer.allocate(4).putInt(b.size).array()); md.update(b)
        }
        // Length-delimited hash of entire traversed tree, including omitted labels and state.
        add(pkg); add(windowId.toString())
        nodes.forEach { n ->
            listOf(n.path,n.windowId,n.packageName,n.className,n.resourceId,n.text,n.description,n.bounds,
                n.visible,n.clickable,n.enabled,n.editable,n.password,n.sensitive,n.selected,n.checked,n.childCount)
                .forEach { add(it.toString()) }
        }
        val lines=nodes.asSequence().filter { it.visible && !it.editable && !it.className.contains("EditText",true) }
            .flatMap { sequenceOf(it.text,it.description).distinct() }.filter(::safe).take(30).toList()
        val targets=nodes.mapNotNull(::target).take(30)
        return ScreenSnapshot(pkg,windowId,md.digest().joinToString("") { "%02x".format(it) },lines,targets)
    }
}
internal data class ClickPermit(val snapshot: ScreenSnapshot, val target: ManualClickTarget, val expiry: Long)
internal class ManualClickGate(private val now: ()->Long) {
    private data class Review(val id: String,val snapshot: ScreenSnapshot,val expires: Long)
    private var review: Review? = null
    private var armed: ClickPermit? = null
    fun review(snapshot: ScreenSnapshot, expires: Long = now()+120_000L): String {
        clear()
        val id=UUID.randomUUID().toString()
        review=Review(id,snapshot,expires)
        return id
    }
    fun arm(pkg: String,id: String,targetId: String): Boolean {
        val r=review
        clear()
        if (r==null || r.id!=id || r.snapshot.packageName!=pkg || now()>=r.expires) return false
        val target=r.snapshot.targets.singleOrNull { it.id==targetId } ?: return false
        armed=ClickPermit(r.snapshot,target,minOf(r.expires,now()+30_000L))
        return true
    }
    fun take(): ClickPermit? {
        val p=armed
        clear()
        return p?.takeIf { now()<it.expiry }
    }
    fun accepts(p: ClickPermit,fresh: ScreenSnapshot?): Boolean =
        now()<p.expiry && fresh!=null && fresh.packageName==p.snapshot.packageName &&
            fresh.windowId==p.snapshot.windowId && fresh.digest==p.snapshot.digest &&
            fresh.targets.singleOrNull { it.id==p.target.id }==p.target
    fun clear(){ review=null;armed=null }
}
