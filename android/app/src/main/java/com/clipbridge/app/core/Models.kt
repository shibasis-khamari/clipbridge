package com.clipbridge.app.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Semantic kind of synchronized clipboard text.
 */
enum class ContentType(val wireName: String) {
    TEXT("text"),
    URL("url"),
    OTP("otp"),
    IMAGE("image");

    companion object {
        fun fromWireName(value: String): ContentType? = when (value) {
            "text" -> TEXT
            "url" -> URL
            "otp" -> OTP
            "image" -> IMAGE
            else -> null
        }
    }
}

/**
 * Classification outcome for a captured clipboard string.
 */
enum class ClassifyResultKind {
    IGNORE,
    TOO_LARGE,
    ACCEPT
}

/**
 * Filter applied to the persisted clipboard history list.
 */
enum class HistoryFilter {
    ALL,
    LINKS,
    IMAGES,
    PINNED
}

/**
 * Overall sync connection state shared across Windows and Android.
 */
enum class ConnectionStatus {
    Connected,
    Reconnecting,
    TailscaleOff,
    Paused
}

/**
 * Result of normalizing, hashing, and classifying raw clipboard text.
 */
data class ClassifiedText(
    val kind: ClassifyResultKind,
    val contentType: ContentType?,
    val persistInHistory: Boolean,
    val normalizedText: String,
    val contentHash: String
)

/**
 * Persisted clipboard history entry synchronized between peers.
 */
data class ClipItem(
    val id: String,
    val originDeviceId: String,
    val seq: Long,
    val contentType: ContentType,
    val text: String,
    val contentHash: String,
    val createdAtMs: Long,
    val isPinned: Boolean,
    val isDeleted: Boolean,
    val deletedAtMs: Long?,
    val updatedAtMs: Long,
    val mediaId: String? = null,
    val mimeType: String? = null,
    val byteSize: Long = 0L,
    val width: Int = 0,
    val height: Int = 0
)

/**
 * QR/JSON pairing payload generated on Windows and consumed by Android.
 */
@Serializable
data class PairingPayload(
    @SerialName("v") val v: Int,
    @SerialName("host") val host: String,
    @SerialName("port") val port: Int,
    @SerialName("laptop_device_id") val laptopDeviceId: String,
    @SerialName("pairing_secret") val pairingSecret: String
)

/**
 * Outcome of attempting to persist or merge a [ClipItem] into history storage.
 */
data class UpsertResult(
    val inserted: Boolean,
    val deduplicated: Boolean,
    val skippedByWatermark: Boolean,
    val item: ClipItem?
)
