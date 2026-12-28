package io.localcodex.agent.accessibility

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/** Explicit foreground user navigation only, no model access, no implicit package inference. */
class LaunchableApplications(private val activity:Activity) {
    fun list():List<LaunchableApplication> {
        val intent=Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val pm=activity.packageManager
        val entries=if(Build.VERSION.SDK_INT>=33) pm.queryIntentActivities(intent,PackageManager.ResolveInfoFlags.of(0))
            else @Suppress("DEPRECATION") pm.queryIntentActivities(intent,0)
        return LaunchableApplicationPolicy.filtered(entries.mapNotNull { item ->
            val info=item.activityInfo ?: return@mapNotNull null
            if(!info.exported || !info.enabled || !info.applicationInfo.enabled || !info.permission.isNullOrBlank()) return@mapNotNull null
            val label=runCatching {item.loadLabel(pm).toString()}.getOrNull()?.trim()?.takeIf{it.isNotBlank()} ?: return@mapNotNull null
            LaunchableApplication(info.packageName,info.name,label)
        },activity.packageName)
    }
    /** Call on the main thread only from the user's direct foreground click, not a model or background task. */
    fun launch(selected:LaunchableApplication):Boolean=runCatching {
        if(!activity.hasWindowFocus() || activity.isFinishing || activity.isDestroyed) return false
        val current=LaunchableApplicationPolicy.reselect(selected,list(),activity.packageName) ?: return false
        activity.startActivity(Intent.makeMainActivity(ComponentName(current.packageName,current.activityName)))
        true
    }.getOrDefault(false)
}
