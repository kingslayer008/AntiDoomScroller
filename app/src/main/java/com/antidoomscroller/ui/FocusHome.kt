@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.antidoomscroller.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.antidoomscroller.AppGraph
import com.antidoomscroller.data.AppRepository
import com.antidoomscroller.enforcement.DeviceOwnerManager
import com.antidoomscroller.enforcement.PermissionSnapshot
import com.antidoomscroller.enforcement.PermissionUtils
import com.antidoomscroller.enforcement.PolicyEngine
import com.antidoomscroller.model.AppLimit
import com.antidoomscroller.model.CachedGrant
import com.antidoomscroller.model.DeviceHealth
import com.antidoomscroller.model.Household
import com.antidoomscroller.model.RequestStatus
import com.antidoomscroller.model.Role
import com.antidoomscroller.model.SessionState
import com.antidoomscroller.model.UnlockRequest
import com.antidoomscroller.model.grantLabel
import com.antidoomscroller.model.roleLabel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class FocusTab(val label: String, val icon: ImageVector) {
    TODAY("Today", Icons.Outlined.Home),
    REQUESTS("Requests", Icons.Outlined.List),
    SETTINGS("Protection", Icons.Outlined.Settings),
}

data class LimitUi(
    val limit: AppLimit,
    val usedMs: Long,
    val effectiveLimitMs: Long?,
    val bonusMs: Long,
    val locked: Boolean,
    val restOfDay: Boolean,
)

fun computeLimitUi(
    limit: AppLimit,
    usedMap: Map<String, Long>,
    grants: List<CachedGrant>,
    dayKey: String,
): LimitUi {
    val used = usedMap[limit.packageName] ?: 0L
    val effective = PolicyEngine.effectiveLimitMs(
        limit.dailyLimitMinutes,
        limit.packageName,
        grants,
        dayKey,
        limit.capEpoch,
    )
    val rawBonus = PolicyEngine.bonusMsFor(limit.packageName, grants, dayKey, limit.capEpoch)
    val locked = PolicyEngine.isLocked(
        limit.packageName,
        limit.dailyLimitMinutes,
        used,
        grants,
        dayKey,
        limit.capEpoch,
    )
    return LimitUi(
        limit = limit,
        usedMs = used,
        effectiveLimitMs = effective,
        bonusMs = if (rawBonus == Long.MAX_VALUE) 0L else rawBonus,
        locked = locked,
        restOfDay = effective == null,
    )
}

@Composable
fun FocusHome(
    repo: AppRepository,
    session: SessionState.SignedIn,
    household: Household,
    limits: List<AppLimit>,
    requests: List<UnlockRequest>,
    syncNotice: String?,
    pendingRequest: Pair<String, String>?,
    onRequestConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val usage by AppGraph.store.usage.collectAsState()
    val cachedGrants by AppGraph.store.grants.collectAsState()
    var snapshot by remember { mutableStateOf(PermissionUtils.snapshot(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) snapshot = PermissionUtils.snapshot(context)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var tab by rememberSaveable { mutableStateOf(FocusTab.TODAY.name) }
    val currentTab = runCatching { FocusTab.valueOf(tab) }.getOrDefault(FocusTab.TODAY)
    var requestTarget by remember { mutableStateOf<Pair<String, String>?>(null) }
    var showAppPicker by remember { mutableStateOf(false) }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(snackbarMessage) {
        val message = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(message)
        snackbarMessage = null
    }

    LaunchedEffect(pendingRequest) {
        val target = pendingRequest ?: return@LaunchedEffect
        requestTarget = target
        tab = FocusTab.REQUESTS.name
        onRequestConsumed()
    }

    val wallTick = rememberNow(1_000L).value
    val nowMs = AppGraph.clock.nowMs()
    val todayKey = PolicyEngine.dayKey(nowMs, household.timezone)
    val usedMap = if (usage.dayKey == todayKey) usage.apps else emptyMap()
    val activeLimits = limits.filter { it.active }
    val waitingLimits = limits.filter { !it.active }
    val uiLimits = activeLimits.map { computeLimitUi(it, usedMap, cachedGrants, todayKey) }
    val openRequests = requests.filter { it.effectiveStatus(nowMs).isOpen }
    val openByPackage = openRequests.associateBy { it.packageName }
    val partnerName = household.partnerDisplayName
    val isDemo = session.isDemo
    val locked = uiLimits.filter { it.locked }
    val message: (String) -> Unit = { snackbarMessage = it }

    val requestSheetTarget = requestTarget
    val requestSheetLimit = requestSheetTarget?.let { target ->
        activeLimits.firstOrNull { it.packageName == target.first }
    }

    ScreenBackground {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                NavigationBar(containerColor = Surface1, tonalElevation = 0.dp) {
                    FocusTab.entries.forEach { item ->
                        NavigationBarItem(
                            selected = currentTab == item,
                            onClick = { tab = item.name },
                            icon = {
                                if (item == FocusTab.REQUESTS && openRequests.isNotEmpty()) {
                                    BadgedBox(badge = {
                                        Badge(containerColor = Danger, contentColor = Ink) {
                                            Text(openRequests.size.coerceAtMost(9).toString())
                                        }
                                    }) {
                                        Icon(item.icon, contentDescription = item.label)
                                    }
                                } else {
                                    Icon(item.icon, contentDescription = item.label)
                                }
                            },
                            label = { Text(item.label) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = AccentInk,
                                selectedTextColor = Accent,
                                indicatorColor = Accent,
                                unselectedIconColor = TextMuted,
                                unselectedTextColor = TextMuted,
                            ),
                        )
                    }
                }
            },
        ) { inner ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = inner.calculateBottomPadding())
                    .statusBarsPadding(),
            ) {
                when (currentTab) {
                    FocusTab.TODAY -> FocusTodayTab(
                        sessionName = session.name,
                        household = household,
                        isDemo = isDemo,
                        uiLimits = uiLimits,
                        waiting = waitingLimits,
                        openByPackage = openByPackage,
                        snapshot = snapshot,
                        syncNotice = syncNotice,
                        nowMs = nowMs,
                        wallNowMs = wallTick,
                        onSwitchDemoRole = { scope.launch { repo.switchDemoRole(Role.PARTNER) } },
                        onRequest = { pkg, label -> requestTarget = pkg to label },
                        onAddApps = { showAppPicker = true },
                        onOpenSetup = { tab = FocusTab.SETTINGS.name },
                        onRemoveWaiting = { pkg ->
                            scope.launch {
                                repo.removeProposedApp(pkg)
                                    .onSuccess { message("Removed from your proposals") }
                                    .onFailure { message(it.message ?: "Could not remove that app.") }
                            }
                        },
                        onCancelRequest = { req ->
                            scope.launch {
                                repo.cancelRequest(req.id).onSuccess { message("Request cancelled") }
                                    .onFailure { message(it.message ?: "Could not cancel the request.") }
                            }
                        },
                        onMessage = message,
                    )
                    FocusTab.REQUESTS -> FocusRequestsTab(
                        household = household,
                        isDemo = isDemo,
                        requests = requests,
                        lockedCount = locked.size,
                        openCount = openRequests.size,
                        nowMs = nowMs,
                        wallNowMs = wallTick,
                        onSwitchDemoRole = { scope.launch { repo.switchDemoRole(Role.PARTNER) } },
                        onRequest = { pkg, label -> requestTarget = pkg to label },
                        onCancelRequest = { req ->
                            scope.launch {
                                repo.cancelRequest(req.id).onSuccess { message("Request cancelled") }
                                    .onFailure { message(it.message ?: "Could not cancel the request.") }
                            }
                        },
                        onMessage = message,
                    )
                    FocusTab.SETTINGS -> FocusSettingsTab(
                        household = household,
                        role = Role.FOCUS,
                        isDemo = isDemo,
                        snapshot = snapshot,
                        syncNotice = syncNotice,
                        onRefreshPermissions = { snapshot = PermissionUtils.snapshot(context) },
                        onSwitchDemoRole = { scope.launch { repo.switchDemoRole(Role.PARTNER) } },
                        onSignOut = {
                            scope.launch {
                                repo.signOut().onFailure {
                                    message(it.message ?: "Could not sign out right now.")
                                }
                            }
                        },
                        onMessage = message,
                    )
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 86.dp),
        ) { data ->
            Snackbar(
                containerColor = Surface3,
                contentColor = TextPrimary,
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(data.visuals.message, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    if (requestSheetTarget != null && requestSheetLimit != null) {
        val info = computeLimitUi(requestSheetLimit, usedMap, cachedGrants, todayKey)
        RequestUnlockSheet(
            packageName = requestSheetLimit.packageName,
            appLabel = requestSheetLimit.appLabel,
            usedMs = info.usedMs,
            limitMs = info.effectiveLimitMs,
            partnerName = partnerName,
            onDismiss = { requestTarget = null },
            onSubmitted = { _, _ ->
                requestTarget = null
                tab = FocusTab.REQUESTS.name
                message("Request sent to $partnerName")
            },
        )
    }

    if (showAppPicker) {
        AppPickerSheet(
            alreadyAdded = limits.map { it.packageName }.toSet(),
            onAdd = { app ->
                val result = repo.proposeApp(app.packageName, app.label, 60)
                result.fold(
                    onSuccess = { message("${app.label} added — waiting for $partnerName to set the limit") },
                    onFailure = { message(it.message ?: "Could not add that app.") },
                )
                result
            },
            onDismiss = { showAppPicker = false },
        )
    }
}

@Composable
private fun DemoRoleStrip(role: Role, isDemo: Boolean, onSwitch: () -> Unit) {
    if (!isDemo) return
    NoticeBanner(
        text = if (role == Role.FOCUS) {
            "Demo mode · You're the Focus user. Switch to Partner to set limits, generate codes, or unlock remotely."
        } else {
            "Demo mode · You're the Partner. Switch to Focus user to request time or redeem a code."
        },
        tone = Sky,
        actionLabel = "SWITCH",
        onAction = onSwitch,
        modifier = Modifier.padding(bottom = 12.dp),
    )
}

@Composable
private fun FocusTodayTab(
    sessionName: String,
    household: Household,
    isDemo: Boolean,
    uiLimits: List<LimitUi>,
    waiting: List<AppLimit>,
    openByPackage: Map<String, UnlockRequest>,
    snapshot: PermissionSnapshot,
    syncNotice: String?,
    nowMs: Long,
    wallNowMs: Long,
    onSwitchDemoRole: () -> Unit,
    onRequest: (String, String) -> Unit,
    onAddApps: () -> Unit,
    onOpenSetup: () -> Unit,
    onRemoveWaiting: (String) -> Unit,
    onCancelRequest: (UnlockRequest) -> Unit,
    onMessage: (String) -> Unit,
) {
    val partnerName = household.partnerDisplayName
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        TopBar(
            title = "Today",
            subtitle = household.name,
            trailing = { if (isDemo) Pill("DEMO", color = Sky) },
        )
        DemoRoleStrip(Role.FOCUS, isDemo, onSwitchDemoRole)

        if (!syncNotice.isNullOrBlank()) {
            NoticeBanner(text = "Sync problem: $syncNotice", tone = Danger)
            Spacer(Modifier.height(12.dp))
        }

        Spacer(Modifier.height(6.dp))
        Text(
            text = "Hi, ${sessionName.ifBlank { "there" }}.",
            style = MaterialTheme.typography.headlineLarge,
            color = TextPrimary,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = "Here's how today is going.",
            style = MaterialTheme.typography.bodyLarge,
            color = TextMuted,
        )
        Spacer(Modifier.height(18.dp))

        FocusHeroCard(
            household = household,
            uiLimits = uiLimits,
            snapshot = snapshot,
            partnerName = partnerName,
            isDemo = isDemo,
            onOpenSetup = onOpenSetup,
            onAddApps = onAddApps,
            onRequest = onRequest,
        )

        if (uiLimits.isNotEmpty()) {
            Spacer(Modifier.height(26.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                SectionLabel("TODAY'S LIMITS")
                TextButton(onClick = onAddApps, contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)) {
                    Icon(Icons.Outlined.Add, contentDescription = null, tint = Accent, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Add app", color = Accent, style = MaterialTheme.typography.labelMedium)
                }
            }
            Spacer(Modifier.height(6.dp))

            uiLimits.forEach { ui ->
                val openRequest = openByPackage[ui.limit.packageName]
                FocusLimitCard(
                    ui = ui,
                    partnerName = partnerName,
                    openRequest = openRequest,
                    nowMs = nowMs,
                    onRequest = { onRequest(ui.limit.packageName, ui.limit.appLabel) },
                    onCancelRequest = { openRequest?.let(onCancelRequest) },
                    onMessage = onMessage,
                )
                Spacer(Modifier.height(12.dp))
            }
        } else {
            Spacer(Modifier.height(26.dp))
            if (waiting.isEmpty()) {
                AppCard {
                    EmptyState(
                        icon = Icons.Outlined.Lock,
                        title = "No apps limited yet",
                        body = "Choose the apps that pull you in. $partnerName will set the final daily minutes before anything is enforced.",
                    )
                    PrimaryButton(
                        text = "Choose apps to limit",
                        onClick = onAddApps,
                        modifier = Modifier.fillMaxWidth(),
                        icon = Icons.Outlined.Add,
                    )
                }
            }
        }

        if (waiting.isNotEmpty()) {
            Spacer(Modifier.height(10.dp))
            SectionLabel("WAITING FOR $partnerName".uppercase())
            Spacer(Modifier.height(8.dp))
            waiting.forEach { limit ->
                WaitingLimitCard(
                    limit = limit,
                    partnerName = partnerName,
                    onRemove = { onRemoveWaiting(limit.packageName) },
                )
                Spacer(Modifier.height(10.dp))
            }
        }

        Spacer(Modifier.height(10.dp))
        Text(
            text = "Day resets at midnight · ${household.timezone}. Top-ups stack only for today.",
            style = MaterialTheme.typography.bodySmall,
            color = TextFaint,
        )
        Spacer(Modifier.height(26.dp))
    }
}

@Composable
private fun FocusHeroCard(
    household: Household,
    uiLimits: List<LimitUi>,
    snapshot: PermissionSnapshot,
    partnerName: String,
    isDemo: Boolean,
    onOpenSetup: () -> Unit,
    onAddApps: () -> Unit,
    onRequest: (String, String) -> Unit,
) {
    val locked = uiLimits.filter { it.locked }
    val totalUsed = uiLimits.sumOf { it.usedMs }
    val totalLimit = uiLimits.sumOf { ui ->
        if (ui.effectiveLimitMs == null) 0L else ui.effectiveLimitMs
    }
    val progress = if (uiLimits.isEmpty()) 0f else uiLimits.map { ui ->
        if (ui.effectiveLimitMs == null || ui.effectiveLimitMs <= 0L) 1f
        else (ui.usedMs.toFloat() / ui.effectiveLimitMs.toFloat()).coerceIn(0f, 1f)
    }.average().toFloat()
    val ringColor = when {
        locked.isNotEmpty() -> Danger
        progress >= 0.85f -> Warn
        else -> Accent
    }

    AppCard(
        containerColor = Surface1,
        borderColor = if (locked.isNotEmpty()) Danger.copy(alpha = 0.35f) else BorderSoft,
        contentPadding = PaddingValues(20.dp),
    ) {
        if (!snapshot.coreReady) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Pill("SETUP INCOMPLETE", color = Warn, dot = true)
                Spacer(Modifier.weight(1f))
                if (isDemo) Pill("DEMO", color = Sky)
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Finish setup to make limits real.",
                style = MaterialTheme.typography.titleLarge,
                color = TextPrimary,
            )
            Spacer(Modifier.height(6.dp))
            val missing = buildList {
                if (!snapshot.usageAccess) add("Usage access")
                if (!snapshot.accessibility) add("Accessibility service")
            }
            Text(
                text = "Still needed: ${missing.joinToString(" and ")}. Without both, AntiDoomscroller cannot see which app is open or block it.",
                style = MaterialTheme.typography.bodyMedium,
                color = TextMuted,
            )
            Spacer(Modifier.height(16.dp))
            PrimaryButton(
                text = "Open protection setup",
                onClick = onOpenSetup,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Outlined.Settings,
            )
            if (uiLimits.isNotEmpty()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "Your limits are configured but not enforcing yet.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                )
            }
            return@AppCard
        }

        if (uiLimits.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Pill("NO ACTIVE LIMITS", color = Warn, dot = true)
            }
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Nothing is being limited yet.",
                style = MaterialTheme.typography.titleLarge,
                color = TextPrimary,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Pick your distracting apps, then $partnerName sets the daily minutes. Only they can raise or remove an active limit.",
                style = MaterialTheme.typography.bodyMedium,
                color = TextMuted,
            )
            Spacer(Modifier.height(16.dp))
            PrimaryButton(
                text = "Choose apps to limit",
                onClick = onAddApps,
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Outlined.Add,
            )
            return@AppCard
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Pill(
                    text = when {
                        locked.isNotEmpty() -> "${locked.size} APP${if (locked.size == 1) "" else "S"} LOCKED"
                        progress >= 0.85f -> "RUNNING LOW"
                        else -> "ON TRACK"
                    },
                    color = ringColor,
                    dot = true,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = when {
                        locked.isNotEmpty() -> "Time's up on\n${locked.joinToString(", ") { it.limit.appLabel.ifBlank { "an app" } }}."
                        else -> "You're in\nthe clear."
                    },
                    style = MaterialTheme.typography.headlineMedium,
                    color = TextPrimary,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = when {
                        locked.isNotEmpty() -> "$partnerName can add time remotely or send a one-time code."
                        else -> "${PolicyEngine.formatDuration((totalLimit - totalUsed).coerceAtLeast(0L))} left across your limited apps today."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                )
            }
            Spacer(Modifier.width(12.dp))
            UsageRing(progress = progress, color = ringColor, size = 108.dp, stroke = 10.dp) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = if (uiLimits.any { it.restOfDay }) "∞" else "${totalUsed / 60_000L}m",
                        style = MaterialTheme.typography.headlineMedium,
                        color = TextPrimary,
                    )
                    Text(
                        text = if (uiLimits.any { it.restOfDay }) "today" else "of ${totalLimit / 60_000L}m",
                        style = MaterialTheme.typography.labelSmall,
                        color = TextMuted,
                    )
                }
            }
        }

        if (locked.isNotEmpty()) {
            val first = locked.first()
            val open = first.limit
            Spacer(Modifier.height(16.dp))
            PrimaryButton(
                text = "Ask $partnerName for more time",
                onClick = { onRequest(open.packageName, open.appLabel) },
                modifier = Modifier.fillMaxWidth(),
                icon = Icons.Outlined.Send,
            )
        }
    }
}

@Composable
private fun FocusLimitCard(
    ui: LimitUi,
    partnerName: String,
    openRequest: UnlockRequest?,
    nowMs: Long,
    onRequest: () -> Unit,
    onCancelRequest: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val label = ui.limit.appLabel.ifBlank { ui.limit.packageName }
    val progress = if (ui.restOfDay || ui.effectiveLimitMs == null) 1f
    else (ui.usedMs.toFloat() / ui.effectiveLimitMs.toFloat()).coerceIn(0f, 1f)
    val color = when {
        openRequest != null && openRequest.status == RequestStatus.CODE_ISSUED -> Sky
        openRequest != null -> Warn
        ui.locked -> Danger
        ui.restOfDay -> Sky
        ui.bonusMs > 0L -> Sky
        progress >= 0.85f -> Warn
        else -> Accent
    }
    val statusText = when {
        openRequest?.status == RequestStatus.CODE_ISSUED -> "CODE READY"
        openRequest != null -> "WAITING"
        ui.locked -> "LOCKED"
        ui.restOfDay -> "UNLIMITED TODAY"
        ui.bonusMs > 0L -> "TOP-UP ACTIVE"
        else -> "ON TRACK"
    }
    val detail = when {
        ui.restOfDay -> "${PolicyEngine.formatDuration(ui.usedMs)} used · unlocked for the rest of today"
        ui.effectiveLimitMs != null && ui.effectiveLimitMs > 0L -> {
            val base = "${PolicyEngine.formatDuration(ui.usedMs)} of ${PolicyEngine.formatDuration(ui.effectiveLimitMs)} used"
            if (ui.bonusMs > 0L) "$base · includes ${PolicyEngine.formatDuration(ui.bonusMs)} top-up" else base
        }
        else -> "${PolicyEngine.formatDuration(ui.usedMs)} used today"
    }

    AppCard(
        containerColor = Surface1,
        borderColor = if (ui.locked || openRequest != null) color.copy(alpha = 0.28f) else BorderSoft,
        contentPadding = PaddingValues(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Monogram(label, size = 46.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium, color = TextPrimary, maxLines = 1)
                Spacer(Modifier.height(2.dp))
                Text(detail, style = MaterialTheme.typography.bodySmall, color = TextMuted)
            }
            Spacer(Modifier.width(8.dp))
            Pill(statusText, color = color, dot = true)
        }
        Spacer(Modifier.height(12.dp))
        UsageBar(progress = progress, color = color)
        Spacer(Modifier.height(12.dp))

        if (openRequest == null) {
            if (ui.locked) {
                PrimaryButton(
                    text = "Ask $partnerName for more time",
                    onClick = onRequest,
                    modifier = Modifier.fillMaxWidth(),
                    icon = Icons.Outlined.Send,
                )
            } else if (ui.effectiveLimitMs != null && ui.effectiveLimitMs > 0L) {
                Text(
                    text = "${PolicyEngine.formatDuration((ui.effectiveLimitMs - ui.usedMs).coerceAtLeast(0L))} left today",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
        } else if (openRequest.status == RequestStatus.PENDING) {
            NoticeBanner(
                text = "Waiting for $partnerName · you asked for ${grantLabel(openRequest.requestedMinutes)}. They can unlock remotely or send a code.",
                tone = Warn,
            )
            if (openRequest.note.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Your note: “${openRequest.note}”",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                )
            }
            TextButton(onClick = onCancelRequest) {
                Text("Cancel request", color = TextMuted)
            }
        } else if (openRequest.status == RequestStatus.CODE_ISSUED) {
            FocusCodeEntry(
                request = openRequest,
                partnerName = partnerName,
                nowMs = nowMs,
                onMessage = onMessage,
            )
            TextButton(onClick = onCancelRequest) {
                Text("Cancel request", color = TextMuted)
            }
        }
    }
}

@Composable
private fun WaitingLimitCard(
    limit: AppLimit,
    partnerName: String,
    onRemove: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Surface1)
            .border(1.dp, BorderSoft, RoundedCornerShape(20.dp))
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Monogram(limit.appLabel.ifBlank { limit.packageName }, size = 40.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                limit.appLabel.ifBlank { limit.packageName },
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
            )
            Text(
                "You proposed ${limit.proposedMinutes} min/day · not enforced until $partnerName sets it",
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
            )
        }
        TextButton(onClick = onRemove) {
            Text("Remove", color = TextMuted, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun FocusCodeEntry(
    request: UnlockRequest,
    partnerName: String,
    nowMs: Long,
    onMessage: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var code by remember(request.id) { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val expiresIn = (request.codeExpiresAt ?: 0L) - nowMs
    val expired = request.codeExpiresAt != null && expiresIn <= 0L
    val codeColor = when {
        expired -> Danger
        expiresIn < 60_000L -> Warn
        else -> Sky
    }

    Column(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Pill("CODE FROM $partnerName".uppercase(), color = Sky, dot = true)
            Text(
                text = if (expired) "Expired" else "Expires in ${PolicyEngine.formatClock(expiresIn)}",
                style = MaterialTheme.typography.labelMedium,
                color = codeColor,
            )
        }
        Spacer(Modifier.height(8.dp))
        Text(
            text = if (request.grantMinutes != null) {
                "$partnerName offered ${grantLabel(request.grantMinutes)}. Enter their 6-digit code to unlock."
            } else {
                "Enter the 6-digit code shown on $partnerName's phone."
            },
            style = MaterialTheme.typography.bodySmall,
            color = TextMuted,
        )
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(
            value = code,
            onValueChange = { value ->
                code = value.filter { it.isDigit() }.take(6)
                error = null
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = !expired && !loading,
            singleLine = true,
            shape = ControlShape,
            placeholder = {
                Text(
                    "••••••",
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = TextAlign.Center,
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 6.sp,
                    color = TextFaint,
                )
            },
            textStyle = MaterialTheme.typography.headlineMedium.copy(
                fontFamily = FontFamily.Monospace,
                letterSpacing = 8.sp,
                textAlign = TextAlign.Center,
                color = TextPrimary,
            ),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword, imeAction = ImeAction.Done),
            colors = OutlinedTextFieldDefaults.colors(
                focusedBorderColor = Sky,
                unfocusedBorderColor = BorderStrong,
                disabledBorderColor = BorderSoft,
                focusedContainerColor = Surface2,
                unfocusedContainerColor = Surface2,
                disabledContainerColor = Surface2.copy(alpha = 0.5f),
                cursorColor = Sky,
                focusedTextColor = TextPrimary,
                unfocusedTextColor = TextPrimary,
                disabledTextColor = TextMuted,
                focusedPlaceholderColor = TextFaint,
                unfocusedPlaceholderColor = TextFaint,
            ),
        )
        Spacer(Modifier.height(10.dp))
        if (expired) {
            NoticeBanner(
                text = "That code expired. Ask $partnerName to generate a new one, or cancel this request and ask again.",
                tone = Warn,
            )
            Spacer(Modifier.height(8.dp))
        }
        if (!error.isNullOrBlank()) {
            NoticeBanner(text = error.orEmpty(), tone = Danger)
            Spacer(Modifier.height(8.dp))
        }
        PrimaryButton(
            text = if (loading) "Checking…" else "Unlock",
            onClick = {
                if (loading || expired) return@PrimaryButton
                error = null
                scope.launch {
                    loading = true
                    val result = AppGraph.repository.redeemCode(request.id, code)
                    loading = false
                    result.fold(
                        onSuccess = { grant ->
                            code = ""
                            onMessage(
                                if (grant.grantMinutes == com.antidoomscroller.model.GRANT_REST_OF_DAY) {
                                    "Unlocked for the rest of today"
                                } else {
                                    "Unlocked · ${grantLabel(grant.grantMinutes)} added"
                                },
                            )
                        },
                        onFailure = { error = it.message ?: "That code didn't work." },
                    )
                }
            },
            modifier = Modifier.fillMaxWidth(),
            enabled = code.length == 6 && !expired && !loading,
            loading = loading,
            icon = Icons.Outlined.Lock,
        )
    }
}

@Composable
private fun FocusRequestsTab(
    household: Household,
    isDemo: Boolean,
    requests: List<UnlockRequest>,
    lockedCount: Int,
    openCount: Int,
    nowMs: Long,
    wallNowMs: Long,
    onSwitchDemoRole: () -> Unit,
    onRequest: (String, String) -> Unit,
    onCancelRequest: (UnlockRequest) -> Unit,
    onMessage: (String) -> Unit,
) {
    val partnerName = household.partnerDisplayName
    val open = requests.filter { it.effectiveStatus(nowMs).isOpen }.sortedByDescending { it.createdAt }
    val history = requests.filterNot { it.effectiveStatus(nowMs).isOpen }.sortedByDescending { it.createdAt }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        TopBar(title = "Requests", subtitle = "Codes, remote unlocks and history")
        DemoRoleStrip(Role.FOCUS, isDemo, onSwitchDemoRole)
        Spacer(Modifier.height(6.dp))

        if (open.isEmpty()) {
            EmptyState(
                icon = Icons.Outlined.Lock,
                title = if (lockedCount > 0) "Ask $partnerName for more time" else "No open requests",
                body = if (lockedCount > 0) {
                    "An app is locked. Send $partnerName a request from the Today tab, or tap the button on the block screen. Their code or remote unlock will appear here."
                } else {
                    "When an app reaches its daily limit, request more time from its block screen. $partnerName can then send a one-time code or unlock it remotely."
                },
            )
        } else {
            SectionLabel("OPEN REQUESTS")
            Spacer(Modifier.height(10.dp))
            open.forEach { request ->
                FocusOpenRequestCard(
                    request = request,
                    partnerName = partnerName,
                    nowMs = nowMs,
                    onCancel = { onCancelRequest(request) },
                    onMessage = onMessage,
                )
                Spacer(Modifier.height(12.dp))
            }
        }

        if (history.isNotEmpty()) {
            Spacer(Modifier.height(14.dp))
            SectionLabel("HISTORY")
            Spacer(Modifier.height(10.dp))
            AppCard(containerColor = Surface1, contentPadding = PaddingValues(0.dp)) {
                history.forEachIndexed { index, request ->
                    RequestHistoryRow(request = request, nowMs = wallNowMs)
                    if (index != history.lastIndex) {
                        HorizontalDivider(color = BorderSoft, modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun FocusOpenRequestCard(
    request: UnlockRequest,
    partnerName: String,
    nowMs: Long,
    onCancel: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val isCode = request.status == RequestStatus.CODE_ISSUED
    AppCard(
        containerColor = if (isCode) Sky.copy(alpha = 0.06f) else Surface1,
        borderColor = if (isCode) Sky.copy(alpha = 0.34f) else Warn.copy(alpha = 0.28f),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Monogram(request.appLabel.ifBlank { request.packageName }, size = 44.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    request.appLabel.ifBlank { request.packageName },
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                )
                Text(
                    "Asked for ${grantLabel(request.requestedMinutes)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
            Pill(
                text = if (isCode) "CODE READY" else "WAITING",
                color = if (isCode) Sky else Warn,
                dot = true,
            )
        }
        Spacer(Modifier.height(14.dp))
        if (isCode) {
            FocusCodeEntry(
                request = request,
                partnerName = partnerName,
                nowMs = nowMs,
                onMessage = onMessage,
            )
        } else {
            Text(
                text = "$partnerName has been notified. They can unlock remotely from their phone, or send you a 6-digit code. You don't need to keep this screen open.",
                style = MaterialTheme.typography.bodyMedium,
                color = TextMuted,
            )
            if (request.note.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Your note: “${request.note}”",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        TextButton(onClick = onCancel) {
            Text("Cancel request", color = TextMuted)
        }
    }
}

@Composable
fun RequestHistoryRow(
    request: UnlockRequest,
    nowMs: Long,
) {
    val status = request.effectiveStatus(nowMs)
    val (title, color) = when {
        status == RequestStatus.REDEEMED && request.redemptionMethod == "remote" -> "Remote unlock by partner" to Accent
        status == RequestStatus.REDEEMED -> "Unlocked with a code" to Accent
        status == RequestStatus.DENIED -> "Declined by partner" to Danger
        status == RequestStatus.CANCELLED -> "Cancelled" to TextMuted
        status == RequestStatus.EXPIRED -> "Expired" to TextMuted
        status == RequestStatus.CODE_ISSUED -> "Code issued" to Sky
        status == RequestStatus.PENDING -> "Waiting" to Warn
        else -> "Request" to TextMuted
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Monogram(request.appLabel.ifBlank { request.packageName }, size = 38.dp)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(
                request.appLabel.ifBlank { request.packageName },
                style = MaterialTheme.typography.titleSmall,
                color = TextPrimary,
            )
            Text(
                text = title + " · " + formatRelativeTime(nowMs, request.resolvedAt ?: request.createdAt),
                style = MaterialTheme.typography.bodySmall,
                color = color,
            )
        }
        if (status == RequestStatus.REDEEMED) {
            Pill(grantLabel(request.grantMinutes), color = Accent)
        } else {
            Pill(grantLabel(request.requestedMinutes), color = TextMuted)
        }
    }
}

@Composable
private fun FocusSettingsTab(
    household: Household,
    role: Role,
    isDemo: Boolean,
    snapshot: PermissionSnapshot,
    syncNotice: String?,
    onRefreshPermissions: () -> Unit,
    onSwitchDemoRole: () -> Unit,
    onSignOut: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    var showDisableOwnerDialog by remember { mutableStateOf(false) }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        onRefreshPermissions()
    }
    val partnerName = household.partnerDisplayName

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        TopBar(title = "Protection", subtitle = "Permissions, engine and household")
        DemoRoleStrip(role, isDemo, onSwitchDemoRole)

        if (!syncNotice.isNullOrBlank()) {
            NoticeBanner(text = "Sync problem: $syncNotice", tone = Danger)
            Spacer(Modifier.height(12.dp))
        }

        AppCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    SectionLabel("ENFORCEMENT ENGINE")
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = when {
                            isDemo -> "Overlay engine · demo"
                            snapshot.isDeviceOwner -> "Managed Device Owner engine"
                            else -> "Overlay engine · personal"
                        },
                        style = MaterialTheme.typography.titleLarge,
                        color = TextPrimary,
                    )
                }
                Spacer(Modifier.width(10.dp))
                Pill(
                    text = when {
                        isDemo -> "DEMO"
                        snapshot.isDeviceOwner -> "STRONG"
                        else -> "STANDARD"
                    },
                    color = when {
                        isDemo -> Sky
                        snapshot.isDeviceOwner -> Accent
                        else -> Warn
                    },
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                text = when {
                    isDemo -> "Demo uses the full-screen overlay only and never suspends apps, even if this phone is provisioned as Device Owner."
                    snapshot.isDeviceOwner -> "Limited apps are suspended by Android once their allowance is used — even when they aren't open — and un-suspended when a partner grant or the daily reset arrives. Casual uninstall is blocked."
                    else -> "The app watches which app is in front and draws a full-screen block screen when a limit is reached. It cannot stop a determined device owner from disabling permissions, force-stopping, or uninstalling it. Protection health is reported to $partnerName."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = TextMuted,
            )
            if (!isDemo && snapshot.isDeviceOwner) {
                Spacer(Modifier.height(12.dp))
                SecondaryButton(
                    text = "Disable managed mode…",
                    onClick = { showDisableOwnerDialog = true },
                    modifier = Modifier.fillMaxWidth(),
                    icon = Icons.Outlined.Warning,
                    contentColor = Warn,
                    borderColor = Warn.copy(alpha = 0.35f),
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionLabel("REQUIRED PERMISSIONS")
        Spacer(Modifier.height(10.dp))
        AppCard(contentPadding = PaddingValues(16.dp)) {
            PermissionRow(
                title = "Usage access",
                body = "Lets the app measure how long limited apps have been in the foreground today. Required.",
                ok = snapshot.usageAccess,
                actionLabel = if (snapshot.usageAccess) "Granted" else "Enable",
                onAction = { PermissionUtils.openUsageAccessSettings(context) },
            )
            HorizontalDivider(color = BorderSoft, modifier = Modifier.padding(vertical = 12.dp))
            PermissionRow(
                title = "Accessibility service",
                body = "Detects which app just opened and hosts the block screen. Reads no screen content or keystrokes. Required.",
                ok = snapshot.accessibility,
                actionLabel = if (snapshot.accessibility) "Enabled" else "Enable",
                onAction = { PermissionUtils.openAccessibilitySettings(context) },
            )
            if (!snapshot.accessibility) {
                Spacer(Modifier.height(12.dp))
                NoticeBanner(
                    text = "Sideloaded apps: if Android won't let you turn on AntiDoomscroller under Installed apps, open App info → three-dot menu → Allow restricted settings, then try again.",
                    tone = Warn,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionLabel("RECOMMENDED")
        Spacer(Modifier.height(10.dp))
        AppCard(contentPadding = PaddingValues(16.dp)) {
            PermissionRow(
                title = "Notifications",
                body = "Alerts you when $partnerName sends a code, unlocks remotely, or when protection needs attention.",
                ok = snapshot.notifications,
                actionLabel = if (snapshot.notifications) "On" else "Allow",
                onAction = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !snapshot.notifications) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        PermissionUtils.openNotificationSettings(context)
                    }
                },
            )
            HorizontalDivider(color = BorderSoft, modifier = Modifier.padding(vertical = 12.dp))
            PermissionRow(
                title = "Battery optimization",
                body = "Keeps the accessibility service alive on aggressive battery managers. Strongly recommended on Xiaomi, Samsung, Oppo and Vivo phones.",
                ok = snapshot.batteryExempt,
                actionLabel = if (snapshot.batteryExempt) "Unrestricted" else "Allow",
                onAction = { PermissionUtils.openBatterySettings(context) },
            )
            Spacer(Modifier.height(12.dp))
            TextButton(
                onClick = onRefreshPermissions,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
            ) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, tint = TextMuted, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Refresh status", color = TextMuted)
            }
        }

        if (!isDemo && !snapshot.isDeviceOwner) {
            Spacer(Modifier.height(14.dp))
            SectionLabel("WANT STRONGER ENFORCEMENT?")
            Spacer(Modifier.height(10.dp))
            AppCard(containerColor = Surface1) {
                Text(
                    text = "Device Owner mode",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "With this phone provisioned as a Device Owner (a fresh device or factory reset), AntiDoomscroller suspends limited apps at their cap instead of drawing an overlay, blocks casual uninstall, and keeps enforcing even when an app isn't open.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
                Spacer(Modifier.height(12.dp))
                Text(
                    text = "On a test phone with no accounts added, connect it by USB, turn on USB debugging and run:",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        text = DeviceOwnerManager.provisioningCommand(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Ink)
                            .padding(12.dp),
                        color = Accent,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.sp,
                        lineHeight = 15.sp,
                    )
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Only do this on a phone you control. Removing Device Owner later may require clearing device admin.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        SectionLabel("HOUSEHOLD")
        Spacer(Modifier.height(10.dp))
        AppCard {
            KeyValueRow("Household", household.name)
            KeyValueRow("Your role", roleLabel(role), valueColor = Accent)
            KeyValueRow("Key holder", partnerName)
            KeyValueRow("Reset timezone", household.timezone)
            KeyValueRow(
                "Sync",
                if (isDemo) "Local demo (this phone)" else "Firebase live",
                valueColor = if (isDemo) Sky else Accent,
            )
        }

        if (isDemo) {
            Spacer(Modifier.height(14.dp))
            AppCard(containerColor = Sky.copy(alpha = 0.06f), borderColor = Sky.copy(alpha = 0.24f)) {
                SectionLabel("DEMO CONTROLS", color = Sky)
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "You're viewing the Focus user. Switch to the Partner to set limits, generate codes, and try remote unlock. Demo data lives only on this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                )
                Spacer(Modifier.height(12.dp))
                PrimaryButton(
                    text = "Switch to Partner view",
                    onClick = onSwitchDemoRole,
                    modifier = Modifier.fillMaxWidth(),
                    icon = Icons.Outlined.Refresh,
                )
            }
        }

        Spacer(Modifier.height(18.dp))
        SecondaryButton(
            text = "Sign out",
            onClick = onSignOut,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Outlined.ExitToApp,
            contentColor = Danger,
            borderColor = Danger.copy(alpha = 0.28f),
        )
        Spacer(Modifier.height(10.dp))
        Text(
            text = "Signing out removes cached limits and stops local enforcement on this phone.",
            style = MaterialTheme.typography.bodySmall,
            color = TextFaint,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(26.dp))
    }

    if (showDisableOwnerDialog) {
        AlertDialog(
            onDismissRequest = { showDisableOwnerDialog = false },
            containerColor = Surface1,
            titleContentColor = TextPrimary,
            textContentColor = TextMuted,
            title = { Text("Disable managed mode?") },
            text = {
                Text("This removes AntiDoomscroller as Device Owner, un-suspends any limited apps immediately, and drops the stronger tamper protection. The overlay engine will continue to enforce limits.")
            },
            confirmButton = {
                TextButton(onClick = {
                    showDisableOwnerDialog = false
                    val cleared = DeviceOwnerManager.clearDeviceOwner(context)
                    onRefreshPermissions()
                    Toast.makeText(
                        context,
                        if (cleared) "Managed mode removed" else "Could not remove Device Owner",
                        Toast.LENGTH_SHORT,
                    ).show()
                }) {
                    Text("Disable managed mode", color = Danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDisableOwnerDialog = false }) {
                    Text("Keep it", color = Accent)
                }
            },
        )
    }
}

@Composable
fun PermissionRow(
    title: String,
    body: String,
    ok: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    actionEnabled: Boolean = !ok,
) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(26.dp)
                .clip(RoundedCornerShape(50))
                .background(if (ok) Accent.copy(alpha = 0.14f) else Warn.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = if (ok) Icons.Outlined.Check else Icons.Outlined.Warning,
                contentDescription = null,
                tint = if (ok) Accent else Warn,
                modifier = Modifier.size(15.dp),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = TextPrimary)
            Spacer(Modifier.height(2.dp))
            Text(body, style = MaterialTheme.typography.bodySmall, color = TextMuted)
        }
        Spacer(Modifier.width(10.dp))
        if (ok) {
            Pill(actionLabel, color = Accent)
        } else {
            TextButton(
                onClick = onAction,
                enabled = actionEnabled,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            ) {
                Text(actionLabel, color = Accent, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

private data class InstalledApp(val packageName: String, val label: String)

private fun loadLaunchableApps(context: Context): List<InstalledApp> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, 0)
        }
    } catch (_: Exception) {
        emptyList()
    }
    return resolved.mapNotNull { info ->
        val activityInfo = info.activityInfo ?: return@mapNotNull null
        val pkg = activityInfo.packageName ?: return@mapNotNull null
        if (pkg == context.packageName) return@mapNotNull null
        val label = try {
            activityInfo.applicationInfo.loadLabel(pm).toString().trim()
        } catch (_: Exception) {
            pkg
        }
        InstalledApp(pkg, label.ifBlank { pkg })
    }.distinctBy { it.packageName }.sortedBy { it.label.lowercase() }
}

@Composable
private fun AppPickerSheet(
    alreadyAdded: Set<String>,
    onAdd: suspend (InstalledApp) -> Result<Unit>,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var apps by remember { mutableStateOf<List<InstalledApp>?>(null) }
    var query by remember { mutableStateOf("") }
    var busyPackage by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.IO) { loadLaunchableApps(context) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = Surface1,
        contentColor = TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            SectionLabel("PROPOSE AN APP")
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Choose an app to limit",
                style = MaterialTheme.typography.headlineMedium,
                color = TextPrimary,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Each app starts with a 60 min/day proposal. Your partner sets the final minutes before it's enforced.",
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
            )
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Search apps") },
                leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = TextMuted) },
                singleLine = true,
                shape = ControlShape,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Accent,
                    unfocusedBorderColor = BorderStrong,
                    focusedContainerColor = Surface2,
                    unfocusedContainerColor = Surface2,
                    cursorColor = Accent,
                    focusedTextColor = TextPrimary,
                    unfocusedTextColor = TextPrimary,
                    focusedPlaceholderColor = TextMuted,
                    unfocusedPlaceholderColor = TextMuted,
                ),
            )
            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(10.dp))
                NoticeBanner(text = error.orEmpty(), tone = Danger)
            }
            Spacer(Modifier.height(10.dp))

            val loaded = apps
            when {
                loaded == null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(180.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(color = Accent, strokeWidth = 2.dp)
                    }
                }
                loaded.isEmpty() -> {
                    EmptyState(
                        icon = Icons.Outlined.Search,
                        title = "No launchable apps found",
                        body = "This device didn't return any apps with a launcher icon.",
                    )
                }
                else -> {
                    val filtered = loaded.filter {
                        query.isBlank() || it.label.contains(query.trim(), ignoreCase = true) || it.packageName.contains(query.trim(), ignoreCase = true)
                    }
                    if (filtered.isEmpty()) {
                        EmptyState(
                            icon = Icons.Outlined.Search,
                            title = "No matches",
                            body = "Try a different app name.",
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 430.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            items(filtered, key = { it.packageName }) { app ->
                                val added = app.packageName in alreadyAdded
                                val busy = busyPackage == app.packageName
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(16.dp))
                                        .clickable(enabled = !added && busyPackage == null) {
                                            error = null
                                            busyPackage = app.packageName
                                            scope.launch {
                                                val result = onAdd(app)
                                                busyPackage = null
                                                result.exceptionOrNull()?.let { error = it.message }
                                            }
                                        }
                                        .padding(horizontal = 6.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Monogram(app.label, size = 40.dp)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(app.label, style = MaterialTheme.typography.titleSmall, color = TextPrimary, maxLines = 1)
                                        Text(
                                            app.packageName,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextFaint,
                                            maxLines = 1,
                                        )
                                    }
                                    when {
                                        busy -> CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            color = Accent,
                                            strokeWidth = 2.dp,
                                        )
                                        added -> Pill("ADDED", color = Accent)
                                        else -> Pill("ADD", color = TextPrimary)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            PrimaryButton(
                text = "Done",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
