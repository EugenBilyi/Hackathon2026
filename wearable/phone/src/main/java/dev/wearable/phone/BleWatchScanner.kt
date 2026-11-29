package dev.wearable.phone

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothStatusCodes
import android.content.BroadcastReceiver
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.IntentFilter
import android.os.ParcelUuid
import android.os.Build
import android.os.Handler
import android.os.Looper
import dev.wearable.protocol.BleProtocol
import dev.wearable.protocol.BleMessage
import dev.wearable.protocol.CompanionAuth
import dev.wearable.protocol.MetadataAssembler
import dev.wearable.protocol.PairingControl
import dev.wearable.protocol.PairingControlCodec
import dev.wearable.protocol.SegmentAssembler
import dev.wearable.protocol.SessionMetadata
import java.security.SecureRandom
import java.util.UUID

@SuppressLint("MissingPermission")
internal class BleWatchScanner(private val context: Context, private val onStatus: (String) -> Unit) {
    private val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
    private var gatt: BluetoothGatt? = null
    private var device: BluetoothDevice? = null
    private var controlCharacteristic: BluetoothGattCharacteristic? = null
    private var scanning = false
    private var bondReceiverRegistered = false
    private var negotiatedMtu = BleProtocol.MIN_MTU
    private var pendingSecret: ByteArray? = null
    private var pendingChallenge: ByteArray? = null
    private var awaitingAuthorization = false
    private var highPriority = false
    private var authorized = false
    private var segmentMetadata: SessionMetadata.Segment? = null
    private var segmentAssembler: SegmentAssembler? = null
    private val metadataAssembler = MetadataAssembler()
    private val secretStore = PairingSecretStore(context)
    private val queueStore = PhoneQueueStore(context)
    private val controlQueue = ArrayDeque<ByteArray>()
    private var inFlightControl: ByteArray? = null
    private val queuedNotices = mutableSetOf<UUID>()
    private val handler = Handler(Looper.getMainLooper())
    private var lastDetail = ""
    private var receivingSegments: Int? = null
    private val reconnect = Runnable { autoReconnect() }
    private val keepAlive = Runnable { sendKeepAlive() }

    val isScanning: Boolean get() = scanning
    val isProvisioned: Boolean get() = secretStore.get() != null

    private fun status(message: String) {
        lastDetail = message
        onStatus(message)
        publish()
    }

    /** Recomputes the user-facing link state from the connection fields. */
    fun publish() {
        val bond = device?.bondState
        val phase = when {
            authorized -> WatchPhase.Ready
            gatt != null && controlCharacteristic == null -> WatchPhase.Connecting
            gatt != null && bond == BluetoothDevice.BOND_BONDING -> WatchPhase.Pairing
            gatt != null && bond != BluetoothDevice.BOND_BONDED -> WatchPhase.NeedsPairing
            gatt != null && (awaitingAuthorization || pendingSecret != null) -> WatchPhase.Authorizing
            gatt != null && isProvisioned -> WatchPhase.Authorizing
            gatt != null -> WatchPhase.NeedsAuthorization
            scanning -> WatchPhase.Searching
            isProvisioned -> WatchPhase.Offline
            else -> WatchPhase.NotSetUp
        }
        PhoneEvents.publishLink(WatchLinkState(phase, lastDetail, if (authorized) receivingSegments else null))
    }

    /** Looks for an already set-up watch whenever there is no connection; never scans while connected. */
    fun autoReconnect() {
        handler.removeCallbacks(reconnect)
        if (gatt != null || scanning || !isProvisioned || !hasScanPermission()) {
            publish()
            return
        }
        start()
    }

    private fun hasScanPermission(): Boolean = if (Build.VERSION.SDK_INT >= 31) {
        context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(android.Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
    } else {
        context.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
    val hasDevice: Boolean get() = device != null
    val canProvision: Boolean get() = device?.bondState == BluetoothDevice.BOND_BONDED && controlCharacteristic != null

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            if (this@BleWatchScanner.gatt !== gatt) {
                gatt.close()
                return
            }
            if (status != BluetoothGatt.GATT_SUCCESS || newState != BluetoothGatt.STATE_CONNECTED) {
                gatt.close()
                this@BleWatchScanner.gatt = null
                controlCharacteristic = null
                metadataAssembler.reset()
                segmentAssembler = null
                segmentMetadata = null
                authorized = false
                highPriority = false
                pendingSecret = null
                pendingChallenge = null
                awaitingAuthorization = false
                negotiatedMtu = BleProtocol.MIN_MTU
                synchronized(this@BleWatchScanner) {
                    controlQueue.clear()
                    inFlightControl = null
                    queuedNotices.clear()
                }
                receivingSegments = null
                status("Watch disconnected")
                handler.postDelayed(reconnect, RECONNECT_DELAY_MS)
                return
            }
            this@BleWatchScanner.gatt = gatt
            status("Watch connected, requesting MTU")
            if (!gatt.requestMtu(247)) {
                status("MTU negotiation unavailable, using default")
                gatt.discoverServices()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
            status(if (status == BluetoothGatt.GATT_SUCCESS) "MTU $mtu" else "MTU negotiation failed")
            gatt.discoverServices()
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            val characteristic = gatt.getService(BleProtocol.SERVICE_UUID)
                ?.getCharacteristic(BleProtocol.DATA_CHARACTERISTIC_UUID)
            controlCharacteristic = gatt.getService(BleProtocol.SERVICE_UUID)
                ?.getCharacteristic(BleProtocol.CONTROL_CHARACTERISTIC_UUID)
            if (status == BluetoothGatt.GATT_SUCCESS && characteristic != null && controlCharacteristic != null) {
                gatt.setCharacteristicNotification(characteristic, true)
                characteristic.getDescriptor(BleProtocol.CLIENT_CONFIGURATION_UUID)?.let { descriptor ->
                    val accepted = if (Build.VERSION.SDK_INT >= 33) {
                        gatt.writeDescriptor(descriptor, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE) == BluetoothStatusCodes.SUCCESS
                    } else {
                        @Suppress("DEPRECATION")
                        run {
                            descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                            gatt.writeDescriptor(descriptor)
                        }
                    }
                    if (!accepted) status("Notification subscription unavailable")
                } ?: status("Watch notification descriptor missing")
            } else {
                status("Watch service missing")
            }
        }

        /** The watch app restarted and rebuilt its GATT service: subscribe and authorize again. */
        override fun onServiceChanged(gatt: BluetoothGatt) {
            if (this@BleWatchScanner.gatt !== gatt) return
            authorized = false
            awaitingAuthorization = false
            controlCharacteristic = null
            segmentAssembler = null
            segmentMetadata = null
            receivingSegments = null
            metadataAssembler.reset()
            synchronized(this@BleWatchScanner) {
                controlQueue.clear()
                inFlightControl = null
                queuedNotices.clear()
            }
            status("Watch app restarted, reconnecting")
            gatt.discoverServices()
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == BleProtocol.CLIENT_CONFIGURATION_UUID) {
                status(if (status == BluetoothGatt.GATT_SUCCESS) "Watch service discovered" else "Notification subscription failed")
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid == BleProtocol.DATA_CHARACTERISTIC_UUID) {
                characteristic.value?.let(::handleDataNotification)
            }
        }

        override fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
            if (characteristic.uuid == BleProtocol.DATA_CHARACTERISTIC_UUID) handleDataNotification(value)
        }

        override fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            if (characteristic.uuid != BleProtocol.CONTROL_CHARACTERISTIC_UUID) return
            synchronized(this@BleWatchScanner) {
                val written = inFlightControl?.let { runCatching { PairingControlCodec.decode(it) }.getOrNull() }
                inFlightControl = null
                onControlWritten(written, status == BluetoothGatt.GATT_SUCCESS)
                sendNextControl()
            }
        }
    }

    private fun onControlWritten(written: PairingControl?, success: Boolean) {
        if (!success) {
            if (written is PairingControl.Provision || written is PairingControl.AuthResponse) {
                pendingSecret = null
                awaitingAuthorization = false
                authorized = false
                status("Pairing control rejected")
            }
            if (written is PairingControl.TranscriptReady) queuedNotices.remove(written.sessionId)
            // The watch rejects StartTransfer only when it no longer knows this phone (its app restarted).
            if (written == PairingControl.StartTransfer && authorized) handler.post { restartLink() }
            return
        }
        when (written) {
            is PairingControl.Provision -> {
                secretStore.put(written.secret)
                pendingSecret = null
                status("Secret provisioned")
                pendingChallenge?.let { nonce ->
                    pendingChallenge = null
                    sendAuthResponse(written.secret, nonce)
                }
            }
            is PairingControl.AuthResponse -> {
                awaitingAuthorization = false
                authorized = true
                writeControl(PairingControlCodec.startTransfer())
                status("Watch authorized")
            }
            PairingControl.StartTransfer -> {
                notifyTranscriptsReady()
                handler.removeCallbacks(keepAlive)
                handler.postDelayed(keepAlive, KEEP_ALIVE_MS)
            }
            is PairingControl.TranscriptReady -> {
                queueStore.markWatchNotified(written.sessionId)
                queuedNotices.remove(written.sessionId)
            }
            null -> Unit
        }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (!scanning) return
            stop()
            device = result.device
            status("Watch found")
            gatt = result.device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            status("BLE scan failed: $errorCode")
        }
    }

    private val bondReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val changed = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            } ?: return
            if (changed.address != device?.address) return
            when (intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                BluetoothDevice.BOND_BONDED -> {
                    status("Watch paired")
                    // First setup: go straight on to the secure companion handshake.
                    if (!isProvisioned && canProvision) provision()
                }
                BluetoothDevice.BOND_BONDING -> status("Confirm pairing code on both devices")
                BluetoothDevice.BOND_NONE -> status("Watch pairing rejected")
            }
        }
    }

    fun start(): Boolean {
        if (gatt != null) {
            status("Watch already connected")
            return false
        }
        val scanner = adapter?.bluetoothLeScanner ?: run {
            status("Bluetooth unavailable")
            return false
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BleProtocol.SERVICE_UUID)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), scanCallback)
        scanning = true
        status("Scanning for watch")
        return true
    }

    fun stop() {
        if (scanning) adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        scanning = false
        publish()
    }

    /**
     * While idle, asks the watch to send anything waiting. This also detects a watch whose app
     * restarted without the phone noticing: the system kept the LE link, so no disconnect arrives.
     */
    private fun sendKeepAlive() {
        if (!authorized || gatt == null) return
        if (segmentMetadata != null || receivingSegments != null) {
            handler.postDelayed(keepAlive, KEEP_ALIVE_MS)
            return
        }
        if (!writeControl(PairingControlCodec.startTransfer())) handler.postDelayed(keepAlive, KEEP_ALIVE_MS)
    }

    /** Drops a link whose watch side lost its state, then reconnects from scratch. */
    private fun restartLink() {
        val connection = gatt ?: return
        status("Watch app restarted, reconnecting")
        connection.disconnect()
        connection.close()
        gatt = null
        controlCharacteristic = null
        metadataAssembler.reset()
        segmentAssembler = null
        segmentMetadata = null
        authorized = false
        highPriority = false
        pendingSecret = null
        pendingChallenge = null
        awaitingAuthorization = false
        receivingSegments = null
        negotiatedMtu = BleProtocol.MIN_MTU
        synchronized(this) {
            controlQueue.clear()
            inFlightControl = null
            queuedNotices.clear()
        }
        handler.removeCallbacks(keepAlive)
        handler.postDelayed(reconnect, RECONNECT_DELAY_MS)
        publish()
    }

    fun close() {
        handler.removeCallbacks(reconnect)
        handler.removeCallbacks(keepAlive)
        stop()
        gatt?.close()
        gatt = null
        controlCharacteristic = null
        pendingSecret = null
        pendingChallenge = null
        awaitingAuthorization = false
        authorized = false
        segmentMetadata = null
        segmentAssembler = null
        metadataAssembler.reset()
        synchronized(this) {
            controlQueue.clear()
            inFlightControl = null
            queuedNotices.clear()
        }
        queueStore.close()
        if (bondReceiverRegistered) {
            context.unregisterReceiver(bondReceiver)
            bondReceiverRegistered = false
        }
    }

    fun pair(): Boolean {
        val watch = device ?: run {
            status("Find watch before pairing")
            return false
        }
        if (watch.bondState == BluetoothDevice.BOND_BONDED) {
            status("Watch already paired")
            return true
        }
        if (!bondReceiverRegistered) {
            context.registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
            bondReceiverRegistered = true
        }
        val requested = watch.createBond()
        status(if (requested) "Confirm pairing code on both devices" else "Pairing request failed")
        return requested
    }

    fun provision(): Boolean {
        if (!canProvision) {
            status("Pair watch before provisioning")
            return false
        }
        val secret = secretStore.get() ?: ByteArray(CompanionAuth.SECRET_BYTES).also(SecureRandom()::nextBytes)
        pendingSecret = secret
        return writeControl(PairingControlCodec.provision(secret))
    }

    private fun handleDataNotification(value: ByteArray) {
        val frame = runCatching { BleProtocol.decode(value, negotiatedMtu) }.getOrNull() ?: return
        if (frame is BleMessage.Data) {
            if (!authorized) return
            val segment = segmentMetadata ?: return
            val assembler = segmentAssembler ?: return
            runCatching {
                assembler.accept(frame)?.let { bytes ->
                    if (!queueStore.isReleased(segment.sessionId)) {
                        queueStore.put(segment.sessionId, segment.index, segment.durationMs, bytes, segment.sha256)
                    }
                    segmentAssembler = null
                    segmentMetadata = null
                    if (writeControl(BleProtocol.ack(segment.sessionId, segment.index, negotiatedMtu))) {
                        receivingSegments = (receivingSegments ?: 0) + 1
                        status("Segment ${segment.index} saved")
                    }
                }
            }.onFailure {
                segmentAssembler = null
                segmentMetadata = null
                status("Segment rejected")
            }
            return
        }
        if (frame !is BleMessage.Metadata) return
        val complete = runCatching { metadataAssembler.accept(frame) }.getOrElse {
            segmentAssembler = null
            segmentMetadata = null
            status("Metadata rejected")
            return
        } ?: return
        if (complete is SessionMetadata.AuthChallenge) {
            authorized = false
            segmentAssembler = null
            segmentMetadata = null
            val provisioningSecret = pendingSecret
            if (provisioningSecret != null) {
                pendingChallenge = complete.nonce
                status("Waiting for secret confirmation")
                return
            }
            val secret = secretStore.get()
            if (secret == null || !canProvision) {
                status("Challenge rejected until pairing")
                return
            }
            sendAuthResponse(secret, complete.nonce)
        } else if (authorized && complete is SessionMetadata.Segment) {
            if (!highPriority) {
                highPriority = gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) == true
            }
            segmentMetadata = complete
            segmentAssembler = SegmentAssembler(complete)
        } else if (authorized && complete is SessionMetadata.Finished) {
            if (highPriority) gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED)
            highPriority = false
            val ready = queueStore.isReleased(complete.sessionId) ||
                runCatching { queueStore.finish(complete) }.getOrDefault(false)
            receivingSegments = null
            if (ready) {
                writeControl(BleProtocol.ack(complete.sessionId, BleProtocol.SESSION_ACK_INDEX, negotiatedMtu))
                SyncWorker.schedule(context)
                PhoneEvents.sessionsChanged()
            }
            status(if (ready) "Session ready for upload" else "Session incomplete on phone")
        }
    }

    /** Tells the watch which sessions now have a saved transcript; safe to call from any thread. */
    @Synchronized
    fun notifyTranscriptsReady() {
        if (!authorized) return
        for (sessionId in queueStore.unnotifiedTranscripts()) {
            if (queuedNotices.add(sessionId)) writeControl(PairingControlCodec.transcriptReady(sessionId))
        }
    }

    private fun sendAuthResponse(secret: ByteArray, nonce: ByteArray) {
        awaitingAuthorization = writeControl(PairingControlCodec.authResponse(CompanionAuth.response(secret, nonce)))
        if (awaitingAuthorization) status("Auth response sent")
    }

    @Synchronized
    private fun writeControl(value: ByteArray): Boolean {
        if (gatt == null || controlCharacteristic == null) return false
        controlQueue.addLast(value)
        sendNextControl()
        return true
    }

    @Synchronized
    private fun sendNextControl() {
        while (inFlightControl == null) {
            val value = controlQueue.removeFirstOrNull() ?: return
            val connection = gatt
            val characteristic = controlCharacteristic
            if (connection == null || characteristic == null) {
                controlQueue.clear()
                return
            }
            val accepted = if (Build.VERSION.SDK_INT >= 33) {
                connection.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                run {
                    characteristic.value = value
                    connection.writeCharacteristic(characteristic)
                }
            }
            if (accepted) inFlightControl = value else status("Watch control write failed")
        }
    }

    private companion object {
        const val RECONNECT_DELAY_MS = 3_000L
        const val KEEP_ALIVE_MS = 30_000L
    }
}
