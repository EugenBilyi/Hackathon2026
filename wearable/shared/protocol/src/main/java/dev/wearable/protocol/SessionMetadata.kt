package dev.wearable.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.UUID

sealed interface SessionMetadata {
    data class Segment(
        val sessionId: UUID,
        val index: Int,
        val size: Int,
        val durationMs: Int,
        val sha256: ByteArray,
    ) : SessionMetadata

    data class Finished(val sessionId: UUID, val incomplete: Boolean, val segmentCount: Int) : SessionMetadata

    data class AuthChallenge(val nonce: ByteArray) : SessionMetadata
}

object SessionMetadataCodec {
    private const val SEGMENT = 1
    private const val FINISHED = 2
    private const val AUTH_CHALLENGE = 3
    private const val SEGMENT_SIZE = 59
    private const val FINISHED_SIZE = 20

    fun encode(value: SessionMetadata): ByteArray = when (value) {
        is SessionMetadata.Segment -> {
            require(value.index in 0..0xffff && value.size in 1..BleProtocol.MAX_SEGMENT_BYTES)
            require(value.durationMs in 1..10_000 && value.sha256.size == 32)
            ByteBuffer.allocate(SEGMENT_SIZE).order(ByteOrder.BIG_ENDIAN)
                .put(SEGMENT.toByte()).putLong(value.sessionId.mostSignificantBits)
                .putLong(value.sessionId.leastSignificantBits)
                .putShort(value.index.toShort()).putInt(value.size).putInt(value.durationMs)
                .put(value.sha256).array()
        }
        is SessionMetadata.Finished -> {
            require(value.segmentCount in 0..0xffff)
            ByteBuffer.allocate(FINISHED_SIZE).order(ByteOrder.BIG_ENDIAN)
                .put(FINISHED.toByte()).putLong(value.sessionId.mostSignificantBits)
                .putLong(value.sessionId.leastSignificantBits)
                .put(if (value.incomplete) 1.toByte() else 0.toByte())
                .putShort(value.segmentCount.toShort()).array()
        }
            is SessionMetadata.AuthChallenge -> {
                require(value.nonce.size == CompanionAuth.NONCE_BYTES)
                ByteBuffer.allocate(1 + CompanionAuth.NONCE_BYTES).put(AUTH_CHALLENGE.toByte()).put(value.nonce).array()
            }
    }

    fun decode(bytes: ByteArray): SessionMetadata {
        require(bytes.isNotEmpty() && bytes.size <= BleProtocol.MAX_METADATA_BYTES)
        val packet = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        val kind = packet.get().toInt() and 0xff
        require(bytes.size == when (kind) {
            SEGMENT -> SEGMENT_SIZE
            FINISHED -> FINISHED_SIZE
            AUTH_CHALLENGE -> 1 + CompanionAuth.NONCE_BYTES
            else -> -1
        })
        if (kind == AUTH_CHALLENGE) {
            return SessionMetadata.AuthChallenge(ByteArray(CompanionAuth.NONCE_BYTES).also(packet::get))
        }
        val sessionId = UUID(packet.long, packet.long)
        return when (kind) {
            SEGMENT -> {
                val index = packet.short.toInt() and 0xffff
                val size = packet.int
                val durationMs = packet.int
                val hash = ByteArray(32).also(packet::get)
                require(size in 1..BleProtocol.MAX_SEGMENT_BYTES && durationMs in 1..10_000)
                SessionMetadata.Segment(sessionId, index, size, durationMs, hash)
            }
            FINISHED -> {
                val flag = packet.get().toInt() and 0xff
                require(flag in 0..1)
                SessionMetadata.Finished(sessionId, flag == 1, packet.short.toInt() and 0xffff)
            }
            else -> throw IllegalArgumentException("Unknown session metadata type")
        }
    }
}

class MetadataAssembler {
    private var expectedTotal = 0
    private var nextOffset = 0
    private var buffer = ByteArray(0)

    fun reset() {
        expectedTotal = 0
        nextOffset = 0
        buffer = ByteArray(0)
    }

    fun accept(fragment: BleMessage.Metadata): SessionMetadata? {
        if (fragment.offset == 0) {
            reset()
            expectedTotal = fragment.total
            buffer = ByteArray(expectedTotal)
        }
        if (expectedTotal != fragment.total || fragment.offset != nextOffset ||
            nextOffset + fragment.bytes.size > expectedTotal
        ) {
            reset()
            throw IllegalArgumentException("Missing or reordered metadata fragment")
        }
        fragment.bytes.copyInto(buffer, nextOffset)
        nextOffset += fragment.bytes.size
        if (nextOffset < expectedTotal) return null
        return try {
            SessionMetadataCodec.decode(buffer)
        } finally {
            reset()
        }
    }
}

class SegmentAssembler(private val metadata: SessionMetadata.Segment) {
    private val bytes = ByteArray(metadata.size)
    private var nextOffset = 0

    fun accept(frame: BleMessage.Data): ByteArray? {
        require(frame.segmentIndex == metadata.index && frame.offset == nextOffset.toLong()) {
            "Missing, reordered or wrong segment data"
        }
        require(frame.bytes.size <= metadata.size - nextOffset) { "Segment data exceeds declared size" }
        frame.bytes.copyInto(bytes, nextOffset)
        nextOffset += frame.bytes.size
        if (nextOffset < metadata.size) return null
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
        require(hash.contentEquals(metadata.sha256)) { "Segment hash mismatch" }
        return bytes.copyOf()
    }
}