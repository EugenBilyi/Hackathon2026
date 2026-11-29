package dev.wearable.watch

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import dev.wearable.watch.ui.WatchApp
import dev.wearable.watch.ui.WatchActions
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.util.UUID

class MainActivity : ComponentActivity() {
    /** False until crash recovery of interrupted recordings has finished. */
    private val ready = MutableStateFlow(false)
    private val message = MutableStateFlow<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val actions = object : WatchActions {
            override fun toggleRecording() = this@MainActivity.toggleRecording()
            override fun send(id: UUID) = this@MainActivity.send(id)
            override fun delete(id: UUID, done: () -> Unit) = this@MainActivity.delete(id, done)
            override fun setAutoSend(enabled: Boolean) {
                WatchSettings(applicationContext).autoSend = enabled
                if (enabled) runCatching { BleLinkService.peripheral?.sendPending() }
            }
            override fun dismissMessage() { message.value = null }
        }
        setContent { WatchApp(ready = ready, message = message, actions = actions) }
        requestBleAdvertising()
        if (AudioCaptureService.isRunning) {
            ready.value = true
        } else {
            recover()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RECORD && grantResults.isNotEmpty() &&
            grantResults.all { it == PackageManager.PERMISSION_GRANTED }
        ) {
            startRecording()
        }
        if (requestCode == REQUEST_BLE && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) BleLinkService.start(this)
    }

    private fun recover() {
        ready.value = false
        Thread({
            val recovered = runCatching { AudioCaptureSession.recover(applicationContext) }
            runOnUiThread {
                ready.value = recovered.isSuccess
                if (recovered.isFailure) message.value = getString(R.string.recordings_unavailable)
                WatchState.recordingsChanged()
            }
        }, "watch-recording-recovery").start()
    }

    private fun toggleRecording() {
        if (AudioCaptureService.isRunning) {
            startService(Intent(this, AudioCaptureService::class.java).setAction(AudioCaptureService.ACTION_STOP))
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        val missing = buildList {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                add(Manifest.permission.RECORD_AUDIO)
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQUEST_RECORD)
            return
        }
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            message.value = getString(R.string.notifications_required)
            return
        }
        startForegroundService(Intent(this, AudioCaptureService::class.java).setAction(AudioCaptureService.ACTION_START))
    }

    private fun send(id: UUID) {
        val sent = runCatching { BleLinkService.peripheral?.sendSession(id) == true }.getOrDefault(false)
        if (!sent) message.value = getString(R.string.watch_not_authorized)
    }

    private fun delete(id: UUID, done: () -> Unit) {
        val directory = File(Recordings.root(applicationContext), id.toString())
        if (AudioCaptureService.isRunning || directory.parentFile != Recordings.root(applicationContext)) return
        ready.value = false
        Thread({
            BleLinkService.peripheral?.forget(id) ?: TransferJournal(applicationContext).forget(id)
            val deleted = directory.deleteRecursively()
            val recovered = runCatching { AudioCaptureSession.recover(applicationContext) }
            runOnUiThread {
                ready.value = recovered.isSuccess
                if (!deleted) message.value = getString(R.string.deletion_failed)
                WatchState.recordingsChanged()
                done()
            }
        }, "watch-recording-delete").start()
    }

    private fun requestBleAdvertising() {
        if (Build.VERSION.SDK_INT >= 31 &&
            (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED)
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), REQUEST_BLE)
            return
        }
        BleLinkService.start(this)
    }

    private companion object {
        const val REQUEST_RECORD = 1
        const val REQUEST_BLE = 2
    }
}
