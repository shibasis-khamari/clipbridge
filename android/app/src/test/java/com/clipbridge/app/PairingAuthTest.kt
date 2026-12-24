package com.clipbridge.app

import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.PairingPayload
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Base64

class PairingAuthTest {

    private fun loadHmacVector(): JsonObject {
        val file = File("../../protocol/test-vectors.json")
        assertTrue("Expected test-vectors.json at ${file.absolutePath}", file.exists())
        return Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject["hmac_proof"]!!.jsonObject
    }

    @Test
    fun computeAndVerifyHmacMatchesProtocolTestVector() {
        val vec = loadHmacVector()
        val secret = vec["secret_base64"]!!.jsonPrimitive.content
        val deviceId = vec["device_id"]!!.jsonPrimitive.content
        val timestampMs = vec["timestamp_ms"]!!.jsonPrimitive.long
        val nonce = vec["nonce_base64"]!!.jsonPrimitive.content
        val expectedProof = vec["proof_hex"]!!.jsonPrimitive.content

        val computed = PairingAuth.computeHmacHex(secret, deviceId, timestampMs, nonce)
        assertEquals(expectedProof, computed)

        assertTrue(
            PairingAuth.verifyHmacConstantTime(
                secretBase64 = secret,
                deviceId = deviceId,
                timestampMs = timestampMs,
                nonceBase64 = nonce,
                proofHex = computed,
                nowMs = timestampMs
            )
        )
    }

    @Test
    fun generateSecretAndNonceProduceDistinct32ByteBase64Values() {
        val s1 = PairingAuth.generateSecretBase64()
        val s2 = PairingAuth.generateSecretBase64()
        val n1 = PairingAuth.generateNonceBase64()
        val n2 = PairingAuth.generateNonceBase64()

        assertNotEquals(s1, s2)
        assertNotEquals(n1, n2)
        assertFalse(s1.contains('\n') || s1.contains('\r'))
        assertFalse(n1.contains('\n') || n1.contains('\r'))
        assertEquals(32, Base64.getDecoder().decode(s1).size)
        assertEquals(32, Base64.getDecoder().decode(s2).size)
        assertEquals(32, Base64.getDecoder().decode(n1).size)
        assertEquals(32, Base64.getDecoder().decode(n2).size)
    }

    @Test
    fun verifyHmacConstantTimeEnforcesSkewOverflowSafetyAndRejectsTampering() {
        val secret = PairingAuth.generateSecretBase64()
        val otherSecret = PairingAuth.generateSecretBase64()
        val deviceId = "11111111-2222-3333-4444-555555555555"
        val timestampMs = 1_735_000_000_100L
        val nonce = PairingAuth.generateNonceBase64()
        val otherNonce = PairingAuth.generateNonceBase64()
        val proof = PairingAuth.computeHmacHex(secret, deviceId, timestampMs, nonce)

        // Exact skew boundaries (±300_000 ms)
        assertTrue(PairingAuth.verifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs = timestampMs + 300_000L))
        assertTrue(PairingAuth.verifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs = timestampMs - 300_000L))
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs = timestampMs + 300_001L))
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs = timestampMs - 300_001L))

        // Overflow-safe extreme timestamps
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, deviceId, Long.MIN_VALUE, nonce, proof, nowMs = Long.MAX_VALUE))
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, deviceId, Long.MAX_VALUE, nonce, proof, nowMs = Long.MIN_VALUE))

        // Tampered or empty inputs
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, deviceId, timestampMs, otherNonce, proof, nowMs = timestampMs))
        assertFalse(PairingAuth.verifyHmacConstantTime(otherSecret, deviceId, timestampMs, nonce, proof, nowMs = timestampMs))
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, "other-device", timestampMs, nonce, proof, nowMs = timestampMs))
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof.uppercase(), nowMs = timestampMs))
        assertFalse(PairingAuth.verifyHmacConstantTime(secret, deviceId, timestampMs, nonce, "deadbeef", nowMs = timestampMs))
        assertFalse(PairingAuth.verifyHmacConstantTime("not-base64!!!", deviceId, timestampMs, nonce, proof, nowMs = timestampMs))
        assertFalse(PairingAuth.verifyHmacConstantTime("", deviceId, timestampMs, nonce, proof, nowMs = timestampMs))
        assertFalse(PairingAuth.verifyHmacConstantTime("   ", deviceId, timestampMs, nonce, proof, nowMs = timestampMs))
    }

    @Test
    fun pairingPayloadRoundTripsWithProtocolJsonSchema() {
        val secret = PairingAuth.generateSecretBase64()
        val payload = PairingPayload(
            v = 1,
            host = "100.64.0.10",
            port = 47651,
            laptopDeviceId = "550e8400-e29b-41d4-a716-446655440000",
            pairingSecret = secret
        )

        val json = PairingAuth.serializePairingPayload(payload)
        val obj = Json.parseToJsonElement(json).jsonObject

        assertEquals(1, obj["v"]!!.jsonPrimitive.int)
        assertEquals("100.64.0.10", obj["host"]!!.jsonPrimitive.content)
        assertEquals(47651, obj["port"]!!.jsonPrimitive.int)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", obj["laptop_device_id"]!!.jsonPrimitive.content)
        assertEquals(secret, obj["pairing_secret"]!!.jsonPrimitive.content)

        assertEquals(payload, PairingAuth.tryParsePairingPayload(json))
    }

    @Test
    fun tryParsePairingPayloadRejectsInvalidPayloads() {
        val invalid = listOf(
            "",
            "{bad json",
            """{"v":2,"host":"100.64.0.10","port":47651,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""",
            """{"v":1,"host":"","port":47651,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""",
            """{"v":1,"host":"100.64.0.10","port":0,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""",
            """{"v":1,"host":"100.64.0.10","port":70000,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""",
            """{"v":1,"host":"100.64.0.10","port":47651,"laptop_device_id":"","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""",
            """{"v":1,"host":"100.64.0.10","port":47651,"laptop_device_id":"abc","pairing_secret":"not_base64!"}""",
            """{"v":1,"host":"100.64.0.10","port":47651,"laptop_device_id":"abc","pairing_secret":""}"""
        )

        for (json in invalid) {
            assertNull("Expected null for: $json", PairingAuth.tryParsePairingPayload(json))
        }
    }

    @Test
    fun httpMediaHmacComputesAndVerifiesWithSkewAndMethodNormalization() {
        val secret = PairingAuth.generateSecretBase64()
        val deviceId = "phone-uuid-123"
        val path = "/media/550e8400-e29b-41d4-a716-446655440000"
        val ts = 1_735_000_000_000L

        val putSig = PairingAuth.computeHttpHmacHex(secret, deviceId, "put", path, ts)
        assertEquals(putSig, PairingAuth.computeHttpHmacHex(secret, deviceId, "PUT", path, ts))
        assertTrue(PairingAuth.verifyHttpHmacConstantTime(secret, deviceId, "PUT", path, ts, putSig, nowMs = ts + 1_000L))
        assertFalse(PairingAuth.verifyHttpHmacConstantTime(secret, deviceId, "GET", path, ts, putSig, nowMs = ts))
        assertFalse(PairingAuth.verifyHttpHmacConstantTime(secret, deviceId, "PUT", "/media/other", ts, putSig, nowMs = ts))
        assertFalse(PairingAuth.verifyHttpHmacConstantTime(secret, deviceId, "PUT", path, ts, putSig, nowMs = ts + 300_001L))
        assertFalse(PairingAuth.verifyHttpHmacConstantTime(secret, deviceId, "PUT", path, ts, putSig.uppercase(), nowMs = ts))
    }
}
