package dev.wearable.phone

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import dev.wearable.phone.ui.PhoneActions
import dev.wearable.phone.ui.PhoneApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

class MainActivity : ComponentActivity() {
    private lateinit var serverConfig: ServerConfigStore
    private lateinit var scanner: BleWatchScanner

    /** A server read from a setup QR or link, waiting for the user to confirm its host. */
    private val pendingServer = MutableStateFlow<ServerConfig?>(null)
    private val message = MutableStateFlow<String?>(null)
    private val permissionsGranted = MutableStateFlow(false)
    private val syncing = MutableStateFlow(false)

    private val permissionLauncher = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionsGranted.value = hasLinkPermissions()
        if (permissionsGranted.value) {
            PhoneLinkService.start(this)
            scanner.autoReconnect()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        serverConfig = ServerConfigStore(applicationContext)
        scanner = PhoneLinkService.scanner(applicationContext)
        PhoneEvents.restoreServer(applicationContext)
        permissionsGranted.value = hasLinkPermissions()
        val settings = AppSettings(applicationContext)
        // Installs from before the setup wizard already have a watch and a server.
        if (!settings.onboarded && scanner.isProvisioned && serverConfig.get() != null) settings.onboarded = true
        if (serverConfig.get() != null) SyncWorker.schedule(applicationContext)

        val actions = object : PhoneActions {
            override fun requestPermissions() = permissionLauncher.launch(linkPermissions())
            override fun findWatch() = this@MainActivity.findWatch()
            override fun pairWatch() { scanner.pair() }
            override fun authorizeWatch() { scanner.provision() }
            override fun scanServerQr() = this@MainActivity.scanServerQr()
            override fun enterServer(address: String, token: String): Boolean = runCatching {
                ServerConfig(address.trim(), token.trim()).also { HttpsJobsApi(it.server, it.token) }
            }.onSuccess { saveServer(it) }.isSuccess
            override fun confirmServer(accept: Boolean) {
                val config = pendingServer.value
                pendingServer.value = null
                if (accept && config != null) saveServer(config)
            }
            override fun syncNow(sessionId: UUID?) = this@MainActivity.syncNow(sessionId)
            override fun delete(sessionId: UUID) = this@MainActivity.delete(sessionId)
            override fun deleteAll() = this@MainActivity.deleteAll()
            override fun setSpeechLanguage(code: String?) = SpeechLanguageStore(applicationContext).set(code)
            override fun copy(text: String) {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText(getString(R.string.transcript), text))
                if (Build.VERSION.SDK_INT < 33) message.value = getString(R.string.copied)
            }
            override fun share(text: String) {
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                startActivity(Intent.createChooser(send, getString(R.string.share_transcript)))
            }
            override fun finishOnboarding() { settings.onboarded = true }
            override fun restartOnboarding() { settings.onboarded = false }
            override fun dismissMessage() { message.value = null }
        }
        setContent {
            PhoneApp(
                onboarded = settings.onboarded,
                pendingServer = pendingServer,
                message = message,
                permissionsGranted = permissionsGranted,
                syncing = syncing,
                actions = actions,
            )
        }
        handleSetup(intent)
    }

    override fun onResume() {
        super.onResume()
        permissionsGranted.value = hasLinkPermissions()
        if (permissionsGranted.value && scanner.isProvisioned) {
            PhoneLinkService.start(this)
            scanner.autoReconnect()
        } else {
            scanner.publish()
        }
        PhoneEvents.sessionsChanged()
        checkServer()
    }

    /** Refreshes the server chip on open; a revoked token is only learned from real requests. */
    private fun checkServer() {
        val config = serverConfig.get() ?: return
        if (PhoneEvents.server.value == ServerHealth.Rejected) return
        lifecycleScope.launch {
            val reachable = withContext(Dispatchers.IO) {
                runCatching { HttpsJobsApi(config.server, config.token).health() }.getOrDefault(false)
            }
            PhoneEvents.serverResult(applicationContext, if (reachable) ServerHealth.Ok else ServerHealth.Unreachable)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleSetup(intent)
    }

    private fun handleSetup(intent: Intent?) {
        val uri: Uri = intent?.data ?: return
        intent.data = null
        acceptSetupUri(uri)
    }

    private fun acceptSetupUri(uri: Uri) {
        runCatching { ServerConfig.fromSetupUri(uri) }
            .onSuccess { pendingServer.value = it }
            .onFailure { message.value = getString(R.string.invalid_setup_code) }
    }

    private fun scanServerQr() {
        val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
        GmsBarcodeScanning.getClient(this, options).startScan()
            .addOnSuccessListener { barcode ->
                val raw = barcode.rawValue
                if (raw == null) message.value = getString(R.string.invalid_setup_code) else acceptSetupUri(Uri.parse(raw))
            }
            .addOnFailureListener { message.value = getString(R.string.scanner_unavailable) }
    }

    private fun saveServer(config: ServerConfig) {
        runCatching { serverConfig.put(config) }
            .onSuccess {
                PhoneEvents.serverResult(applicationContext, ServerHealth.Unknown)
                message.value = getString(R.string.server_saved)
                SyncWorker.schedule(applicationContext)
            }
            .onFailure { message.value = getString(R.string.invalid_server) }
    }

    private fun findWatch() {
        if (!hasLinkPermissions()) {
            permissionLauncher.launch(linkPermissions())
            return
        }
        PhoneLinkService.start(this)
        if (!scanner.isScanning) scanner.start()
    }

    /** Uploads one session, or all pending ones, right now instead of waiting for WorkManager. */
    private fun syncNow(sessionId: UUID?) {
        val config = serverConfig.get() ?: run {
            message.value = getString(R.string.server_not_configured)
            return
        }
        if (syncing.value) return
        syncing.value = true
        val language = SpeechLanguageStore(applicationContext).get()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val store = PhoneQueueStore(applicationContext)
                try {
                    val sync = BackendSync(store, HttpsJobsApi(config.server, config.token, language))
                    val ids = sessionId?.let { listOf(it) } ?: store.pendingSync()
                    runCatching { ids.forEach { sync.sync(it) } }
                } finally {
                    store.close()
                }
            }
            syncing.value = false
            result.onSuccess {
                PhoneEvents.serverResult(applicationContext, ServerHealth.Ok)
            }.onFailure { error ->
                when (error) {
                    is UnauthorizedException -> {
                        PhoneEvents.serverResult(applicationContext, ServerHealth.Rejected)
                        message.value = getString(R.string.token_rejected)
                    }
                    is IOException -> {
                        PhoneEvents.serverResult(applicationContext, ServerHealth.Unreachable)
                        message.value = getString(R.string.server_unreachable_retry)
                    }
                    else -> message.value = getString(R.string.upload_failed)
                }
            }
            SyncWorker.schedule(applicationContext)
            PhoneEvents.sessionsChanged()
            PhoneLinkService.active()?.notifyTranscriptsReady()
        }
    }

    private fun delete(sessionId: UUID) {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                // Server memory keeps the text for recap (ADR 0043); it must forget it too.
                MemoryDeletes.add(applicationContext, listOf(sessionId))
                val store = PhoneQueueStore(applicationContext)
                try {
                    if (store.isReleased(sessionId)) store.deleteTranscript(sessionId) else store.deleteSession(sessionId)
                } finally {
                    store.close()
                }
            }
            SyncWorker.schedule(applicationContext)
            PhoneEvents.sessionsChanged()
        }
    }

    private fun deleteAll() {
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val store = PhoneQueueStore(applicationContext)
                try {
                    MemoryDeletes.add(applicationContext, store.readySessions())
                    store.deleteAllSessions()
                } finally {
                    store.close()
                }
            }
            SyncWorker.schedule(applicationContext)
            PhoneEvents.sessionsChanged()
        }
    }

    private fun linkPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }.toTypedArray()

    /** Notifications are optional; Bluetooth (or location before Android 12) is required. */
    private fun hasLinkPermissions(): Boolean = linkPermissions()
        .filter { it != Manifest.permission.POST_NOTIFICATIONS }
        .all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }
}
