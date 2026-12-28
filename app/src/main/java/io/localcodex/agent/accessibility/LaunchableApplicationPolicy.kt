package io.localcodex.agent.accessibility

/** Platform-independent identity of a launcher entry. Not an executable model capability. */
data class LaunchableApplication(val packageName:String,val activityName:String,val label:String)

/** Conservative initial user-navigation policy. Name-based screening cannot prove app content safe. */
object LaunchableApplicationPolicy {
    private val packagePattern=Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val classPattern=Regex("[A-Za-z_$][A-Za-z0-9_$.]*")
    private val blockedPackage=Regex("(?i)(^android\\.|systemui|settings|packageinstaller|permissioncontroller|keyguard|launcher|bank|wallet|pay|authenticator|password|security|credential|vending|finance)")
    private val blockedLabel=Regex("(?iu)(bank|wallet|payment|authenticator|password|security|credential|finance|банк|кошел|оплат|парол|безопас)")
    fun packageAllowed(pkg:String):Boolean = pkg.length in 3..255 && packagePattern.matches(pkg) && !blockedPackage.containsMatchIn(pkg)
    fun allowed(app:LaunchableApplication,ownPackage:String):Boolean =
        app.packageName!=ownPackage && packageAllowed(app.packageName) &&
        app.activityName.length in 3..255 && classPattern.matches(app.activityName) && app.activityName.contains('.') &&
        app.label.length in 1..160 && app.label.none { it.isISOControl() || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069 } &&
        !blockedLabel.containsMatchIn(app.label)
    fun filtered(candidates:Iterable<LaunchableApplication>,ownPackage:String):List<LaunchableApplication> =
        candidates.filter {allowed(it,ownPackage)}.distinctBy {it.packageName to it.activityName}
            .sortedWith(compareBy<LaunchableApplication,String>(String.CASE_INSENSITIVE_ORDER){it.label}.thenBy{it.packageName}.thenBy{it.activityName}).take(100)
    fun reselect(selected:LaunchableApplication,fresh:Iterable<LaunchableApplication>,ownPackage:String):LaunchableApplication? =
        filtered(fresh,ownPackage).singleOrNull { it==selected }
}
