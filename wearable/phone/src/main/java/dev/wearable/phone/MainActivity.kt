package dev.wearable.phone

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.format.DateFormat
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.wearable.protocol.BleProtocol
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

class MainActivity : Activity() {
    private data class SessionSummary(
        val id: UUID,
        val capturedAt: Long,
        val durationMs: Long,
        val segmentCount: Int,
        val transcript: String?,
        val incomplete: Boolean,
        val acknowledged: Boolean,
    ) {
        val statusLabel: String
            get() = when {
                transcript != null -> "Transcript ready"
                acknowledged -> "Awaiting transcript"
                else -> "Pending upload"
            }
    }
    private lateinit var status: TextView
    private lateinit var scanner: BleWatchScanner
    private lateinit var scanButton: Button
    private lateinit var pairButton: Button
    private lateinit var provisionButton: Button
    private lateinit var serverConfig: ServerConfigStore
    private lateinit var languageButton: Button
    private var syncing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val padding = (24 * resources.displayMetrics.density).toInt()
        status = TextView(this).apply {
            text = getString(R.string.ready, BleProtocol.VERSION)
            textSize = 16f
            gravity = Gravity.CENTER
        }
        PhoneLinkService.statusListener = { message ->
            runOnUiThread {
                if (!isDestroyed) {
                    status.text = message
                    updateScanButton()
                    pairButton.isEnabled = scanner.hasDevice
                    provisionButton.isEnabled = scanner.canProvision
                }
            }
        }
        scanner = PhoneLinkService.scanner(applicationContext)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(padding, padding, padding, padding)
            addView(status)
            scanButton = Button(this@MainActivity).apply { setOnClickListener { toggleScan() } }
            addView(scanButton)
            pairButton = Button(this@MainActivity).apply {
                text = getString(R.string.pair_watch)
                isEnabled = false
                setOnClickListener { scanner.pair() }
            }
            addView(pairButton)
            provisionButton = Button(this@MainActivity).apply {
                text = getString(R.string.provision_companion)
                isEnabled = false
                setOnClickListener { scanner.provision() }
            }
            addView(provisionButton)
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.sessions)
                setOnClickListener { showSessions() }
            })
            addView(Button(this@MainActivity).apply {
                text = getString(R.string.server)
                setOnClickListener { configureServer() }
            })
            languageButton = Button(this@MainActivity).apply { setOnClickListener { chooseLanguage() } }
            addView(languageButton)
        })
        updateLanguageButton()
        updateScanButton()
        serverConfig = ServerConfigStore(applicationContext)
        if (serverConfig.get() != null) SyncWorker.schedule(applicationContext)
        handleSetup(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSetup(intent)
    }

    private fun handleSetup(intent: Intent?) {
        val uri: Uri = intent?.data ?: return
        intent.data = null
        val config = runCatching { ServerConfig.fromSetupUri(uri) }.getOrElse {
            status.text = getString(R.string.invalid_server)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.server)
            .setMessage(getString(R.string.confirm_server, Uri.parse(config.server).host))
            .setPositiveButton(android.R.string.ok) { _, _ -> saveServer(config) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun saveServer(config: ServerConfig) {
        runCatching { serverConfig.put(config) }
            .onSuccess {
                status.text = getString(R.string.server_ready)
                SyncWorker.schedule(applicationContext)
            }
            .onFailure { status.text = getString(R.string.invalid_server) }
    }

    override fun onDestroy() {
        PhoneLinkService.statusListener = null
        super.onDestroy()
    }

    private fun showSessions() {
        val store = PhoneQueueStore(applicationContext)
        val sessions = try { buildSessionSummaries(store) } finally { store.close() }
        if (sessions.isEmpty()) {
            status.text = getString(R.string.no_ready_sessions)
            return
        }
        val items = sessions.map { summary ->
            val date = DateFormat.format("yyyy-MM-dd HH:mm", summary.capturedAt).toString()
            val duration = formatDuration(summary.durationMs)
            val state = summary.statusLabel
            "$date • $duration • $state"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.session_history)
            .setItems(items) { _, position -> showSessionActions(sessions[position].id) }
            .setNeutralButton(R.string.delete_all_history) { _, _ -> deleteAllSessions() }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun buildSessionSummaries(store: PhoneQueueStore): List<SessionSummary> {
        return store.readySessions().mapNotNull { sessionId ->
            val sessionDir = File(applicationContext.filesDir, "pending-audio/${sessionId}")
            val manifestFile = File(sessionDir, "manifest.json")
            if (!manifestFile.isFile) return@mapNotNull null
            val transcript = store.transcript(sessionId)
            val incomplete = store.transcriptIncomplete(sessionId) ?: false
            val acknowledged = store.isReleased(sessionId)
            val meta = parseSessionMetadata(manifestFile)
            SessionSummary(sessionId, manifestFile.lastModified(), meta.first, meta.second, transcript, incomplete, acknowledged)
        }.sortedByDescending { it.capturedAt }
    }

    private fun parseSessionMetadata(manifest: File): Pair<Long, Int> {
        val json = runCatching { JSONObject(manifest.readText()) }.getOrElse { return 0L to 0 }
        val segments = json.optJSONArray("segments") ?: return 0L to 0
        var totalDurationMs = 0L
        for (index in 0 until segments.length()) {
            totalDurationMs += segments.getJSONObject(index).optLong("duration_ms", 0L)
        }
        return totalDurationMs to segments.length()
    }

    private fun formatDuration(totalDurationMs: Long): String {
        val totalSeconds = (totalDurationMs / 1000L).coerceAtLeast(0L)
        val minutes = totalSeconds / 60
        val seconds = totalSeconds % 60
        return String.format(Locale.US, "%d:%02d", minutes, seconds)
    }

    private fun showSessionActions(sessionId: UUID) {
        val store = PhoneQueueStore(applicationContext)
        val summary = try { buildSessionSummaries(store).firstOrNull { it.id == sessionId } } finally { store.close() }
        if (summary == null) {
            status.text = getString(R.string.no_ready_sessions)
            return
        }
        val actions = buildList {
            add(getString(R.string.view_transcript))
            add(getString(R.string.send_session))
            if (summary.transcript != null) add(getString(R.string.delete_transcript))
            add(getString(R.string.delete_session))
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(summary.id.toString())
            .setItems(actions) { _, position ->
                when (actions[position]) {
                    getString(R.string.view_transcript) -> showSession(sessionId)
                    getString(R.string.send_session) -> sync(sessionId)
                    getString(R.string.delete_transcript) -> deleteTranscript(sessionId)
                    getString(R.string.delete_session) -> deleteSession(sessionId)
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showSession(sessionId: UUID) {
        val store = PhoneQueueStore(applicationContext)
        val transcript: String?
        val incomplete: Boolean?
        try {
            transcript = store.transcript(sessionId)
            incomplete = store.transcriptIncomplete(sessionId)
        } finally { store.close() }
        val message = if (incomplete == true && transcript != null) getString(R.string.incomplete_transcript, transcript)
        else transcript ?: getString(R.string.awaiting_transcript)
        AlertDialog.Builder(this)
            .setTitle(sessionId.toString())
            .setMessage(message)
            .setPositiveButton(R.string.send_session) { _, _ -> sync(sessionId) }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteTranscript(sessionId: UUID) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_transcript)
            .setMessage(R.string.delete_transcript_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val store = PhoneQueueStore(applicationContext)
                try {
                    store.deleteTranscript(sessionId)
                    status.text = getString(R.string.transcript_saved)
                } catch (e: IllegalStateException) {
                    status.text = e.message ?: getString(R.string.upload_failed)
                } finally { store.close() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteSession(sessionId: UUID) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_session)
            .setMessage(R.string.delete_session_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val store = PhoneQueueStore(applicationContext)
                try {
                    store.deleteSession(sessionId)
                    status.text = getString(R.string.no_ready_sessions)
                } finally { store.close() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun deleteAllSessions() {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_all_history)
            .setMessage(R.string.delete_history_confirm)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val store = PhoneQueueStore(applicationContext)
                try {
                    store.deleteAllSessions()
                    status.text = getString(R.string.no_ready_sessions)
                } finally { store.close() }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun configureServer(after: UUID? = null) {
        val padding = (20 * resources.displayMetrics.density).toInt()
        val address = EditText(this).apply {
            hint = getString(R.string.server_address)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        }
        val token = EditText(this).apply {
            hint = getString(R.string.server_token)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.server)
            .setView(LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padding, 0, padding, 0)
                addView(address)
                addView(token)
            })
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val configured = runCatching { ServerConfig(address.text.toString().trim(), token.text.toString()).also {
                    HttpsJobsApi(it.server, it.token)
                } }
                token.text.clear()
                configured.onSuccess {
                    saveServer(it)
                    if (after != null) sync(after)
                }.onFailure { status.text = getString(R.string.invalid_server) }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun chooseLanguage() {
        val store = SpeechLanguageStore(applicationContext)
        val codes = listOf<String?>(null) + SpeechLanguageStore.CODES
        val labels = resources.getStringArray(R.array.speech_languages)
        AlertDialog.Builder(this)
            .setTitle(R.string.speech_language)
            .setSingleChoiceItems(labels, codes.indexOf(store.get())) { dialog, which ->
                store.set(codes[which])
                updateLanguageButton()
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun updateLanguageButton() {
        val code = SpeechLanguageStore(applicationContext).get()
        val labels = resources.getStringArray(R.array.speech_languages)
        languageButton.text = getString(R.string.speech_language_value, labels[SpeechLanguageStore.CODES.indexOf(code) + 1])
    }

    private fun sync(sessionId: UUID) {
        if (syncing) return
        val config = serverConfig.get() ?: run {
            configureServer(sessionId)
            return
        }
        val language = SpeechLanguageStore(applicationContext).get()
        syncing = true
        status.text = getString(R.string.sending_session)
        Thread({
            val store = PhoneQueueStore(applicationContext)
            val result = try {
                runCatching { BackendSync(store, HttpsJobsApi(config.server, config.token, language)).sync(sessionId) }
            } finally { store.close() }
            runOnUiThread {
                syncing = false
                if (isDestroyed) return@runOnUiThread
                result.onSuccess { transcript ->
                    status.text = getString(if (transcript == null) R.string.processing_session else R.string.transcript_saved)
                    if (transcript != null) showSession(sessionId) else SyncWorker.schedule(applicationContext)
                }.onFailure { error ->
                    status.text = getString(if (error is UnauthorizedException) R.string.token_rejected else R.string.upload_failed)
                    if (error !is UnauthorizedException) SyncWorker.schedule(applicationContext)
                }
            }
        }, "phone-backend-sync").start()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1 && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            PhoneLinkService.start(this)
            scanner.start()
        }
    }

    private fun startScan() {
        if (Build.VERSION.SDK_INT >= 31 &&
            (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
        ) {
            requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT), 1)
            return
        }
        if (Build.VERSION.SDK_INT < 31 && checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION), 1)
            return
        }
        PhoneLinkService.start(this)
        scanner.start()
        updateScanButton()
    }

    private fun toggleScan() {
        if (scanner.isScanning) {
            scanner.stop()
            status.text = getString(R.string.scan_stopped)
            updateScanButton()
        } else {
            startScan()
        }
    }

    private fun updateScanButton() {
        if (::scanButton.isInitialized) {
            scanButton.text = getString(if (scanner.isScanning) R.string.stop_scan else R.string.find_watch)
        }
        if (::pairButton.isInitialized) pairButton.isEnabled = scanner.hasDevice
        if (::provisionButton.isInitialized) provisionButton.isEnabled = scanner.canProvision
    }
}