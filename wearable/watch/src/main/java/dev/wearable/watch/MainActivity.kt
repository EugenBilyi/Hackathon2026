package dev.wearable.watch

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import org.json.JSONObject

class MainActivity : Activity() {
    private lateinit var recordButton: Button
    private lateinit var recordingsButton: ImageButton
    private lateinit var statusText: TextView
    private var recoveryFinished = false
    private var incompleteSessions = 0
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusUpdater = object : Runnable {
        override fun run() {
            updateButton()
            statusHandler.postDelayed(this, 2_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val padding = (36 * resources.displayMetrics.density).toInt()
        recordButton = Button(this).apply {
            setOnClickListener {
                if (AudioCaptureService.isRunning) {
                    startService(Intent(this@MainActivity, AudioCaptureService::class.java).setAction(AudioCaptureService.ACTION_STOP))
                } else {
                    startRecording()
                }
                recordButton.postDelayed({ updateButton() }, 500)
            }
        }
        BleLinkService.statusListener = { status ->
            runOnUiThread {
                if (!isDestroyed && !AudioCaptureService.isRunning) statusText.text = status
            }
        }
        statusText = TextView(this).apply {
            textSize = 16f
            gravity = Gravity.CENTER
        }
        recordingsButton = ImageButton(this).apply {
            setImageResource(android.R.drawable.ic_menu_delete)
            contentDescription = getString(R.string.stored_recordings)
            setOnClickListener { showRecordings() }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padding, padding, padding, padding)
            addView(statusText)
            addView(recordButton)
            addView(recordingsButton)
        })
        updateButton()
        requestBleAdvertising()
        if (AudioCaptureService.isRunning) {
            recoveryFinished = true
            updateButton()
            return
        }
        Thread({
            val recovered = runCatching { AudioCaptureSession.recover(applicationContext) }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                recoveryFinished = recovered.isSuccess
                incompleteSessions = recovered.getOrDefault(0)
                if (recovered.isFailure) statusText.text = getString(R.string.recordings_unavailable)
                updateButton()
            }
        }, "watch-recording-recovery").start()
    }

    override fun onResume() {
        super.onResume()
        if (::recordButton.isInitialized) statusHandler.post(statusUpdater)
    }

    override fun onPause() {
        statusHandler.removeCallbacks(statusUpdater)
        super.onPause()
    }

    override fun onDestroy() {
        BleLinkService.statusListener = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startRecording()
        }
        if (requestCode == 2 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) BleLinkService.start(this)
        updateButton()
    }

    private fun startRecording() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        if (!getSystemService(NotificationManager::class.java).areNotificationsEnabled()) {
            statusText.text = getString(R.string.notifications_required)
            return
        }
        startForegroundService(Intent(this, AudioCaptureService::class.java).setAction(AudioCaptureService.ACTION_START))
        recordButton.postDelayed({ updateButton() }, 500)
    }

    private fun requestBleAdvertising() {
        if (Build.VERSION.SDK_INT >= 31 &&
            (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED)
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE), 2)
            return
        }
        BleLinkService.start(this)
    }

    private fun updateButton() {
        recordButton.isEnabled = recoveryFinished
        recordingsButton.isEnabled = recoveryFinished && !AudioCaptureService.isRunning
        recordButton.text = getString(if (AudioCaptureService.isRunning) R.string.stop else R.string.record)
        if (recoveryFinished) {
            statusText.text = when {
                AudioCaptureService.isRunning -> getString(R.string.recording)
                incompleteSessions > 0 -> getString(R.string.incomplete_sessions, AudioCaptureService.lastStatus, incompleteSessions)
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                    getString(R.string.microphone_required)
                Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED ->
                    getString(R.string.notification_permission_required)
                else -> AudioCaptureService.lastStatus
            }
        }
    }

    private fun showRecordings() {
        val root = File(filesDir, "recordings")
        val sessions = root.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.lastModified() }.orEmpty()
        if (sessions.isEmpty()) {
            statusText.text = getString(R.string.no_recordings)
            return
        }
        val labels = sessions.map { directory ->
            val metadata = runCatching { JSONObject(File(directory, "session.json").readText()) }.getOrNull()
            val duration = (metadata?.optLong("duration_ms") ?: 0) / 1000
            val state = getString(if (metadata?.optBoolean("incomplete", true) != false) R.string.session_incomplete else R.string.session_saved)
            getString(R.string.session_label,
                DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(directory.lastModified())),
                duration, state)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.recordings)
            .setItems(labels.toTypedArray()) { _, position -> showRecordingActions(sessions[position]) }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun showRecordingActions(directory: File) {
        AlertDialog.Builder(this)
            .setTitle(R.string.recordings)
            .setItems(arrayOf(getString(R.string.send_recording), getString(R.string.delete))) { _, action ->
                if (action == 0) {
                    val sent = runCatching {
                        BleLinkService.peripheral?.sendSession(UUID.fromString(directory.name)) == true
                    }.getOrDefault(false)
                    statusText.text = getString(if (sent) R.string.sending_recording else R.string.watch_not_authorized)
                } else {
                    confirmDeletion(directory)
                }
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun confirmDeletion(directory: File) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_recording)
            .setMessage(R.string.delete_warning)
            .setPositiveButton(R.string.delete) { _, _ ->
                if (!AudioCaptureService.isRunning && directory.parentFile == File(filesDir, "recordings")) {
                    recoveryFinished = false
                    recordButton.isEnabled = false
                    recordingsButton.isEnabled = false
                    statusText.text = getString(R.string.deleting)
                    Thread({
                        val deleted = directory.deleteRecursively()
                        val recovered = runCatching { AudioCaptureSession.recover(applicationContext) }
                        runOnUiThread {
                            if (isDestroyed) return@runOnUiThread
                            recoveryFinished = recovered.isSuccess
                            incompleteSessions = recovered.getOrDefault(0)
                            updateButton()
                            if (!deleted) statusText.text = getString(R.string.deletion_failed)
                        }
                    }, "watch-recording-delete").start()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }
}