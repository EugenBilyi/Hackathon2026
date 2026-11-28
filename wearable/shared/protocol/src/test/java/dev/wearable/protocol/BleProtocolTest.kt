package dev.wearable.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.UUID
import java.security.MessageDigest

class BleProtocolTest {
    @Test
    fun smallestMtuCarriesMetadataAndFileData() {
        val metadata = BleProtocol.decode(BleProtocol.metadata(0, 48, ByteArray(14) { 7 }, 23), 23)
            as BleMessage.Metadata
        assertEquals(48, metadata.total)
        assertArrayEquals(ByteArray(14) { 7 }, metadata.bytes)
        val data = BleProtocol.decode(BleProtocol.data(42, 12, ByteArray(12) { 3 }, 23), 23)
            as BleMessage.Data
        assertEquals(42, data.segmentIndex)
        assertEquals(12L, data.offset)
        assertArrayEquals(ByteArray(12) { 3 }, data.bytes)
        val sessionId = UUID.randomUUID()
        val ack = BleProtocol.decode(BleProtocol.ack(sessionId, 42, 23), 23) as BleMessage.Ack
        assertEquals(sessionId, ack.sessionId)
        assertEquals(42, ack.segmentIndex)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNotificationLargerThanNegotiatedMtu() {
        BleProtocol.data(1, 0, ByteArray(13), 23)
    }

    @Test
    fun largeMtuIsCappedAtAttributeValueLimit() {
        assertEquals(512, BleProtocol.valueCapacity(517))
        assertEquals(504, BleProtocol.dataPayloadCapacity(517))
        val frame = BleProtocol.data(0, 0, ByteArray(504), 517)
        assertEquals(512, frame.size)
        assertEquals(504, (BleProtocol.decode(frame, 517) as BleMessage.Data).bytes.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsValueAboveAttributeLimitEvenWithLargeMtu() {
        BleProtocol.data(0, 0, ByteArray(505), 517)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownVersionWithoutAcknowledgement() {
        val packet = BleProtocol.ack(UUID.randomUUID(), 1, 23)
        packet[0] = 2
        BleProtocol.decode(packet, 23)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsInvalidMetadataFragment() {
        BleProtocol.metadata(47, 48, ByteArray(2), 23)
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsUnknownMessageType() {
        val packet = BleProtocol.ack(UUID.randomUUID(), 1, 23)
        packet[1] = 99
        BleProtocol.decode(packet, 23)
    }

    @Test
    fun segmentMetadataRoundTripsAcrossMinimumMtu() {
        val metadata = SessionMetadata.Segment(UUID.randomUUID(), 42, 22_000, 10_000, ByteArray(32) { 4 })
        val encoded = SessionMetadataCodec.encode(metadata)
        val assembler = MetadataAssembler()
        var decoded: SessionMetadata? = null
        encoded.indices.step(14).forEach { offset ->
            val part = encoded.copyOfRange(offset, minOf(offset + 14, encoded.size))
            val packet = BleProtocol.decode(BleProtocol.metadata(offset, encoded.size, part, 23), 23)
            decoded = assembler.accept(packet as BleMessage.Metadata) ?: decoded
        }
        val result = decoded as SessionMetadata.Segment
        assertEquals(metadata.sessionId, result.sessionId)
        assertEquals(metadata.index, result.index)
        assertEquals(metadata.size, result.size)
        assertEquals(metadata.durationMs, result.durationMs)
        assertArrayEquals(metadata.sha256, result.sha256)
    }

    @Test
    fun completedSessionMetadataRoundTrips() {
        val completed = SessionMetadata.Finished(UUID.randomUUID(), true, 180)
        assertEquals(completed, SessionMetadataCodec.decode(SessionMetadataCodec.encode(completed)))
    }

    @Test
    fun missingMetadataFragmentRejectsAndResets() {
        val assembler = MetadataAssembler()
        val first = BleMessage.Metadata(0, 20, ByteArray(14))
        assertNull(assembler.accept(first))
        try {
            assembler.accept(BleMessage.Metadata(15, 20, ByteArray(5)))
            throw AssertionError("Missing metadata byte was accepted")
        } catch (_: IllegalArgumentException) {
            assertNull(assembler.accept(first))
        }
    }

    @Test
    fun segmentAssemblerReturnsOnlyCompleteVerifiedFile() {
        val content = ByteArray(30) { it.toByte() }
        val metadata = SessionMetadata.Segment(
            UUID.randomUUID(), 3, content.size, 10_000,
            MessageDigest.getInstance("SHA-256").digest(content),
        )
        val assembler = SegmentAssembler(metadata)
        assertNull(assembler.accept(BleMessage.Data(3, 0, content.copyOfRange(0, 12))))
        assertNull(assembler.accept(BleMessage.Data(3, 12, content.copyOfRange(12, 24))))
        assertArrayEquals(content, assembler.accept(BleMessage.Data(3, 24, content.copyOfRange(24, 30))))
    }

    @Test(expected = IllegalArgumentException::class)
    fun segmentAssemblerRejectsMissingData() {
        val content = ByteArray(30) { it.toByte() }
        val metadata = SessionMetadata.Segment(
            UUID.randomUUID(), 3, content.size, 10_000,
            MessageDigest.getInstance("SHA-256").digest(content),
        )
        SegmentAssembler(metadata).accept(BleMessage.Data(3, 1, content))
    }

    @Test(expected = IllegalArgumentException::class)
    fun segmentAssemblerRejectsHashMismatch() {
        val content = ByteArray(4) { it.toByte() }
        val metadata = SessionMetadata.Segment(UUID.randomUUID(), 0, 4, 10_000, ByteArray(32))
        SegmentAssembler(metadata).accept(BleMessage.Data(0, 0, content))
    }

    @Test
    fun hmacResponseNeedsTheSameSecretAndFreshNonce() {
        val secret = ByteArray(CompanionAuth.SECRET_BYTES) { 9 }
        val nonce = ByteArray(CompanionAuth.NONCE_BYTES) { 2 }
        val response = CompanionAuth.response(secret, nonce)
        assertEquals(true, CompanionAuth.verifies(secret, nonce, response))
        assertEquals(false, CompanionAuth.verifies(secret, ByteArray(CompanionAuth.NONCE_BYTES) { 3 }, response))
        assertEquals(false, CompanionAuth.verifies(ByteArray(CompanionAuth.SECRET_BYTES) { 8 }, nonce, response))
    }

    @Test
    fun pairingControlAndChallengeRoundTrip() {
        val secret = ByteArray(CompanionAuth.SECRET_BYTES) { 7 }
        val provision = PairingControlCodec.decode(PairingControlCodec.provision(secret)) as PairingControl.Provision
        assertArrayEquals(secret, provision.secret)
        val challenge = SessionMetadata.AuthChallenge(ByteArray(CompanionAuth.NONCE_BYTES) { 1 })
        val decoded = SessionMetadataCodec.decode(SessionMetadataCodec.encode(challenge)) as SessionMetadata.AuthChallenge
        assertArrayEquals(challenge.nonce, decoded.nonce)
        val response = CompanionAuth.response(secret, challenge.nonce)
        assertArrayEquals(response, (PairingControlCodec.decode(PairingControlCodec.authResponse(response)) as PairingControl.AuthResponse).response)
        assertEquals(PairingControl.StartTransfer, PairingControlCodec.decode(PairingControlCodec.startTransfer()))
        val session = UUID.randomUUID()
        assertEquals(PairingControl.TranscriptReady(session), PairingControlCodec.decode(PairingControlCodec.transcriptReady(session)))
        val sessionAck = BleProtocol.decode(BleProtocol.ack(session, BleProtocol.SESSION_ACK_INDEX, 23), 23) as BleMessage.Ack
        assertEquals(BleProtocol.SESSION_ACK_INDEX, sessionAck.segmentIndex)
    }
}