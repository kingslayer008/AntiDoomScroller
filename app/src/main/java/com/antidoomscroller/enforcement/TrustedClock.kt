package com.antidoomscroller.enforcement

import android.content.Context
import android.os.SystemClock
import android.provider.Settings

/**
 * A clock that does not trust wall-clock changes once the server has anchored it.
 *
 * While the device stays booted, time is derived from the monotonic elapsedRealtime clock.
 * After a reboot without connectivity it falls back to the wall clock, never earlier than the
 * last server anchor. Daily rollover is additionally kept monotonic by LocalStore.
 */
class TrustedClock(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("trusted_clock", Context.MODE_PRIVATE)

    @Volatile
    var serverOffsetMs: Long = 0L
        private set

    private var anchorWallMs: Long = prefs.getLong(KEY_ANCHOR_WALL, 0L)
    private var anchorElapsedMs: Long = prefs.getLong(KEY_ANCHOR_ELAPSED, 0L)
    private var anchorBoot: Int = prefs.getInt(KEY_ANCHOR_BOOT, -1)
    private var anchored: Boolean = prefs.getBoolean(KEY_ANCHORED, false)

    fun anchor(serverNowMs: Long) {
        val elapsed = SystemClock.elapsedRealtime()
        val boot = bootCount()
        anchorWallMs = serverNowMs
        anchorElapsedMs = elapsed
        anchorBoot = boot
        anchored = true
        serverOffsetMs = serverNowMs - System.currentTimeMillis()
        prefs.edit()
            .putLong(KEY_ANCHOR_WALL, anchorWallMs)
            .putLong(KEY_ANCHOR_ELAPSED, anchorElapsedMs)
            .putInt(KEY_ANCHOR_BOOT, anchorBoot)
            .putBoolean(KEY_ANCHORED, true)
            .apply()
    }

    fun nowMs(): Long {
        if (anchored && anchorBoot == bootCount()) {
            val elapsed = SystemClock.elapsedRealtime()
            return anchorWallMs + (elapsed - anchorElapsedMs).coerceAtLeast(0L)
        }
        if (anchored) {
            return maxOf(System.currentTimeMillis(), anchorWallMs)
        }
        return System.currentTimeMillis()
    }

    fun hasMonotonicAnchor(): Boolean = anchored && anchorBoot == bootCount()

    private fun bootCount(): Int = try {
        Settings.Global.getInt(appContext.contentResolver, Settings.Global.BOOT_COUNT, 0)
    } catch (_: Exception) {
        0
    }

    private companion object {
        const val KEY_ANCHOR_WALL = "anchor_wall_ms"
        const val KEY_ANCHOR_ELAPSED = "anchor_elapsed_ms"
        const val KEY_ANCHOR_BOOT = "anchor_boot"
        const val KEY_ANCHORED = "anchored"
    }
}
