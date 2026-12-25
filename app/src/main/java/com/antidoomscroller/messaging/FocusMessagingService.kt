package com.antidoomscroller.messaging

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.antidoomscroller.MainActivity
import com.antidoomscroller.R
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage

/** Creates the channel used by both local alerts and FCM data messages. */
fun ensureUnlockChannel(context: Context) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
    val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    if (manager.getNotificationChannel(UNLOCK_CHANNEL_ID) != null) return
    val channel = NotificationChannel(
        UNLOCK_CHANNEL_ID,
        "Unlock and protection alerts",
        NotificationManager.IMPORTANCE_HIGH,
    ).apply {
        description = "Unlock requests, code-ready alerts and protection warnings"
    }
    manager.createNotificationChannel(channel)
}

class FocusMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        PushToken.value = token
    }

    override fun onMessageReceived(message: RemoteMessage) {
        super.onMessageReceived(message)
        // Server data messages never contain the unlock code itself.
        val data = message.data
        val title = data["title"]?.takeIf { it.isNotBlank() } ?: return
        val body = data["body"]?.takeIf { it.isNotBlank() } ?: return
        showAlert(title, body)
    }

    private fun showAlert(title: String, body: String) {
        ensureUnlockChannel(this)
        val manager = NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            1001,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, UNLOCK_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()
        try {
            manager.notify((System.currentTimeMillis() and 0x00FFFFFF).toInt(), notification)
        } catch (_: SecurityException) {
            // Notification permission was revoked between the check and notify.
        }
    }
}
