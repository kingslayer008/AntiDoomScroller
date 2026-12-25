@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.antidoomscroller.ui

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.antidoomscroller.AppGraph
import com.antidoomscroller.data.AppRepository
import com.antidoomscroller.enforcement.PolicyEngine
import com.antidoomscroller.model.AppLimit
import com.antidoomscroller.model.CachedGrant
import com.antidoomscroller.model.DeviceHealth
import com.antidoomscroller.model.Grant
import com.antidoomscroller.model.Household
import com.antidoomscroller.model.IssuedCode
import com.antidoomscroller.model.RequestStatus
import com.antidoomscroller.model.Role
import com.antidoomscroller.model.SessionState
import com.antidoomscroller.model.UnlockRequest
import com.antidoomscroller.model.grantLabel
import kotlinx.coroutines.launch

private enum class PartnerTab(val label: String, val icon: ImageVector) {
    REQUESTS("Requests", Icons.Outlined.List),
    LIMITS("Limits", Icons.Outlined.Lock),
    HOUSEHOLD("Household", Icons.Outlined.Settings),
}

private data class GrantTarget(
    val request: UnlockRequest?,
    val packageName: String,
    val appLabel: String,
)

private data class CodeDialogState(
    val requestId: String,
    val appLabel: String,
    val issued: IssuedCode,
)

@Composable
fun PartnerHome(
    repo: AppRepository,
    session: SessionState.SignedIn,
    household: Household,
    limits: List<AppLimit>,
    requests: List<UnlockRequest>,
    grants: List<Grant>,
    usageDocs: Map<String, Map<String, Long>>,
    deviceHealth: DeviceHealth?,
    syncNotice: String?,
) {
    val scope = rememberCoroutineScope()
    val localUsage by AppGraph.store.usage.collectAsState()
    val wallTick = rememberNow(1_000L).value
    val nowMs = AppGraph.clock.nowMs()
    val isDemo = session.isDemo
    val todayKey = PolicyEngine.dayKey(nowMs, household.timezone)
    val usedMap: Map<String, Long> = if (isDemo) {
        if (localUsage.dayKey == todayKey) localUsage.apps else emptyMap()
    } else {
        usageDocs[todayKey].orEmpty()
    }
    val todayGrants: List<CachedGrant> = grants.filter { it.dayKey == todayKey }.map {
        CachedGrant(
            id = it.id,
            requestId = it.requestId,
            packageName = it.packageName,
            appLabel = it.appLabel,
            grantMinutes = it.grantMinutes,
            dayKey = it.dayKey,
            source = it.source,
            capEpoch = it.capEpoch,
        )
    }
    val activeLimits = limits.filter { it.active }
    val waitingLimits = limits.filter { !it.active }
    val uiByPackage = activeLimits.associate { limit ->
        limit.packageName to computeLimitUi(limit, usedMap, todayGrants, todayKey)
    }
    val openRequests = requests.filter { it.effectiveStatus(nowMs).isOpen }.sortedByDescending { it.createdAt }
    val history = requests.filterNot { it.effectiveStatus(nowMs).isOpen }.sortedByDescending { it.createdAt }
    val focusName = household.focusDisplayName

    var tab by rememberSaveable { mutableStateOf(PartnerTab.REQUESTS.name) }
    val currentTab = runCatching { PartnerTab.valueOf(tab) }.getOrDefault(PartnerTab.REQUESTS)
    var grantTarget by remember { mutableStateOf<GrantTarget?>(null) }
    var codeDialog by remember { mutableStateOf<CodeDialogState?>(null) }
    var snackbarMessage by remember { mutableStateOf<String?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    val message: (String) -> Unit = { snackbarMessage = it }

    LaunchedEffect(snackbarMessage) {
        val text = snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(text)
        snackbarMessage = null
    }

    ScreenBackground {
        Scaffold(
            containerColor = Color.Transparent,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            bottomBar = {
                NavigationBar(containerColor = Surface1, tonalElevation = 0.dp) {
                    PartnerTab.entries.forEach { item ->
                        NavigationBarItem(
                            selected = currentTab == item,
                            onClick = { tab = item.name },
                            icon = {
                                if (item == PartnerTab.REQUESTS && openRequests.isNotEmpty()) {
                                    BadgedBox(badge = {
                                        Badge(containerColor = Accent, contentColor = AccentInk) {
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
                    PartnerTab.REQUESTS -> PartnerRequestsTab(
                        household = household,
                        isDemo = isDemo,
                        openRequests = openRequests,
                        history = history,
                        uiByPackage = uiByPackage,
                        nowMs = nowMs,
                        wallNowMs = wallTick,
                        syncNotice = syncNotice,
                        onSwitchDemoRole = { scope.launch { repo.switchDemoRole(Role.FOCUS) } },
                        onRespond = { request ->
                            grantTarget = GrantTarget(request, request.packageName, request.appLabel)
                        },
                        onOpenLimits = { tab = PartnerTab.LIMITS.name },
                    )
                    PartnerTab.LIMITS -> PartnerLimitsTab(
                        household = household,
                        isDemo = isDemo,
                        activeLimits = activeLimits,
                        waitingLimits = waitingLimits,
                        uiByPackage = uiByPackage,
                        deviceHealth = deviceHealth,
                        wallNowMs = wallTick,
                        hasUsage = if (isDemo) localUsage.dayKey == todayKey && usedMap.isNotEmpty() else usageDocs.containsKey(todayKey),
                        syncNotice = syncNotice,
                        onSwitchDemoRole = { scope.launch { repo.switchDemoRole(Role.FOCUS) } },
                        onRemoteUnlock = { limit ->
                            grantTarget = GrantTarget(null, limit.packageName, limit.appLabel)
                        },
                    )
                    PartnerTab.HOUSEHOLD -> PartnerHouseholdTab(
                        household = household,
                        isDemo = isDemo,
                        deviceHealth = deviceHealth,
                        wallNowMs = wallTick,
                        syncNotice = syncNotice,
                        onSwitchDemoRole = { scope.launch { repo.switchDemoRole(Role.FOCUS) } },
                        onSignOut = { scope.launch { repo.signOut() } },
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

    GrantTargetSheet(
        target = grantTarget,
        household = household,
        onDismiss = { grantTarget = null },
        onDone = { msg ->
            grantTarget = null
            message(msg)
        },
        onCodeIssued = { target, issued ->
            val request = target.request
            if (request != null) {
                codeDialog = CodeDialogState(request.id, request.appLabel, issued)
            }
            grantTarget = null
        },
    )

    val openCode = codeDialog
    if (openCode != null) {
        IssuedCodeDialog(
            requestId = openCode.requestId,
            appLabel = openCode.appLabel,
            initial = openCode.issued,
            onNewCode = { updated -> codeDialog = openCode.copy(issued = updated) },
            onDismiss = { codeDialog = null },
        )
    }
}

@Composable
private fun DemoPartnerStrip(isDemo: Boolean, onSwitch: () -> Unit) {
    if (!isDemo) return
    NoticeBanner(
        text = "Demo mode · You're the Partner holding the key. Set limits, respond to requests, send a code or unlock remotely. Switch to Focus user to see the other side.",
        tone = Sky,
        actionLabel = "SWITCH",
        onAction = onSwitch,
        modifier = Modifier.padding(bottom = 12.dp),
    )
}

@Composable
private fun PartnerRequestsTab(
    household: Household,
    isDemo: Boolean,
    openRequests: List<UnlockRequest>,
    history: List<UnlockRequest>,
    uiByPackage: Map<String, LimitUi>,
    nowMs: Long,
    wallNowMs: Long,
    syncNotice: String?,
    onSwitchDemoRole: () -> Unit,
    onRespond: (UnlockRequest) -> Unit,
    onOpenLimits: () -> Unit,
) {
    val focusName = household.focusDisplayName
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        TopBar(
            title = "Requests",
            subtitle = "You hold the key for $focusName",
            trailing = { if (isDemo) Pill("PARTNER", color = Accent) else Pill("KEY HOLDER", color = Accent) },
        )
        DemoPartnerStrip(isDemo, onSwitchDemoRole)

        if (!syncNotice.isNullOrBlank()) {
            NoticeBanner(text = "Sync problem: $syncNotice", tone = Danger)
            Spacer(Modifier.height(12.dp))
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = if (openRequests.isEmpty()) "Nothing needs\nyour key." else "${openRequests.size} request${if (openRequests.size == 1) "" else "s"} waiting.",
            style = MaterialTheme.typography.headlineLarge,
            color = TextPrimary,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "Choose 5, 15, 30, 60 minutes or the rest of today. Unlock remotely instantly, or generate a one-time code shown only on this phone.",
            style = MaterialTheme.typography.bodyMedium,
            color = TextMuted,
        )
        Spacer(Modifier.height(20.dp))

        if (openRequests.isEmpty()) {
            AppCard {
                EmptyState(
                    icon = Icons.Outlined.CheckCircle,
                    title = "All caught up",
                    body = "When $focusName reaches a limit and asks for more time, their request appears here with a notification. You can also grant time proactively from Limits.",
                )
                SecondaryButton(
                    text = "Go to limits",
                    onClick = onOpenLimits,
                    modifier = Modifier.fillMaxWidth(),
                    icon = Icons.Outlined.Lock,
                )
            }
        } else {
            openRequests.forEach { request ->
                PartnerRequestCard(
                    request = request,
                    usage = uiByPackage[request.packageName],
                    nowMs = nowMs,
                    onRespond = { onRespond(request) },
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

        Spacer(Modifier.height(16.dp))
        NoticeBanner(
            text = "A code is valid for 5 minutes, works once, and is never sent in a notification or stored in readable form. Generating a new code cancels the old one.",
            tone = Sky,
        )
        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun PartnerRequestCard(
    request: UnlockRequest,
    usage: LimitUi?,
    nowMs: Long,
    onRespond: () -> Unit,
) {
    val isCode = request.status == RequestStatus.CODE_ISSUED
    val codeRemaining = (request.codeExpiresAt ?: 0L) - nowMs
    val codeExpired = isCode && request.codeExpiresAt != null && codeRemaining <= 0L
    val label = request.appLabel.ifBlank { request.packageName }

    AppCard(
        containerColor = if (isCode) Sky.copy(alpha = 0.06f) else Warn.copy(alpha = 0.06f),
        borderColor = if (isCode) Sky.copy(alpha = 0.36f) else Warn.copy(alpha = 0.36f),
        contentPadding = PaddingValues(18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Monogram(label, size = 46.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleLarge, color = TextPrimary, maxLines = 1)
                Text(
                    text = "${request.focusName.ifBlank { "Focus user" }} · asked for ${grantLabel(request.requestedMinutes)} · ${formatRelativeTime(nowMs, request.createdAt)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
            Pill(
                text = when {
                    isCode && codeExpired -> "CODE EXPIRED"
                    isCode -> "CODE SENT"
                    else -> "NEW"
                },
                color = when {
                    isCode && codeExpired -> Warn
                    isCode -> Sky
                    else -> Warn
                },
                dot = true,
            )
        }

        if (request.note.isNotBlank()) {
            Spacer(Modifier.height(12.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Ink.copy(alpha = 0.55f))
                    .padding(horizontal = 14.dp, vertical = 11.dp),
            ) {
                Text(
                    text = "“${request.note}”",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextPrimary,
                )
            }
        }

        Spacer(Modifier.height(14.dp))
        if (usage != null) {
            val progress = if (usage.restOfDay || usage.effectiveLimitMs == null || usage.effectiveLimitMs <= 0L) 1f
            else (usage.usedMs.toFloat() / usage.effectiveLimitMs.toFloat()).coerceIn(0f, 1f)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = if (usage.restOfDay) {
                        "${PolicyEngine.formatDuration(usage.usedMs)} used · rest of day unlocked"
                    } else {
                        "${PolicyEngine.formatDuration(usage.usedMs)} used of ${PolicyEngine.formatDuration(usage.effectiveLimitMs ?: 0L)} allowed"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
                if (usage.locked) Pill("LOCKED", color = Danger, dot = true)
            }
            Spacer(Modifier.height(8.dp))
            UsageBar(progress = progress, color = if (usage.locked) Danger else Accent)
            Spacer(Modifier.height(5.dp))
            Text(
                text = "Usage synced from ${request.focusName.ifBlank { "the focus phone" }}'s phone. It can lag by a few seconds.",
                style = MaterialTheme.typography.bodySmall,
                color = TextFaint,
            )
        } else {
            Text(
                text = "No usage snapshot has arrived yet. You can still add time; it applies when the focus phone syncs.",
                style = MaterialTheme.typography.bodySmall,
                color = TextFaint,
            )
        }

        if (isCode) {
            Spacer(Modifier.height(12.dp))
            NoticeBanner(
                text = when {
                    codeExpired -> "The code expired before it was entered. Generate a fresh code or unlock remotely."
                    else -> "Code generated ${formatRelativeTime(nowMs, request.codeIssuedAt ?: 0L)} · expires in ${PolicyEngine.formatClock(codeRemaining)}. Waiting for ${request.focusName.ifBlank { "the focus user" }} to enter it. The code is only visible on this phone."
                },
                tone = if (codeExpired) Warn else Sky,
            )
        }

        Spacer(Modifier.height(16.dp))
        PrimaryButton(
            text = when {
                isCode && codeExpired -> "Issue a new code or unlock remotely"
                isCode -> "Manage code / add more time"
                else -> "Respond with time"
            },
            onClick = onRespond,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Outlined.Send,
        )
    }
}

@Composable
private fun PartnerLimitsTab(
    household: Household,
    isDemo: Boolean,
    activeLimits: List<AppLimit>,
    waitingLimits: List<AppLimit>,
    uiByPackage: Map<String, LimitUi>,
    deviceHealth: DeviceHealth?,
    wallNowMs: Long,
    hasUsage: Boolean,
    syncNotice: String?,
    onSwitchDemoRole: () -> Unit,
    onRemoteUnlock: (AppLimit) -> Unit,
) {
    val focusName = household.focusDisplayName
    val context = androidx.compose.ui.platform.LocalContext.current
    var editing by remember { mutableStateOf<AppLimit?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        TopBar(
            title = "Limits",
            subtitle = "Only you can change the cap",
            trailing = { if (isDemo) Pill("PARTNER", color = Accent) },
        )
        DemoPartnerStrip(isDemo, onSwitchDemoRole)

        if (!syncNotice.isNullOrBlank()) {
            NoticeBanner(text = "Sync problem: $syncNotice", tone = Danger)
            Spacer(Modifier.height(12.dp))
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "You set the cap.\nThey live with it.",
            style = MaterialTheme.typography.headlineLarge,
            color = TextPrimary,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "$focusName can propose apps, but cannot raise or remove an active limit. Top-ups apply to today only — the base cap returns tomorrow.",
            style = MaterialTheme.typography.bodyMedium,
            color = TextMuted,
        )
        Spacer(Modifier.height(18.dp))

        if (!isDemo) {
            PartnerHealthCard(health = deviceHealth, focusName = focusName, wallNowMs = wallNowMs)
            Spacer(Modifier.height(16.dp))
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            SectionLabel("ACTIVE LIMITS")
            Spacer(Modifier.width(8.dp))
            if (activeLimits.isNotEmpty()) Pill(activeLimits.size.toString(), color = Accent)
        }
        Spacer(Modifier.height(10.dp))

        if (activeLimits.isEmpty() && waitingLimits.isEmpty()) {
            AppCard {
                EmptyState(
                    icon = Icons.Outlined.Lock,
                    title = "No apps yet",
                    body = "$focusName chooses the apps that distract them on their phone. Each one shows up here for you to approve and cap.",
                )
                if (isDemo) {
                    SecondaryButton(
                        text = "Switch to Focus view to pick apps",
                        onClick = onSwitchDemoRole,
                        modifier = Modifier.fillMaxWidth(),
                        icon = Icons.Outlined.Refresh,
                    )
                }
            }
        }

        activeLimits.forEach { limit ->
            val usage = uiByPackage[limit.packageName]
            if (usage != null) {
                PartnerLimitCard(
                    usage = usage,
                    focusName = focusName,
                    hasUsage = hasUsage,
                    onEdit = { editing = limit },
                    onRemoteUnlock = { onRemoteUnlock(limit) },
                )
                Spacer(Modifier.height(12.dp))
            }
        }

        if (waitingLimits.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            SectionLabel("WAITING FOR YOUR CAP · PROPOSED BY $focusName".uppercase())
            Spacer(Modifier.height(10.dp))
            waitingLimits.forEach { limit ->
                WaitingApprovalCard(limit = limit, onSet = { editing = limit })
                Spacer(Modifier.height(10.dp))
            }
        }

        if (activeLimits.isNotEmpty() && !hasUsage) {
            Spacer(Modifier.height(4.dp))
            NoticeBanner(
                text = "Usage numbers are zero until $focusName's phone syncs its first snapshot. That takes about 10 seconds while protection is active.",
                tone = Sky,
            )
            Spacer(Modifier.height(12.dp))
        }

        Spacer(Modifier.height(10.dp))
        AppCard(containerColor = Surface1, contentPadding = PaddingValues(16.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Outlined.Info, contentDescription = null, tint = TextMuted, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "Remote unlock adds time immediately, with no code for $focusName to type. If their phone is offline, it applies as soon as the phone reconnects.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
        }
        Spacer(Modifier.height(28.dp))
    }

    val current = editing
    if (current != null) {
        LimitEditorDialog(
            limit = current,
            focusName = focusName,
            onDismiss = { editing = null },
            onSaved = { msg ->
                editing = null
                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
            },
        )
    }
}

@Composable
private fun PartnerLimitCard(
    usage: LimitUi,
    focusName: String,
    hasUsage: Boolean,
    onEdit: () -> Unit,
    onRemoteUnlock: () -> Unit,
) {
    val limit = usage.limit
    val label = limit.appLabel.ifBlank { limit.packageName }
    val progress = if (usage.restOfDay || usage.effectiveLimitMs == null || usage.effectiveLimitMs <= 0L) 1f
    else (usage.usedMs.toFloat() / usage.effectiveLimitMs.toFloat()).coerceIn(0f, 1f)
    val color = when {
        usage.locked -> Danger
        usage.restOfDay || usage.bonusMs > 0L -> Sky
        progress >= 0.85f -> Warn
        else -> Accent
    }
    val pill = when {
        usage.locked -> "LOCKED"
        usage.restOfDay -> "REST OF DAY"
        usage.bonusMs > 0L -> "TOP-UP ACTIVE"
        progress >= 0.85f -> "NEAR LIMIT"
        else -> "ON TRACK"
    }
    val detail = when {
        usage.restOfDay -> "${PolicyEngine.formatDuration(usage.usedMs)} used · unlimited for the rest of today"
        usage.bonusMs > 0L -> {
            val base = "${PolicyEngine.formatDuration(usage.usedMs)} used of ${PolicyEngine.formatDuration(usage.effectiveLimitMs ?: 0L)} allowed"
            "$base (${limit.dailyLimitMinutes}m cap + ${PolicyEngine.formatDuration(usage.bonusMs)} top-up)"
        }
        else -> "${PolicyEngine.formatDuration(usage.usedMs)} used of ${PolicyEngine.formatDuration(usage.effectiveLimitMs ?: (limit.dailyLimitMinutes * 60_000L))} allowed"
    }

    AppCard(
        containerColor = Surface1,
        borderColor = if (usage.locked) Danger.copy(alpha = 0.30f) else BorderSoft,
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
            Pill(pill, color = color, dot = true)
        }
        Spacer(Modifier.height(12.dp))
        UsageBar(progress = progress, color = color)
        if (!hasUsage) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Waiting for a usage snapshot from $focusName's phone",
                style = MaterialTheme.typography.bodySmall,
                color = TextFaint,
            )
        }
        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton(
                text = "Remote unlock",
                onClick = onRemoteUnlock,
                modifier = Modifier.weight(1f),
                icon = Icons.Outlined.Send,
                containerColor = Accent.copy(alpha = 0.10f),
                contentColor = Accent,
                borderColor = Accent.copy(alpha = 0.34f),
            )
            SecondaryButton(
                text = "Edit cap",
                onClick = onEdit,
                modifier = Modifier.weight(1f),
                icon = Icons.Outlined.Edit,
            )
        }
    }
}

@Composable
private fun WaitingApprovalCard(
    limit: AppLimit,
    onSet: () -> Unit,
) {
    val label = limit.appLabel.ifBlank { limit.packageName }
    AppCard(
        containerColor = Surface1,
        borderColor = Warn.copy(alpha = 0.26f),
        contentPadding = PaddingValues(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Monogram(label, size = 42.dp)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium, color = TextPrimary, maxLines = 1)
                Text(
                    "Proposed ${limit.proposedMinutes} min/day · not enforced until you set it",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextMuted,
                )
            }
            Pill("NEEDS CAP", color = Warn, dot = true)
        }
        Spacer(Modifier.height(12.dp))
        PrimaryButton(
            text = "Set daily limit",
            onClick = onSet,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Outlined.Lock,
        )
    }
}

@Composable
private fun LimitEditorDialog(
    limit: AppLimit,
    focusName: String,
    onDismiss: () -> Unit,
    onSaved: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var minutesText by remember(limit.packageName, limit.dailyLimitMinutes) {
        mutableStateOf((if (limit.dailyLimitMinutes > 0) limit.dailyLimitMinutes else limit.proposedMinutes).toString())
    }
    var loading by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val busy = loading != null
    val label = limit.appLabel.ifBlank { limit.packageName }
    val parsed = minutesText.toIntOrNull()
    val presets = listOf(15, 30, 45, 60, 90, 120, 180)

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        containerColor = Surface1,
        titleContentColor = TextPrimary,
        textContentColor = TextMuted,
        title = {
            Column {
                SectionLabel(if (limit.active) "EDIT ACTIVE LIMIT" else "SET DAILY LIMIT")
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Monogram(label, size = 36.dp)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(label, style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                        Text("$focusName cannot change this cap", style = MaterialTheme.typography.bodySmall, color = TextMuted)
                    }
                }
            }
        },
        text = {
            Column {
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(presets) { preset ->
                        FilterChip(
                            selected = parsed == preset,
                            onClick = {
                                minutesText = preset.toString()
                                error = null
                            },
                            label = { Text("${preset}m", fontWeight = FontWeight.Bold) },
                            shape = RoundedCornerShape(50),
                            colors = FilterChipDefaults.filterChipColors(
                                containerColor = Surface2,
                                labelColor = TextMuted,
                                selectedContainerColor = Accent,
                                selectedLabelColor = AccentInk,
                            ),
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = parsed == preset,
                                borderColor = BorderStrong,
                                selectedBorderColor = Accent,
                                selectedBorderWidth = 0.dp,
                                borderWidth = 1.dp,
                            ),
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = minutesText,
                    onValueChange = { value ->
                        minutesText = value.filter { it.isDigit() }.take(4)
                        error = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("Minutes per day") },
                    suffix = { Text("min", color = TextMuted) },
                    singleLine = true,
                    enabled = !busy,
                    isError = parsed != null && parsed !in 1..AppRepository.MAX_DAILY_MINUTES,
                    shape = ControlShape,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Accent,
                        unfocusedBorderColor = BorderStrong,
                        focusedContainerColor = Surface2,
                        unfocusedContainerColor = Surface2,
                        cursorColor = Accent,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                        focusedLabelColor = Accent,
                        unfocusedLabelColor = TextMuted,
                        focusedSuffixColor = TextMuted,
                        unfocusedSuffixColor = TextMuted,
                    ),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "1 minute to 24 hours. Saving a new cap resets today's top-ups for this app and invalidates outstanding codes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                )
                if (!error.isNullOrBlank()) {
                    Spacer(Modifier.height(10.dp))
                    NoticeBanner(text = error.orEmpty(), tone = Danger)
                }
                if (limit.active) {
                    Spacer(Modifier.height(6.dp))
                    TextButton(
                        onClick = {
                            if (busy) return@TextButton
                            error = null
                            scope.launch {
                                loading = "remove"
                                val result = AppGraph.repository.removeLimit(limit.packageName)
                                loading = null
                                result.fold(
                                    onSuccess = { onSaved("Limit removed for $label") },
                                    onFailure = { error = it.message ?: "Could not remove the limit." },
                                )
                            }
                        },
                        enabled = !busy,
                    ) {
                        Text(if (loading == "remove") "Removing…" else "Remove limit", color = Danger)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (busy) return@TextButton
                    val minutes = minutesText.toIntOrNull()
                    if (minutes == null || minutes !in 1..AppRepository.MAX_DAILY_MINUTES) {
                        error = "Choose between 1 minute and 1,440 minutes per day."
                        return@TextButton
                    }
                    error = null
                    scope.launch {
                        loading = "save"
                        val result = AppGraph.repository.setLimit(limit.packageName, label, minutes)
                        loading = null
                        result.fold(
                            onSuccess = { onSaved("$label limited to $minutes min/day") },
                            onFailure = { error = it.message ?: "Could not save the limit." },
                        )
                    }
                },
                enabled = !busy,
            ) {
                Text(
                    text = when {
                        loading == "save" -> "Saving…"
                        limit.active -> "Save limit"
                        else -> "Activate limit"
                    },
                    color = Accent,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) {
                Text("Cancel", color = TextMuted)
            }
        },
    )
}

@Composable
private fun PartnerHealthCard(
    health: DeviceHealth?,
    focusName: String,
    wallNowMs: Long,
) {
    when {
        health == null -> NoticeBanner(
            text = "Waiting for $focusName's phone to check in. Once they sign in and open AntiDoomscroller, protection status appears here.",
            tone = Warn,
        )
        !health.coreReady -> {
            val missing = buildList {
                if (!health.usageAccess) add("Usage access")
                if (!health.accessibilityEnabled) add("Accessibility service")
            }
            AppCard(containerColor = Danger.copy(alpha = 0.07f), borderColor = Danger.copy(alpha = 0.32f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Pill("PROTECTION OFF", color = Danger, dot = true)
                    Spacer(Modifier.weight(1f))
                    Text(formatRelativeTime(wallNowMs, health.lastSeenAt), style = MaterialTheme.typography.bodySmall, color = TextFaint)
                }
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "Limits aren't being enforced on $focusName's phone.",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "Missing: ${missing.joinToString(" and ")}. Ask them to finish setup under Protection. Until then apps won't lock.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                )
                if (!health.notificationsEnabled) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Notifications are also off, so they may miss code-ready alerts.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted,
                    )
                }
            }
        }
        wallNowMs - health.lastSeenAt > STALE_CHECKIN_MS -> NoticeBanner(
            text = "Last check-in from $focusName's phone was ${formatRelativeTime(wallNowMs, health.lastSeenAt)}. It may be offline, force-stopped, or protection may be off.",
            tone = Danger,
        )
        !health.batteryExempt -> NoticeBanner(
            text = "Protection is active on $focusName's phone, but battery optimization is on. Ask them to allow unrestricted battery use so Android doesn't pause it.",
            tone = Warn,
        )
        else -> NoticeBanner(
            text = "Protection active on $focusName's phone · checked in ${formatRelativeTime(wallNowMs, health.lastSeenAt)} · ${if (health.engine == "managed") "managed engine" else "overlay engine"}.",
            tone = Accent,
        )
    }
}

@Composable
private fun PartnerHouseholdTab(
    household: Household,
    isDemo: Boolean,
    deviceHealth: DeviceHealth?,
    wallNowMs: Long,
    syncNotice: String?,
    onSwitchDemoRole: () -> Unit,
    onSignOut: () -> Unit,
) {
    val focusName = household.focusDisplayName
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp),
    ) {
        TopBar(
            title = "Household",
            subtitle = "Your role and the key you hold",
            trailing = { if (isDemo) Pill("PARTNER", color = Accent) },
        )
        DemoPartnerStrip(isDemo, onSwitchDemoRole)

        if (!syncNotice.isNullOrBlank()) {
            NoticeBanner(text = "Sync problem: $syncNotice", tone = Danger)
            Spacer(Modifier.height(12.dp))
        }

        Spacer(Modifier.height(8.dp))
        Text(
            text = "You're the\nkey holder.",
            style = MaterialTheme.typography.headlineLarge,
            color = TextPrimary,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            text = "$focusName does the focusing. You decide when the limit can bend.",
            style = MaterialTheme.typography.bodyMedium,
            color = TextMuted,
        )
        Spacer(Modifier.height(18.dp))

        if (!isDemo) {
            PartnerHealthCard(health = deviceHealth, focusName = focusName, wallNowMs = wallNowMs)
            Spacer(Modifier.height(14.dp))
        }

        AppCard {
            KeyValueRow("Household", household.name)
            KeyValueRow("Focus user", focusName)
            KeyValueRow("You", "Accountability partner", valueColor = Accent)
            KeyValueRow("Reset timezone", household.timezone)
            KeyValueRow("Sync", if (isDemo) "Local demo (this phone)" else "Firebase live", valueColor = if (isDemo) Sky else Accent)
        }

        Spacer(Modifier.height(14.dp))
        AppCard {
            SectionLabel("WHAT YOUR KEY CAN DO")
            Spacer(Modifier.height(12.dp))
            PartnerPowerRow(Icons.Outlined.Lock, "Set and change limits", "Only you can activate, edit, or remove an active daily cap.")
            Spacer(Modifier.height(12.dp))
            PartnerPowerRow(Icons.Outlined.Send, "Unlock remotely", "Add 5, 15, 30, 60 minutes or the rest of today from anywhere. No code is needed.")
            Spacer(Modifier.height(12.dp))
            PartnerPowerRow(Icons.Outlined.CheckCircle, "Send a one-time code", "A 6-digit code shown only on this phone. It expires in 5 minutes and works once.")
            Spacer(Modifier.height(12.dp))
            PartnerPowerRow(Icons.Outlined.Warning, "See protection health", "If $focusName's phone stops checking in or permissions are revoked, you see it here.")
        }

        Spacer(Modifier.height(14.dp))
        NoticeBanner(
            text = "Privacy: you see foreground time for limited apps, unlock requests, and protection health. You never see what $focusName views or types.",
            tone = Sky,
        )

        if (isDemo) {
            Spacer(Modifier.height(14.dp))
            AppCard(containerColor = Sky.copy(alpha = 0.06f), borderColor = Sky.copy(alpha = 0.24f)) {
                SectionLabel("DEMO CONTROLS", color = Sky)
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "You're viewing the Partner. Switch to the Focus user to pick apps, send a request, and enter a code. Demo data lives only on this phone.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                )
                Spacer(Modifier.height(12.dp))
                PrimaryButton(
                    text = "Switch to Focus view",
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
        Spacer(Modifier.height(28.dp))
    }
}

@Composable
private fun PartnerPowerRow(icon: ImageVector, title: String, body: String) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(30.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Accent.copy(alpha = 0.10f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = Accent, modifier = Modifier.size(16.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = TextPrimary)
            Text(body, style = MaterialTheme.typography.bodySmall, color = TextMuted)
        }
    }
}

@Composable
private fun GrantTargetSheet(
    target: GrantTarget?,
    household: Household,
    onDismiss: () -> Unit,
    onDone: (String) -> Unit,
    onCodeIssued: (GrantTarget, IssuedCode) -> Unit,
) {
    val current = target ?: return
    GrantActionSheet(
        request = current.request,
        packageName = current.packageName,
        appLabel = current.appLabel,
        partnerName = household.partnerDisplayName,
        onDismiss = onDismiss,
        onDone = onDone,
        onCodeIssued = { issued -> onCodeIssued(current, issued) },
    )
}

private const val STALE_CHECKIN_MS = 3 * 60 * 1000L
