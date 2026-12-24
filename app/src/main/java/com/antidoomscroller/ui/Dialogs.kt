package com.antidoomscroller.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.antidoomscroller.AppGraph
import com.antidoomscroller.enforcement.PolicyEngine
import com.antidoomscroller.model.GRANT_CHOICES
import com.antidoomscroller.model.GRANT_REST_OF_DAY
import com.antidoomscroller.model.Grant
import com.antidoomscroller.model.IssuedCode
import com.antidoomscroller.model.UnlockRequest
import com.antidoomscroller.model.grantLabel
import kotlinx.coroutines.launch

tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
private fun GrantChip(
    choice: Int,
    selectedChoice: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isSelected = choice == selectedChoice
    FilterChip(
        selected = isSelected,
        onClick = { onSelect(choice) },
        modifier = modifier,
        label = {
            Text(
                text = grantLabel(choice),
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                maxLines = 1,
            )
        },
        shape = RoundedCornerShape(50),
        colors = FilterChipDefaults.filterChipColors(
            containerColor = Surface2,
            labelColor = TextMuted,
            selectedContainerColor = Accent,
            selectedLabelColor = AccentInk,
        ),
        border = FilterChipDefaults.filterChipBorder(
            enabled = true,
            selected = isSelected,
            borderColor = BorderStrong,
            selectedBorderColor = Accent,
            selectedBorderWidth = 0.dp,
            borderWidth = 1.dp,
        ),
    )
}

@Composable
fun GrantChoices(
    selected: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Show every choice without horizontal scrolling: four top-ups on one row and the
    // rest-of-day choice full-width beneath them.
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            GRANT_CHOICES.filter { it != GRANT_REST_OF_DAY }.forEach { choice ->
                GrantChip(
                    choice = choice,
                    selectedChoice = selected,
                    onSelect = onSelect,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        GrantChip(
            choice = GRANT_REST_OF_DAY,
            selectedChoice = selected,
            onSelect = onSelect,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RequestUnlockSheet(
    packageName: String,
    appLabel: String,
    usedMs: Long,
    limitMs: Long?,
    partnerName: String,
    onDismiss: () -> Unit,
    onSubmitted: (requestId: String, choice: Int) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var choice by remember { mutableStateOf(15) }
    var note by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = { if (!loading) onDismiss() },
        sheetState = sheetState,
        containerColor = Surface1,
        contentColor = TextPrimary,
        dragHandle = { Box(Modifier.padding(top = 12.dp, bottom = 6.dp).size(width = 38.dp, height = 4.dp).clip(RoundedCornerShape(50)).background(BorderStrong)) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
                .navigationBarsPadding()
                .padding(bottom = 22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Monogram(appLabel.ifBlank { packageName }, size = 46.dp)
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    SectionLabel("REQUEST MORE TIME")
                    Spacer(Modifier.height(2.dp))
                    Text(appLabel.ifBlank { packageName }, style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                }
            }
            Spacer(Modifier.height(10.dp))
            Text(
                text = if (limitMs != null) {
                    "${PolicyEngine.formatDuration(usedMs)} used of ${PolicyEngine.formatDuration(limitMs)} allowed today."
                } else {
                    "This app's allowance is finished for today."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = TextMuted,
            )

            Spacer(Modifier.height(22.dp))
            SectionLabel("HOW MUCH EXTRA TIME DO YOU NEED?")
            Spacer(Modifier.height(10.dp))
            GrantChoices(selected = choice, onSelect = { choice = it })
            Spacer(Modifier.height(8.dp))
            Text(
                text = "$partnerName chooses the final amount and can give less.",
                style = MaterialTheme.typography.bodySmall,
                color = TextFaint,
            )

            Spacer(Modifier.height(18.dp))
            OutlinedTextField(
                value = note,
                onValueChange = { note = it.take(280) },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Note for $partnerName (optional)") },
                placeholder = { Text("Why do you need a little more time?") },
                minLines = 2,
                maxLines = 4,
                shape = ControlShape,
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
                    focusedPlaceholderColor = TextFaint,
                    unfocusedPlaceholderColor = TextFaint,
                ),
            )

            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(12.dp))
                NoticeBanner(text = error.orEmpty(), tone = Danger)
            }

            Spacer(Modifier.height(18.dp))
            NoticeBanner(
                text = "$partnerName can unlock remotely or send a one-time code. You get the extra time as soon as they approve.",
                tone = Sky,
            )
            Spacer(Modifier.height(16.dp))
            PrimaryButton(
                text = "Send request",
                onClick = {
                    if (loading) return@PrimaryButton
                    error = null
                    scope.launch {
                        loading = true
                        val result = AppGraph.repository.requestUnlock(packageName, appLabel, choice, note)
                        loading = false
                        result.fold(
                            onSuccess = { onSubmitted(it, choice) },
                            onFailure = { error = it.message ?: "Could not send the request." },
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                loading = loading,
                icon = Icons.Outlined.Send,
            )
            Spacer(Modifier.height(6.dp))
            TextButton(
                onClick = onDismiss,
                enabled = !loading,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Not now", color = TextMuted)
            }
        }
    }
}

/**
 * Partner-side action sheet. GrantRequest can be a pending request or a proactive remote unlock
 * for an active app limit. Both remote unlock and one-time code issuance are available for
 * requests; proactive actions only use remote unlock because a code needs a request to bind to.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun GrantActionSheet(
    request: UnlockRequest?,
    packageName: String,
    appLabel: String,
    partnerName: String,
    onDismiss: () -> Unit,
    onDone: (message: String) -> Unit,
    onCodeIssued: (IssuedCode) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    var choice by remember {
        mutableStateOf(request?.grantMinutes ?: request?.requestedMinutes ?: 15)
    }
    var loadingAction by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val busy = loadingAction != null

    ModalBottomSheet(
        onDismissRequest = { if (!busy) onDismiss() },
        sheetState = sheetState,
        containerColor = Surface1,
        contentColor = TextPrimary,
        dragHandle = { Box(Modifier.padding(top = 12.dp, bottom = 6.dp).size(width = 38.dp, height = 4.dp).clip(RoundedCornerShape(50)).background(BorderStrong)) },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp)
                .navigationBarsPadding()
                .padding(bottom = 22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Monogram(appLabel.ifBlank { packageName }, size = 46.dp)
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    SectionLabel(if (request != null) "UNLOCK REQUEST" else "REMOTE UNLOCK")
                    Spacer(Modifier.height(2.dp))
                    Text(appLabel.ifBlank { packageName }, style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                }
            }
            Spacer(Modifier.height(10.dp))
            if (request != null) {
                Text(
                    text = "${request.focusName.ifBlank { "Your focus user" }} asked for ${grantLabel(request.requestedMinutes)}" +
                        if (request.note.isNotBlank()) " — “${request.note}”" else ".",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                )
            } else {
                Text(
                    text = "Add time to today's allowance from anywhere. Your focus user does not need to request it or type a code.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TextMuted,
                )
            }

            Spacer(Modifier.height(22.dp))
            SectionLabel("HOW MUCH TIME WILL YOU GIVE?")
            Spacer(Modifier.height(10.dp))
            GrantChoices(selected = choice, onSelect = { choice = it; error = null })
            Spacer(Modifier.height(8.dp))
            Text(
                text = "Works as a top-up on today's limit. Once the extra time is used, the app locks again.",
                style = MaterialTheme.typography.bodySmall,
                color = TextFaint,
            )

            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(14.dp))
                NoticeBanner(text = error.orEmpty(), tone = Danger)
            }

            Spacer(Modifier.height(20.dp))
            PrimaryButton(
                text = if (loadingAction == "remote") "Unlocking remotely…" else "Unlock remotely now",
                onClick = {
                    if (busy) return@PrimaryButton
                    error = null
                    scope.launch {
                        loadingAction = "remote"
                        val result = AppGraph.repository.remoteGrant(
                            requestId = request?.id,
                            packageName = packageName,
                            appLabel = appLabel,
                            grantMinutes = choice,
                        )
                        loadingAction = null
                        result.fold(
                            onSuccess = {
                                onDone(
                                    if (choice == GRANT_REST_OF_DAY) {
                                        "Unlocked remotely for the rest of today"
                                    } else {
                                        "Unlocked remotely · ${grantLabel(choice)} added"
                                    },
                                )
                            },
                            onFailure = { error = it.message ?: "Remote unlock failed." },
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                loading = loadingAction == "remote",
                enabled = !busy,
                icon = Icons.Outlined.Send,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = "No code needed. Applies as soon as your focus phone is online.",
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall,
                color = TextFaint,
                textAlign = TextAlign.Center,
            )

            if (request != null) {
                Spacer(Modifier.height(18.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f).height(1.dp).background(BorderSoft))
                    Text("OR SEND A CODE", modifier = Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelSmall, color = TextFaint)
                    Box(Modifier.weight(1f).height(1.dp).background(BorderSoft))
                }
                Spacer(Modifier.height(18.dp))
                SecondaryButton(
                    text = if (loadingAction == "code") "Generating code…" else if (request.grantMinutes == choice && request.status == com.antidoomscroller.model.RequestStatus.CODE_ISSUED) "Replace current code" else "Generate a 6-digit code instead",
                    onClick = {
                        if (busy) return@SecondaryButton
                        error = null
                        scope.launch {
                            loadingAction = "code"
                            val result = AppGraph.repository.issueCode(request.id, choice)
                            loadingAction = null
                            result.fold(
                                onSuccess = { onCodeIssued(it) },
                                onFailure = { error = it.message ?: "Could not generate a code." },
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    icon = Icons.Outlined.Lock,
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Shown only on this phone. Read it to ${request.focusName.ifBlank { "your focus user" }} — it expires in 5 minutes and works once.",
                    modifier = Modifier.fillMaxWidth(),
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                    textAlign = TextAlign.Center,
                )

                Spacer(Modifier.height(8.dp))
                TextButton(
                    onClick = {
                        if (busy) return@TextButton
                        error = null
                        scope.launch {
                            loadingAction = "deny"
                            val result = AppGraph.repository.denyRequest(request.id)
                            loadingAction = null
                            result.fold(
                                onSuccess = { onDone("Request declined") },
                                onFailure = { error = it.message ?: "Could not decline the request." },
                            )
                        }
                    },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(if (loadingAction == "deny") "Declining…" else "Decline request", color = Danger)
                }
            } else {
                Spacer(Modifier.height(12.dp))
                SecondaryButton(
                    text = "Close",
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                )
            }
        }
    }
}

@Composable
fun IssuedCodeDialog(
    requestId: String,
    appLabel: String,
    initial: IssuedCode,
    onNewCode: (IssuedCode) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    var issued by remember { mutableStateOf(initial) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // Keep the code out of screenshots and the recents preview while it is on screen.
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    // Re-anchor to server time if the device clock is far off, so the countdown is meaningful.
    LaunchedEffect(requestId) {
        runCatching { AppGraph.repository.syncClock() }
    }

    Dialog(
        onDismissRequest = { if (!loading) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false, dismissOnClickOutside = false),
    ) {
        // Read the ticking clock inside the dialog content so the countdown recomposes itself.
        rememberNow(250).value
        val trustedNow = AppGraph.clock.nowMs()
        val remaining = issued.expiresAt - trustedNow
        val expired = remaining <= 0L
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .clip(RoundedCornerShape(28.dp))
                .background(Surface1)
                .border(1.dp, Accent.copy(alpha = 0.32f), RoundedCornerShape(28.dp))
                .padding(22.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Monogram(appLabel.ifBlank { "App" }, size = 44.dp)
                Spacer(Modifier.size(12.dp))
                Column(Modifier.weight(1f)) {
                    SectionLabel(if (expired) "CODE EXPIRED" else "CODE READY · THIS PHONE ONLY", color = if (expired) Danger else Accent)
                    Spacer(Modifier.height(2.dp))
                    Text(appLabel.ifBlank { "Your app" }, style = MaterialTheme.typography.titleLarge, color = TextPrimary)
                }
                Pill(grantLabel(issued.grantMinutes), color = if (issued.grantMinutes == GRANT_REST_OF_DAY) Sky else Accent)
            }

            Spacer(Modifier.height(20.dp))
            CodeDisplay(code = issued.code, muted = expired)
            Spacer(Modifier.height(14.dp))

            Text(
                text = if (expired) "This code has expired." else "Expires in ${PolicyEngine.formatClock(remaining)}",
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.titleMedium,
                color = if (expired || remaining < 60_000L) Warn else Accent,
                textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Read it aloud or show it only to your focus user. It works once, and generating a new code cancels this one.",
                modifier = Modifier.fillMaxWidth(),
                style = MaterialTheme.typography.bodySmall,
                color = TextMuted,
                textAlign = TextAlign.Center,
            )

            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(12.dp))
                NoticeBanner(text = error.orEmpty(), tone = Danger)
            }

            Spacer(Modifier.height(20.dp))
            PrimaryButton(
                text = if (loading) "Generating…" else if (expired) "Generate a fresh code" else "Generate a new code",
                onClick = {
                    if (loading) return@PrimaryButton
                    error = null
                    scope.launch {
                        loading = true
                        val result = AppGraph.repository.issueCode(requestId, issued.grantMinutes)
                        loading = false
                        result.fold(
                            onSuccess = {
                                issued = it
                                onNewCode(it)
                            },
                            onFailure = { error = it.message ?: "Could not generate a new code." },
                        )
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                loading = loading,
                icon = Icons.Outlined.Lock,
            )
            Spacer(Modifier.height(8.dp))
            SecondaryButton(
                text = "Done — hide code",
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth(),
                enabled = !loading,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Outlined.Lock, contentDescription = null, tint = TextFaint, modifier = Modifier.size(12.dp))
                Spacer(Modifier.size(5.dp))
                Text("Screenshot protection is on", style = MaterialTheme.typography.labelSmall, color = TextFaint)
            }
        }
    }
}
