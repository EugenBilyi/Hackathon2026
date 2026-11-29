package dev.wearable.watch

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.os.PowerManager
import android.util.Log
import dev.wearable.protocol.BleProtocol
import dev.wearable.protocol.BleMessage
import dev.wearable.protocol.CompanionAuth
import dev.wearable.protocol.PairingControl
import dev.wearable.protocol.PairingControlCodec
import dev.wearable.protocol.SessionMetadata
import dev.wearable.protocol.SessionMetadataCodec
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import org.json.JSONObject

@SuppressLint("MissingPermission")
internal class BlePeripheral(private val context: Context, private val onStatus: (String) -> Unit) {
    private val bluetoothManager = context.getSystemService(BluetoothManager::class.java)
    private val adapter: BluetoothAdapter? get() = bluetoothManager?.adapter
    private val secretStore = PairingSecretStore(context)
    private val subscribed = mutableSetOf<String>()
    private val authorized = mutableSetOf<String>()
    private val challenges = mutableMapOf<String, ByteArray>()
    private val negotiatedMtu = mutableMapOf<String, Int>()
    private val outgoing = ArrayDeque<ByteArray>()
    private val journal = TransferJournal(context)
    private val timeouts = Handler(Looper.getMainLooper())
    private val ackTimeout = Runnable { onAckTimeout() }
    private var segmentAttempts = 0
    private var keptAwake = false
    private val transferLock = context.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Wearable:BleTransfer")
        .apply { setReferenceCounted(false) }
    private var recipient: BluetoothDevice? = null
    private var awaitingAck: Pair<UUID, Int>? = null
    private var notificationInFlight = false
    private var server: BluetoothGattServer? = null
    private var dataCharacteristic: BluetoothGattCharacteristic? = null

    private val callback = object : BluetoothGattServerCallback() {
        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            if (status == BluetoothGatt.GATT_SUCCESS && service.uuid == BleProtocol.SERVICE_UUID) {
                dropInheritedConnections()
                startAdvertising()
            } else {
                WatchState.setLink(PhoneLink.Unavailable)
                onStatus("GATT service unavailable")
            }
        }

        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            if (newState != BluetoothGatt.STATE_CONNECTED) {
                subscribed.remove(device.address)
                authorized.remove(device.address)
                challenges.remove(device.address)
                negotiatedMtu.remove(device.address)
                synchronized(this@BlePeripheral) {
                    if (recipient?.address == device.address) resetTransfer()
                }
                WatchState.setLink(PhoneLink.Waiting)
                onStatus("Watch advertising")
                return
            }
            WatchState.setLink(PhoneLink.Connected)
            onStatus(if (device.bondState == BluetoothDevice.BOND_BONDED) "Bonded watch connected" else "Unpaired watch connected")
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            negotiatedMtu[device.address] = mtu
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            synchronized(this@BlePeripheral) {
                if (recipient?.address != device.address) return
                notificationInFlight = false
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    outgoing.clear()
                    awaitingAck = null
                    timeouts.removeCallbacks(ackTimeout)
                    keepAwake(false)
                    onStatus("Transfer paused")
                } else {
                    sendNextNotification()
                    if (outgoing.isEmpty() && !notificationInFlight) {
                        if (awaitingAck != null) {
                            timeouts.postDelayed(ackTimeout, ACK_TIMEOUT_MS)
                        } else if (device.address in authorized) {
                            queueNextSegment(device)
                        }
                    }
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: android.bluetooth.BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            val enabled = descriptor.uuid == BleProtocol.CLIENT_CONFIGURATION_UUID &&
                value.contentEquals(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val disabled = descriptor.uuid == BleProtocol.CLIENT_CONFIGURATION_UUID &&
                value.contentEquals(BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE)
            val valid = !preparedWrite && offset == 0 && (enabled || disabled)
            if (valid && enabled) {
                subscribed.add(device.address)
            } else if (valid) {
                subscribed.remove(device.address)
                authorized.remove(device.address)
                challenges.remove(device.address)
                synchronized(this@BlePeripheral) {
                    if (recipient?.address == device.address) resetTransfer()
                }
            }
            if (responseNeeded) server?.sendResponse(device, requestId,
                if (valid) BluetoothGatt.GATT_SUCCESS else BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED, 0, null)
            if (valid && enabled && device.bondState == BluetoothDevice.BOND_BONDED && secretStore.get() != null) issueChallenge(device)
        }

        override fun onCharacteristicWriteRequest(
            device: android.bluetooth.BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray,
        ) {
            var advanceTransfer = false
            val status = when {
                characteristic.uuid != BleProtocol.CONTROL_CHARACTERISTIC_UUID || offset != 0 || preparedWrite ->
                    BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                device.bondState != BluetoothDevice.BOND_BONDED -> BluetoothGatt.GATT_INSUFFICIENT_AUTHENTICATION
                else -> runCatching {
                    when (val control = PairingControlCodec.decode(value)) {
                        is PairingControl.Provision -> {
                            secretStore.put(control.secret)
                            authorized.remove(device.address)
                            synchronized(this@BlePeripheral) { resetTransfer() }
                            onStatus("Secret provisioned")
                            issueChallenge(device)
                        }
                        is PairingControl.AuthResponse -> {
                            val nonce = challenges.remove(device.address)
                                ?: throw IllegalArgumentException("No pending challenge")
                            require(CompanionAuth.verifies(secretStore.get() ?: ByteArray(0), nonce, control.response))
                            authorized += device.address
                            WatchState.setLink(PhoneLink.Ready)
                            onStatus("Companion authorized")
                        }
                        PairingControl.StartTransfer -> {
                            require(device.address in authorized)
                            synchronized(this@BlePeripheral) {
                                if (journal.active == null && WatchSettings(context).autoSend) {
                                    journal.active = Recordings.nextToSend(context)
                                }
                            }
                            advanceTransfer = journal.active != null
                        }
                        is PairingControl.TranscriptReady -> {
                            require(device.address in authorized)
                            TranscriptNotifier.show(context)
                        }
                    }
                    BluetoothGatt.GATT_SUCCESS
                }.recoverCatching {
                    if (authorized.contains(device.address)) {
                        val ack = BleProtocol.decode(value, negotiatedMtu[device.address] ?: BleProtocol.MIN_MTU) as BleMessage.Ack
                        synchronized(this@BlePeripheral) {
                            require(recipient?.address == device.address && awaitingAck == (ack.sessionId to ack.segmentIndex))
                            if (ack.segmentIndex == BleProtocol.SESSION_ACK_INDEX) {
                                releaseSession(ack.sessionId)
                            } else {
                                journal.acknowledge(ack.sessionId, ack.segmentIndex)
                                WatchState.setTransfer(progress(ack.sessionId))
                                onStatus("Segment ${ack.segmentIndex} acknowledged")
                            }
                            timeouts.removeCallbacks(ackTimeout)
                            outgoing.clear()
                            awaitingAck = null
                            segmentAttempts = 0
                            advanceTransfer = !notificationInFlight
                        }
                        BluetoothGatt.GATT_SUCCESS
                    } else throw it
                }.getOrElse {
                    onStatus("Control frame rejected")
                    BluetoothGatt.GATT_FAILURE
                }
            }
            if (responseNeeded) server?.sendResponse(device, requestId, status, 0, null)
            if (status == BluetoothGatt.GATT_SUCCESS && advanceTransfer) {
                synchronized(this@BlePeripheral) { queueNextSegment(device) }
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) = onStatus("Watch advertising")
        override fun onStartFailure(errorCode: Int) {
            WatchState.setLink(PhoneLink.Unavailable)
            onStatus("Advertising unavailable: $errorCode")
        }
    }

    fun start(): Boolean {
        if (server != null) return true
        val bluetoothAdapter = adapter ?: run {
            onStatus("Bluetooth unavailable")
            return false
        }
        val data = BluetoothGattCharacteristic(
            BleProtocol.DATA_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        ).apply {
            addDescriptor(BluetoothGattDescriptor(
                BleProtocol.CLIENT_CONFIGURATION_UUID,
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED,
            ))
        }
        val control = BluetoothGattCharacteristic(
            BleProtocol.CONTROL_CHARACTERISTIC_UUID,
            BluetoothGattCharacteristic.PROPERTY_WRITE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED,
        )
        val gattServer = bluetoothManager.openGattServer(context, callback) ?: run {
            onStatus("GATT server unavailable")
            return false
        }
        if (!gattServer.addService(BluetoothGattService(BleProtocol.SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY).apply {
                addCharacteristic(data)
                addCharacteristic(control)
            })) {
            gattServer.close()
            onStatus("GATT service unavailable")
            return false
        }
        server = gattServer
        dataCharacteristic = data
        return true
    }

    /**
     * The system keeps the LE link when this process dies, so a restarted app can inherit a phone
     * that subscribed to the previous GATT server and now waits forever. Dropping such links makes
     * the phone reconnect, subscribe again and receive a fresh challenge.
     */
    private fun dropInheritedConnections() {
        val gattServer = server ?: return
        runCatching {
            bluetoothManager.getConnectedDevices(BluetoothProfile.GATT_SERVER).forEach { device ->
                Log.i("WatchTransfer", "Dropping link inherited from a previous app process")
                gattServer.cancelConnection(device)
            }
        }.onFailure { Log.w("WatchTransfer", "Cannot list inherited connections", it) }
    }

    private fun startAdvertising() {
        adapter?.bluetoothLeAdvertiser?.startAdvertising(
            AdvertiseSettings.Builder().setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER).build(),
            AdvertiseData.Builder().addServiceUuid(ParcelUuid(BleProtocol.SERVICE_UUID)).setIncludeDeviceName(false).build(),
            advertiseCallback,
        ) ?: onStatus("BLE advertiser unavailable")
    }

    fun stop() {
        adapter?.bluetoothLeAdvertiser?.stopAdvertising(advertiseCallback)
        server?.close()
        server = null
        dataCharacteristic = null
        subscribed.clear()
        authorized.clear()
        challenges.clear()
        negotiatedMtu.clear()
        synchronized(this) { resetTransfer() }
    }

    private fun issueChallenge(device: BluetoothDevice) {
        if (device.address !in subscribed || secretStore.get() == null) return
        val nonce = ByteArray(CompanionAuth.NONCE_BYTES).also(SecureRandom()::nextBytes)
        authorized.remove(device.address)
        challenges[device.address] = nonce
        val metadata = SessionMetadataCodec.encode(SessionMetadata.AuthChallenge(nonce))
        val mtu = negotiatedMtu[device.address] ?: BleProtocol.MIN_MTU
        val payloadCapacity = BleProtocol.metadataPayloadCapacity(mtu)
        var offset = 0
        synchronized(this) {
            resetTransfer()
            recipient = device
            while (offset < metadata.size) {
                val end = minOf(offset + payloadCapacity, metadata.size)
                outgoing.addLast(BleProtocol.metadata(offset, metadata.size, metadata.copyOfRange(offset, end), mtu))
                offset = end
            }
            sendNextNotification()
        }
        onStatus("Challenge sent")
    }

    private fun resetTransfer() {
        timeouts.removeCallbacks(ackTimeout)
        keepAwake(false)
        outgoing.clear()
        segmentAttempts = 0
        awaitingAck = null
        recipient = null
        notificationInFlight = false
    }

    private fun onAckTimeout() = synchronized(this) {
        val device = recipient ?: return@synchronized
        if (awaitingAck == null || notificationInFlight || outgoing.isNotEmpty()) return@synchronized
        awaitingAck = null
        if (segmentAttempts >= MAX_SEGMENT_ATTEMPTS) {
            segmentAttempts = 0
            keepAwake(false)
            onStatus("Transfer paused")
            return@synchronized
        }
        queueNextSegment(device)
    }

    private fun keepAwake(active: Boolean) {
        if (keptAwake == active) return
        keptAwake = active
        if (active) transferLock.acquire(MAX_TRANSFER_MS) else if (transferLock.isHeld) transferLock.release()
    }

    private fun queueNextSegment(device: BluetoothDevice) {
        if (AudioCaptureService.isRunning || recipient?.address != device.address ||
            device.address !in subscribed || device.address !in authorized || notificationInFlight ||
            outgoing.isNotEmpty() || awaitingAck != null
        ) return
        val sessionToSend = journal.active ?: return
        val acknowledged = journal.acknowledged(sessionToSend)
        val root = File(context.filesDir, "recordings")
        val next = runCatching {
            val directory = File(root, sessionToSend.toString())
                val sessionId = UUID.fromString(directory.name)
                val session = JSONObject(File(directory, "session.json").readText())
                val entries = session.getJSONArray("segments")
                if (entries.length() == 0 || session.getInt("segment_count") != entries.length()) return@runCatching null
                val index = (0 until entries.length()).firstOrNull { it !in acknowledged }
                if (index == null) {
                    return@runCatching SessionMetadata.Finished(sessionId, session.getBoolean("incomplete"), entries.length()) to ByteArray(0)
                }
                val entry = entries.getJSONObject(index)
                if (entry.getInt("index") != index) return@runCatching null
                val file = File(directory, "%06d.ogg".format(index))
                val bytes = file.readBytes()
                if (bytes.isEmpty() || bytes.size > BleProtocol.MAX_SEGMENT_BYTES ||
                    entry.getString("file") != file.name || entry.getString("sha256") !=
                    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
                ) return@runCatching null
                SessionMetadata.Segment(sessionId, index, bytes.size, entry.getInt("duration_ms"),
                    MessageDigest.getInstance("SHA-256").digest(bytes)) to bytes
            }.getOrNull() ?: return
        WatchState.setTransfer(progress(sessionToSend))
        val (metadata, bytes) = next
        val mtu = negotiatedMtu[device.address] ?: BleProtocol.MIN_MTU
        val metadataStep = BleProtocol.metadataPayloadCapacity(mtu)
        val dataStep = BleProtocol.dataPayloadCapacity(mtu)
        val encoded = SessionMetadataCodec.encode(metadata)
        for (offset in encoded.indices step metadataStep) {
            val end = minOf(offset + metadataStep, encoded.size)
            outgoing.addLast(BleProtocol.metadata(offset, encoded.size, encoded.copyOfRange(offset, end), mtu))
        }
        if (metadata is SessionMetadata.Segment) {
            for (offset in bytes.indices step dataStep) {
                val end = minOf(offset + dataStep, bytes.size)
                outgoing.addLast(BleProtocol.data(metadata.index, offset.toLong(), bytes.copyOfRange(offset, end), mtu))
            }
            awaitingAck = metadata.sessionId to metadata.index
            segmentAttempts++
            keepAwake(true)
        } else if (metadata is SessionMetadata.Finished) {
            awaitingAck = metadata.sessionId to BleProtocol.SESSION_ACK_INDEX
            segmentAttempts++
        }
        sendNextNotification()
    }

    /** The phone holds the whole session now, so the watch copy can go (ADR 0002, 0013). */
    private fun releaseSession(sessionId: UUID) {
        val directory = File(File(context.filesDir, "recordings"), sessionId.toString())
        if (!directory.deleteRecursively()) Log.w("WatchTransfer", "Sent session could not be fully deleted")
        journal.forget(sessionId)
        keepAwake(false)
        WatchState.setTransfer(null)
        WatchState.recordingsChanged()
        onStatus("Recording sent")
        if (WatchSettings(context).autoSend) journal.active = Recordings.nextToSend(context, except = sessionId)
    }

    /** Sends the next waiting recording if auto-send is on and the phone is ready; safe to call any time. */
    fun sendPending(): Boolean = synchronized(this) {
        if (journal.active == null) {
            if (!WatchSettings(context).autoSend) return@synchronized false
            journal.active = Recordings.nextToSend(context) ?: return@synchronized false
        }
        val device = recipient ?: return@synchronized false
        queueNextSegment(device)
        awaitingAck != null || outgoing.isNotEmpty()
    }

    /** Drops transfer bookkeeping for a recording the user deleted, so auto-send moves on. */
    fun forget(sessionId: UUID) = synchronized(this) {
        if (awaitingAck?.first == sessionId) {
            timeouts.removeCallbacks(ackTimeout)
            outgoing.clear()
            awaitingAck = null
            segmentAttempts = 0
            keepAwake(false)
        }
        journal.forget(sessionId)
        if (WatchState.transfer.value?.sessionId == sessionId) WatchState.setTransfer(null)
    }

    private fun progress(sessionId: UUID): TransferProgress {
        val total = Recordings.find(context, sessionId)?.segmentCount ?: 0
        return TransferProgress(sessionId, journal.acknowledged(sessionId).size, total)
    }

    fun sendSession(sessionId: UUID): Boolean = synchronized(this) {
        if (journal.active != sessionId) journal.forget(sessionId)
        journal.active = sessionId
        val device = recipient ?: return@synchronized false
        if (device.address !in authorized || device.address !in subscribed ||
            AudioCaptureService.isRunning || notificationInFlight || outgoing.isNotEmpty() || awaitingAck != null
        ) return@synchronized false
        queueNextSegment(device)
        awaitingAck != null || outgoing.isNotEmpty()
    }

    private fun sendNextNotification() {
        if (notificationInFlight) return
        val device = recipient ?: return
        val value = outgoing.firstOrNull() ?: return
        val characteristic = dataCharacteristic ?: return
        val sent = if (Build.VERSION.SDK_INT >= 33) {
            server?.notifyCharacteristicChanged(device, characteristic, false, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            run {
                characteristic.value = value
                server?.notifyCharacteristicChanged(device, characteristic, false) == true
            }
        }
        if (sent) {
            outgoing.removeFirst()
            notificationInFlight = true
        } else {
            outgoing.clear()
            awaitingAck = null
            keepAwake(false)
            onStatus("Notification delivery failed")
        }
    }

    private companion object {
        const val ACK_TIMEOUT_MS = 10_000L
        const val MAX_SEGMENT_ATTEMPTS = 3
        const val MAX_TRANSFER_MS = 30 * 60 * 1000L
    }
}