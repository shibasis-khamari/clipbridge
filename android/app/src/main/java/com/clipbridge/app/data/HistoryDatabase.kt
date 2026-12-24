package com.clipbridge.app.data

import android.content.Context
import androidx.room.ColumnInfo
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room entity mirroring the Windows `items` SQLite schema.
 */
@Entity(
    tableName = "items",
    indices = [
        Index(
            name = "ix_items_origin_seq",
            value = ["origin_device_id", "seq"],
            unique = true
        ),
        Index(
            name = "ix_items_deleted_pinned_created",
            value = ["is_deleted", "is_pinned", "created_at_ms"],
            orders = [Index.Order.ASC, Index.Order.ASC, Index.Order.DESC]
        ),
        Index(
            name = "ix_items_origin_updated",
            value = ["origin_device_id", "updated_at_ms"]
        )
    ]
)
data class ItemEntity(
    @PrimaryKey
    @ColumnInfo(name = "id")
    val id: String,
    @ColumnInfo(name = "origin_device_id")
    val originDeviceId: String,
    @ColumnInfo(name = "seq")
    val seq: Long,
    @ColumnInfo(name = "content_type")
    val contentType: String,
    @ColumnInfo(name = "text")
    val text: String,
    @ColumnInfo(name = "content_hash")
    val contentHash: String,
    @ColumnInfo(name = "created_at_ms")
    val createdAtMs: Long,
    @ColumnInfo(name = "is_pinned")
    val isPinned: Boolean,
    @ColumnInfo(name = "is_deleted")
    val isDeleted: Boolean,
    @ColumnInfo(name = "deleted_at_ms")
    val deletedAtMs: Long?,
    @ColumnInfo(name = "updated_at_ms")
    val updatedAtMs: Long,
    @ColumnInfo(name = "media_id")
    val mediaId: String? = null,
    @ColumnInfo(name = "mime_type")
    val mimeType: String? = null,
    @ColumnInfo(name = "byte_size", defaultValue = "0")
    val byteSize: Long = 0L,
    @ColumnInfo(name = "width", defaultValue = "0")
    val width: Int = 0,
    @ColumnInfo(name = "height", defaultValue = "0")
    val height: Int = 0
)

/**
 * Room entity mirroring the Windows `sync_state` SQLite schema.
 */
@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey
    @ColumnInfo(name = "peer_device_id")
    val peerDeviceId: String,
    @ColumnInfo(name = "last_acked_seq", defaultValue = "0")
    val lastAckedSeq: Long = 0L,
    @ColumnInfo(name = "last_cleared_before_ms", defaultValue = "0")
    val lastClearedBeforeMs: Long = 0L
)

/**
 * Key-value table for local monotonic sequence counters and clear-unpinned watermark.
 */
@Entity(tableName = "local_meta")
data class LocalMetaEntity(
    @PrimaryKey
    @ColumnInfo(name = "key")
    val key: String,
    @ColumnInfo(name = "value")
    val value: String
)

/**
 * Local SQLite database storing ClipBridge history, sync cursors, and local metadata.
 */
@Database(
    entities = [
        ItemEntity::class,
        SyncStateEntity::class,
        LocalMetaEntity::class
    ],
    version = 2,
    exportSchema = true
)
abstract class HistoryDatabase : RoomDatabase() {
    abstract fun historyDao(): HistoryDao

    companion object {
        const val DEFAULT_DB_NAME = "clipbridge_history.db"

        val MIGRATION_1_2: Migration = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `items` ADD COLUMN `media_id` TEXT")
                db.execSQL("ALTER TABLE `items` ADD COLUMN `mime_type` TEXT")
                db.execSQL("ALTER TABLE `items` ADD COLUMN `byte_size` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `items` ADD COLUMN `width` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `items` ADD COLUMN `height` INTEGER NOT NULL DEFAULT 0")
            }
        }

        @Volatile
        private var sharedInstance: HistoryDatabase? = null

        /**
         * Returns the process-wide shared database instance so [com.clipbridge.app.service.ClipBridgeService]
         * and the Compose UI share a single Room [androidx.room.InvalidationTracker].
         */
        fun getInstance(context: Context): HistoryDatabase {
            val existing = sharedInstance
            if (existing != null) {
                return existing
            }
            return synchronized(this) {
                sharedInstance ?: create(context.applicationContext, DEFAULT_DB_NAME).also {
                    sharedInstance = it
                }
            }
        }

        fun create(context: Context, dbName: String = DEFAULT_DB_NAME): HistoryDatabase =
            Room.databaseBuilder(context.applicationContext, HistoryDatabase::class.java, dbName)
                .addMigrations(MIGRATION_1_2)
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()
    }
}
