package com.antidoomscroller.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.antidoomscroller.AppGraph
import com.antidoomscroller.model.Role
import com.antidoomscroller.model.SessionState

@Composable
fun AntiDoomApp(
    pendingRequest: Pair<String, String>?,
    onRequestConsumed: () -> Unit,
) {
    AntiDoomTheme {
        val repo = AppGraph.repository
        val session by repo.session.collectAsStateWithLifecycle()
        val household by repo.household.collectAsStateWithLifecycle()
        val role by repo.role.collectAsStateWithLifecycle()
        val limits by repo.limits.collectAsStateWithLifecycle()
        val requests by repo.requests.collectAsStateWithLifecycle()
        val grants by repo.grants.collectAsStateWithLifecycle()
        val usageDocs by repo.usageDocs.collectAsStateWithLifecycle()
        val deviceHealth by repo.deviceHealth.collectAsStateWithLifecycle()
        val syncNotice by repo.syncNotice.collectAsStateWithLifecycle()

        when (val current = session) {
            SessionState.Loading -> LoadingScreen()
            is SessionState.SignedOut -> AuthScreen(
                firebaseReady = current.firebaseReady,
                notice = current.notice,
            )
            is SessionState.SignedIn -> {
                val home = household
                val currentRole = role
                when {
                    home == null || currentRole == null -> HouseholdSetupScreen(
                        userName = current.name,
                        initialNotice = syncNotice,
                    )
                    !home.bothJoined -> {
                        // Tick periodically so the invite expiry notice stays fresh.
                        val tick = rememberNow(30_000L).value
                        @Suppress("UNUSED_VARIABLE")
                        val unusedTick = tick
                        WaitingForPartnerScreen(
                            household = home,
                            role = currentRole,
                            nowMs = AppGraph.clock.nowMs(),
                        )
                    }
                    currentRole == Role.FOCUS -> FocusHome(
                        repo = repo,
                        session = current,
                        household = home,
                        limits = limits,
                        requests = requests,
                        syncNotice = syncNotice,
                        pendingRequest = pendingRequest,
                        onRequestConsumed = onRequestConsumed,
                    )
                    else -> PartnerHome(
                        repo = repo,
                        session = current,
                        household = home,
                        limits = limits,
                        requests = requests,
                        grants = grants,
                        usageDocs = usageDocs,
                        deviceHealth = deviceHealth,
                        syncNotice = syncNotice,
                    )
                }
            }
        }
    }
}

@Composable
private fun LoadingScreen() {
    ScreenBackground {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BrandMark(54.dp)
            Spacer(Modifier.height(18.dp))
            Text(
                text = "AntiDoomscroller",
                style = MaterialTheme.typography.titleLarge,
                color = TextPrimary,
            )
            Spacer(Modifier.height(16.dp))
            CircularProgressIndicator(
                modifier = Modifier.size(22.dp),
                color = Accent,
                strokeWidth = 2.dp,
            )
        }
    }
}
