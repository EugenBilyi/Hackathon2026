package dev.wearable.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

sealed interface BleMessage {
    data class Metadata(val offset: Int, val total: Int, val bytes: ByteArray) : BleMessage
    data class Data(val segmentIndex: Int, val offset: Long, val bytes: ByteArray) : BleMessage
    data class Ack(val sessionId: UUID, val segmentIndex: Int) : BleMessage
}

object BleProtocol {
    const val VERSION = 1
    const val MIN_MTU = 23
    const val MAX_METADATA_BYTES = 128
    val SERVICE_UUID: UUID = UUID.fromString("f4691900-6a46-4aca-bc55-a83f75aa4b01")
    val DATA_CHARACTERISTIC_UUID: UUID = UUID.fromString("f4691901-6a46-4aca-bc55-a83f75aa4b01")
    val CONTROL_CHARACTERISTIC_UUID: UUID = UUID.fromString("f4691902-6a46-4aca-bc55-a83f75aa4b01")
    val CLIENT_CONFIGURATION_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    private const val TYPE_METADATA = 1
    private const val TYPE_DATA = 2
    private const val TYPE_ACK = 3
    const val MAX_SEGMENT_BYTES = 256 * 1024L
    /** ACK with this index confirms the phone published the whole session manifest. */
    const val SESSION_ACK_INDEX = 0xFFFF
    /** ATT limits an attribute value to 512 bytes regardless of the negotiated MTU. */
    const val MAX_VALUE_BYTES = 512

    fun valueCapacity(mtu: Int): Int = minOf(mtu - 3, MAX_VALUE_BYTES)

    fun metadataPayloadCapacity(mtu: Int): Int = valueCapacity(mtu) - 6

    fun dataPayloadCapacity(mtu: Int): Int = valueCapacity(mtu) - 8

    fun metadata(offset: Int, total: Int, bytes: ByteArray, mtu: Int): ByteArray {
        require(total in 1..MAX_METADATA_BYTES && offset in 0 until total)
        require(bytes.isNotEmpty() && offset + bytes.size <= total)
        val packet = packet(TYPE_METADATA, 6 + bytes.size, mtu)
        packet.putShort(offset.toShort()).putShort(total.toShort()).put(bytes)
        return packet.array()
    }

    fun data(segmentIndex: Int, offset: Long, bytes: ByteArray, mtu: Int): ByteArray {
        require(segmentIndex in 0..0xffff && offset >= 0 && bytes.isNotEmpty())
        require(offset + bytes.size <= MAX_SEGMENT_BYTES)
        val packet = packet(TYPE_DATA, 8 + bytes.size, mtu)
        packet.putShort(segmentIndex.toShort()).putInt(offset.toInt()).put(bytes)
        return packet.array()
    }

    fun ack(sessionId: UUID, segmentIndex: Int, mtu: Int): ByteArray {
        require(segmentIndex in 0..0xffff)
        return packet(TYPE_ACK, 20, mtu)
            .putLong(sessionId.mostSignificantBits).putLong(sessionId.leastSignificantBits)
            .putShort(segmentIndex.toShort()).array()
    }

    fun decode(value: ByteArray, mtu: Int): BleMessage {
        checkSize(value.size, mtu)
        require(value.size >= 2 && (value[0].toInt() and 0xff) == VERSION) { "Unsupported BLE version" }
        val packet = ByteBuffer.wrap(value).order(ByteOrder.BIG_ENDIAN)
        packet.get()
        return when (packet.get().toInt() and 0xff) {
            TYPE_METADATA -> {
                require(packet.remaining() >= 5)
                val offset = packet.short.toInt() and 0xffff
                val total = packet.short.toInt() and 0xffff
                val bytes = ByteArray(packet.remaining()).also(packet::get)
                require(total in 1..MAX_METADATA_BYTES && offset < total && offset + bytes.size <= total)
                BleMessage.Metadata(offset, total, bytes)
            }
            TYPE_DATA -> {
                require(packet.remaining() >= 7)
                val index = packet.short.toInt() and 0xffff
                val offset = packet.int.toLong() and 0xffff_ffffL
                val bytes = ByteArray(packet.remaining()).also(packet::get)
                require(offset + bytes.size <= MAX_SEGMENT_BYTES)
                BleMessage.Data(index, offset, bytes)
            }
            TYPE_ACK -> {
                require(packet.remaining() == 18)
                val sessionId = UUID(packet.long, packet.long)
                BleMessage.Ack(sessionId, packet.short.toInt() and 0xffff)
            }
            else -> throw IllegalArgumentException("Unknown BLE message type")
        }
    }

    private fun packet(type: Int, size: Int, mtu: Int): ByteBuffer {
        checkSize(size, mtu)
        return ByteBuffer.allocate(size).order(ByteOrder.BIG_ENDIAN)
            .put(VERSION.toByte()).put(type.toByte())
    }

    private fun checkSize(size: Int, mtu: Int) {
        require(mtu >= MIN_MTU && size in 1..valueCapacity(mtu)) { "BLE value exceeds negotiated MTU" }
    }
}