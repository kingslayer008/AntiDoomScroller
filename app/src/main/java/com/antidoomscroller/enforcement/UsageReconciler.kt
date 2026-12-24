package com.antidoomscroller.enforcement

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context

/**
 * Best-effort answer to "which activity is in front right now?" from UsageStats events.
 *
 * Only used to recover after the AccessibilityService is re-bound (for example when Android
 * or another accessibility tool unbinds it). Without this, an app sitting underneath a block
 * overlay would stay usable after the service reconnects until the next window transition.
 */
object UsageReconciler {
    fun latestResumedPackage(context: Context, lookbackMs: Long = 60_000L): String? {
        if (!PermissionUtils.hasUsageAccess(context)) return null
        val manager = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        return try {
            val events = manager.queryEvents(now - lookbackMs, now) ?: return null
            val event = UsageEvents.Event()
            var latest: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                // 1 == MOVE_TO_FOREGROUND on API 26-28, ACTIVITY_RESUMED on API 29+.
                if (event.eventType == UsageEvents.Event.ACTIVITY_RESUMED) {
                    val pkg = event.packageName
                    if (!pkg.isNullOrBlank()) latest = pkg
                }
            }
            latest
        } catch (_: Exception) {
            null
        }
    }
}
