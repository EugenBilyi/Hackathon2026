package dev.wearable.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log

/** Owns the GATT server so BLE transfer keeps running after the activity leaves the screen. */
class BleLinkService : Service() {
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
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } catch (exception: RuntimeException) {
            Log.w("WatchTransfer", "BLE link service cannot run in foreground", exception)
            stopSelf()
            return START_NOT_STICKY
        }
        if (peripheral == null) {
            peripheral = BlePeripheral(applicationContext) { status -> statusListener?.invoke(status) }
                .also { if (!it.start()) Log.w("WatchTransfer", "GATT server unavailable") }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        peripheral?.stop()
        peripheral = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "ble-link"
        private const val NOTIFICATION_ID = 3

        @Volatile
        internal var peripheral: BlePeripheral? = null
            private set

        @Volatile
        var statusListener: ((String) -> Unit)? = null

        /** Must be called while the app is in the foreground. */
        fun start(context: Context) {
            runCatching { context.startForegroundService(Intent(context, BleLinkService::class.java)) }
                .onFailure { Log.w("WatchTransfer", "Cannot start BLE link service", it) }
        }
    }
}
