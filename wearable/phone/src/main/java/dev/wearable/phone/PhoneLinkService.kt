package dev.wearable.phone

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/** Keeps the phone process alive so BLE reception continues with the screen locked. */
class PhoneLinkService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.link_channel), NotificationManager.IMPORTANCE_MIN),
        )
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle(getString(R.string.link_active))
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (exception: RuntimeException) {
            Log.w("PhoneLink", "Link service cannot run in foreground", exception)
            stopSelf()
        }
        scanner(this).autoReconnect()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(PhoneLinkService) {
            scanner?.close()
            scanner = null
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "watch-link"
        private const val NOTIFICATION_ID = 4
        private var scanner: BleWatchScanner? = null

        @Volatile
        var statusListener: ((String) -> Unit)? = null

        internal fun scanner(context: Context): BleWatchScanner = synchronized(this) {
            scanner ?: BleWatchScanner(context.applicationContext) { statusListener?.invoke(it) }.also { scanner = it }
        }

        internal fun active(): BleWatchScanner? = synchronized(this) { scanner }

        /** Must be called while the app is in the foreground and Bluetooth permissions are granted. */
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, PhoneLinkService::class.java)) }
                .onFailure { Log.w("PhoneLink", "Cannot start link service", it) }
        }
    }
}
