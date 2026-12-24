package com.clipbridge.app.service

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.clipbridge.app.data.LocalMediaStore
import java.io.ByteArrayOutputStream
import java.io.InputStream

/**
 * Decoded and optionally normalized image payload ready for local storage and upload.
 */
data class PreparedImage(
    val bytes: ByteArray,
    val mimeType: String,
    val sha256Hex: String,
    val width: Int,
    val height: Int
)

/**
 * Lightweight image helpers using Android's built-in [BitmapFactory] (zero external imaging libs).
 */
object ImageUtils {
    private const val MAX_RAW_READ_BYTES = 50 * 1024 * 1024 // Guard against huge malicious streams
    private const val MAX_RESIZE_LONG_EDGE_PX = 2560
    private const val WEBP_PNG_MAX_BYTES = 4 * 1024 * 1024
    private const val JPEG_QUALITY_STEP_INITIAL = 88
    private const val JPEG_QUALITY_MIN = 60

    /**
     * Reads image dimensions (`width` to `height`) from [bytes] without allocating pixel memory.
     */
    fun decodeDimensions(bytes: ByteArray): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        val w = if (opts.outWidth > 0) opts.outWidth else 0
        val h = if (opts.outHeight > 0) opts.outHeight else 0
        return w to h
    }

    /**
     * Reads image dimensions (`width` to `height`) from a local file without allocating pixels.
     */
    fun decodeDimensionsFromFile(path: String): Pair<Int, Int> {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        val w = if (opts.outWidth > 0) opts.outWidth else 0
        val h = if (opts.outHeight > 0) opts.outHeight else 0
        return w to h
    }

    /**
     * Detects PNG / JPEG / WebP MIME type from magic bytes, falling back to [declaredMime].
     */
    fun detectMimeType(bytes: ByteArray, declaredMime: String? = null): String? {
        if (bytes.size >= 8 &&
            bytes[0] == 0x89.toByte() &&
            bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() &&
            bytes[3] == 0x47.toByte()
        ) {
            return "image/png"
        }
        if (bytes.size >= 3 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) {
            return "image/jpeg"
        }
        if (bytes.size >= 12 &&
            bytes[0] == 0x52.toByte() && bytes[1] == 0x49.toByte() &&
            bytes[2] == 0x46.toByte() && bytes[3] == 0x46.toByte() &&
            bytes[8] == 0x57.toByte() && bytes[9] == 0x45.toByte() &&
            bytes[10] == 0x42.toByte() && bytes[11] == 0x50.toByte()
        ) {
            return "image/webp"
        }
        return LocalMediaStore.normalizeMimeType(declaredMime)
    }

    /**
     * Safely reads up to [maxBytes] from [inputStream]. Returns null if the stream exceeds [maxBytes].
     */
    fun readBytesWithLimit(inputStream: InputStream, maxBytes: Int = MAX_RAW_READ_BYTES): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = inputStream.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) {
                return null
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    /**
     * Reads [uri] bytes and prepares them for ClipBridge v2 sync.
     * Scales/re-encodes ONLY when the raw file exceeds [LocalMediaStore.MAX_IMAGE_BYTES] (15 MB).
     */
    fun prepareFromUri(contentResolver: ContentResolver, uri: Uri): PreparedImage? {
        val declaredMime = try {
            contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        val rawBytes = try {
            contentResolver.openInputStream(uri)?.use { readBytesWithLimit(it) }
        } catch (_: Exception) {
            null
        } ?: return null

        return prepareFromBytes(rawBytes, declaredMime)
    }

    /**
     * Validates MIME type, transcodes WebP sources to PNG (or JPEG q=88 if > 4 MB) for
     * Windows clipboard/WIC compatibility, and downscales/compresses when > 15 MB.
     */
    fun prepareFromBytes(rawBytes: ByteArray, declaredMime: String? = null): PreparedImage? {
        if (rawBytes.isEmpty()) return null

        var mime = detectMimeType(rawBytes, declaredMime)
        if (mime == "image/webp") {
            return transcodeWebp(rawBytes)
        }

        var bytes = rawBytes
        var (width, height) = decodeDimensions(bytes)

        if (bytes.size > LocalMediaStore.MAX_IMAGE_BYTES || mime == null) {
            val compressed = compressToFitLimit(rawBytes) ?: return null
            bytes = compressed.bytes
            mime = compressed.mimeType
            width = compressed.width
            height = compressed.height
        }

        if (bytes.size > LocalMediaStore.MAX_IMAGE_BYTES) {
            return null
        }

        return PreparedImage(
            bytes = bytes,
            mimeType = mime,
            sha256Hex = LocalMediaStore.sha256Hex(bytes),
            width = width,
            height = height
        )
    }

    private fun transcodeWebp(rawBytes: ByteArray): PreparedImage? {
        val decoded = decodeSampledBitmap(rawBytes) ?: return null
        val scaled = scaleDownIfNeeded(decoded, MAX_RESIZE_LONG_EDGE_PX)
        return try {
            transcodeBitmapForWindows(scaled)
        } finally {
            if (scaled !== decoded) {
                scaled.recycle()
            }
            decoded.recycle()
        }
    }

    internal fun transcodeBitmapForWindows(
        bitmap: Bitmap,
        maxPngBytes: Int = WEBP_PNG_MAX_BYTES
    ): PreparedImage? {
        val pngOut = ByteArrayOutputStream()
        if (bitmap.compress(Bitmap.CompressFormat.PNG, 100, pngOut)) {
            val pngBytes = pngOut.toByteArray()
            if (pngBytes.isNotEmpty() && pngBytes.size <= maxPngBytes) {
                return PreparedImage(
                    bytes = pngBytes,
                    mimeType = "image/png",
                    sha256Hex = LocalMediaStore.sha256Hex(pngBytes),
                    width = bitmap.width,
                    height = bitmap.height
                )
            }
        }
        return encodeJpegToFitLimit(bitmap)
    }

    private fun decodeSampledBitmap(rawBytes: ByteArray): Bitmap? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, boundsOpts)
        if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) {
            return null
        }

        var sampleSize = 1
        val longEdge = maxOf(boundsOpts.outWidth, boundsOpts.outHeight)
        while (longEdge / sampleSize > MAX_RESIZE_LONG_EDGE_PX * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(rawBytes, 0, rawBytes.size, decodeOpts)
    }

    private fun compressToFitLimit(rawBytes: ByteArray): PreparedImage? {
        val decoded = decodeSampledBitmap(rawBytes) ?: return null
        val scaled = scaleDownIfNeeded(decoded, MAX_RESIZE_LONG_EDGE_PX)
        return try {
            encodeJpegToFitLimit(scaled)
        } finally {
            if (scaled !== decoded) {
                scaled.recycle()
            }
            decoded.recycle()
        }
    }

    private fun encodeJpegToFitLimit(bitmap: Bitmap): PreparedImage? {
        var quality = JPEG_QUALITY_STEP_INITIAL
        while (quality >= JPEG_QUALITY_MIN) {
            val out = ByteArrayOutputStream()
            if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)) {
                val jpegBytes = out.toByteArray()
                if (jpegBytes.isNotEmpty() && jpegBytes.size <= LocalMediaStore.MAX_IMAGE_BYTES) {
                    return PreparedImage(
                        bytes = jpegBytes,
                        mimeType = "image/jpeg",
                        sha256Hex = LocalMediaStore.sha256Hex(jpegBytes),
                        width = bitmap.width,
                        height = bitmap.height
                    )
                }
            }
            quality -= 10
        }
        return null
    }

    private fun scaleDownIfNeeded(bitmap: Bitmap, maxLongEdge: Int): Bitmap {
        val w = bitmap.width
        val h = bitmap.height
        val longEdge = maxOf(w, h)
        if (longEdge <= maxLongEdge) return bitmap
        val ratio = maxLongEdge.toFloat() / longEdge.toFloat()
        val targetW = maxOf(1, (w * ratio).toInt())
        val targetH = maxOf(1, (h * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
    }

    /**
     * Formats byte size concisely (e.g. `420 KB`, `2.1 MB`).
     */
    fun formatByteSize(bytes: Long): String {
        if (bytes <= 0L) return ""
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> "${(bytes + 512L) / 1024L} KB"
            else -> String.format(java.util.Locale.US, "%.1f MB", bytes.toDouble() / (1024.0 * 1024.0))
        }
    }
}
