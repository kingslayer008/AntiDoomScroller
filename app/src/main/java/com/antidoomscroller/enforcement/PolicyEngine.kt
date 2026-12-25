package com.antidoomscroller.enforcement

import com.antidoomscroller.model.CachedGrant
import com.antidoomscroller.model.GRANT_REST_OF_DAY
import java.time.Instant
import java.time.ZoneId

/**
 * Pure daily-limit rules. The same rules drive blocking, partner usage views and unit tests.
 *
 * Grants are additive top-ups on top of today's base limit, but only when the grant's cap epoch
 * matches the app's current limit epoch. When the partner changes or removes a cap, the epoch
 * advances and all older top-ups for that app stop counting immediately. A "rest of day" grant
 * makes the effective allowance unlimited for that app until the next daily reset.
 */
object PolicyEngine {
    const val MINUTE_MS = 60_000L

    fun dayKey(nowMs: Long, timezone: String): String {
        val zone = try {
            ZoneId.of(timezone)
        } catch (_: Exception) {
            ZoneId.systemDefault()
        }
        return Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()
    }

    fun bonusMsFor(
        packageName: String,
        grants: List<CachedGrant>,
        dayKey: String,
        capEpoch: Int = 0,
    ): Long {
        var bonus = 0L
        for (grant in grants) {
            if (grant.packageName != packageName || grant.dayKey != dayKey || grant.capEpoch != capEpoch) continue
            if (grant.grantMinutes == GRANT_REST_OF_DAY) return Long.MAX_VALUE
            if (grant.grantMinutes > 0) {
                bonus += grant.grantMinutes * MINUTE_MS
            }
        }
        return bonus
    }

    fun hasRestOfDay(
        packageName: String,
        grants: List<CachedGrant>,
        dayKey: String,
        capEpoch: Int = 0,
    ): Boolean =
        grants.any {
            it.packageName == packageName && it.dayKey == dayKey && it.capEpoch == capEpoch &&
                it.grantMinutes == GRANT_REST_OF_DAY
        }

    /** Null means unlimited for the rest of the day. */
    fun effectiveLimitMs(
        dailyLimitMinutes: Int,
        packageName: String,
        grants: List<CachedGrant>,
        dayKey: String,
        capEpoch: Int = 0,
    ): Long? {
        if (dailyLimitMinutes <= 0) return 0L
        val bonus = bonusMsFor(packageName, grants, dayKey, capEpoch)
        if (bonus == Long.MAX_VALUE) return null
        return dailyLimitMinutes * MINUTE_MS + bonus
    }

    fun isLocked(
        packageName: String,
        dailyLimitMinutes: Int,
        usedMs: Long,
        grants: List<CachedGrant>,
        dayKey: String,
        capEpoch: Int = 0,
    ): Boolean {
        if (dailyLimitMinutes <= 0) return false
        val limit = effectiveLimitMs(dailyLimitMinutes, packageName, grants, dayKey, capEpoch) ?: return false
        return usedMs >= limit
    }

    fun formatDuration(ms: Long): String {
        val totalMinutes = (ms.coerceAtLeast(0L) / MINUTE_MS)
        if (totalMinutes < 60) return "${totalMinutes}m"
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return if (minutes == 0L) "${hours}h" else "${hours}h ${minutes}m"
    }

    fun formatClock(ms: Long): String {
        val totalSeconds = (ms.coerceAtLeast(0L) / 1000L)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return "%d:%02d".format(minutes, seconds)
    }
}
