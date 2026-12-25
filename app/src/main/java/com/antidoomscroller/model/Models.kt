package com.antidoomscroller.model

enum class Role(val wire: String) {
    FOCUS("focus"),
    PARTNER("partner");

    companion object {
        fun fromWire(value: String?): Role? = entries.firstOrNull { it.wire == value }
    }
}

sealed interface SessionState {
    data object Loading : SessionState
    data class SignedOut(val firebaseReady: Boolean, val notice: String? = null) : SessionState
    data class SignedIn(
        val uid: String,
        val email: String,
        val name: String,
        val isDemo: Boolean,
        val demoRole: Role? = null,
    ) : SessionState
}

data class Household(
    val id: String,
    val name: String,
    val focusUid: String?,
    val partnerUid: String?,
    val focusName: String,
    val partnerName: String,
    val inviteCode: String?,
    val timezone: String,
    val policyVersion: Long,
    val inviteExpiresAt: Long = 0L,
) {
    val bothJoined: Boolean get() = focusUid != null && partnerUid != null
    val partnerDisplayName: String get() = partnerName.ifBlank { "your partner" }
    val focusDisplayName: String get() = focusName.ifBlank { "your focus user" }
}

data class AppLimit(
    val packageName: String,
    val appLabel: String,
    val dailyLimitMinutes: Int,
    val proposedMinutes: Int,
    /** Incremented by the partner's cap changes; grants from older epochs no longer count. */
    val capEpoch: Int = 0,
) {
    val active: Boolean get() = dailyLimitMinutes > 0
}

enum class RequestStatus {
    PENDING, CODE_ISSUED, REDEEMED, DENIED, CANCELLED, EXPIRED, UNKNOWN;

    val isOpen: Boolean get() = this == PENDING || this == CODE_ISSUED

    companion object {
        fun from(value: String?): RequestStatus = when (value) {
            "PENDING" -> PENDING
            "CODE_ISSUED" -> CODE_ISSUED
            "REDEEMED" -> REDEEMED
            "DENIED" -> DENIED
            "CANCELLED" -> CANCELLED
            "EXPIRED" -> EXPIRED
            else -> UNKNOWN
        }
    }
}

data class UnlockRequest(
    val id: String,
    val householdId: String,
    val packageName: String,
    val appLabel: String,
    val requestedMinutes: Int,
    val note: String,
    val status: RequestStatus,
    val grantMinutes: Int?,
    val createdAt: Long,
    val expiresAt: Long,
    val codeIssuedAt: Long?,
    val codeExpiresAt: Long?,
    val resolvedAt: Long?,
    val focusName: String,
    val redemptionMethod: String?,
) {
    fun effectiveStatus(nowMs: Long): RequestStatus {
        if (status.isOpen && expiresAt in 1..nowMs) return RequestStatus.EXPIRED
        return status
    }
}

data class Grant(
    val id: String,
    val requestId: String?,
    val packageName: String,
    val appLabel: String,
    val grantMinutes: Int,
    val dayKey: String,
    val issuedAt: Long,
    val redeemedAt: Long,
    val source: String,
    /** Epoch of the app's limit when this top-up was issued. */
    val capEpoch: Int = 0,
)

data class IssuedCode(
    val code: String,
    val expiresAt: Long,
    val grantMinutes: Int,
    val serverTime: Long,
)

data class DeviceHealth(
    val accessibilityEnabled: Boolean = false,
    val usageAccess: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val batteryExempt: Boolean = false,
    val isDeviceOwner: Boolean = false,
    val engine: String = ENGINE_OVERLAY,
    val lastSeenAt: Long = 0L,
    val appVersion: String = "",
    val deviceLabel: String = "",
) {
    val coreReady: Boolean get() = accessibilityEnabled && usageAccess
    val healthy: Boolean get() = coreReady && lastSeenAt > 0
}

const val ENGINE_OVERLAY = "overlay"
const val ENGINE_MANAGED = "managed"

data class LocalUsage(
    val dayKey: String = "",
    val apps: Map<String, Long> = emptyMap(),
    val updatedAt: Long = 0L,
)

data class CachedPolicy(
    val householdId: String,
    val focusName: String,
    val partnerName: String,
    val timezone: String,
    val limits: List<AppLimit>,
    val isFocusDevice: Boolean,
    val demo: Boolean,
)

data class CachedGrant(
    val id: String,
    val requestId: String?,
    val packageName: String,
    val appLabel: String,
    val grantMinutes: Int,
    val dayKey: String,
    val source: String,
    val capEpoch: Int = 0,
)

const val GRANT_REST_OF_DAY = -1
val GRANT_CHOICES = listOf(5, 15, 30, 60, GRANT_REST_OF_DAY)

fun grantLabel(minutes: Int?): String = when {
    minutes == null -> "No extra time"
    minutes == GRANT_REST_OF_DAY -> "Rest of day"
    else -> "+$minutes min"
}

fun grantActionLabel(minutes: Int): String = when (minutes) {
    GRANT_REST_OF_DAY -> "Unlock for rest of day"
    else -> "Add $minutes minutes"
}

fun roleLabel(role: Role): String = when (role) {
    Role.FOCUS -> "Focus user"
    Role.PARTNER -> "Accountability partner"
}
