package dev.wearable.protocol

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object CompanionAuth {
    const val SECRET_BYTES = 32
    const val NONCE_BYTES = 16

    fun response(secret: ByteArray, nonce: ByteArray): ByteArray {
        require(secret.size == SECRET_BYTES && nonce.size == NONCE_BYTES)
        return Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(secret, "HmacSHA256"))
        }.doFinal(nonce)
    }

    fun verifies(secret: ByteArray, nonce: ByteArray, response: ByteArray): Boolean {
        if (response.size != 32) return false
        return MessageDigest.isEqual(response(secret, nonce), response)
    }
}

sealed interface PairingControl {
    data class Provision(val secret: ByteArray) : PairingControl
    data class AuthResponse(val response: ByteArray) : PairingControl
    data object StartTransfer : PairingControl
    data class TranscriptReady(val sessionId: UUID) : PairingControl
}

object PairingControlCodec {
    private const val PROVISION = 16
    private const val AUTH_RESPONSE = 17
    private const val START_TRANSFER = 18
    private const val TRANSCRIPT_READY = 19

    fun provision(secret: ByteArray): ByteArray {
        require(secret.size == CompanionAuth.SECRET_BYTES)
        return byteArrayOf(BleProtocol.VERSION.toByte(), PROVISION.toByte()) + secret
    }

    fun authResponse(response: ByteArray): ByteArray {
        require(response.size == 32)
        return byteArrayOf(BleProtocol.VERSION.toByte(), AUTH_RESPONSE.toByte()) + response
    }

    fun startTransfer(): ByteArray = byteArrayOf(BleProtocol.VERSION.toByte(), START_TRANSFER.toByte())

    fun transcriptReady(sessionId: UUID): ByteArray = ByteBuffer.allocate(18)
        .put(BleProtocol.VERSION.toByte()).put(TRANSCRIPT_READY.toByte())
        .putLong(sessionId.mostSignificantBits).putLong(sessionId.leastSignificantBits).array()

    fun decode(value: ByteArray): PairingControl {
        require(value.size >= 2 && (value[0].toInt() and 0xff) == BleProtocol.VERSION) { "Unsupported control version" }
        val payload = value.copyOfRange(2, value.size)
        return when (value[1].toInt() and 0xff) {
            PROVISION -> {
                require(payload.size == CompanionAuth.SECRET_BYTES)
                PairingControl.Provision(payload)
            }
            AUTH_RESPONSE -> {
                require(payload.size == 32)
                PairingControl.AuthResponse(payload)
            }
            START_TRANSFER -> {
                require(payload.isEmpty())
                PairingControl.StartTransfer
            }
            TRANSCRIPT_READY -> {
                require(payload.size == 16)
                val buffer = ByteBuffer.wrap(payload)
                PairingControl.TranscriptReady(UUID(buffer.long, buffer.long))
            }
            else -> throw IllegalArgumentException("Unknown pairing control type")
        }
    }
}