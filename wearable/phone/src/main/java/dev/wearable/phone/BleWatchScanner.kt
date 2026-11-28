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
import android.content.IntentFilter
import android.os.ParcelUuid
import android.os.Build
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

    val isScanning: Boolean get() = scanning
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
                onStatus("Watch disconnected")
                return
            }
            this@BleWatchScanner.gatt = gatt
            onStatus("Watch connected, requesting MTU")
            if (!gatt.requestMtu(247)) {
                onStatus("MTU negotiation unavailable, using default")
                gatt.discoverServices()
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) negotiatedMtu = mtu
            onStatus(if (status == BluetoothGatt.GATT_SUCCESS) "MTU $mtu" else "MTU negotiation failed")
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
                    if (!accepted) onStatus("Notification subscription unavailable")
                } ?: onStatus("Watch notification descriptor missing")
            } else {
                onStatus("Watch service missing")
            }
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == BleProtocol.CLIENT_CONFIGURATION_UUID) {
                onStatus(if (status == BluetoothGatt.GATT_SUCCESS) "Watch service discovered" else "Notification subscription failed")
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
                onStatus("Pairing control rejected")
            }
            if (written is PairingControl.TranscriptReady) queuedNotices.remove(written.sessionId)
            return
        }
        when (written) {
            is PairingControl.Provision -> {
                secretStore.put(written.secret)
                pendingSecret = null
                onStatus("Secret provisioned")
                pendingChallenge?.let { nonce ->
                    pendingChallenge = null
                    sendAuthResponse(written.secret, nonce)
                }
            }
            is PairingControl.AuthResponse -> {
                awaitingAuthorization = false
                authorized = true
                writeControl(PairingControlCodec.startTransfer())
                onStatus("Watch authorized")
            }
            PairingControl.StartTransfer -> notifyTranscriptsReady()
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
            onStatus("Watch found")
            gatt = result.device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        }

        override fun onScanFailed(errorCode: Int) {
            scanning = false
            onStatus("BLE scan failed: $errorCode")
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
                BluetoothDevice.BOND_BONDED -> onStatus("Watch paired")
                BluetoothDevice.BOND_NONE -> onStatus("Watch pairing rejected")
            }
        }
    }

    fun start(): Boolean {
        if (gatt != null) {
            onStatus("Watch already connected")
            return false
        }
        val scanner = adapter?.bluetoothLeScanner ?: run {
            onStatus("Bluetooth unavailable")
            return false
        }
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(BleProtocol.SERVICE_UUID)).build()
        scanner.startScan(listOf(filter), ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build(), scanCallback)
        scanning = true
        onStatus("Scanning for watch")
        return true
    }

    fun stop() {
        if (scanning) adapter?.bluetoothLeScanner?.stopScan(scanCallback)
        scanning = false
    }

    fun close() {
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
            onStatus("Find watch before pairing")
            return false
        }
        if (watch.bondState == BluetoothDevice.BOND_BONDED) {
            onStatus("Watch already paired")
            return true
        }
        if (!bondReceiverRegistered) {
            context.registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED)
            bondReceiverRegistered = true
        }
        val requested = watch.createBond()
        onStatus(if (requested) "Confirm pairing code on both devices" else "Pairing request failed")
        return requested
    }

    fun provision(): Boolean {
        if (!canProvision) {
            onStatus("Pair watch before provisioning")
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
                        onStatus("Segment ${segment.index} saved")
                    }
                }
            }.onFailure {
                segmentAssembler = null
                segmentMetadata = null
                onStatus("Segment rejected")
            }
            return
        }
        if (frame !is BleMessage.Metadata) return
        val complete = runCatching { metadataAssembler.accept(frame) }.getOrElse {
            segmentAssembler = null
            segmentMetadata = null
            onStatus("Metadata rejected")
            return
        } ?: return
        if (complete is SessionMetadata.AuthChallenge) {
            authorized = false
            segmentAssembler = null
            segmentMetadata = null
            val provisioningSecret = pendingSecret
            if (provisioningSecret != null) {
                pendingChallenge = complete.nonce
                onStatus("Waiting for secret confirmation")
                return
            }
            val secret = secretStore.get()
            if (secret == null || !canProvision) {
                onStatus("Challenge rejected until pairing")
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
            if (ready) {
                writeControl(BleProtocol.ack(complete.sessionId, BleProtocol.SESSION_ACK_INDEX, negotiatedMtu))
                SyncWorker.schedule(context)
            }
            onStatus(if (ready) "Session ready for upload" else "Session incomplete on phone")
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
        if (awaitingAuthorization) onStatus("Auth response sent")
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
            if (accepted) inFlightControl = value else onStatus("Watch control write failed")
        }
    }
}