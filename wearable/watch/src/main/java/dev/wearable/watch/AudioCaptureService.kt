package dev.wearable.watch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator

class AudioCaptureService : Service() {
    companion object {
        const val ACTION_START = "dev.wearable.watch.START"
        const val ACTION_STOP = "dev.wearable.watch.STOP"
        private const val CHANNEL_ID = "recording"
        private const val NOTIFICATION_ID = 1

        @Volatile
        var isRunning = false
            private set

        @Volatile
        var lastStatus = "Ready"
            private set

        /** `SystemClock.elapsedRealtime()` when the current recording started; 0 when idle. */
        @Volatile
        var startedAt = 0L
            private set
    }

    private var session: AudioCaptureSession? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Recording", NotificationManager.IMPORTANCE_LOW),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action != ACTION_START) {
            if (intent?.action == ACTION_STOP && session != null) session?.stop() else stopSelf()
            return START_NOT_STICKY
        }
        if (isRunning) return START_NOT_STICKY

        val stopIntent = Intent(this, AudioCaptureService::class.java).setAction(ACTION_STOP)
        val stopAction = PendingIntent.getService(
            this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("Wearable recording")
            .setContentText("Recording is active")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stopAction).build())
            .build()

        try {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            isRunning = true
            startedAt = android.os.SystemClock.elapsedRealtime()
            lastStatus = "Recording"
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Wearable:AudioCapture")
                .apply { acquire(AudioCaptureSession.MAX_DURATION_MS + 30_000) }
            getSystemService(NotificationManager::class.java).cancel(NOTIFICATION_ID + 1)
            getSystemService(Vibrator::class.java)
                ?.vibrate(VibrationEffect.createOneShot(80, VibrationEffect.DEFAULT_AMPLITUDE))
            session = AudioCaptureSession(applicationContext) { reason ->
                lastStatus = reason
                stopSelf()
            }.also { it.start() }
        } catch (exception: RuntimeException) {
            lastStatus = "Unable to start recording"
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val wasRecording = isRunning
        session?.stop()
        session = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        wakeLock = null
        isRunning = false
        startedAt = 0L
        WatchState.recordingsChanged()
        // The finished recording goes to the phone right away when it is connected (auto-send).
        if (wasRecording) runCatching { BleLinkService.peripheral?.sendPending() }
        if (wasRecording) {
            val pattern = if (lastStatus == "Stopped") longArrayOf(0, 150) else longArrayOf(0, 80, 100, 80)
            getSystemService(Vibrator::class.java)?.vibrate(VibrationEffect.createWaveform(pattern, -1))
        }
        if (wasRecording && lastStatus != "Stopped") {
            val openApp = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            getSystemService(NotificationManager::class.java).notify(
                NOTIFICATION_ID + 1,
                Notification.Builder(this, CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("Recording stopped")
                    .setContentText(lastStatus)
                    .setContentIntent(openApp)
                    .setAutoCancel(true)
                    .build(),
            )
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}