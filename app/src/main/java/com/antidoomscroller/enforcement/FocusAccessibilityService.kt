package com.antidoomscroller.enforcement

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.antidoomscroller.AppGraph
import com.antidoomscroller.MainActivity
import com.antidoomscroller.R
import com.antidoomscroller.model.GRANT_REST_OF_DAY

/**
 * Foreground-app sensor and overlay host.
 *
 * It only receives window-state events and package names; it does not retrieve window
 * content, read text, or inspect what is typed. The block UI itself is a full-screen
 * TYPE_ACCESSIBILITY_OVERLAY window drawn over a limited app once its allowance is spent.
 */
class FocusAccessibilityService : AccessibilityService(), OverlayHost {
    private var overlayView: View? = null
    private var overlayPackage: String? = null
    private var receiverRegistered = false

    private val mainHandler = Handler(Looper.getMainLooper())

    private var imePackagesCache: Set<String> = emptySet()
    private var imeCacheAtMs: Long = 0L
    private var lastPipPackages: Set<String> = emptySet()

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> AppGraph.controller.onScreenOff()
                Intent.ACTION_SCREEN_ON, Intent.ACTION_USER_PRESENT -> AppGraph.controller.nudge()
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        AppGraph.init(application)
        serviceInfo = serviceInfo?.apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 100
            flags = AccessibilityServiceInfo.DEFAULT or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        AppGraph.controller.attachHost(this)
        // If Android re-bound us while an app was already open, recover the foreground package;
        // otherwise the app under a previous overlay could stay usable until the next switch.
        UsageReconciler.latestResumedPackage(this, 60_000L)?.let {
            AppGraph.controller.onForegroundPackage(it)
        }
        lastPipPackages = currentPictureInPicturePackages()
        if (lastPipPackages.isNotEmpty()) AppGraph.controller.nudge()
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiverRegistered = true
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) {
            // A PiP window can enter/leave without a normal foreground-app change.
            notifyIfPictureInPictureChanged()
            return
        }
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        notifyIfPictureInPictureChanged()
        val pkg = event.packageName?.toString() ?: return
        val className = event.className?.toString().orEmpty()

        if (pkg == packageName) {
            // The block overlay's root is a plain FrameLayout (emitted with our package). Ignore
            // that one event class while the overlay exists, but treat any other own-package
            // window — the main activity, the request bottom sheet or another dialog — as our app
            // being in front so the controller removes the overlay. Relying only on the MainActivity
            // class name is not enough: when the bottom sheet is the focused window after an overlay
            // tap, the activity's own window may not emit a fresh event.
            val isBlockOverlayWindow = overlayView != null && className == "android.widget.FrameLayout"
            if (!isBlockOverlayWindow) {
                AppGraph.controller.onForegroundPackage(pkg)
            }
            return
        }

        if (isImePackage(pkg)) return

        // System UI (notification shade, recents, volume dialog) can draw above or below the
        // overlay. Do not treat it as "the limited app was closed", otherwise pulling the shade
        // would become a bypass.
        if (overlayView != null && (pkg == SYSTEM_UI || pkg == "com.android.permissioncontroller")) {
            return
        }

        AppGraph.controller.onForegroundPackage(pkg)
    }

    override fun onInterrupt() = Unit

    override fun currentPictureInPicturePackages(): Set<String> {
        val result = mutableSetOf<String>()
        try {
            for (window in windows.orEmpty()) {
                if (!window.isInPictureInPictureMode) continue
                val root = window.root ?: continue
                try {
                    root.packageName?.toString()?.takeIf { it.isNotBlank() }?.let { result += it }
                } finally {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            }
        } catch (_: Exception) {
            // Window list can disappear mid-query; polling/events recover on the next pass.
        }
        return result
    }

    override fun blockPictureInPicture(packageName: String): Boolean {
        try {
            for (window in windows.orEmpty()) {
                if (!window.isInPictureInPictureMode) continue
                val root = window.root ?: continue
                try {
                    if (root.packageName?.toString() != packageName) continue
                    // Android exposes ACTION_DISMISS on the PiP window root. It closes PiP even
                    // when another app owns the foreground. Expanding to fullscreen is the
                    // fallback: the app then hits the normal full-screen block overlay.
                    if (root.performAction(AccessibilityNodeInfo.ACTION_DISMISS)) return true
                    if (root.performAction(AccessibilityNodeInfo.ACTION_EXPAND)) return true
                } finally {
                    @Suppress("DEPRECATION")
                    root.recycle()
                }
            }
        } catch (_: Exception) {
            // Retry on the next enforcement tick.
        }
        return false
    }

    private fun notifyIfPictureInPictureChanged() {
        val nowPip = currentPictureInPicturePackages()
        if (nowPip != lastPipPackages) {
            lastPipPackages = nowPip
            AppGraph.controller.nudge()
        }
    }

    override fun onDestroy() {
        hideBlockOverlay()
        if (receiverRegistered) {
            try {
                unregisterReceiver(screenReceiver)
            } catch (_: Exception) {
                // already gone
            }
            receiverRegistered = false
        }
        AppGraph.controller.detachHost(this)
        super.onDestroy()
    }

    override fun showBlockOverlay(info: BlockInfo) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { showBlockOverlay(info) }
            return
        }
        val existing = overlayView
        if (existing != null && overlayPackage == info.packageName) {
            bindOverlayText(existing, info)
            return
        }
        hideBlockOverlay()

        val root = LayoutInflater.from(this).inflate(R.layout.view_block_overlay, null)
        bindOverlayText(root, info)
        applySystemBarInsets(root)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            title = "AntiDoomscroller block screen"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }

        val requestButton = root.findViewById<TextView>(R.id.overlayRequestButton)
        val homeButton = root.findViewById<TextView>(R.id.overlayHomeButton)
        requestButton.setOnClickListener {
            AppGraph.controller.launchRequestFromOverlay(info.packageName, info.appLabel)
        }
        homeButton.setOnClickListener {
            val wentHome = performGlobalAction(GLOBAL_ACTION_HOME)
            if (wentHome) {
                AppGraph.controller.onHomeFromOverlay()
            }
        }
        root.isFocusableInTouchMode = true
        root.requestFocus()
        root.setOnKeyListener { _, keyCode, keyEvent ->
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                // Swallow Back so the limited app underneath cannot be revealed by it.
                true
            } else {
                keyEvent.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_HOME
            }
        }

        try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            wm.addView(root, params)
            overlayView = root
            overlayPackage = info.packageName
        } catch (_: Exception) {
            overlayView = null
            overlayPackage = null
        }
    }

    override fun hideBlockOverlay() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainHandler.post { hideBlockOverlay() }
            return
        }
        val view = overlayView ?: return
        overlayView = null
        overlayPackage = null
        try {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeViewImmediate(view)
        } catch (_: Exception) {
            // window already detached by the system
        }
    }

    override fun launchRequestScreen(packageName: String, appLabel: String) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_REQUEST_PACKAGE, packageName)
            putExtra(MainActivity.EXTRA_REQUEST_LABEL, appLabel)
        }
        try {
            startActivity(intent)
        } catch (_: Exception) {
            // If a vendor ROM blocks the background start, the overlay stays usable:
            // the user can press Home and open AntiDoomscroller themselves.
        }
    }

    private fun bindOverlayText(root: View, info: BlockInfo) {
        val appName = info.appLabel.ifBlank { "This app" }
        root.findViewById<TextView>(R.id.overlayAppName).text = appName
        root.findViewById<TextView>(R.id.overlayUsage).text =
            "You've used today's allowance of ${PolicyEngine.formatDuration(info.limitMs)}."
        root.findViewById<TextView>(R.id.overlaySummary).text =
            "${PolicyEngine.formatDuration(info.usedMs)} used of ${PolicyEngine.formatDuration(info.limitMs)} allowed today."
        val partner = info.partnerName.ifBlank { "your partner" }
        root.findViewById<TextView>(R.id.overlayPartner).text =
            "Only $partner can unlock more time. They can send a one-time code or unlock it remotely from their app."
        root.findViewById<TextView>(R.id.overlayRequestButton).text = "Ask $partner for more time"
    }

    private fun applySystemBarInsets(root: View) {
        root.setOnApplyWindowInsetsListener { view, insets ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
                )
                view.setPadding(0, bars.top, 0, bars.bottom)
            } else {
                @Suppress("DEPRECATION")
                view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
            }
            insets
        }
        root.requestApplyInsets()
    }

    private fun isImePackage(pkg: String): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - imeCacheAtMs > IME_CACHE_MS) {
            imeCacheAtMs = now
            val result = mutableSetOf<String>()
            try {
                val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                imm.enabledInputMethodList.forEach { info ->
                    info.packageName?.let { result += it }
                }
                Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
                    ?.substringBefore('/')
                    ?.takeIf { it.isNotBlank() }
                    ?.let { result += it }
            } catch (_: Exception) {
                // best effort
            }
            imePackagesCache = result
        }
        return pkg in imePackagesCache
    }

    private companion object {
        const val SYSTEM_UI = "com.android.systemui"
        const val IME_CACHE_MS = 15_000L
    }
}
