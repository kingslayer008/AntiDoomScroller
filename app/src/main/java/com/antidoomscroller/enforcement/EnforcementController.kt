package com.antidoomscroller.enforcement

import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import com.antidoomscroller.data.LocalStore
import com.antidoomscroller.model.AppLimit
import com.antidoomscroller.model.ENGINE_OVERLAY
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

data class BlockInfo(
    val packageName: String,
    val appLabel: String,
    val usedMs: Long,
    val limitMs: Long,
    val partnerName: String,
    val engine: String = ENGINE_OVERLAY,
)

interface OverlayHost {
    fun showBlockOverlay(info: BlockInfo)
    fun hideBlockOverlay()
    fun launchRequestScreen(packageName: String, appLabel: String)
    fun currentPictureInPicturePackages(): Set<String>
    fun blockPictureInPicture(packageName: String): Boolean
}

/**
 * The on-device enforcement loop. It lives in the application process so both the
 * accessibility service and the main activity see exactly the same state.
 *
 * - Overlay engine: blocks a limited app while it is in the foreground after its allowance is used.
 * - Managed engine (Device Owner): suspends every limited app whose allowance is used, even if
 *   it is not currently open, then un-suspends it when a grant or the daily reset arrives.
 */
class EnforcementController(
    context: Context,
    private val store: LocalStore,
    private val clock: TrustedClock,
) {
    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val powerManager = appContext.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val keyguardManager = appContext.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager

    private var host: OverlayHost? = null
    private var foregroundPackage: String? = null
    private var overlayPackage: String? = null
    private var overlayAttached = false
    private var lastAccountedPackage: String? = null
    private var lastTickElapsedMs: Long = SystemClock.elapsedRealtime()
    private var lastReconcileElapsedMs: Long = 0L
    private var lastUninstallGuard: Boolean? = null

    fun start() {
        scope.launch {
            while (isActive) {
                try {
                    tick()
                } catch (e: Exception) {
                    // Never let one bad tick kill enforcement.
                    Log.e(TAG, "enforcement tick failed", e)
                }
                delay(TICK_MS)
            }
        }
    }

    /** Called from the accessibility service once it is connected. */
    fun attachHost(newHost: OverlayHost) {
        host = newHost
        overlayAttached = false
        overlayPackage = null
        foregroundPackage = null
        lastAccountedPackage = null
        lastTickElapsedMs = SystemClock.elapsedRealtime()
    }

    fun detachHost(oldHost: OverlayHost) {
        if (host === oldHost) {
            host = null
            overlayAttached = false
            overlayPackage = null
            foregroundPackage = null
            lastAccountedPackage = null
        }
    }

    fun onForegroundPackage(packageName: String?) {
        if (foregroundPackage == packageName) return
        foregroundPackage = packageName
        // Do not charge the interval spent in the previous app to the new one.
        lastTickElapsedMs = SystemClock.elapsedRealtime()
        if (overlayAttached && overlayPackage != packageName) {
            hideOverlay()
        }
    }

    /** Hide the overlay for the lock screen without forgetting which app is underneath. */
    fun onScreenOff() {
        hideOverlay()
        lastAccountedPackage = null
        store.flushUsage()
    }

    /** Called after GLOBAL_ACTION_HOME succeeds from the block screen. */
    fun onHomeFromOverlay() {
        lastAccountedPackage = null
        foregroundPackage = null
        hideOverlay()
    }

    fun launchRequestFromOverlay(packageName: String, appLabel: String) {
        host?.launchRequestScreen(packageName, appLabel)
    }

    fun nudge() {
        scope.launch {
            try {
                tick()
            } catch (e: Exception) {
                Log.e(TAG, "enforcement tick failed", e)
            }
        }
    }

    private fun tick() {
        val elapsed = SystemClock.elapsedRealtime()
        val deltaMs = (elapsed - lastTickElapsedMs).coerceIn(0L, MAX_TICK_DELTA_MS)
        lastTickElapsedMs = elapsed

        val policy = store.policy.value
        if (policy == null || !policy.isFocusDevice) {
            hideOverlay()
            lastAccountedPackage = null
            if (policy == null) {
                releaseAllSuspended()
            } else {
                clearStaleSuspensionWithoutOwner()
                lastUninstallGuard = null
            }
            return
        }

        // Demo mode always uses the non-destructive overlay engine, even on a provisioned phone.
        val managed = !policy.demo && DeviceOwnerManager.isDeviceOwner(appContext)
        val interactive = powerManager.isInteractive && !keyguardManager.isDeviceLocked
        if (!interactive) {
            hideOverlay()
            lastAccountedPackage = null
            store.flushUsage()
        }

        val dayKey = store.ensureDay(PolicyEngine.dayKey(clock.nowMs(), policy.timezone))
        val grants = store.grants.value
        val activeLimits = policy.limits.filter { it.active }
        val limitByPackage = activeLimits.associateBy { it.packageName }

        // Defensive recovery: if window events stopped arriving (service re-bind, vendor ROM quirk)
        // and we don't know the foreground package, ask UsageStats for the most recent activity.
        if (interactive && foregroundPackage == null && host != null && activeLimits.isNotEmpty() &&
            elapsed - lastReconcileElapsedMs >= RECONCILE_INTERVAL_MS
        ) {
            lastReconcileElapsedMs = elapsed
            UsageReconciler.latestResumedPackage(appContext, 10 * 60_000L)?.let { recovered ->
                onForegroundPackage(recovered)
            }
        }

        val fg = foregroundPackage
        val fgLimit = fg?.let { limitByPackage[it] }
        val pipPackages = host?.currentPictureInPicturePackages().orEmpty()
        val pipLimits = pipPackages.mapNotNull { limitByPackage[it] }.distinctBy { it.packageName }

        if (!interactive) {
            // Still reconcile managed suspensions below, but do not count usage or show UI.
            lastAccountedPackage = null
        } else {
            // Foreground time is charged to the foreground limit unless our block screen is up.
            val foregroundCharged = fg != null && fgLimit != null &&
                !(overlayAttached && overlayPackage == fg)
            if (foregroundCharged) {
                if (lastAccountedPackage == fg && deltaMs > 0L) {
                    store.addUsage(fg, deltaMs, clock.nowMs())
                }
                lastAccountedPackage = fg
            } else {
                lastAccountedPackage = null
            }
            // A PiP window keeps the limited app visible while another app is in the foreground,
            // so it must keep consuming allowance instead of becoming an unlimited bypass.
            if (deltaMs > 0L && pipLimits.isNotEmpty()) {
                val now = clock.nowMs()
                for (limit in pipLimits) {
                    if (limit.packageName != fg) {
                        store.addUsage(limit.packageName, deltaMs, now)
                    }
                }
            }
        }

        val usage = store.usage.value.apps
        fun usedFor(limit: AppLimit): Long = usage[limit.packageName] ?: 0L
        fun lockedNow(limit: AppLimit): Boolean = PolicyEngine.isLocked(
            packageName = limit.packageName,
            dailyLimitMinutes = limit.dailyLimitMinutes,
            usedMs = usedFor(limit),
            grants = grants,
            dayKey = dayKey,
            capEpoch = limit.capEpoch,
        )

        if (managed) {
            applyManagedSuspensions(activeLimits, ::lockedNow)
        } else {
            clearStaleSuspensionWithoutOwner()
        }

        // A limited app's PiP window is closed as soon as its cap is reached, even while
        // another app is in the foreground or the screen is locked. Managed mode also does
        // this in case suspension did not tear down the pinned task immediately.
        host?.let { activeHost ->
            for (limit in pipLimits) {
                if (lockedNow(limit)) {
                    activeHost.blockPictureInPicture(limit.packageName)
                }
            }
        }

        if (!interactive) {
            hideOverlay()
            return
        }

        if (fg == null || fgLimit == null) {
            hideOverlay()
            return
        }
        if (!lockedNow(fgLimit)) {
            hideOverlay()
            return
        }

        if (managed && store.suspended.value.contains(fgLimit.packageName)) {
            hideOverlay()
            lastAccountedPackage = null
            return
        }

        // Overlay path, also the fallback if Device Owner suspension could not be applied.
        val usedMs = usedFor(fgLimit)
        val limitMs = PolicyEngine.effectiveLimitMs(
            fgLimit.dailyLimitMinutes,
            fgLimit.packageName,
            grants,
            dayKey,
            fgLimit.capEpoch,
        ) ?: return
        val info = BlockInfo(
            packageName = fgLimit.packageName,
            appLabel = fgLimit.appLabel.ifBlank { fgLimit.packageName },
            usedMs = usedMs,
            limitMs = limitMs,
            partnerName = policy.partnerName.ifBlank { "your partner" },
            engine = ENGINE_OVERLAY,
        )
        if (!overlayAttached || overlayPackage != fgLimit.packageName) {
            val overlayHost = host
            if (overlayHost != null) {
                overlayHost.showBlockOverlay(info)
                overlayAttached = true
                overlayPackage = fgLimit.packageName
                lastAccountedPackage = null
                store.flushUsage()
            }
        }
    }

    private fun applyManagedSuspensions(
        activeLimits: List<AppLimit>,
        lockedNow: (AppLimit) -> Boolean,
    ) {
        val current = store.suspended.value
        val desired = activeLimits.filter(lockedNow).map { it.packageName }.toSet()
        var updated = current
        for (pkg in desired - current) {
            if (DeviceOwnerManager.setSuspended(appContext, pkg, true)) {
                updated = updated + pkg
            }
        }
        for (pkg in current - desired) {
            if (DeviceOwnerManager.setSuspended(appContext, pkg, false)) {
                updated = updated - pkg
            }
        }
        if (updated != current) store.setSuspended(updated)

        val guard = activeLimits.isNotEmpty()
        if (lastUninstallGuard != guard) {
            lastUninstallGuard = guard
            DeviceOwnerManager.setUninstallBlocked(appContext, guard)
        }
    }

    private fun releaseAllSuspended() {
        val suspended = store.suspended.value
        if (suspended.isEmpty()) {
            lastUninstallGuard = null
            return
        }
        val managed = DeviceOwnerManager.isDeviceOwner(appContext)
        var remaining = suspended
        if (managed) {
            for (pkg in suspended) {
                if (DeviceOwnerManager.setSuspended(appContext, pkg, false)) {
                    remaining = remaining - pkg
                }
            }
            if (lastUninstallGuard != false) {
                lastUninstallGuard = false
                DeviceOwnerManager.setUninstallBlocked(appContext, false)
            }
        } else {
            remaining = emptySet()
        }
        store.setSuspended(remaining)
    }

    private fun clearStaleSuspensionWithoutOwner() {
        if (store.suspended.value.isNotEmpty() && !DeviceOwnerManager.isDeviceOwner(appContext)) {
            store.setSuspended(emptySet())
        }
        if (lastUninstallGuard == true) lastUninstallGuard = false
    }

    private fun hideOverlay() {
        if (overlayAttached) {
            host?.hideBlockOverlay()
        }
        overlayAttached = false
        overlayPackage = null
    }

    companion object {
        private const val TAG = "FocusEnforce"
        private const val TICK_MS = 500L
        private const val MAX_TICK_DELTA_MS = 1_500L
        private const val RECONCILE_INTERVAL_MS = 1_500L
    }
}
