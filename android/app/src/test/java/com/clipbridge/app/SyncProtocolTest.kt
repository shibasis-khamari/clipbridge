package com.clipbridge.app

import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.ProtocolConstants
import com.clipbridge.app.core.ProtocolViolationException
import com.clipbridge.app.core.SyncMessage
import com.clipbridge.app.core.SyncProtocol
import com.clipbridge.app.core.WireHistoryItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SyncProtocolTest {

    @Test
    fun constantsMatchSchemaV1() {
        assertEquals(1, ProtocolConstants.PROTOCOL_VERSION)
        assertEquals(47651, ProtocolConstants.DEFAULT_PORT)
        assertEquals(25_000L, ProtocolConstants.PING_INTERVAL_MS)
        assertEquals(300_000L, ProtocolConstants.MAX_SKEW_MS)
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L), ProtocolConstants.RECONNECT_BACKOFF_MS)
        assertEquals(4001, ProtocolConstants.CLOSE_UNAUTHORIZED)
        assertEquals(4002, ProtocolConstants.CLOSE_UNSUPPORTED_VERSION)
        assertEquals(4003, ProtocolConstants.CLOSE_OVERSIZED)
        assertEquals(4004, ProtocolConstants.CLOSE_MALFORMED)
        assertEquals(4005, ProtocolConstants.CLOSE_SUPERSEDED)
    }

    @Test
    fun challengeRoundTrips() {
        val msg = SyncMessage.Challenge(nonce = "abc123==", serverTimeMs = 1_735_000_000_000L)
        val json = SyncProtocol.encode(msg)
        val obj = Json.parseToJsonElement(json).jsonObject

        assertEquals(1, obj["v"]!!.jsonPrimitive.int)
        assertEquals("challenge", obj["type"]!!.jsonPrimitive.content)
        assertEquals("abc123==", obj["nonce"]!!.jsonPrimitive.content)
        assertEquals(1_735_000_000_000L, obj["server_time_ms"]!!.jsonPrimitive.long)

        assertEquals(msg, SyncProtocol.decode(json))
    }

    @Test
    fun helloAndHelloAckRoundTripAndDefaultClearedBeforeMs() {
        val hello = SyncMessage.Hello(
            deviceId = "phone-1",
            deviceName = "Motorola Edge 50 Neo",
            timestampMs = 1_735_000_000_100L,
            nonce = "nonce==",
            authProof = "deadbeef",
            lastSeenSeqByPeer = mapOf("laptop-1" to 42L),
            lastClearedBeforeMs = 1_734_990_000_000L
        )
        val helloJson = SyncProtocol.encode(hello)
        val helloObj = Json.parseToJsonElement(helloJson).jsonObject
        assertEquals(1, helloObj["v"]!!.jsonPrimitive.int)
        assertEquals("hello", helloObj["type"]!!.jsonPrimitive.content)
        assertEquals("phone-1", helloObj["device_id"]!!.jsonPrimitive.content)
        assertEquals("Motorola Edge 50 Neo", helloObj["device_name"]!!.jsonPrimitive.content)
        assertEquals(1_735_000_000_100L, helloObj["timestamp_ms"]!!.jsonPrimitive.long)
        assertEquals("nonce==", helloObj["nonce"]!!.jsonPrimitive.content)
        assertEquals("deadbeef", helloObj["auth_proof"]!!.jsonPrimitive.content)
        assertEquals(42L, helloObj["last_seen_seq_by_peer"]!!.jsonObject["laptop-1"]!!.jsonPrimitive.long)
        assertEquals(1_734_990_000_000L, helloObj["last_cleared_before_ms"]!!.jsonPrimitive.long)
        assertEquals(hello, SyncProtocol.decode(helloJson))

        // Default last_cleared_before_ms = 0L when omitted
        val minimalHelloJson = """
            {"v":1,"type":"hello","device_id":"phone-1","device_name":"Pixel","timestamp_ms":100,"nonce":"n==","auth_proof":"aa"}
        """.trimIndent()
        val decodedMinimalHello = SyncProtocol.decode(minimalHelloJson) as SyncMessage.Hello
        assertEquals(0L, decodedMinimalHello.lastClearedBeforeMs)
        assertTrue(decodedMinimalHello.lastSeenSeqByPeer.isEmpty())

        val ack = SyncMessage.HelloAck(
            deviceId = "laptop-1",
            serverTimeMs = 1_735_000_000_120L,
            lastSeenSeqByPeer = mapOf("phone-1" to 17L),
            lastClearedBeforeMs = 1_734_990_000_000L
        )
        val ackJson = SyncProtocol.encode(ack)
        val ackObj = Json.parseToJsonElement(ackJson).jsonObject
        assertEquals("hello_ack", ackObj["type"]!!.jsonPrimitive.content)
        assertEquals("laptop-1", ackObj["device_id"]!!.jsonPrimitive.content)
        assertEquals(17L, ackObj["last_seen_seq_by_peer"]!!.jsonObject["phone-1"]!!.jsonPrimitive.long)
        assertEquals(ack, SyncProtocol.decode(ackJson))

        val minimalAckJson = """{"v":1,"type":"hello_ack","device_id":"laptop-1","server_time_ms":200}"""
        val decodedMinimalAck = SyncProtocol.decode(minimalAckJson) as SyncMessage.HelloAck
        assertEquals(0L, decodedMinimalAck.lastClearedBeforeMs)
        assertTrue(decodedMinimalAck.lastSeenSeqByPeer.isEmpty())
    }

    @Test
    fun clipPushAndAckRoundTripForTextAndOtp() {
        val textPush = SyncMessage.ClipPush(
            id = "id-1",
            seq = 43L,
            originDeviceId = "laptop-1",
            contentType = "text",
            persistInHistory = true,
            text = "normalized\nline",
            contentHash = "hash123",
            createdAtMs = 1_735_000_001_000L
        )
        val textJson = SyncProtocol.encode(textPush)
        val textObj = Json.parseToJsonElement(textJson).jsonObject
        assertEquals("clip_push", textObj["type"]!!.jsonPrimitive.content)
        assertEquals(43L, textObj["seq"]!!.jsonPrimitive.long)
        assertEquals(true, textObj["persist_in_history"]!!.jsonPrimitive.boolean)
        assertEquals("normalized\nline", textObj["text"]!!.jsonPrimitive.content)
        assertEquals(textPush, SyncProtocol.decode(textJson))

        val otpPush = SyncMessage.ClipPush(
            id = "otp-1",
            seq = null,
            originDeviceId = "phone-1",
            contentType = "otp",
            persistInHistory = false,
            text = "482910",
            contentHash = "41d59ff0ac9815d60d3565149806eb6415348b7aa45a04ac6b2ba7eb8cb879ae",
            createdAtMs = 1_735_000_001_500L
        )
        val otpJson = SyncProtocol.encode(otpPush)
        val otpObj = Json.parseToJsonElement(otpJson).jsonObject
        assertEquals(JsonNull, otpObj["seq"])
        assertEquals(false, otpObj["persist_in_history"]!!.jsonPrimitive.boolean)
        assertEquals("otp", otpObj["content_type"]!!.jsonPrimitive.content)
        val decodedOtp = SyncProtocol.decode(otpJson) as SyncMessage.ClipPush
        assertNull(decodedOtp.seq)
        assertEquals(otpPush, decodedOtp)

        val ack = SyncMessage.Ack(id = "id-1", originDeviceId = "laptop-1", seq = 43L)
        val ackJson = SyncProtocol.encode(ack)
        val ackObj = Json.parseToJsonElement(ackJson).jsonObject
        assertEquals("ack", ackObj["type"]!!.jsonPrimitive.content)
        assertEquals("id-1", ackObj["id"]!!.jsonPrimitive.content)
        assertEquals("laptop-1", ackObj["origin_device_id"]!!.jsonPrimitive.content)
        assertEquals(43L, ackObj["seq"]!!.jsonPrimitive.long)
        assertEquals(ack, SyncProtocol.decode(ackJson))
    }

    @Test
    fun historyBatchPinDeleteAndClearUnpinnedRoundTrip() {
        val batch = SyncMessage.HistoryBatch(
            items = listOf(
                WireHistoryItem(
                    id = "item-1",
                    originDeviceId = "laptop-1",
                    seq = 41L,
                    contentType = "url",
                    text = "https://example.com/a?b=1",
                    contentHash = "hash-url",
                    createdAtMs = 1_734_995_000_000L,
                    isPinned = false
                )
            )
        )
        val batchJson = SyncProtocol.encode(batch)
        val batchObj = Json.parseToJsonElement(batchJson).jsonObject
        assertEquals("history_batch", batchObj["type"]!!.jsonPrimitive.content)
        assertEquals(1, batchObj["items"]!!.jsonArray.size)
        val itemObj = batchObj["items"]!!.jsonArray[0].jsonObject
        assertEquals("url", itemObj["content_type"]!!.jsonPrimitive.content)
        assertEquals(false, itemObj["is_pinned"]!!.jsonPrimitive.boolean)
        assertEquals(batch, SyncProtocol.decode(batchJson))

        val pin = SyncMessage.ItemPin(
            id = "item-1",
            isPinned = true,
            updatedAtMs = 1_735_000_002_000L,
            originDeviceId = "phone-1"
        )
        val pinJson = SyncProtocol.encode(pin)
        assertEquals("item_pin", Json.parseToJsonElement(pinJson).jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(pin, SyncProtocol.decode(pinJson))

        val delete = SyncMessage.ItemDelete(
            id = "item-1",
            deletedAtMs = 1_735_000_003_000L,
            originDeviceId = "phone-1"
        )
        val deleteJson = SyncProtocol.encode(delete)
        assertEquals("item_delete", Json.parseToJsonElement(deleteJson).jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(delete, SyncProtocol.decode(deleteJson))

        val clear = SyncMessage.ClearUnpinned(
            clearedBeforeMs = 1_735_000_004_000L,
            originDeviceId = "laptop-1"
        )
        val clearJson = SyncProtocol.encode(clear)
        assertEquals("clear_unpinned", Json.parseToJsonElement(clearJson).jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(clear, SyncProtocol.decode(clearJson))
    }

    @Test
    fun decodeEnforcesVersionAndMalformedErrorsAndAllowsUnknownContentType() {
        assertThrowsCloseCode(ProtocolConstants.CLOSE_UNSUPPORTED_VERSION) {
            SyncProtocol.decode("""{"v":2,"type":"ack","id":"1","origin_device_id":"d","seq":1}""")
        }
        assertThrowsCloseCode(ProtocolConstants.CLOSE_UNSUPPORTED_VERSION) {
            SyncProtocol.decode("""{"type":"ack","id":"1","origin_device_id":"d","seq":1}""")
        }
        assertThrowsCloseCode(ProtocolConstants.CLOSE_MALFORMED) {
            SyncProtocol.decode("""{not valid json""")
        }
        assertThrowsCloseCode(ProtocolConstants.CLOSE_MALFORMED) {
            SyncProtocol.decode("""{"v":1}""")
        }
        assertThrowsCloseCode(ProtocolConstants.CLOSE_MALFORMED) {
            SyncProtocol.decode("""{"v":1,"type":"unknown_type"}""")
        }

        // Schema v1 Section 8: forward-compatible future content_type ("audio") does not throw.
        val futurePush = SyncProtocol.decode(
            """{"v":1,"type":"clip_push","id":"aud-1","seq":9,"origin_device_id":"laptop-1","content_type":"audio","persist_in_history":true,"text":"","content_hash":"abc","created_at_ms":1000}"""
        ) as SyncMessage.ClipPush
        assertEquals("audio", futurePush.contentType)
    }

    @Test
    fun imageClipPushAndHistoryBatchRoundTripWithMediaFields() {
        val imgPush = SyncMessage.ClipPush(
            id = "img-1",
            seq = 12L,
            originDeviceId = "phone-1",
            contentType = "image",
            persistInHistory = true,
            text = "",
            contentHash = "deadbeef",
            createdAtMs = 1_735_000_005_000L,
            mediaId = "550e8400-e29b-41d4-a716-446655440000",
            mimeType = "image/png",
            byteSize = 42_000L,
            width = 1080,
            height = 2400
        )
        val json = SyncProtocol.encode(imgPush)
        val obj = Json.parseToJsonElement(json).jsonObject
        assertEquals("image", obj["content_type"]!!.jsonPrimitive.content)
        assertEquals("", obj["text"]!!.jsonPrimitive.content)
        assertEquals("550e8400-e29b-41d4-a716-446655440000", obj["media_id"]!!.jsonPrimitive.content)
        assertEquals("image/png", obj["mime_type"]!!.jsonPrimitive.content)
        assertEquals(42_000L, obj["byte_size"]!!.jsonPrimitive.long)
        assertEquals(1080, obj["width"]!!.jsonPrimitive.int)
        assertEquals(2400, obj["height"]!!.jsonPrimitive.int)
        assertEquals(true, obj["persist_in_history"]!!.jsonPrimitive.boolean)
        assertEquals(imgPush, SyncProtocol.decode(json))

        // Text clip_push omits media fields for v1 compatibility.
        val textJson = SyncProtocol.encode(
            SyncMessage.ClipPush(
                id = "t-1",
                seq = 1L,
                originDeviceId = "laptop-1",
                contentType = "text",
                persistInHistory = true,
                text = "hi",
                contentHash = "abc",
                createdAtMs = 100L
            )
        )
        val textObj = Json.parseToJsonElement(textJson).jsonObject
        assertTrue("media_id" !in textObj)

        val batch = SyncMessage.HistoryBatch(
            items = listOf(
                WireHistoryItem(
                    id = "img-b1",
                    originDeviceId = "laptop-1",
                    seq = 5L,
                    contentType = "image",
                    text = "",
                    contentHash = "cafebabe",
                    createdAtMs = 2_000L,
                    isPinned = true,
                    mediaId = "11111111-2222-3333-4444-555555555555",
                    mimeType = "image/webp",
                    byteSize = 12_345L,
                    width = 640,
                    height = 480
                )
            )
        )
        val batchJson = SyncProtocol.encode(batch)
        assertEquals(batch, SyncProtocol.decode(batchJson))
    }

    @Test
    fun diagnosticLogRetainsBoundedRecentLinesInOrder() {
        val log = DiagnosticLog(maxLines = 3)
        log.info("one")
        log.warn("two")
        log.error("three")
        log.info("four")

        val lines = log.getRecentLines(10)
        assertEquals(3, lines.size)
        assertTrue(lines[0].contains("[WARN] two"))
        assertTrue(lines[1].contains("[ERROR] three"))
        assertTrue(lines[2].contains("[INFO] four"))
        assertEquals(1, log.getRecentLines(1).size)
        assertTrue(log.getRecentLines(1)[0].contains("[INFO] four"))
        assertTrue(log.getRecentLines(0).isEmpty())
    }

    private fun assertThrowsCloseCode(expectedCode: Int, block: () -> Unit) {
        try {
            block()
            fail("Expected ProtocolViolationException with code $expectedCode")
        } catch (ex: ProtocolViolationException) {
            assertEquals(expectedCode, ex.closeCode)
        }
    }
}
