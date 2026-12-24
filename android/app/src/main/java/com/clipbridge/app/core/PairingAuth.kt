package com.clipbridge.app.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic helpers for pairing payload serialization and HMAC-SHA256 handshake authentication.
 * Uses java.util.Base64 so pure JVM unit tests run identically without Android stubs.
 */
object PairingAuth {
    private const val KEY_BYTE_LENGTH = 32
    private const val HMAC_ALGORITHM = "HmacSHA256"

    private val secureRandom = SecureRandom()
    private val base64Encoder = Base64.getEncoder()
    private val base64Decoder = Base64.getDecoder()
    private val hexChars = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = false
    }

    /**
     * Generates a 256-bit (32-byte) standard Base64 pairing secret without line wraps.
     */
    fun generateSecretBase64(): String = generateRandomBase64()

    /**
     * Generates a 256-bit (32-byte) standard Base64 handshake nonce without line wraps.
     */
    fun generateNonceBase64(): String = generateRandomBase64()

    /**
     * Computes the lowercase hex HMAC-SHA256 over "deviceId:timestampMs:nonceBase64".
     */
    fun computeHmacHex(
        secretBase64: String,
        deviceId: String,
        timestampMs: Long,
        nonceBase64: String
    ): String {
        require(secretBase64.isNotBlank()) { "secretBase64 must not be blank." }
        require(deviceId.isNotEmpty()) { "deviceId must not be empty." }
        require(nonceBase64.isNotEmpty()) { "nonceBase64 must not be empty." }

        val key = base64Decoder.decode(secretBase64)
        require(key.isNotEmpty()) { "Decoded secret key must not be empty." }
        return computeHmacHexFromKey(key, deviceId, timestampMs, nonceBase64)
    }

    /**
     * Verifies an incoming handshake HMAC proof in constant time within the allowed clock skew window.
     */
    fun verifyHmacConstantTime(
        secretBase64: String,
        deviceId: String,
        timestampMs: Long,
        nonceBase64: String,
        proofHex: String,
        nowMs: Long,
        maxSkewMs: Long = ProtocolConstants.MAX_SKEW_MS
    ): Boolean {
        if (maxSkewMs < 0L ||
            secretBase64.isBlank() ||
            deviceId.isEmpty() ||
            nonceBase64.isEmpty() ||
            proofHex.isEmpty()
        ) {
            return false
        }

        val skew = if (nowMs >= timestampMs) {
            nowMs.toULong() - timestampMs.toULong()
        } else {
            timestampMs.toULong() - nowMs.toULong()
        }
        if (skew > maxSkewMs.toULong()) {
            return false
        }

        val key = try {
            base64Decoder.decode(secretBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (key.isEmpty()) {
            return false
        }

        val expectedHex = computeHmacHexFromKey(key, deviceId, timestampMs, nonceBase64)
        return MessageDigest.isEqual(
            expectedHex.toByteArray(Charsets.UTF_8),
            proofHex.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Computes the lowercase hex HMAC-SHA256 for an HTTP `/media/{media_id}` request over
     * "$deviceId:$method:$path:$timestampMs" with uppercase HTTP method.
     */
    fun computeHttpHmacHex(
        secretBase64: String,
        deviceId: String,
        method: String,
        path: String,
        timestampMs: Long
    ): String {
        require(secretBase64.isNotBlank()) { "secretBase64 must not be blank." }
        require(deviceId.isNotEmpty()) { "deviceId must not be empty." }
        require(method.isNotBlank()) { "method must not be blank." }
        require(path.isNotEmpty()) { "path must not be empty." }

        val key = base64Decoder.decode(secretBase64)
        require(key.isNotEmpty()) { "Decoded secret key must not be empty." }
        return computeHmacHexOverMessage(key, "$deviceId:${method.uppercase()}:$path:$timestampMs")
    }

    /**
     * Verifies an incoming HTTP `/media/{media_id}` HMAC proof in constant time within the allowed clock skew window.
     */
    fun verifyHttpHmacConstantTime(
        secretBase64: String,
        deviceId: String,
        method: String,
        path: String,
        timestampMs: Long,
        proofHex: String,
        nowMs: Long,
        maxSkewMs: Long = ProtocolConstants.MAX_SKEW_MS
    ): Boolean {
        if (maxSkewMs < 0L ||
            secretBase64.isBlank() ||
            deviceId.isEmpty() ||
            method.isBlank() ||
            path.isEmpty() ||
            proofHex.isEmpty()
        ) {
            return false
        }

        val skew = if (nowMs >= timestampMs) {
            nowMs.toULong() - timestampMs.toULong()
        } else {
            timestampMs.toULong() - nowMs.toULong()
        }
        if (skew > maxSkewMs.toULong()) {
            return false
        }

        val key = try {
            base64Decoder.decode(secretBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        if (key.isEmpty()) {
            return false
        }

        val expectedHex = computeHmacHexOverMessage(key, "$deviceId:${method.uppercase()}:$path:$timestampMs")
        return MessageDigest.isEqual(
            expectedHex.toByteArray(Charsets.UTF_8),
            proofHex.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Serializes a pairing payload using the v1 snake_case wire schema.
     */
    fun serializePairingPayload(payload: PairingPayload): String =
        json.encodeToString(payload)

    /**
     * Parses and validates a v1 pairing payload JSON string, returning null when invalid.
     */
    fun tryParsePairingPayload(rawJson: String): PairingPayload? {
        if (rawJson.isBlank()) {
            return null
        }

        val parsed = try {
            json.decodeFromString<PairingPayload>(rawJson)
        } catch (_: SerializationException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }

        if (parsed.v != ProtocolConstants.PROTOCOL_VERSION ||
            parsed.port !in 1..65535 ||
            parsed.host.isBlank() ||
            parsed.laptopDeviceId.isBlank() ||
            parsed.pairingSecret.isBlank() ||
            !isValidNonEmptyBase64(parsed.pairingSecret)
        ) {
            return null
        }

        return parsed
    }

    private fun generateRandomBase64(): String {
        val bytes = ByteArray(KEY_BYTE_LENGTH)
        secureRandom.nextBytes(bytes)
        return base64Encoder.encodeToString(bytes)
    }

    private fun computeHmacHexFromKey(
        key: ByteArray,
        deviceId: String,
        timestampMs: Long,
        nonceBase64: String
    ): String = computeHmacHexOverMessage(key, "$deviceId:$timestampMs:$nonceBase64")

    private fun computeHmacHexOverMessage(key: ByteArray, message: String): String {
        val mac = Mac.getInstance(HMAC_ALGORITHM)
        mac.init(SecretKeySpec(key, HMAC_ALGORITHM))
        val digest = mac.doFinal(message.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xFF
            chars[i * 2] = hexChars[value ushr 4]
            chars[i * 2 + 1] = hexChars[value and 0x0F]
        }
        return String(chars)
    }

    private fun isValidNonEmptyBase64(value: String): Boolean =
        try {
            base64Decoder.decode(value).isNotEmpty()
        } catch (_: IllegalArgumentException) {
            false
        }
}
