package com.tera.app.nearby

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.tera.app.MainActivity
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Clean Minimalist System Notification Helper for Incoming Nearby Requests & Offline/Online Messages.
 * Ensures the receiving phone immediately alerts the user even when on another screen or locked.
 */
@Singleton
class TeraNotificationHelper @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        private const val CHANNEL_ALERTS = "tera_alerts_channel"
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ALERTS) == null) {
                val ch = NotificationChannel(
                    CHANNEL_ALERTS,
                    "Tera Messages & Nearby Requests",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts for incoming encrypted messages and nearby connection requests."
                    enableVibration(true)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun notifyIncomingNearbyRequest(senderName: String, pubkeyHex: String) {
        if (!NearbyPermissionHelper.hasNotificationPermission(context)) return
        ensureChannel()
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            pubkeyHex.take(8).hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("Nearby connection request")
            .setContentText("$senderName wants to connect nearby")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(3000 + (pubkeyHex.hashCode() and 0x7FFF), notif)
        }
    }

    @SuppressLint("MissingPermission")
    fun notifyIncomingMessage(senderName: String, previewText: String, peerPubkeyHex: String) {
        if (!NearbyPermissionHelper.hasNotificationPermission(context)) return
        ensureChannel()
        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            context,
            peerPubkeyHex.take(8).hashCode(),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle(senderName)
            .setContentText(previewText.take(80).ifBlank { "New encrypted message" })
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()

        runCatching {
            NotificationManagerCompat.from(context).notify(5000 + (peerPubkeyHex.hashCode() and 0x7FFF), notif)
        }
    }

    fun dismissRequestNotification(pubkeyHex: String) {
        runCatching {
            NotificationManagerCompat.from(context).cancel(3000 + (pubkeyHex.hashCode() and 0x7FFF))
        }
    }
}
