package com.antidoomscroller.messaging

/** Latest FCM registration token, refreshed by [FocusMessagingService]. */
object PushToken {
    @Volatile
    var value: String? = null
}

const val UNLOCK_CHANNEL_ID = "unlock_alerts"
