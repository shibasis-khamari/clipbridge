package com.clipbridge.app.data

import com.clipbridge.app.core.ClipItem
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.HistoryFilter
import com.clipbridge.app.core.UpsertResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.util.concurrent.Callable

/**
 * Thread-safe repository wrapping [HistoryDatabase] with exact Windows HistoryStore parity:
 * OTP refusal, idempotent replay, top-item dedup, clear-unpinned watermark, literal substring
 * search, tombstone-inclusive catch-up, and overflow-safe retention pruning.
 */
class HistoryRepository(
    private val db: HistoryDatabase,
    private val mediaStore: LocalMediaStore? = null
) {
    private val dao = db.historyDao()

    /**
     * Allocates and persists the next monotonically increasing sequence number for [originDeviceId].
     */
    fun allocateNextSeq(originDeviceId: String): Long {
        require(originDeviceId.isNotBlank()) { "originDeviceId must not be blank." }
        return db.runInTransaction(Callable {
            val metaKey = SEQ_KEY_PREFIX + originDeviceId
            val metaSeq = getLocalMetaLong(metaKey)
            val maxItemSeq = dao.getMaxSeqForOrigin(originDeviceId)
            val nextSeq = maxOf(metaSeq, maxItemSeq) + 1L
            dao.putLocalMeta(LocalMetaEntity(key = metaKey, value = nextSeq.toString()))
            nextSeq
        })
    }

    /**
     * Inserts or deduplicates a clipboard item while enforcing OTP refusal and watermark rules.
     */
    fun upsertItem(item: ClipItem): UpsertResult {
        if (item.contentType == ContentType.OTP) {
            throw IllegalArgumentException("OTP items must never be persisted in HistoryRepository.")
        }
        require(item.id.isNotBlank()) { "item.id must not be blank." }
        require(item.originDeviceId.isNotBlank()) { "item.originDeviceId must not be blank." }
        require(item.contentHash.isNotBlank()) { "item.contentHash must not be blank." }

        return db.runInTransaction(Callable {
            val existing = dao.findByIdOrOriginSeq(item.id, item.originDeviceId, item.seq)
            if (existing != null) {
                return@Callable UpsertResult(
                    inserted = false,
                    deduplicated = true,
                    skippedByWatermark = false,
                    item = existing.toDomain()
                )
            }

            val watermark = getLocalMetaLong(CLEAR_WATERMARK_KEY)
            if (!item.isPinned && !item.isDeleted && item.createdAtMs <= watermark) {
                return@Callable UpsertResult(
                    inserted = false,
                    deduplicated = false,
                    skippedByWatermark = true,
                    item = null
                )
            }

            if (!item.isDeleted) {
                val latest = dao.getLatestActive()
                if (latest != null && latest.contentHash == item.contentHash) {
                    val newCreatedAtMs = maxOf(latest.createdAtMs, item.createdAtMs)
                    val newUpdatedAtMs = maxOf(latest.updatedAtMs, item.updatedAtMs)
                    val newIsPinned = latest.isPinned || item.isPinned
                    dao.updateTopDedup(latest.id, newCreatedAtMs, newUpdatedAtMs, newIsPinned)
                    val updated = latest.copy(
                        createdAtMs = newCreatedAtMs,
                        updatedAtMs = newUpdatedAtMs,
                        isPinned = newIsPinned
                    ).toDomain()
                    return@Callable UpsertResult(
                        inserted = false,
                        deduplicated = true,
                        skippedByWatermark = false,
                        item = updated
                    )
                }
            }

            dao.insertItem(item.toEntity())
            UpsertResult(
                inserted = true,
                deduplicated = false,
                skippedByWatermark = false,
                item = item
            )
        })
    }

    /**
     * Updates the pinned state of a non-deleted item when [updatedAtMs] is at least its current timestamp.
     */
    fun setPinned(id: String, pinned: Boolean, updatedAtMs: Long): Boolean {
        require(id.isNotBlank()) { "id must not be blank." }
        return db.runInTransaction(Callable {
            val current = dao.getById(id) ?: return@Callable false
            if (current.isDeleted || current.updatedAtMs > updatedAtMs) {
                return@Callable false
            }
            dao.updatePinned(id, pinned, updatedAtMs) > 0
        })
    }

    /**
     * Replaces the stored media metadata on an active item (e.g., when a pruned blob is re-staged via dedup).
     */
    fun updateItemMedia(
        id: String,
        mediaId: String,
        mimeType: String,
        byteSize: Long,
        width: Int,
        height: Int,
        updatedAtMs: Long
    ): Boolean {
        require(id.isNotBlank()) { "id must not be blank." }
        require(mediaId.isNotBlank()) { "mediaId must not be blank." }
        return db.runInTransaction(Callable {
            dao.updateItemMedia(id, mediaId, mimeType, byteSize, width, height, updatedAtMs) > 0
        })
    }

    /**
     * Tombstones an active item with [deletedAtMs] and deletes its local media file if unreferenced.
     */
    fun deleteItem(id: String, deletedAtMs: Long): Boolean {
        require(id.isNotBlank()) { "id must not be blank." }
        var orphanedMediaId: String? = null
        val deleted = db.runInTransaction(Callable {
            val existing = dao.getById(id)
            val changed = dao.markDeleted(id, deletedAtMs) > 0
            if (changed && existing?.mediaId != null && dao.countActiveReferencesToMedia(existing.mediaId) == 0) {
                dao.deleteLocalMeta(PENDING_UPLOAD_KEY_PREFIX + existing.mediaId)
                orphanedMediaId = existing.mediaId
            }
            changed
        })
        orphanedMediaId?.let { mediaStore?.delete(it) }
        return deleted
    }

    /**
     * Tombstones all non-pinned active items at or before [clearedBeforeMs], advances the watermark,
     * and deletes only media files cleared by this operation that have zero remaining references
     * and are not pending upload.
     */
    fun applyClearUnpinned(clearedBeforeMs: Long, originDeviceId: String): Int {
        require(originDeviceId.isNotBlank()) { "originDeviceId must not be blank." }
        val mediaIdsToDelete = ArrayList<String>()
        val cleared = db.runInTransaction(Callable {
            val currentWatermark = getLocalMetaLong(CLEAR_WATERMARK_KEY)
            val newWatermark = maxOf(currentWatermark, clearedBeforeMs)
            dao.putLocalMeta(LocalMetaEntity(key = CLEAR_WATERMARK_KEY, value = newWatermark.toString()))
            val candidateMediaIds = dao.getUnpinnedMediaIdsAtOrBefore(clearedBeforeMs)
            val changed = dao.clearUnpinnedBefore(clearedBeforeMs)
            if (changed > 0 && candidateMediaIds.isNotEmpty()) {
                val pending = getPendingUploadMediaIds().toSet()
                for (mediaId in candidateMediaIds) {
                    if (dao.countActiveReferencesToMedia(mediaId) == 0 && mediaId !in pending) {
                        mediaIdsToDelete.add(mediaId)
                    }
                }
            }
            changed
        })
        if (mediaStore != null) {
            for (mediaId in mediaIdsToDelete) {
                mediaStore.delete(mediaId)
            }
        }
        return cleared
    }

    /**
     * Marks [mediaId] in `local_meta` as waiting for HTTP `PUT /media/{id}` completion.
     */
    fun markMediaPendingUpload(mediaId: String, itemId: String = "1") {
        require(mediaId.isNotBlank()) { "mediaId must not be blank." }
        dao.putLocalMeta(
            LocalMetaEntity(
                key = PENDING_UPLOAD_KEY_PREFIX + mediaId,
                value = itemId.ifBlank { "1" }
            )
        )
    }

    /**
     * Clears the pending-upload marker for [mediaId] after HTTP upload succeeds or item is discarded.
     */
    fun clearMediaPendingUpload(mediaId: String) {
        if (mediaId.isBlank()) return
        dao.deleteLocalMeta(PENDING_UPLOAD_KEY_PREFIX + mediaId)
    }

    /**
     * Returns `true` when [mediaId] has an incomplete local media upload in `local_meta`.
     */
    fun isMediaPendingUpload(mediaId: String): Boolean {
        if (mediaId.isBlank()) return false
        return dao.getLocalMeta(PENDING_UPLOAD_KEY_PREFIX + mediaId) != null
    }

    /**
     * Returns all media IDs currently marked as pending upload in `local_meta`.
     */
    fun getPendingUploadMediaIds(): List<String> =
        dao.getPendingUploadMetaKeys()
            .mapNotNull { key ->
                key.removePrefix(PENDING_UPLOAD_KEY_PREFIX).takeIf { it.isNotBlank() }
            }

    /**
     * Returns the most recent active [ClipItem] referencing [mediaId], or `null` if none exists.
     */
    fun getActiveByMediaId(mediaId: String): ClipItem? {
        if (mediaId.isBlank()) return null
        return dao.getActiveByMediaId(mediaId)?.toDomain()
    }

    /**
     * Returns all media IDs referenced by active pinned items.
     */
    fun getPinnedMediaIds(): Set<String> = dao.getPinnedMediaIds().toSet()

    /**
     * Returns all media IDs referenced by any active (non-deleted) item.
     */
    fun getReferencedMediaIds(): Set<String> = dao.getReferencedMediaIds().toSet()

    /**
     * Returns the item with [id], or null if missing.
     */
    fun getById(id: String): ClipItem? = dao.getById(id)?.toDomain()

    /**
     * Returns the highest acknowledged sequence number for [peerDeviceId], or `0L` if none.
     */
    fun getLastAckedSeq(peerDeviceId: String): Long {
        require(peerDeviceId.isNotBlank()) { "peerDeviceId must not be blank." }
        return dao.getLastAckedSeq(peerDeviceId) ?: 0L
    }

    /**
     * Monotonically advances the acknowledged sequence number for [peerDeviceId].
     */
    fun advanceAckedSeq(peerDeviceId: String, seq: Long) {
        require(peerDeviceId.isNotBlank()) { "peerDeviceId must not be blank." }
        require(seq >= 0L) { "seq must be non-negative." }
        db.runInTransaction {
            dao.insertSyncStateIgnore(
                SyncStateEntity(
                    peerDeviceId = peerDeviceId,
                    lastAckedSeq = seq,
                    lastClearedBeforeMs = 0L
                )
            )
            dao.advanceAckedSeqExisting(peerDeviceId, seq)
        }
    }

    /**
     * Returns the persisted global clear-unpinned watermark timestamp in milliseconds, or `0L` if never cleared.
     */
    fun getLastClearedBeforeMs(): Long = getLocalMetaLong(CLEAR_WATERMARK_KEY)

    /**
     * Returns all items (including tombstones) for [originDeviceId] with `seq > afterSeq` ordered by `seq ASC`.
     */
    fun getMissedItemsSince(originDeviceId: String, afterSeq: Long): List<ClipItem> {
        require(originDeviceId.isNotBlank()) { "originDeviceId must not be blank." }
        return dao.getMissedItemsSince(originDeviceId, afterSeq).map { it.toDomain() }
    }

    /**
     * Returns all items (including tombstones and pin updates) for [originDeviceId]
     * with `updated_at_ms > afterUpdatedMs` ordered by `updated_at_ms ASC, seq ASC`.
     */
    fun getModifiedItemsSince(originDeviceId: String, afterUpdatedMs: Long): List<ClipItem> {
        require(originDeviceId.isNotBlank()) { "originDeviceId must not be blank." }
        return dao.getModifiedItemsSince(originDeviceId, afterUpdatedMs).map { it.toDomain() }
    }

    /**
     * Returns the most recent non-deleted item, or `null` if history is empty.
     */
    fun getLatestItem(): ClipItem? = dao.getLatestActive()?.toDomain()

    /**
     * Searches non-deleted history items matching [filter] and case-insensitive literal substring [query].
     */
    fun search(query: String, filter: HistoryFilter, limit: Int = 200): List<ClipItem> {
        require(limit > 0) { "limit must be positive." }
        return dao.searchItems(query, filter.toCode(), limit).map { it.toDomain() }
    }

    /**
     * Observes non-deleted history items matching [filter] and case-insensitive literal substring [query].
     */
    fun observeHistory(query: String, filter: HistoryFilter, limit: Int = 200): Flow<List<ClipItem>> {
        require(limit > 0) { "limit must be positive." }
        return dao.observeItems(query, filter.toCode(), limit).map { list -> list.map { it.toDomain() } }
    }

    /**
     * Prunes non-pinned active items older than [maxAgeDays] or exceeding [maxNonPinned] newest entries.
     * Uses overflow-safe Long arithmetic. Pinned items are never pruned.
     */
    fun pruneRetention(nowMs: Long, maxNonPinned: Int = 1000, maxAgeDays: Long = 90L): Int {
        require(maxNonPinned >= 0) { "maxNonPinned must be non-negative." }
        require(maxAgeDays >= 0L) { "maxAgeDays must be non-negative." }

        val pruned = db.runInTransaction(Callable {
            var count = 0
            if (maxAgeDays <= Long.MAX_VALUE / MILLIS_PER_DAY) {
                val ageMs = maxAgeDays * MILLIS_PER_DAY
                if (nowMs >= Long.MIN_VALUE + ageMs) {
                    val cutoffMs = nowMs - ageMs
                    count += dao.deleteExpiredNonPinned(cutoffMs)
                }
            }
            count += dao.deleteExcessNonPinned(maxNonPinned)
            count
        })
        if (mediaStore != null) {
            val pendingUploads = getPendingUploadMediaIds().toSet()
            mediaStore.deleteUnreferenced(
                referencedMediaIds = getReferencedMediaIds(),
                nowMs = nowMs,
                protectedMediaIds = pendingUploads
            )
            mediaStore.prune(
                nowMs = nowMs,
                protectedMediaIds = getPinnedMediaIds() + pendingUploads
            )
        }
        return pruned
    }

    private fun getLocalMetaLong(key: String): Long =
        dao.getLocalMeta(key)?.toLongOrNull() ?: 0L

    private fun HistoryFilter.toCode(): Int = when (this) {
        HistoryFilter.ALL -> 0
        HistoryFilter.LINKS -> 1
        HistoryFilter.PINNED -> 2
        HistoryFilter.IMAGES -> 3
    }

    private fun ClipItem.toEntity(): ItemEntity {
        val dbContentType = when (contentType) {
            ContentType.TEXT -> "text"
            ContentType.URL -> "url"
            ContentType.IMAGE -> "image"
            ContentType.OTP -> throw IllegalArgumentException("OTP items must never be persisted.")
        }
        return ItemEntity(
            id = id,
            originDeviceId = originDeviceId,
            seq = seq,
            contentType = dbContentType,
            text = text,
            contentHash = contentHash,
            createdAtMs = createdAtMs,
            isPinned = isPinned,
            isDeleted = isDeleted,
            deletedAtMs = deletedAtMs,
            updatedAtMs = updatedAtMs,
            mediaId = mediaId,
            mimeType = mimeType,
            byteSize = byteSize,
            width = width,
            height = height
        )
    }

    private fun ItemEntity.toDomain(): ClipItem {
        val domainContentType = when (contentType) {
            "text" -> ContentType.TEXT
            "url" -> ContentType.URL
            "image" -> ContentType.IMAGE
            else -> throw IllegalStateException("Unsupported persisted content_type '$contentType'.")
        }
        return ClipItem(
            id = id,
            originDeviceId = originDeviceId,
            seq = seq,
            contentType = domainContentType,
            text = text,
            contentHash = contentHash,
            createdAtMs = createdAtMs,
            isPinned = isPinned,
            isDeleted = isDeleted,
            deletedAtMs = deletedAtMs,
            updatedAtMs = updatedAtMs,
            mediaId = mediaId,
            mimeType = mimeType,
            byteSize = byteSize,
            width = width,
            height = height
        )
    }

    companion object {
        private const val CLEAR_WATERMARK_KEY = "last_cleared_before_ms"
        private const val SEQ_KEY_PREFIX = "seq:"
        private const val PENDING_UPLOAD_KEY_PREFIX = "pending_upload:"
        private const val MILLIS_PER_DAY = 86_400_000L
    }
}
