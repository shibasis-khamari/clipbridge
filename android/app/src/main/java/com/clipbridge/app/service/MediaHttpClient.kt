package com.clipbridge.app.service

import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.PairingPayload
import com.clipbridge.app.data.LocalMediaStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Downloaded image blob from `GET /media/{media_id}`.
 */
data class DownloadedMedia(
    val bytes: ByteArray,
    val mimeType: String,
    val sha256Hex: String?
)

/**
 * OkHttp client for the ClipBridge v2 HTTP binary media lane over Tailscale (`PUT`/`GET /media/{media_id}`).
 * Reuses the strict Tailscale `100.64.0.0/10` IPv4 literal guard and HMAC-SHA256 request signing.
 */
class MediaHttpClient(
    baseClient: OkHttpClient = OkHttpClient(),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val log: DiagnosticLog = DiagnosticLog()
) {
    private val httpClient: OkHttpClient = baseClient.newBuilder()
        .connectTimeout(10L, TimeUnit.SECONDS)
        .readTimeout(30L, TimeUnit.SECONDS)
        .writeTimeout(30L, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    /**
     * Uploads raw image bytes to `PUT http://{host}:{port}/media/{mediaId}`.
     * Returns `true` on HTTP 2xx.
     */
    fun uploadMedia(
        payload: PairingPayload,
        phoneDeviceId: String,
        mediaId: String,
        mimeType: String,
        bytes: ByteArray,
        sha256Hex: String
    ): Boolean {
        if (!TailscaleDetector.isTailscaleIpv4Literal(payload.host)) {
            log.warn("Refusing media upload to non-Tailscale host '${payload.host}'.")
            return false
        }
        if (!LocalMediaStore.validateMediaId(mediaId)) {
            log.warn("Refusing media upload with invalid mediaId '$mediaId'.")
            return false
        }
        if (bytes.isEmpty() || bytes.size > LocalMediaStore.MAX_IMAGE_BYTES) {
            log.warn("Refusing media upload outside size bounds (${bytes.size} bytes).")
            return false
        }
        val normalizedMime = LocalMediaStore.normalizeMimeType(mimeType) ?: return false

        val path = "/media/$mediaId"
        val url = "http://${payload.host}:${payload.port}$path"
        val timestampMs = clockMs()
        val authHex = PairingAuth.computeHttpHmacHex(
            secretBase64 = payload.pairingSecret,
            deviceId = phoneDeviceId,
            method = "PUT",
            path = path,
            timestampMs = timestampMs
        )

        val request = Request.Builder()
            .url(url)
            .put(bytes.toRequestBody(normalizedMime.toMediaType()))
            .header(HEADER_DEVICE, phoneDeviceId)
            .header(HEADER_TIMESTAMP, timestampMs.toString())
            .header(HEADER_AUTH, authHex)
            .header(HEADER_HASH, sha256Hex.lowercase())
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    log.warn("Media PUT $path failed with HTTP ${response.code}.")
                    false
                } else {
                    true
                }
            }
        } catch (ex: IOException) {
            log.warn("Media PUT $path I/O error: ${ex.message ?: ex.javaClass.simpleName}")
            false
        } catch (ex: Exception) {
            log.warn("Media PUT $path failed: ${ex.message ?: ex.javaClass.simpleName}")
            false
        }
    }

    /**
     * Downloads raw image bytes from `GET http://{host}:{port}/media/{mediaId}`,
     * enforcing the 15 MB ceiling. Returns `null` on failure.
     */
    fun downloadMedia(
        payload: PairingPayload,
        phoneDeviceId: String,
        mediaId: String
    ): DownloadedMedia? {
        if (!TailscaleDetector.isTailscaleIpv4Literal(payload.host)) {
            log.warn("Refusing media download from non-Tailscale host '${payload.host}'.")
            return null
        }
        if (!LocalMediaStore.validateMediaId(mediaId)) {
            log.warn("Refusing media download with invalid mediaId '$mediaId'.")
            return null
        }

        val path = "/media/$mediaId"
        val url = "http://${payload.host}:${payload.port}$path"
        val timestampMs = clockMs()
        val authHex = PairingAuth.computeHttpHmacHex(
            secretBase64 = payload.pairingSecret,
            deviceId = phoneDeviceId,
            method = "GET",
            path = path,
            timestampMs = timestampMs
        )

        val request = Request.Builder()
            .url(url)
            .get()
            .header(HEADER_DEVICE, phoneDeviceId)
            .header(HEADER_TIMESTAMP, timestampMs.toString())
            .header(HEADER_AUTH, authHex)
            .build()

        return try {
            httpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    log.warn("Media GET $path failed with HTTP ${response.code}.")
                    return null
                }
                val contentLength = response.body?.contentLength() ?: -1L
                if (contentLength > LocalMediaStore.MAX_IMAGE_BYTES) {
                    log.warn("Media GET $path rejected oversized Content-Length=$contentLength.")
                    return null
                }
                val stream = response.body?.byteStream() ?: return null
                val bytes = ImageUtils.readBytesWithLimit(stream, LocalMediaStore.MAX_IMAGE_BYTES)
                if (bytes == null || bytes.isEmpty()) {
                    log.warn("Media GET $path body empty or exceeded 15 MB ceiling.")
                    return null
                }
                val headerMime = response.header("Content-Type")?.substringBefore(';')?.trim()
                val mime = ImageUtils.detectMimeType(bytes, headerMime) ?: "image/png"
                val hashHeader = response.header(HEADER_HASH)?.trim()?.lowercase()
                DownloadedMedia(bytes = bytes, mimeType = mime, sha256Hex = hashHeader)
            }
        } catch (ex: IOException) {
            log.warn("Media GET $path I/O error: ${ex.message ?: ex.javaClass.simpleName}")
            null
        } catch (ex: Exception) {
            log.warn("Media GET $path failed: ${ex.message ?: ex.javaClass.simpleName}")
            null
        }
    }

    companion object {
        const val HEADER_DEVICE = "X-ClipBridge-Device"
        const val HEADER_TIMESTAMP = "X-ClipBridge-Timestamp"
        const val HEADER_AUTH = "X-ClipBridge-Auth"
        const val HEADER_HASH = "X-ClipBridge-Hash"
    }
}
