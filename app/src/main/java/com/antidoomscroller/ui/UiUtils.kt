package com.antidoomscroller.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Wall clock that ticks while a composable is on screen. Use TrustedClock for enforcement. */
@Composable
fun rememberNow(intervalMs: Long = 1_000L): State<Long> = produceState(
    initialValue = System.currentTimeMillis(),
    key1 = intervalMs,
) {
    while (true) {
        value = System.currentTimeMillis()
        delay(intervalMs)
    }
}

fun formatTimeOfDay(epochMs: Long, timezone: String): String = try {
    val zone = ZoneId.of(timezone)
    DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
        .format(Instant.ofEpochMilli(epochMs).atZone(zone))
} catch (_: Exception) {
    "—"
}

fun formatDateTime(epochMs: Long, timezone: String): String = try {
    val zone = ZoneId.of(timezone)
    val date = Instant.ofEpochMilli(epochMs).atZone(zone)
    DateTimeFormatter.ofPattern("d MMM, h:mm a", Locale.getDefault()).format(date)
} catch (_: Exception) {
    "—"
}

fun formatRelativeTime(nowMs: Long, thenMs: Long): String {
    if (thenMs <= 0L) return "never"
    val diff = (nowMs - thenMs).coerceAtLeast(0L)
    val minutes = diff / 60_000L
    return when {
        minutes < 1L -> "just now"
        minutes < 60L -> "${minutes}m ago"
        minutes < 24L * 60L -> "${minutes / 60L}h ago"
        else -> "${minutes / (24L * 60L)}d ago"
    }
}

fun progressFor(usedMs: Long, limitMs: Long?): Float {
    if (limitMs == null || limitMs <= 0L) return 1f
    return (usedMs.toDouble() / limitMs.toDouble()).toFloat().coerceIn(0f, 1f)
}
