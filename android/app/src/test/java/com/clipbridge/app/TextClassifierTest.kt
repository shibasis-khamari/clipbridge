package com.clipbridge.app

import com.clipbridge.app.core.ClassifyResultKind
import com.clipbridge.app.core.ClipItem
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.HistoryFilter
import com.clipbridge.app.core.TextClassifier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TextClassifierTest {

    private val vectors: JsonObject by lazy {
        val file = File("../../protocol/test-vectors.json")
        assertTrue("Expected test-vectors.json at ${file.absolutePath}", file.exists())
        Json.parseToJsonElement(file.readText(Charsets.UTF_8)).jsonObject
    }

    @Test
    fun maxBytesMatchesProtocolLimit() {
        assertEquals(524_288, TextClassifier.MAX_BYTES)
        assertEquals(TextClassifier.MAX_BYTES, vectors["max_utf8_bytes"]!!.jsonPrimitive.int)
    }

    @Test
    fun normalizeNewlinesMatchesAllTestVectors() {
        for (element in vectors["normalize_newlines"]!!.jsonArray) {
            val obj = element.jsonObject
            val raw = obj["raw"]!!.jsonPrimitive.content
            val expected = obj["normalized"]!!.jsonPrimitive.content
            assertEquals(expected, TextClassifier.normalizeNewlines(raw))
        }
    }

    @Test
    fun computeHashMatchesAllTestVectors() {
        for (element in vectors["compute_hash"]!!.jsonArray) {
            val obj = element.jsonObject
            val raw = obj["raw"]!!.jsonPrimitive.content
            val normalized = obj["normalized"]!!.jsonPrimitive.content
            val expectedHash = obj["sha256_hex"]!!.jsonPrimitive.content

            assertEquals(normalized, TextClassifier.normalizeNewlines(raw))
            assertEquals(expectedHash, TextClassifier.computeHash(normalized))
        }
    }

    @Test
    fun classifyMatchesAllContentVectors() {
        for (element in vectors["classify_content"]!!.jsonArray) {
            val obj = element.jsonObject
            val raw = obj["raw"]!!.jsonPrimitive.content
            val expectedKind = ClassifyResultKind.valueOf(obj["expected_kind"]!!.jsonPrimitive.content.uppercase())
            val expectedTypeEl = obj["expected_content_type"]!!
            val expectedType = if (expectedTypeEl is JsonNull) {
                null
            } else {
                ContentType.valueOf(expectedTypeEl.jsonPrimitive.content.uppercase())
            }
            val expectedPersist = obj["persist_in_history"]!!.jsonPrimitive.boolean
            val expectedNormalized = obj["normalized_text"]!!.jsonPrimitive.content
            val expectedHash = obj["content_hash"]!!.jsonPrimitive.content

            val result = TextClassifier.classify(raw)

            assertEquals("Kind mismatch for '$raw'", expectedKind, result.kind)
            assertEquals("ContentType mismatch for '$raw'", expectedType, result.contentType)
            assertEquals("persistInHistory mismatch for '$raw'", expectedPersist, result.persistInHistory)
            assertEquals("normalizedText mismatch for '$raw'", expectedNormalized, result.normalizedText)
            assertEquals("contentHash mismatch for '$raw'", expectedHash, result.contentHash)
        }
    }

    @Test
    fun classifyMatchesAllSizeLimitVectors() {
        for (element in vectors["size_limit"]!!.jsonArray) {
            val obj = element.jsonObject
            val name = obj["name"]!!.jsonPrimitive.content
            val unit = obj["repeat_unit"]!!.jsonPrimitive.content
            val count = obj["repeat_count"]!!.jsonPrimitive.int
            val expectedUtf8Bytes = obj["expected_utf8_bytes"]!!.jsonPrimitive.int
            val expectedKind = when (obj["expected_kind"]!!.jsonPrimitive.content) {
                "Accept" -> ClassifyResultKind.ACCEPT
                "TooLarge" -> ClassifyResultKind.TOO_LARGE
                "Ignore" -> ClassifyResultKind.IGNORE
                else -> error("Unknown expected_kind")
            }

            val input = unit.repeat(count)
            assertEquals(name, expectedUtf8Bytes, input.toByteArray(Charsets.UTF_8).size)

            val result = TextClassifier.classify(input)
            assertEquals("Vector '$name'", expectedKind, result.kind)

            if (expectedKind == ClassifyResultKind.TOO_LARGE) {
                assertNull(result.contentType)
                assertFalse(result.persistInHistory)
            } else {
                assertEquals(ContentType.TEXT, result.contentType)
                assertTrue(result.persistInHistory)
            }
        }
    }

    @Test
    fun nonAsciiOrOutOfRangeDigitsAreTextNotOtp() {
        val cases = listOf(
            "١٢٣٤٥٦",      // Arabic-Indic digits
            "१२३४५६",      // Devanagari digits
            "1 2",         // < 4 ASCII digits
            "12-3",        // < 4 ASCII digits
            "1234-56789",  // > 8 ASCII digits
            "12345-678"    // first group > 4 digits
        )

        for (raw in cases) {
            val result = TextClassifier.classify(raw)
            assertEquals("For '$raw'", ClassifyResultKind.ACCEPT, result.kind)
            assertEquals("For '$raw'", ContentType.TEXT, result.contentType)
            assertTrue("For '$raw'", result.persistInHistory)
        }
    }

    @Test
    fun validOtpVariantsAreOtpAndNotPersisted() {
        val cases = listOf("12 34", "1234 5678", "1234-5678", "  482910\r\n")
        for (raw in cases) {
            val result = TextClassifier.classify(raw)
            assertEquals("For '$raw'", ClassifyResultKind.ACCEPT, result.kind)
            assertEquals("For '$raw'", ContentType.OTP, result.contentType)
            assertFalse("For '$raw'", result.persistInHistory)
        }
    }

    @Test
    fun urlEdgeCasesMatchWindowsParity() {
        val cases = listOf(
            "HTTP://EXAMPLE.COM/path?x=1" to ContentType.URL,
            "  https://example.com/a  " to ContentType.URL,
            "https://" to ContentType.TEXT,
            "https:foo" to ContentType.TEXT,
            "http:///nohost" to ContentType.TEXT,
            "ftp://example.com/file" to ContentType.TEXT,
            "https://a.com https://b.com" to ContentType.TEXT
        )

        for ((raw, expectedType) in cases) {
            val result = TextClassifier.classify(raw)
            assertEquals("For '$raw'", ClassifyResultKind.ACCEPT, result.kind)
            assertEquals("For '$raw'", expectedType, result.contentType)
            assertTrue("For '$raw'", result.persistInHistory)
        }
    }

    @Test
    fun modelsAndEnumsHaveExpectedShape() {
        val item = ClipItem(
            id = "id-1",
            originDeviceId = "dev-1",
            seq = 1L,
            contentType = ContentType.TEXT,
            text = "hello",
            contentHash = TextClassifier.computeHash("hello"),
            createdAtMs = 1000L,
            isPinned = false,
            isDeleted = false,
            deletedAtMs = null,
            updatedAtMs = 1000L
        )
        assertEquals("id-1", item.id)
        assertEquals(
            listOf(HistoryFilter.ALL, HistoryFilter.LINKS, HistoryFilter.IMAGES, HistoryFilter.PINNED),
            HistoryFilter.entries
        )
        assertEquals(
            listOf(ContentType.TEXT, ContentType.URL, ContentType.OTP, ContentType.IMAGE),
            ContentType.entries
        )
        assertEquals(
            listOf(
                ConnectionStatus.Connected,
                ConnectionStatus.Reconnecting,
                ConnectionStatus.TailscaleOff,
                ConnectionStatus.Paused
            ),
            ConnectionStatus.entries
        )
    }
}
