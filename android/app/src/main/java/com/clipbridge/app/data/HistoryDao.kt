package com.clipbridge.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * Room DAO backing [HistoryRepository].
 */
@Dao
interface HistoryDao {

    @Query(
        """
        SELECT * FROM items
        WHERE id = :id
           OR (origin_device_id = :originDeviceId AND seq = :seq)
        LIMIT 1
        """
    )
    fun findByIdOrOriginSeq(id: String, originDeviceId: String, seq: Long): ItemEntity?

    @Query("SELECT * FROM items WHERE id = :id LIMIT 1")
    fun getById(id: String): ItemEntity?

    @Query(
        """
        SELECT * FROM items
        WHERE is_deleted = 0
        ORDER BY created_at_ms DESC, updated_at_ms DESC, rowid DESC
        LIMIT 1
        """
    )
    fun getLatestActive(): ItemEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertItem(item: ItemEntity)

    @Query(
        """
        UPDATE items
        SET created_at_ms = :createdAtMs,
            updated_at_ms = :updatedAtMs,
            is_pinned = :isPinned
        WHERE id = :id
        """
    )
    fun updateTopDedup(id: String, createdAtMs: Long, updatedAtMs: Long, isPinned: Boolean)

    @Query(
        """
        UPDATE items
        SET media_id = :mediaId,
            mime_type = :mimeType,
            byte_size = :byteSize,
            width = :width,
            height = :height,
            updated_at_ms = MAX(updated_at_ms, :updatedAtMs)
        WHERE id = :id AND is_deleted = 0
        """
    )
    fun updateItemMedia(
        id: String,
        mediaId: String,
        mimeType: String,
        byteSize: Long,
        width: Int,
        height: Int,
        updatedAtMs: Long
    ): Int

    @Query(
        """
        UPDATE items
        SET is_pinned = :isPinned,
            updated_at_ms = :updatedAtMs
        WHERE id = :id AND is_deleted = 0
        """
    )
    fun updatePinned(id: String, isPinned: Boolean, updatedAtMs: Long): Int

    @Query(
        """
        UPDATE items
        SET is_deleted = 1,
            deleted_at_ms = :deletedAtMs,
            updated_at_ms = MAX(updated_at_ms, :deletedAtMs)
        WHERE id = :id AND is_deleted = 0
        """
    )
    fun markDeleted(id: String, deletedAtMs: Long): Int

    @Query(
        """
        UPDATE items
        SET is_deleted = 1,
            deleted_at_ms = :clearedBeforeMs,
            updated_at_ms = MAX(updated_at_ms, :clearedBeforeMs)
        WHERE is_deleted = 0
          AND is_pinned = 0
          AND created_at_ms <= :clearedBeforeMs
        """
    )
    fun clearUnpinnedBefore(clearedBeforeMs: Long): Int

    @Query("SELECT COALESCE(MAX(seq), 0) FROM items WHERE origin_device_id = :originDeviceId")
    fun getMaxSeqForOrigin(originDeviceId: String): Long

    @Query(
        """
        SELECT * FROM items
        WHERE origin_device_id = :originDeviceId
          AND seq > :afterSeq
        ORDER BY seq ASC
        """
    )
    fun getMissedItemsSince(originDeviceId: String, afterSeq: Long): List<ItemEntity>

    @Query(
        """
        SELECT * FROM items
        WHERE origin_device_id = :originDeviceId
          AND updated_at_ms > :afterUpdatedMs
        ORDER BY updated_at_ms ASC, seq ASC
        """
    )
    fun getModifiedItemsSince(originDeviceId: String, afterUpdatedMs: Long): List<ItemEntity>

    @Query(
        """
        SELECT * FROM items
        WHERE is_deleted = 0
          AND (
              :filterCode = 0
              OR (:filterCode = 1 AND content_type = 'url')
              OR (:filterCode = 2 AND is_pinned = 1)
              OR (:filterCode = 3 AND content_type = 'image')
          )
          AND (:query = '' OR INSTR(LOWER(text), LOWER(:query)) > 0)
        ORDER BY created_at_ms DESC, updated_at_ms DESC, rowid DESC
        LIMIT :limit
        """
    )
    fun searchItems(query: String, filterCode: Int, limit: Int): List<ItemEntity>

    @Query(
        """
        SELECT * FROM items
        WHERE is_deleted = 0
          AND (
              :filterCode = 0
              OR (:filterCode = 1 AND content_type = 'url')
              OR (:filterCode = 2 AND is_pinned = 1)
              OR (:filterCode = 3 AND content_type = 'image')
          )
          AND (:query = '' OR INSTR(LOWER(text), LOWER(:query)) > 0)
        ORDER BY created_at_ms DESC, updated_at_ms DESC, rowid DESC
        LIMIT :limit
        """
    )
    fun observeItems(query: String, filterCode: Int, limit: Int): Flow<List<ItemEntity>>

    @Query(
        """
        SELECT DISTINCT media_id FROM items
        WHERE is_deleted = 0
          AND is_pinned = 1
          AND media_id IS NOT NULL
          AND media_id != ''
        """
    )
    fun getPinnedMediaIds(): List<String>

    @Query(
        """
        SELECT DISTINCT media_id FROM items
        WHERE is_deleted = 0
          AND media_id IS NOT NULL
          AND media_id != ''
        """
    )
    fun getReferencedMediaIds(): List<String>

    @Query(
        """
        SELECT DISTINCT media_id FROM items
        WHERE is_deleted = 0
          AND is_pinned = 0
          AND created_at_ms <= :clearedBeforeMs
          AND media_id IS NOT NULL
          AND media_id != ''
        """
    )
    fun getUnpinnedMediaIdsAtOrBefore(clearedBeforeMs: Long): List<String>

    @Query(
        """
        SELECT * FROM items
        WHERE is_deleted = 0
          AND media_id = :mediaId
        ORDER BY seq DESC
        LIMIT 1
        """
    )
    fun getActiveByMediaId(mediaId: String): ItemEntity?

    @Query(
        """
        SELECT COUNT(*) FROM items
        WHERE is_deleted = 0
          AND media_id = :mediaId
        """
    )
    fun countActiveReferencesToMedia(mediaId: String): Int

    @Query(
        """
        DELETE FROM items
        WHERE is_deleted = 0
          AND is_pinned = 0
          AND created_at_ms < :cutoffMs
        """
    )
    fun deleteExpiredNonPinned(cutoffMs: Long): Int

    @Query(
        """
        DELETE FROM items
        WHERE is_deleted = 0
          AND is_pinned = 0
          AND id NOT IN (
              SELECT id
              FROM items
              WHERE is_deleted = 0
                AND is_pinned = 0
              ORDER BY created_at_ms DESC, updated_at_ms DESC, rowid DESC
              LIMIT :maxNonPinned
          )
        """
    )
    fun deleteExcessNonPinned(maxNonPinned: Int): Int

    @Query("SELECT last_acked_seq FROM sync_state WHERE peer_device_id = :peerDeviceId LIMIT 1")
    fun getLastAckedSeq(peerDeviceId: String): Long?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertSyncStateIgnore(entity: SyncStateEntity)

    @Query(
        """
        UPDATE sync_state
        SET last_acked_seq = MAX(last_acked_seq, :seq)
        WHERE peer_device_id = :peerDeviceId
        """
    )
    fun advanceAckedSeqExisting(peerDeviceId: String, seq: Long)

    @Query("SELECT value FROM local_meta WHERE key = :key LIMIT 1")
    fun getLocalMeta(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putLocalMeta(entity: LocalMetaEntity)

    @Query("DELETE FROM local_meta WHERE key = :key")
    fun deleteLocalMeta(key: String): Int

    @Query("SELECT key FROM local_meta WHERE SUBSTR(key, 1, 15) = 'pending_upload:'")
    fun getPendingUploadMetaKeys(): List<String>
}
