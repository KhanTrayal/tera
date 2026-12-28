package com.tera.app.nearby

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.tera.app.MainActivity
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Android 14 / 15 / 16 Compliant Optional Background Standby Service.
 *  - Declares connectedDevice | remoteMessaging foreground service types
 *  - Properly overrides onTimeout() -> stopSelf() to prevent Android 15/16 system crash
 *  - Low-importance silent notification channel (zero audio/vibration disturbance)
 */
@AndroidEntryPoint
class TeraBackgroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "tera_standby_channel"
        private const val NOTIF_ID = 2042

        fun start(context: Context) {
            val intent = Intent(context, TeraBackgroundService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (_: Exception) {
                // Gracefully swallow ForegroundServiceStartNotAllowedException on Android 12+ background launch
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TeraBackgroundService::class.java))
        }
    }

    @Inject lateinit var bleTransport: BleNearbyTransport

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureNotificationChannel()
        val notif = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val fgsType = if (NearbyPermissionHelper.hasNearbyPermissions(this)) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
                }
                startForeground(NOTIF_ID, notif, fgsType)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (_: Exception) {
            stopSelf()
            return START_NOT_STICKY
        }

        bleTransport.startBackgroundHardwareScan()
        return START_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        bleTransport.stopBackgroundHardwareScan()
        stopSelf()
    }

    override fun onDestroy() {
        bleTransport.stopBackgroundHardwareScan()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Tera Nearby Standby",
                NotificationManager.IMPORTANCE_MIN
            ).apply {
                description = "Keeps offline Bluetooth and relay delivery ready in the background."
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Tera")
            .setContentText("Nearby offline standby active")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(pi)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }
}

/**
 * Hardware-offloaded BLE ScanFilter receiver: woken by Bluetooth controller during Deep Doze
 * only when a matching Tera device enters radio range.
 */
@AndroidEntryPoint
class BleScanWakeReceiver : BroadcastReceiver() {

    @Inject lateinit var bleTransport: BleNearbyTransport

    override fun onReceive(context: Context, intent: Intent) {
        val results = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableArrayListExtra(
                android.bluetooth.le.BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT,
                android.bluetooth.le.ScanResult::class.java
            )
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra(
                android.bluetooth.le.BluetoothLeScanner.EXTRA_LIST_SCAN_RESULT
            )
        } ?: return

        results.forEach { bleTransport.handleScanResult(it) }
    }
}
