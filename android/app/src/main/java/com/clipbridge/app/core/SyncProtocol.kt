package com.clipbridge.app.core

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * Protocol constants shared between Windows host and Android client (schema-v1.md).
 */
object ProtocolConstants {
    const val PROTOCOL_VERSION: Int = 1
    const val DEFAULT_PORT: Int = 47651
    const val PING_INTERVAL_MS: Long = 25_000L
    const val MAX_SKEW_MS: Long = 300_000L

    val RECONNECT_BACKOFF_MS: List<Long> = listOf(1_000L, 2_000L, 5_000L, 10_000L, 30_000L)

    const val CLOSE_UNAUTHORIZED: Int = 4001
    const val CLOSE_UNSUPPORTED_VERSION: Int = 4002
    const val CLOSE_OVERSIZED: Int = 4003
    const val CLOSE_MALFORMED: Int = 4004
    const val CLOSE_SUPERSEDED: Int = 4005
}

/**
 * Exception raised when an incoming protocol message violates the v1 schema contract.
 */
class ProtocolViolationException(val closeCode: Int, message: String) : Exception(message)

/**
 * Wire DTO representing a single entry in a `history_batch` frame.
 */
@Serializable
data class WireHistoryItem(
    @SerialName("id") val id: String,
    @SerialName("origin_device_id") val originDeviceId: String,
    @SerialName("seq") val seq: Long,
    @SerialName("content_type") val contentType: String,
    @SerialName("text") val text: String,
    @SerialName("content_hash") val contentHash: String,
    @SerialName("created_at_ms") val createdAtMs: Long,
    @SerialName("is_pinned") val isPinned: Boolean,
    @SerialName("media_id") val mediaId: String? = null,
    @SerialName("mime_type") val mimeType: String? = null,
    @SerialName("byte_size") val byteSize: Long = 0L,
    @SerialName("width") val width: Int = 0,
    @SerialName("height") val height: Int = 0
)

/**
 * Typed representation of every ClipBridge v1 WebSocket message.
 */
sealed class SyncMessage {
    data class Challenge(
        val nonce: String,
        val serverTimeMs: Long
    ) : SyncMessage()

    data class Hello(
        val deviceId: String,
        val deviceName: String,
        val timestampMs: Long,
        val nonce: String,
        val authProof: String,
        val lastSeenSeqByPeer: Map<String, Long> = emptyMap(),
        val lastClearedBeforeMs: Long = 0L
    ) : SyncMessage()

    data class HelloAck(
        val deviceId: String,
        val serverTimeMs: Long,
        val lastSeenSeqByPeer: Map<String, Long> = emptyMap(),
        val lastClearedBeforeMs: Long = 0L
    ) : SyncMessage()

    data class ClipPush(
        val id: String,
        val seq: Long?,
        val originDeviceId: String,
        val contentType: String,
        val persistInHistory: Boolean,
        val text: String,
        val contentHash: String,
        val createdAtMs: Long,
        val mediaId: String? = null,
        val mimeType: String? = null,
        val byteSize: Long = 0L,
        val width: Int = 0,
        val height: Int = 0
    ) : SyncMessage()

    data class Ack(
        val id: String,
        val originDeviceId: String,
        val seq: Long
    ) : SyncMessage()

    data class HistoryBatch(
        val items: List<WireHistoryItem>
    ) : SyncMessage()

    data class ItemPin(
        val id: String,
        val isPinned: Boolean,
        val updatedAtMs: Long,
        val originDeviceId: String
    ) : SyncMessage()

    data class ItemDelete(
        val id: String,
        val deletedAtMs: Long,
        val originDeviceId: String
    ) : SyncMessage()

    data class ClearUnpinned(
        val clearedBeforeMs: Long,
        val originDeviceId: String
    ) : SyncMessage()
}

/**
 * Encodes and decodes ClipBridge v1 WebSocket JSON frames strictly matching protocol/schema-v1.md.
 */
@OptIn(ExperimentalSerializationApi::class)
object SyncProtocol {
    private val encodeJson = Json {
        encodeDefaults = true
        explicitNulls = true
    }

    private val decodeJson = Json {
        ignoreUnknownKeys = true
    }

    @Serializable
    private data class ChallengeWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "challenge",
        @SerialName("nonce") val nonce: String,
        @SerialName("server_time_ms") val serverTimeMs: Long
    )

    @Serializable
    private data class HelloWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "hello",
        @SerialName("device_id") val deviceId: String,
        @SerialName("device_name") val deviceName: String = "",
        @SerialName("timestamp_ms") val timestampMs: Long,
        @SerialName("nonce") val nonce: String,
        @SerialName("auth_proof") val authProof: String,
        @SerialName("last_seen_seq_by_peer") val lastSeenSeqByPeer: Map<String, Long>? = emptyMap(),
        @SerialName("last_cleared_before_ms") val lastClearedBeforeMs: Long? = 0L
    )

    @Serializable
    private data class HelloAckWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "hello_ack",
        @SerialName("device_id") val deviceId: String,
        @SerialName("server_time_ms") val serverTimeMs: Long,
        @SerialName("last_seen_seq_by_peer") val lastSeenSeqByPeer: Map<String, Long>? = emptyMap(),
        @SerialName("last_cleared_before_ms") val lastClearedBeforeMs: Long? = 0L
    )

    @Serializable
    private data class ClipPushWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "clip_push",
        @SerialName("id") val id: String,
        @SerialName("seq") val seq: Long? = null,
        @SerialName("origin_device_id") val originDeviceId: String,
        @SerialName("content_type") val contentType: String,
        @SerialName("persist_in_history") val persistInHistory: Boolean,
        @SerialName("text") val text: String,
        @SerialName("content_hash") val contentHash: String,
        @SerialName("created_at_ms") val createdAtMs: Long,
        @SerialName("media_id") val mediaId: String? = null,
        @SerialName("mime_type") val mimeType: String? = null,
        @SerialName("byte_size") val byteSize: Long = 0L,
        @SerialName("width") val width: Int = 0,
        @SerialName("height") val height: Int = 0
    )

    @Serializable
    private data class AckWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "ack",
        @SerialName("id") val id: String,
        @SerialName("origin_device_id") val originDeviceId: String,
        @SerialName("seq") val seq: Long
    )

    @Serializable
    private data class HistoryBatchWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "history_batch",
        @SerialName("items") val items: List<WireHistoryItem>
    )

    @Serializable
    private data class ItemPinWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "item_pin",
        @SerialName("id") val id: String,
        @SerialName("is_pinned") val isPinned: Boolean,
        @SerialName("updated_at_ms") val updatedAtMs: Long,
        @SerialName("origin_device_id") val originDeviceId: String
    )

    @Serializable
    private data class ItemDeleteWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "item_delete",
        @SerialName("id") val id: String,
        @SerialName("deleted_at_ms") val deletedAtMs: Long,
        @SerialName("origin_device_id") val originDeviceId: String
    )

    @Serializable
    private data class ClearUnpinnedWire(
        @SerialName("v") val v: Int = ProtocolConstants.PROTOCOL_VERSION,
        @SerialName("type") val type: String = "clear_unpinned",
        @SerialName("cleared_before_ms") val clearedBeforeMs: Long,
        @SerialName("origin_device_id") val originDeviceId: String
    )

    /**
     * Serializes a [SyncMessage] into a compact v1 JSON frame.
     */
    fun encode(message: SyncMessage): String = when (message) {
        is SyncMessage.Challenge -> encodeJson.encodeToString(
            ChallengeWire(nonce = message.nonce, serverTimeMs = message.serverTimeMs)
        )
        is SyncMessage.Hello -> encodeJson.encodeToString(
            HelloWire(
                deviceId = message.deviceId,
                deviceName = message.deviceName,
                timestampMs = message.timestampMs,
                nonce = message.nonce,
                authProof = message.authProof,
                lastSeenSeqByPeer = message.lastSeenSeqByPeer,
                lastClearedBeforeMs = message.lastClearedBeforeMs
            )
        )
        is SyncMessage.HelloAck -> encodeJson.encodeToString(
            HelloAckWire(
                deviceId = message.deviceId,
                serverTimeMs = message.serverTimeMs,
                lastSeenSeqByPeer = message.lastSeenSeqByPeer,
                lastClearedBeforeMs = message.lastClearedBeforeMs
            )
        )
        is SyncMessage.ClipPush -> {
            if (message.mediaId != null || message.contentType == ContentType.IMAGE.wireName) {
                encodeJson.encodeToString(
                    ClipPushWire(
                        id = message.id,
                        seq = message.seq,
                        originDeviceId = message.originDeviceId,
                        contentType = message.contentType,
                        persistInHistory = message.persistInHistory,
                        text = message.text,
                        contentHash = message.contentHash,
                        createdAtMs = message.createdAtMs,
                        mediaId = message.mediaId,
                        mimeType = message.mimeType,
                        byteSize = message.byteSize,
                        width = message.width,
                        height = message.height
                    )
                )
            } else {
                val obj = buildJsonObject {
                    put("v", ProtocolConstants.PROTOCOL_VERSION)
                    put("type", "clip_push")
                    put("id", message.id)
                    if (message.seq != null) put("seq", message.seq) else put("seq", kotlinx.serialization.json.JsonNull)
                    put("origin_device_id", message.originDeviceId)
                    put("content_type", message.contentType)
                    put("persist_in_history", message.persistInHistory)
                    put("text", message.text)
                    put("content_hash", message.contentHash)
                    put("created_at_ms", message.createdAtMs)
                }
                encodeJson.encodeToString(JsonObject.serializer(), obj)
            }
        }
        is SyncMessage.Ack -> encodeJson.encodeToString(
            AckWire(
                id = message.id,
                originDeviceId = message.originDeviceId,
                seq = message.seq
            )
        )
        is SyncMessage.HistoryBatch -> {
            val obj = buildJsonObject {
                put("v", ProtocolConstants.PROTOCOL_VERSION)
                put("type", "history_batch")
                put(
                    "items",
                    buildJsonArray {
                        for (item in message.items) {
                            add(
                                buildJsonObject {
                                    put("id", item.id)
                                    put("origin_device_id", item.originDeviceId)
                                    put("seq", item.seq)
                                    put("content_type", item.contentType)
                                    put("text", item.text)
                                    put("content_hash", item.contentHash)
                                    put("created_at_ms", item.createdAtMs)
                                    put("is_pinned", item.isPinned)
                                    if (item.mediaId != null || item.contentType == ContentType.IMAGE.wireName) {
                                        if (item.mediaId != null) put("media_id", item.mediaId)
                                        if (item.mimeType != null) put("mime_type", item.mimeType)
                                        put("byte_size", item.byteSize)
                                        put("width", item.width)
                                        put("height", item.height)
                                    }
                                }
                            )
                        }
                    }
                )
            }
            encodeJson.encodeToString(JsonObject.serializer(), obj)
        }
        is SyncMessage.ItemPin -> encodeJson.encodeToString(
            ItemPinWire(
                id = message.id,
                isPinned = message.isPinned,
                updatedAtMs = message.updatedAtMs,
                originDeviceId = message.originDeviceId
            )
        )
        is SyncMessage.ItemDelete -> encodeJson.encodeToString(
            ItemDeleteWire(
                id = message.id,
                deletedAtMs = message.deletedAtMs,
                originDeviceId = message.originDeviceId
            )
        )
        is SyncMessage.ClearUnpinned -> encodeJson.encodeToString(
            ClearUnpinnedWire(
                clearedBeforeMs = message.clearedBeforeMs,
                originDeviceId = message.originDeviceId
            )
        )
    }

    /**
     * Parses and validates a raw v1 JSON frame. Throws [ProtocolViolationException] with
     * close code `4002` for missing/unsupported version or `4004` for malformed frames.
     */
    fun decode(rawJson: String): SyncMessage {
        val root: JsonObject = try {
            decodeJson.parseToJsonElement(rawJson).jsonObject
        } catch (_: Exception) {
            throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "Invalid JSON object.")
        }

        val versionEl = root["v"] as? JsonPrimitive
        if (versionEl == null || versionEl.isString || versionEl.intOrNull != ProtocolConstants.PROTOCOL_VERSION) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_UNSUPPORTED_VERSION,
                "Missing or unsupported protocol version."
            )
        }

        val typeEl = root["type"] as? JsonPrimitive
        val type = if (typeEl != null && typeEl.isString) typeEl.content else null
        if (type.isNullOrBlank()) {
            throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "Missing message type.")
        }

        return try {
            when (type) {
                "challenge" -> {
                    val wire = decodeJson.decodeFromJsonElement(ChallengeWire.serializer(), root)
                    requireNonBlank(wire.nonce, "nonce")
                    SyncMessage.Challenge(nonce = wire.nonce, serverTimeMs = wire.serverTimeMs)
                }
                "hello" -> {
                    val wire = decodeJson.decodeFromJsonElement(HelloWire.serializer(), root)
                    requireNonBlank(wire.deviceId, "device_id")
                    requireNonBlank(wire.nonce, "nonce")
                    requireNonBlank(wire.authProof, "auth_proof")
                    SyncMessage.Hello(
                        deviceId = wire.deviceId,
                        deviceName = wire.deviceName,
                        timestampMs = wire.timestampMs,
                        nonce = wire.nonce,
                        authProof = wire.authProof,
                        lastSeenSeqByPeer = wire.lastSeenSeqByPeer ?: emptyMap(),
                        lastClearedBeforeMs = wire.lastClearedBeforeMs ?: 0L
                    )
                }
                "hello_ack" -> {
                    val wire = decodeJson.decodeFromJsonElement(HelloAckWire.serializer(), root)
                    requireNonBlank(wire.deviceId, "device_id")
                    SyncMessage.HelloAck(
                        deviceId = wire.deviceId,
                        serverTimeMs = wire.serverTimeMs,
                        lastSeenSeqByPeer = wire.lastSeenSeqByPeer ?: emptyMap(),
                        lastClearedBeforeMs = wire.lastClearedBeforeMs ?: 0L
                    )
                }
                "clip_push" -> {
                    val wire = decodeJson.decodeFromJsonElement(ClipPushWire.serializer(), root)
                    requireNonBlank(wire.id, "id")
                    requireNonBlank(wire.originDeviceId, "origin_device_id")
                    requireNonBlank(wire.contentType, "content_type")
                    if (wire.contentType == ContentType.IMAGE.wireName) {
                        requireNonBlank(wire.mediaId ?: "", "media_id")
                    }
                    SyncMessage.ClipPush(
                        id = wire.id,
                        seq = wire.seq,
                        originDeviceId = wire.originDeviceId,
                        contentType = wire.contentType,
                        persistInHistory = wire.persistInHistory,
                        text = wire.text,
                        contentHash = wire.contentHash,
                        createdAtMs = wire.createdAtMs,
                        mediaId = wire.mediaId,
                        mimeType = wire.mimeType,
                        byteSize = wire.byteSize,
                        width = wire.width,
                        height = wire.height
                    )
                }
                "ack" -> {
                    val wire = decodeJson.decodeFromJsonElement(AckWire.serializer(), root)
                    requireNonBlank(wire.id, "id")
                    requireNonBlank(wire.originDeviceId, "origin_device_id")
                    if (wire.seq < 0L) {
                        throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, "ack seq must be non-negative.")
                    }
                    SyncMessage.Ack(id = wire.id, originDeviceId = wire.originDeviceId, seq = wire.seq)
                }
                "history_batch" -> {
                    val wire = decodeJson.decodeFromJsonElement(HistoryBatchWire.serializer(), root)
                    SyncMessage.HistoryBatch(items = wire.items)
                }
                "item_pin" -> {
                    val wire = decodeJson.decodeFromJsonElement(ItemPinWire.serializer(), root)
                    requireNonBlank(wire.id, "id")
                    requireNonBlank(wire.originDeviceId, "origin_device_id")
                    SyncMessage.ItemPin(
                        id = wire.id,
                        isPinned = wire.isPinned,
                        updatedAtMs = wire.updatedAtMs,
                        originDeviceId = wire.originDeviceId
                    )
                }
                "item_delete" -> {
                    val wire = decodeJson.decodeFromJsonElement(ItemDeleteWire.serializer(), root)
                    requireNonBlank(wire.id, "id")
                    requireNonBlank(wire.originDeviceId, "origin_device_id")
                    SyncMessage.ItemDelete(
                        id = wire.id,
                        deletedAtMs = wire.deletedAtMs,
                        originDeviceId = wire.originDeviceId
                    )
                }
                "clear_unpinned" -> {
                    val wire = decodeJson.decodeFromJsonElement(ClearUnpinnedWire.serializer(), root)
                    requireNonBlank(wire.originDeviceId, "origin_device_id")
                    SyncMessage.ClearUnpinned(
                        clearedBeforeMs = wire.clearedBeforeMs,
                        originDeviceId = wire.originDeviceId
                    )
                }
                else -> throw ProtocolViolationException(
                    ProtocolConstants.CLOSE_MALFORMED,
                    "Unknown message type '$type'."
                )
            }
        } catch (ex: ProtocolViolationException) {
            throw ex
        } catch (ex: SerializationException) {
            throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, ex.message ?: "Malformed message.")
        } catch (ex: IllegalArgumentException) {
            throw ProtocolViolationException(ProtocolConstants.CLOSE_MALFORMED, ex.message ?: "Invalid field.")
        }
    }

    private fun requireNonBlank(value: String, fieldName: String) {
        if (value.isBlank()) {
            throw ProtocolViolationException(
                ProtocolConstants.CLOSE_MALFORMED,
                "Field '$fieldName' must not be blank."
            )
        }
    }
}
