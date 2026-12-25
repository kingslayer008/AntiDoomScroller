package com.antidoomscroller.ui

import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Send
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.antidoomscroller.AppGraph
import com.antidoomscroller.model.Household
import com.antidoomscroller.model.Role
import kotlinx.coroutines.launch

private enum class SetupMode { CREATE, JOIN }

@Composable
fun HouseholdSetupScreen(userName: String, initialNotice: String? = null) {
    val scope = rememberCoroutineScope()
    var mode by rememberSaveable { mutableStateOf(SetupMode.CREATE) }
    var creatorRole by rememberSaveable { mutableStateOf(Role.FOCUS) }
    var inviteCode by rememberSaveable { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun create() {
        if (loading) return
        error = null
        scope.launch {
            loading = true
            val result = AppGraph.repository.createHousehold(creatorRole)
            loading = false
            result.exceptionOrNull()?.let { error = it.message }
        }
    }

    fun join() {
        if (loading) return
        error = null
        val code = inviteCode.trim().uppercase()
        if (code.length < 4) {
            error = "Enter the invite code your partner shared with you."
            return
        }
        scope.launch {
            loading = true
            val result = AppGraph.repository.joinHousehold(code)
            loading = false
            result.exceptionOrNull()?.let { error = it.message }
        }
    }

    ScreenBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp),
        ) {
            Spacer(Modifier.height(14.dp))
            TopBar(
                subtitle = "Signed in as $userName",
                trailing = {
                    TextButton(onClick = { scope.launch { AppGraph.repository.signOut() } }) {
                        Text("Sign out", color = TextMuted)
                    }
                },
            )
            Spacer(Modifier.height(22.dp))
            Text(
                text = "Two people.\nOne shared limit.",
                style = MaterialTheme.typography.displayMedium,
                color = TextPrimary,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "One person focuses. The other holds the key. Connect your phones to start.",
                style = MaterialTheme.typography.bodyLarge,
                color = TextMuted,
            )
            Spacer(Modifier.height(24.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Surface1)
                    .border(1.dp, BorderSoft, RoundedCornerShape(16.dp))
                    .padding(4.dp),
            ) {
                SetupTab("Start a household", mode == SetupMode.CREATE, Modifier.weight(1f)) {
                    mode = SetupMode.CREATE
                    error = null
                }
                SetupTab("Join with a code", mode == SetupMode.JOIN, Modifier.weight(1f)) {
                    mode = SetupMode.JOIN
                    error = null
                }
            }
            Spacer(Modifier.height(16.dp))

            if (mode == SetupMode.CREATE) {
                SectionLabel("I AM THE…")
                Spacer(Modifier.height(10.dp))
                RoleChoiceCard(
                    selected = creatorRole == Role.FOCUS,
                    title = "Focus user",
                    badge = "MY SCREEN TIME",
                    body = "I'll pick the apps that distract me and propose a daily limit. My partner approves the final minutes.",
                    onClick = { creatorRole = Role.FOCUS },
                )
                Spacer(Modifier.height(12.dp))
                RoleChoiceCard(
                    selected = creatorRole == Role.PARTNER,
                    title = "Accountability partner",
                    badge = "I HOLD THE KEY",
                    body = "I'll set limits and control unlock codes. My focus user cannot raise or remove their own limits.",
                    onClick = { creatorRole = Role.PARTNER },
                )
                Spacer(Modifier.height(18.dp))
                PrimaryButton(
                    text = "Create household",
                    onClick = ::create,
                    modifier = Modifier.fillMaxWidth(),
                    loading = loading,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "You'll get an invite code to send to the other person. Nothing is enforced until they join and a limit is set.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                )
            } else {
                AppCard {
                    SectionLabel("INVITE CODE")
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = inviteCode,
                        onValueChange = { value ->
                            inviteCode = value.uppercase().filter { it.isLetterOrDigit() }.take(8)
                            error = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        placeholder = { Text("e.g. K7M2QX", fontFamily = FontFamily.Monospace, letterSpacing = 3.sp) },
                        singleLine = true,
                        shape = ControlShape,
                        textStyle = MaterialTheme.typography.titleLarge.copy(
                            fontFamily = FontFamily.Monospace,
                            letterSpacing = 3.sp,
                            color = TextPrimary,
                        ),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            autoCorrectEnabled = false,
                            imeAction = ImeAction.Done,
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Accent,
                            unfocusedBorderColor = BorderStrong,
                            focusedContainerColor = Surface2,
                            unfocusedContainerColor = Surface2,
                            cursorColor = Accent,
                            focusedTextColor = TextPrimary,
                            unfocusedTextColor = TextPrimary,
                            focusedPlaceholderColor = TextFaint,
                            unfocusedPlaceholderColor = TextFaint,
                        ),
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = "Your role is assigned automatically: if you started the household you are the focus user, otherwise you are the partner.",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextFaint,
                    )
                }
                Spacer(Modifier.height(18.dp))
                PrimaryButton(
                    text = "Join household",
                    onClick = ::join,
                    modifier = Modifier.fillMaxWidth(),
                    loading = loading,
                )
                Spacer(Modifier.height(10.dp))
                Text(
                    text = "The code works once and expires after 24 hours.",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextFaint,
                )
            }

            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(14.dp))
                NoticeBanner(text = error.orEmpty(), tone = Danger)
            } else if (!initialNotice.isNullOrBlank()) {
                Spacer(Modifier.height(14.dp))
                NoticeBanner(text = initialNotice, tone = Warn)
            }
            Spacer(Modifier.height(28.dp))
        }
    }
}

@Composable
private fun SetupTab(text: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) Accent else androidx.compose.ui.graphics.Color.Transparent)
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp, horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            color = if (selected) AccentInk else TextMuted,
        )
    }
}

@Composable
private fun RoleChoiceCard(
    selected: Boolean,
    title: String,
    badge: String,
    body: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(if (selected) Accent.copy(alpha = 0.08f) else Surface1)
            .border(
                width = if (selected) 1.5.dp else 1.dp,
                color = if (selected) Accent.copy(alpha = 0.7f) else BorderSoft,
                shape = CardShape,
            )
            .clickable(onClick = onClick)
            .padding(18.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            modifier = Modifier
                .padding(top = 2.dp)
                .size(22.dp)
                .clip(RoundedCornerShape(50))
                .border(
                    width = if (selected) 6.dp else 1.5.dp,
                    color = if (selected) Accent else BorderStrong,
                    shape = RoundedCornerShape(50),
                ),
        )
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleLarge, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            Text(
                text = badge,
                style = MaterialTheme.typography.labelSmall,
                color = if (selected) Accent else TextMuted,
            )
            Spacer(Modifier.height(8.dp))
            Text(body, style = MaterialTheme.typography.bodyMedium, color = TextMuted)
        }
    }
}

@Composable
fun WaitingForPartnerScreen(
    household: Household,
    role: Role,
    nowMs: Long,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var rotating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val code = household.inviteCode
    val expired = household.inviteExpiresAt in 1..nowMs
    val isFocus = role == Role.FOCUS

    fun rotate() {
        if (rotating) return
        scope.launch {
            rotating = true
            error = null
            val result = AppGraph.repository.rotateInvite()
            rotating = false
            result.exceptionOrNull()?.let { error = it.message }
        }
    }

    ScreenBackground {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp),
        ) {
            Spacer(Modifier.height(14.dp))
            TopBar(
                subtitle = if (isFocus) "Focus user · setting up" else "Partner · setting up",
                trailing = {
                    TextButton(onClick = { scope.launch { AppGraph.repository.signOut() } }) {
                        Text("Sign out", color = TextMuted)
                    }
                },
            )
            Spacer(Modifier.height(22.dp))
            Pill(if (isFocus) "WAITING FOR YOUR PARTNER" else "WAITING FOR YOUR FOCUS USER", dot = true, color = Accent)
            Spacer(Modifier.height(16.dp))
            Text(
                text = if (isFocus) "Your side is ready.\nSend the key." else "You're in.\nInvite your focus user.",
                style = MaterialTheme.typography.displayMedium,
                color = TextPrimary,
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = if (isFocus) {
                    "Share this one-time invite code with your accountability partner. Once they join, they can set your limits and hold your unlock codes."
                } else {
                    "Share this one-time invite code with the person you're helping. Once they join, they can pick their apps and propose daily limits."
                },
                style = MaterialTheme.typography.bodyLarge,
                color = TextMuted,
            )
            Spacer(Modifier.height(24.dp))

            AppCard(
                containerColor = if (expired || code == null) Surface1 else Accent.copy(alpha = 0.06f),
                borderColor = if (expired || code == null) BorderSoft else Accent.copy(alpha = 0.35f),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SectionLabel("YOUR INVITE CODE")
                    if (code != null && !expired) {
                        Pill("SINGLE USE", color = Sky)
                    }
                }
                Spacer(Modifier.height(16.dp))
                if (code == null || expired) {
                    Text(
                        text = "This invite code is no longer valid.",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = "Generate a fresh code and send it to the other person.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TextMuted,
                    )
                } else {
                    Text(
                        text = code.chunked(1).joinToString("  "),
                        modifier = Modifier.fillMaxWidth(),
                        color = Accent,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 28.sp,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                        letterSpacing = 2.sp,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        text = "Expires ${formatDateTime(household.inviteExpiresAt, household.timezone)}",
                        modifier = Modifier.fillMaxWidth(),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextFaint,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
                Spacer(Modifier.height(18.dp))
                if (code != null && !expired) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        PrimaryButton(
                            text = "Copy code",
                            onClick = {
                                clipboard.setText(AnnotatedString(code))
                                Toast.makeText(context, "Invite code copied", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f),
                        )
                        SecondaryButton(
                            text = "Share",
                            onClick = {
                                val share = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(
                                        Intent.EXTRA_TEXT,
                                        "Join my AntiDoomscroller household with invite code $code. It expires in 24 hours.",
                                    )
                                }
                                context.startActivity(Intent.createChooser(share, "Share invite code"))
                            },
                            modifier = Modifier.weight(1f),
                            icon = Icons.Outlined.Send,
                        )
                    }
                    Spacer(Modifier.height(10.dp))
                    TextButton(
                        onClick = ::rotate,
                        enabled = !rotating,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Refresh, contentDescription = null, tint = TextMuted, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(6.dp))
                        Text(if (rotating) "Generating…" else "Generate a new code", color = TextMuted)
                    }
                } else {
                    PrimaryButton(
                        text = if (rotating) "Generating…" else "Generate a new invite code",
                        onClick = ::rotate,
                        modifier = Modifier.fillMaxWidth(),
                        loading = rotating,
                        icon = Icons.Outlined.Refresh,
                    )
                }
            }

            if (!error.isNullOrBlank()) {
                Spacer(Modifier.height(14.dp))
                NoticeBanner(text = error.orEmpty(), tone = Danger)
            }

            Spacer(Modifier.height(22.dp))
            SectionLabel("WHAT HAPPENS NEXT")
            Spacer(Modifier.height(12.dp))
            NextStep(1, if (isFocus) "Your partner joins and becomes the key holder." else "Your focus user joins with this code.")
            NextStep(2, if (isFocus) "You pick the apps that distract you and propose daily limits." else "They pick their distracting apps and propose daily limits.")
            NextStep(3, if (isFocus) "They set the final minutes. Only they can add time or unlock early." else "You set the final minutes. Only you can issue codes or remote-unlock early.")
            Spacer(Modifier.height(8.dp))
            NoticeBanner(
                text = "Nothing is blocked yet. Protection starts after both people join and at least one active limit is set.",
                tone = Warn,
            )
            Spacer(Modifier.height(28.dp))
        }
    }
}

@Composable
private fun NextStep(number: Int, text: String) {
    Row(
        modifier = Modifier.padding(bottom = 12.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            Icons.Outlined.CheckCircle,
            contentDescription = null,
            tint = Accent,
            modifier = Modifier
                .padding(top = 1.dp)
                .size(18.dp),
        )
        Spacer(Modifier.size(10.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = TextMuted)
    }
}
