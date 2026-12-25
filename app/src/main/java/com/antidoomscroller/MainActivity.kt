package com.antidoomscroller

import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.antidoomscroller.messaging.ensureUnlockChannel
import com.antidoomscroller.ui.AntiDoomApp

class MainActivity : ComponentActivity() {
    private var pendingRequest by mutableStateOf<Pair<String, String>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppGraph.init(application)
        ensureUnlockChannel(this)
        // App-wide privacy and anti-tapjacking hardening:
        // - FLAG_SECURE blocks screenshots, screen recording and recents thumbnails of household data/codes.
        // - filterTouchesWhenObscured rejects touches while another window is drawn over this app.
        // - hideOverlayWindows (Android 12+) hides untrusted overlay windows over sensitive actions.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.decorView.filterTouchesWhenObscured = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                window.setHideOverlayWindows(true)
            } catch (_: SecurityException) {
                // HIDE_OVERLAY_WINDOWS is a normal permission declared in the manifest; if an OEM
                // refuses it, FLAG_SECURE + filterTouchesWhenObscured still apply.
            }
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
        )
        readRequestIntent(intent)
        setContent {
            AntiDoomApp(
                pendingRequest = pendingRequest,
                onRequestConsumed = { pendingRequest = null },
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readRequestIntent(intent)
    }

    private fun readRequestIntent(intent: Intent?) {
        val pkg = intent?.getStringExtra(EXTRA_REQUEST_PACKAGE) ?: return
        val label = intent.getStringExtra(EXTRA_REQUEST_LABEL).orEmpty()
        pendingRequest = pkg to label
        intent.removeExtra(EXTRA_REQUEST_PACKAGE)
        intent.removeExtra(EXTRA_REQUEST_LABEL)
    }

    companion object {
        const val EXTRA_REQUEST_PACKAGE = "request_package"
        const val EXTRA_REQUEST_LABEL = "request_label"
    }
}
