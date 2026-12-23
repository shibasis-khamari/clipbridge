package com.clipbridge.app.core

import java.net.URI
import java.security.MessageDigest

/**
 * Pure text normalization, SHA-256 hashing, size checking, and content classification.
 * Byte-for-byte parity with Windows TextClassifier.cs and protocol/test-vectors.json.
 */
object TextClassifier {
    /**
     * Maximum allowed UTF-8 byte length for synchronized clipboard text (512 KiB).
     */
    const val MAX_BYTES: Int = 524_288

    private val OTP_PATTERN = Regex("\\A(?:[0-9]{4,8}|[0-9]{1,4}[ -][0-9]{1,4})\\z")
    private val HEX_CHARS = charArrayOf(
        '0', '1', '2', '3', '4', '5', '6', '7',
        '8', '9', 'a', 'b', 'c', 'd', 'e', 'f'
    )

    /**
     * Normalizes CRLF and standalone CR line endings to LF.
     */
    fun normalizeNewlines(raw: String): String =
        raw.replace("\r\n", "\n").replace("\r", "\n")

    /**
     * Computes the lowercase hexadecimal SHA-256 hash of UTF-8 encoded normalized text.
     */
    fun computeHash(normalized: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(normalized.toByteArray(Charsets.UTF_8))
        val chars = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val value = digest[i].toInt() and 0xFF
            chars[i * 2] = HEX_CHARS[value ushr 4]
            chars[i * 2 + 1] = HEX_CHARS[value and 0x0F]
        }
        return String(chars)
    }

    /**
     * Normalizes, hashes, validates UTF-8 size limits, and classifies raw clipboard text.
     */
    fun classify(raw: String): ClassifiedText {
        val normalized = normalizeNewlines(raw)
        val hash = computeHash(normalized)
        val trimmed = normalized.trim()

        if (trimmed.isEmpty()) {
            return ClassifiedText(
                kind = ClassifyResultKind.IGNORE,
                contentType = null,
                persistInHistory = false,
                normalizedText = normalized,
                contentHash = hash
            )
        }

        if (normalized.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return ClassifiedText(
                kind = ClassifyResultKind.TOO_LARGE,
                contentType = null,
                persistInHistory = false,
                normalizedText = normalized,
                contentHash = hash
            )
        }

        if (isOtp(trimmed)) {
            return ClassifiedText(
                kind = ClassifyResultKind.ACCEPT,
                contentType = ContentType.OTP,
                persistInHistory = false,
                normalizedText = normalized,
                contentHash = hash
            )
        }

        if (isUrl(trimmed)) {
            return ClassifiedText(
                kind = ClassifyResultKind.ACCEPT,
                contentType = ContentType.URL,
                persistInHistory = true,
                normalizedText = normalized,
                contentHash = hash
            )
        }

        return ClassifiedText(
            kind = ClassifyResultKind.ACCEPT,
            contentType = ContentType.TEXT,
            persistInHistory = true,
            normalizedText = normalized,
            contentHash = hash
        )
    }

    private fun isOtp(trimmed: String): Boolean {
        if (!OTP_PATTERN.matches(trimmed)) {
            return false
        }
        var digitCount = 0
        for (ch in trimmed) {
            if (ch in '0'..'9') {
                digitCount++
            }
        }
        return digitCount in 4..8
    }

    private fun isUrl(trimmed: String): Boolean {
        for (ch in trimmed) {
            if (ch.isWhitespace()) {
                return false
            }
        }

        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }

        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme ?: return false
            (scheme.equals("http", ignoreCase = true) || scheme.equals("https", ignoreCase = true)) &&
                !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }
}
