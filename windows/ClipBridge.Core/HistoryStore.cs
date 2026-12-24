using Microsoft.Data.Sqlite;

namespace ClipBridge.Core;

/// <summary>
/// Outcome of attempting to persist or merge a <see cref="ClipItem"/> into <see cref="HistoryStore"/>.
/// </summary>
public sealed record UpsertResult(
    bool Inserted,
    bool Deduplicated,
    bool SkippedByWatermark,
    ClipItem? Item);

/// <summary>
/// Thread-safe local SQLite clipboard history and sync-state store.
/// </summary>
public sealed class HistoryStore : IDisposable
{
    private const string ClearWatermarkKey = "last_cleared_before_ms";
    private const string SeqKeyPrefix = "seq:";
    private const long MillisPerDay = 86_400_000L;

    private const string ItemColumns =
        "id, origin_device_id, seq, content_type, text, content_hash, created_at_ms, is_pinned, is_deleted, deleted_at_ms, updated_at_ms, media_id, mime_type, byte_size, width, height";

    private readonly string _dbPath;
    private readonly Lock _gate = new();
    private SqliteConnection? _connection;
    private bool _disposed;

    /// <summary>
    /// Creates a new <see cref="HistoryStore"/> backed by the SQLite file at <paramref name="dbPath"/>.
    /// </summary>
    public HistoryStore(string dbPath)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(dbPath);
        _dbPath = dbPath;
    }

    /// <summary>
    /// Opens the SQLite connection, configures WAL mode and busy timeout, and creates tables and indexes if missing.
    /// </summary>
    public void Initialize()
    {
        lock (_gate)
        {
            ObjectDisposedException.ThrowIf(_disposed, this);
            if (_connection is not null)
            {
                return;
            }

            if (_dbPath != ":memory:")
            {
                var directory = Path.GetDirectoryName(_dbPath);
                if (!string.IsNullOrWhiteSpace(directory))
                {
                    Directory.CreateDirectory(directory);
                }
            }

            var builder = new SqliteConnectionStringBuilder
            {
                DataSource = _dbPath,
                Mode = SqliteOpenMode.ReadWriteCreate,
                Pooling = false
            };

            var connection = new SqliteConnection(builder.ToString());
            try
            {
                connection.Open();

                using (var pragmaCmd = connection.CreateCommand())
                {
                    pragmaCmd.CommandText = """
                        PRAGMA journal_mode=WAL;
                        PRAGMA busy_timeout=5000;
                        """;
                    pragmaCmd.ExecuteNonQuery();
                }

                using var tx = connection.BeginTransaction();
                EnsureSchemaAndMigrateV2(connection, tx);

                tx.Commit();
                _connection = connection;
            }
            catch
            {
                connection.Dispose();
                throw;
            }
        }
    }

    /// <summary>
    /// Allocates and persists the next monotonically increasing sequence number for <paramref name="originDeviceId"/>.
    /// </summary>
    public long AllocateNextSeq(string originDeviceId)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(originDeviceId);

        return ExecuteInTransaction((conn, tx) =>
        {
            var metaKey = SeqKeyPrefix + originDeviceId;
            var metaSeq = GetLocalMetaInt(conn, tx, metaKey);

            using var maxCmd = conn.CreateCommand();
            maxCmd.Transaction = tx;
            maxCmd.CommandText = "SELECT COALESCE(MAX(seq), 0) FROM items WHERE origin_device_id = $origin;";
            maxCmd.Parameters.AddWithValue("$origin", originDeviceId);
            var maxItemSeq = Convert.ToInt64(maxCmd.ExecuteScalar());

            var nextSeq = Math.Max(metaSeq, maxItemSeq) + 1;
            SetLocalMetaInt(conn, tx, metaKey, nextSeq);
            return nextSeq;
        });
    }

    /// <summary>
    /// Inserts or deduplicates a clipboard item while enforcing OTP refusal and clear-unpinned watermark rules.
    /// </summary>
    public UpsertResult UpsertItem(ClipItem item)
    {
        ArgumentNullException.ThrowIfNull(item);
        if (item.ContentType == ContentType.Otp)
        {
            throw new ArgumentException("OTP items must never be persisted in HistoryStore.", nameof(item));
        }

        ArgumentException.ThrowIfNullOrWhiteSpace(item.Id);
        ArgumentException.ThrowIfNullOrWhiteSpace(item.OriginDeviceId);
        ArgumentNullException.ThrowIfNull(item.Text);
        ArgumentException.ThrowIfNullOrWhiteSpace(item.ContentHash);
        if (item.ContentType == ContentType.Image && !LocalMediaStore.ValidateMediaId(item.MediaId))
        {
            throw new ArgumentException("Image items require a valid media_id.", nameof(item));
        }

        return ExecuteInTransaction((conn, tx) =>
        {
            var existing = FindExistingByIdOrOriginSeq(conn, tx, item.Id, item.OriginDeviceId, item.Seq);
            if (existing is not null)
            {
                return new UpsertResult(Inserted: false, Deduplicated: true, SkippedByWatermark: false, Item: existing);
            }

            var watermark = GetLocalMetaInt(conn, tx, ClearWatermarkKey);
            if (!item.IsPinned && !item.IsDeleted && item.CreatedAtMs <= watermark)
            {
                return new UpsertResult(Inserted: false, Deduplicated: false, SkippedByWatermark: true, Item: null);
            }

            if (!item.IsDeleted)
            {
                var latest = QueryLatestItem(conn, tx);
                if (latest is not null && string.Equals(latest.ContentHash, item.ContentHash, StringComparison.Ordinal))
                {
                    var newCreatedAtMs = Math.Max(latest.CreatedAtMs, item.CreatedAtMs);
                    var newUpdatedAtMs = Math.Max(latest.UpdatedAtMs, item.UpdatedAtMs);
                    var newIsPinned = latest.IsPinned || item.IsPinned;

                    using var updateCmd = conn.CreateCommand();
                    updateCmd.Transaction = tx;
                    updateCmd.CommandText = """
                        UPDATE items
                        SET created_at_ms = $createdAtMs,
                            updated_at_ms = $updatedAtMs,
                            is_pinned = $isPinned
                        WHERE id = $id;
                        """;
                    updateCmd.Parameters.AddWithValue("$createdAtMs", newCreatedAtMs);
                    updateCmd.Parameters.AddWithValue("$updatedAtMs", newUpdatedAtMs);
                    updateCmd.Parameters.AddWithValue("$isPinned", newIsPinned ? 1 : 0);
                    updateCmd.Parameters.AddWithValue("$id", latest.Id);
                    updateCmd.ExecuteNonQuery();

                    var updatedItem = latest with
                    {
                        CreatedAtMs = newCreatedAtMs,
                        UpdatedAtMs = newUpdatedAtMs,
                        IsPinned = newIsPinned
                    };

                    return new UpsertResult(Inserted: false, Deduplicated: true, SkippedByWatermark: false, Item: updatedItem);
                }
            }

            using var insertCmd = conn.CreateCommand();
            insertCmd.Transaction = tx;
            insertCmd.CommandText = """
                INSERT INTO items (
                    id, origin_device_id, seq, content_type, text, content_hash,
                    created_at_ms, is_pinned, is_deleted, deleted_at_ms, updated_at_ms,
                    media_id, mime_type, byte_size, width, height
                ) VALUES (
                    $id, $originDeviceId, $seq, $contentType, $text, $contentHash,
                    $createdAtMs, $isPinned, $isDeleted, $deletedAtMs, $updatedAtMs,
                    $mediaId, $mimeType, $byteSize, $width, $height
                );
                """;
            insertCmd.Parameters.AddWithValue("$id", item.Id);
            insertCmd.Parameters.AddWithValue("$originDeviceId", item.OriginDeviceId);
            insertCmd.Parameters.AddWithValue("$seq", item.Seq);
            insertCmd.Parameters.AddWithValue("$contentType", ToDbContentType(item.ContentType));
            insertCmd.Parameters.AddWithValue("$text", item.Text);
            insertCmd.Parameters.AddWithValue("$contentHash", item.ContentHash);
            insertCmd.Parameters.AddWithValue("$createdAtMs", item.CreatedAtMs);
            insertCmd.Parameters.AddWithValue("$isPinned", item.IsPinned ? 1 : 0);
            insertCmd.Parameters.AddWithValue("$isDeleted", item.IsDeleted ? 1 : 0);
            insertCmd.Parameters.AddWithValue("$deletedAtMs", item.DeletedAtMs.HasValue ? item.DeletedAtMs.Value : DBNull.Value);
            insertCmd.Parameters.AddWithValue("$updatedAtMs", item.UpdatedAtMs);
            insertCmd.Parameters.AddWithValue("$mediaId", item.MediaId is null ? DBNull.Value : item.MediaId);
            insertCmd.Parameters.AddWithValue("$mimeType", item.MimeType is null ? DBNull.Value : item.MimeType);
            insertCmd.Parameters.AddWithValue("$byteSize", item.ByteSize);
            insertCmd.Parameters.AddWithValue("$width", item.Width);
            insertCmd.Parameters.AddWithValue("$height", item.Height);
            insertCmd.ExecuteNonQuery();

            return new UpsertResult(Inserted: true, Deduplicated: false, SkippedByWatermark: false, Item: item);
        });
    }

    /// <summary>
    /// Updates the media metadata columns for an existing history item identified by <paramref name="id"/>.
    /// </summary>
    public bool UpdateItemMedia(
        string id,
        string mediaId,
        string mimeType,
        long byteSize,
        int width,
        int height,
        long updatedAtMs)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(id);
        if (!LocalMediaStore.ValidateMediaId(mediaId))
        {
            throw new ArgumentException("Image items require a valid media_id.", nameof(mediaId));
        }

        ArgumentException.ThrowIfNullOrWhiteSpace(mimeType);
        ArgumentOutOfRangeException.ThrowIfNegative(byteSize);
        ArgumentOutOfRangeException.ThrowIfNegative(width);
        ArgumentOutOfRangeException.ThrowIfNegative(height);

        return ExecuteInTransaction((conn, tx) =>
        {
            using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                UPDATE items
                SET media_id = $mediaId,
                    mime_type = $mimeType,
                    byte_size = $byteSize,
                    width = $width,
                    height = $height,
                    updated_at_ms = MAX(updated_at_ms, $updatedAtMs)
                WHERE id = $id;
                """;
            cmd.Parameters.AddWithValue("$mediaId", mediaId);
            cmd.Parameters.AddWithValue("$mimeType", mimeType);
            cmd.Parameters.AddWithValue("$byteSize", byteSize);
            cmd.Parameters.AddWithValue("$width", width);
            cmd.Parameters.AddWithValue("$height", height);
            cmd.Parameters.AddWithValue("$updatedAtMs", updatedAtMs);
            cmd.Parameters.AddWithValue("$id", id);
            return cmd.ExecuteNonQuery() > 0;
        });
    }

    /// <summary>
    /// Updates the pinned state of a non-deleted item when <paramref name="updatedAtMs"/> is at least its current timestamp.
    /// </summary>
    public bool SetPinned(string id, bool pinned, long updatedAtMs)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(id);

        return ExecuteInTransaction((conn, tx) =>
        {
            using (var checkCmd = conn.CreateCommand())
            {
                checkCmd.Transaction = tx;
                checkCmd.CommandText = "SELECT is_deleted, updated_at_ms FROM items WHERE id = $id LIMIT 1;";
                checkCmd.Parameters.AddWithValue("$id", id);

                using var reader = checkCmd.ExecuteReader();
                if (!reader.Read())
                {
                    return false;
                }

                var isDeleted = reader.GetInt64(0) != 0;
                var currentUpdatedAtMs = reader.GetInt64(1);
                if (isDeleted || currentUpdatedAtMs > updatedAtMs)
                {
                    return false;
                }
            }

            using var updateCmd = conn.CreateCommand();
            updateCmd.Transaction = tx;
            updateCmd.CommandText = """
                UPDATE items
                SET is_pinned = $isPinned,
                    updated_at_ms = $updatedAtMs
                WHERE id = $id AND is_deleted = 0;
                """;
            updateCmd.Parameters.AddWithValue("$isPinned", pinned ? 1 : 0);
            updateCmd.Parameters.AddWithValue("$updatedAtMs", updatedAtMs);
            updateCmd.Parameters.AddWithValue("$id", id);
            return updateCmd.ExecuteNonQuery() > 0;
        });
    }

    /// <summary>
    /// Tombstones an active item with <paramref name="deletedAtMs"/>.
    /// </summary>
    public bool DeleteItem(string id, long deletedAtMs)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(id);

        return ExecuteInTransaction((conn, tx) =>
        {
            using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                UPDATE items
                SET is_deleted = 1,
                    deleted_at_ms = $deletedAtMs,
                    updated_at_ms = MAX(updated_at_ms, $deletedAtMs)
                WHERE id = $id AND is_deleted = 0;
                """;
            cmd.Parameters.AddWithValue("$deletedAtMs", deletedAtMs);
            cmd.Parameters.AddWithValue("$id", id);
            return cmd.ExecuteNonQuery() > 0;
        });
    }

    /// <summary>
    /// Tombstones all non-pinned active items at or before <paramref name="clearedBeforeMs"/> and advances the watermark.
    /// </summary>
    public int ApplyClearUnpinned(long clearedBeforeMs, string originDeviceId)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(originDeviceId);

        return ExecuteInTransaction((conn, tx) =>
        {
            var currentWatermark = GetLocalMetaInt(conn, tx, ClearWatermarkKey);
            var newWatermark = Math.Max(currentWatermark, clearedBeforeMs);
            SetLocalMetaInt(conn, tx, ClearWatermarkKey, newWatermark);

            using var clearCmd = conn.CreateCommand();
            clearCmd.Transaction = tx;
            clearCmd.CommandText = """
                UPDATE items
                SET is_deleted = 1,
                    deleted_at_ms = $clearedBeforeMs,
                    updated_at_ms = MAX(updated_at_ms, $clearedBeforeMs)
                WHERE is_deleted = 0
                  AND is_pinned = 0
                  AND created_at_ms <= $clearedBeforeMs;
                """;
            clearCmd.Parameters.AddWithValue("$clearedBeforeMs", clearedBeforeMs);
            return clearCmd.ExecuteNonQuery();
        });
    }

    /// <summary>
    /// Returns the highest acknowledged sequence number for <paramref name="peerDeviceId"/>, or <c>0</c> if none.
    /// </summary>
    public long GetLastAckedSeq(string peerDeviceId)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(peerDeviceId);

        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT last_acked_seq FROM sync_state WHERE peer_device_id = $peer LIMIT 1;";
            cmd.Parameters.AddWithValue("$peer", peerDeviceId);
            var result = cmd.ExecuteScalar();
            return result is null || result == DBNull.Value ? 0 : Convert.ToInt64(result);
        }
    }

    /// <summary>
    /// Monotonically advances the acknowledged sequence number for <paramref name="peerDeviceId"/>.
    /// </summary>
    public void AdvanceAckedSeq(string peerDeviceId, long seq)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(peerDeviceId);
        ArgumentOutOfRangeException.ThrowIfNegative(seq);

        ExecuteInTransaction((conn, tx) =>
        {
            using var cmd = conn.CreateCommand();
            cmd.Transaction = tx;
            cmd.CommandText = """
                INSERT INTO sync_state (peer_device_id, last_acked_seq, last_cleared_before_ms)
                VALUES ($peer, $seq, 0)
                ON CONFLICT(peer_device_id) DO UPDATE SET
                    last_acked_seq = MAX(sync_state.last_acked_seq, excluded.last_acked_seq);
                """;
            cmd.Parameters.AddWithValue("$peer", peerDeviceId);
            cmd.Parameters.AddWithValue("$seq", seq);
            cmd.ExecuteNonQuery();
            return 0;
        });
    }

    /// <summary>
    /// Returns the persisted global clear-unpinned watermark timestamp in milliseconds, or <c>0</c> if never cleared.
    /// </summary>
    public long GetLastClearedBeforeMs()
    {
        lock (_gate)
        {
            var conn = GetConnection();
            return GetLocalMetaInt(conn, tx: null, ClearWatermarkKey);
        }
    }

    /// <summary>
    /// Returns all items (including tombstones) for <paramref name="originDeviceId"/> with <c>seq &gt; afterSeq</c> ordered by <c>seq ASC</c>.
    /// </summary>
    public IReadOnlyList<ClipItem> GetMissedItemsSince(string originDeviceId, long afterSeq)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(originDeviceId);

        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = $"""
                SELECT {ItemColumns}
                FROM items
                WHERE origin_device_id = $origin
                  AND seq > $afterSeq
                ORDER BY seq ASC;
                """;
            cmd.Parameters.AddWithValue("$origin", originDeviceId);
            cmd.Parameters.AddWithValue("$afterSeq", afterSeq);
            return ReadClipItems(cmd);
        }
    }

    /// <summary>
    /// Returns all items (including tombstones and pin updates) for <paramref name="originDeviceId"/>
    /// with <c>updated_at_ms &gt; afterUpdatedMs</c> ordered by <c>updated_at_ms ASC, seq ASC</c>.
    /// </summary>
    public IReadOnlyList<ClipItem> GetModifiedItemsSince(string originDeviceId, long afterUpdatedMs)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(originDeviceId);

        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = $"""
                SELECT {ItemColumns}
                FROM items
                WHERE origin_device_id = $origin
                  AND updated_at_ms > $afterUpdatedMs
                ORDER BY updated_at_ms ASC, seq ASC;
                """;
            cmd.Parameters.AddWithValue("$origin", originDeviceId);
            cmd.Parameters.AddWithValue("$afterUpdatedMs", afterUpdatedMs);
            return ReadClipItems(cmd);
        }
    }

    /// <summary>
    /// Returns the most recent non-deleted item, or <c>null</c> if history is empty.
    /// </summary>
    public ClipItem? GetLatestItem()
    {
        lock (_gate)
        {
            var conn = GetConnection();
            return QueryLatestItem(conn, tx: null);
        }
    }

    /// <summary>
    /// Searches non-deleted history items matching <paramref name="filter"/> and case-insensitive substring <paramref name="query"/>.
    /// </summary>
    public IReadOnlyList<ClipItem> Search(string query, HistoryFilter filter, int limit = 200)
    {
        ArgumentNullException.ThrowIfNull(query);
        ArgumentOutOfRangeException.ThrowIfNegativeOrZero(limit);

        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();

            var filterClause = filter switch
            {
                HistoryFilter.All => string.Empty,
                HistoryFilter.Links => " AND content_type = 'url'",
                HistoryFilter.Images => " AND content_type = 'image'",
                HistoryFilter.Pinned => " AND is_pinned = 1",
                _ => throw new ArgumentOutOfRangeException(nameof(filter), filter, "Unsupported history filter.")
            };

            var queryClause = string.IsNullOrEmpty(query)
                ? string.Empty
                : " AND INSTR(LOWER(text), LOWER($query)) > 0";

            cmd.CommandText = $"""
                SELECT {ItemColumns}
                FROM items
                WHERE is_deleted = 0{filterClause}{queryClause}
                ORDER BY created_at_ms DESC, updated_at_ms DESC, rowid DESC
                LIMIT $limit;
                """;

            if (!string.IsNullOrEmpty(query))
            {
                cmd.Parameters.AddWithValue("$query", query);
            }

            cmd.Parameters.AddWithValue("$limit", limit);
            return ReadClipItems(cmd);
        }
    }

    /// <summary>
    /// Returns all <c>media_id</c> values belonging to active pinned image items.
    /// </summary>
    public IReadOnlySet<string> GetPinnedMediaIds()
    {
        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT DISTINCT media_id
                FROM items
                WHERE is_deleted = 0
                  AND is_pinned = 1
                  AND media_id IS NOT NULL;
                """;
            return ReadStringSet(cmd);
        }
    }

    /// <summary>
    /// Returns all <c>media_id</c> values belonging to active (non-deleted) image items.
    /// </summary>
    public IReadOnlySet<string> GetReferencedMediaIds()
    {
        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT DISTINCT media_id
                FROM items
                WHERE is_deleted = 0
                  AND media_id IS NOT NULL;
                """;
            return ReadStringSet(cmd);
        }
    }

    /// <summary>
    /// Returns the <c>media_id</c> associated with <paramref name="id"/>, or <c>null</c> if none.
    /// </summary>
    public string? GetMediaId(string id)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(id);

        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = "SELECT media_id FROM items WHERE id = $id LIMIT 1;";
            cmd.Parameters.AddWithValue("$id", id);
            var result = cmd.ExecuteScalar();
            return result is null || result == DBNull.Value ? null : Convert.ToString(result);
        }
    }

    /// <summary>
    /// Returns <c>media_id</c> values of active non-pinned items created at or before <paramref name="clearedBeforeMs"/>.
    /// </summary>
    public IReadOnlyList<string> GetUnpinnedMediaIdsAtOrBefore(long clearedBeforeMs)
    {
        lock (_gate)
        {
            var conn = GetConnection();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                SELECT DISTINCT media_id
                FROM items
                WHERE is_deleted = 0
                  AND is_pinned = 0
                  AND media_id IS NOT NULL
                  AND created_at_ms <= $clearedBeforeMs;
                """;
            cmd.Parameters.AddWithValue("$clearedBeforeMs", clearedBeforeMs);

            var list = new List<string>();
            using var reader = cmd.ExecuteReader();
            while (reader.Read())
            {
                list.Add(reader.GetString(0));
            }

            return list;
        }
    }

    /// <summary>
    /// Prunes non-pinned active items older than <paramref name="maxAgeDays"/> or exceeding <paramref name="maxNonPinned"/> newest entries.
    /// Pinned items are never pruned.
    /// </summary>
    public int PruneRetention(long nowMs, int maxNonPinned = 1000, long maxAgeDays = 90)
    {
        ArgumentOutOfRangeException.ThrowIfNegative(maxNonPinned);
        ArgumentOutOfRangeException.ThrowIfNegative(maxAgeDays);

        return ExecuteInTransaction((conn, tx) =>
        {
            var pruned = 0;

            // Compute age cutoff safely without signed overflow.
            if (maxAgeDays <= long.MaxValue / MillisPerDay)
            {
                var ageMs = maxAgeDays * MillisPerDay;
                if (nowMs >= long.MinValue + ageMs)
                {
                    var cutoffMs = nowMs - ageMs;
                    using var ageCmd = conn.CreateCommand();
                    ageCmd.Transaction = tx;
                    ageCmd.CommandText = """
                        DELETE FROM items
                        WHERE is_deleted = 0
                          AND is_pinned = 0
                          AND created_at_ms < $cutoffMs;
                        """;
                    ageCmd.Parameters.AddWithValue("$cutoffMs", cutoffMs);
                    pruned += ageCmd.ExecuteNonQuery();
                }
            }

            using var countCmd = conn.CreateCommand();
            countCmd.Transaction = tx;
            countCmd.CommandText = """
                DELETE FROM items
                WHERE is_deleted = 0
                  AND is_pinned = 0
                  AND id NOT IN (
                      SELECT id
                      FROM items
                      WHERE is_deleted = 0
                        AND is_pinned = 0
                      ORDER BY created_at_ms DESC, updated_at_ms DESC, rowid DESC
                      LIMIT $maxNonPinned
                  );
                """;
            countCmd.Parameters.AddWithValue("$maxNonPinned", maxNonPinned);
            pruned += countCmd.ExecuteNonQuery();

            return pruned;
        });
    }

    /// <inheritdoc />
    public void Dispose()
    {
        lock (_gate)
        {
            if (_disposed)
            {
                return;
            }

            _disposed = true;
            _connection?.Dispose();
            _connection = null;
        }
    }

    private SqliteConnection GetConnection()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        return _connection ?? throw new InvalidOperationException("HistoryStore must be initialized before use.");
    }

    private T ExecuteInTransaction<T>(Func<SqliteConnection, SqliteTransaction, T> action)
    {
        lock (_gate)
        {
            var conn = GetConnection();
            using var tx = conn.BeginTransaction();
            var result = action(conn, tx);
            tx.Commit();
            return result;
        }
    }

    private static long GetLocalMetaInt(SqliteConnection conn, SqliteTransaction? tx, string key, long defaultValue = 0)
    {
        using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = "SELECT int_value FROM local_meta WHERE key = $key LIMIT 1;";
        cmd.Parameters.AddWithValue("$key", key);
        var result = cmd.ExecuteScalar();
        return result is null || result == DBNull.Value ? defaultValue : Convert.ToInt64(result);
    }

    private static void SetLocalMetaInt(SqliteConnection conn, SqliteTransaction tx, string key, long value)
    {
        using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = """
            INSERT INTO local_meta (key, int_value)
            VALUES ($key, $value)
            ON CONFLICT(key) DO UPDATE SET int_value = excluded.int_value;
            """;
        cmd.Parameters.AddWithValue("$key", key);
        cmd.Parameters.AddWithValue("$value", value);
        cmd.ExecuteNonQuery();
    }

    private static ClipItem? FindExistingByIdOrOriginSeq(
        SqliteConnection conn,
        SqliteTransaction tx,
        string id,
        string originDeviceId,
        long seq)
    {
        using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = $"""
            SELECT {ItemColumns}
            FROM items
            WHERE id = $id
               OR (origin_device_id = $originDeviceId AND seq = $seq)
            LIMIT 1;
            """;
        cmd.Parameters.AddWithValue("$id", id);
        cmd.Parameters.AddWithValue("$originDeviceId", originDeviceId);
        cmd.Parameters.AddWithValue("$seq", seq);

        using var reader = cmd.ExecuteReader();
        return reader.Read() ? ReadClipItem(reader) : null;
    }

    private static ClipItem? QueryLatestItem(SqliteConnection conn, SqliteTransaction? tx)
    {
        using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = $"""
            SELECT {ItemColumns}
            FROM items
            WHERE is_deleted = 0
            ORDER BY created_at_ms DESC, updated_at_ms DESC, rowid DESC
            LIMIT 1;
            """;

        using var reader = cmd.ExecuteReader();
        return reader.Read() ? ReadClipItem(reader) : null;
    }

    private static List<ClipItem> ReadClipItems(SqliteCommand cmd)
    {
        var items = new List<ClipItem>();
        using var reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            items.Add(ReadClipItem(reader));
        }

        return items;
    }

    private static void EnsureSchemaAndMigrateV2(SqliteConnection conn, SqliteTransaction tx)
    {
        string? existingItemsSql;
        using (var checkCmd = conn.CreateCommand())
        {
            checkCmd.Transaction = tx;
            checkCmd.CommandText = "SELECT sql FROM sqlite_master WHERE type = 'table' AND name = 'items' LIMIT 1;";
            var scalar = checkCmd.ExecuteScalar();
            existingItemsSql = scalar is null || scalar == DBNull.Value ? null : Convert.ToString(scalar);
        }

        if (existingItemsSql is null)
        {
            using var createCmd = conn.CreateCommand();
            createCmd.Transaction = tx;
            createCmd.CommandText = """
                CREATE TABLE IF NOT EXISTS items (
                    id TEXT PRIMARY KEY,
                    origin_device_id TEXT NOT NULL,
                    seq INTEGER NOT NULL,
                    content_type TEXT NOT NULL CHECK (content_type IN ('text', 'url', 'image')),
                    text TEXT NOT NULL,
                    content_hash TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    is_pinned INTEGER NOT NULL,
                    is_deleted INTEGER NOT NULL,
                    deleted_at_ms INTEGER NULL,
                    updated_at_ms INTEGER NOT NULL,
                    media_id TEXT NULL,
                    mime_type TEXT NULL,
                    byte_size INTEGER NOT NULL DEFAULT 0,
                    width INTEGER NOT NULL DEFAULT 0,
                    height INTEGER NOT NULL DEFAULT 0
                );
                """;
            createCmd.ExecuteNonQuery();
        }
        else
        {
            var existingColumns = GetTableColumns(conn, tx, "items");
            var needsRecreateForCheck = !existingItemsSql.Contains("'image'", StringComparison.OrdinalIgnoreCase);
            var hasAllMediaCols =
                existingColumns.Contains("media_id") &&
                existingColumns.Contains("mime_type") &&
                existingColumns.Contains("byte_size") &&
                existingColumns.Contains("width") &&
                existingColumns.Contains("height");

            if (needsRecreateForCheck)
            {
                var mediaIdSelect = existingColumns.Contains("media_id") ? "media_id" : "NULL";
                var mimeTypeSelect = existingColumns.Contains("mime_type") ? "mime_type" : "NULL";
                var byteSizeSelect = existingColumns.Contains("byte_size") ? "byte_size" : "0";
                var widthSelect = existingColumns.Contains("width") ? "width" : "0";
                var heightSelect = existingColumns.Contains("height") ? "height" : "0";

                using var migrateCmd = conn.CreateCommand();
                migrateCmd.Transaction = tx;
                migrateCmd.CommandText = $"""
                    CREATE TABLE items_v2 (
                        id TEXT PRIMARY KEY,
                        origin_device_id TEXT NOT NULL,
                        seq INTEGER NOT NULL,
                        content_type TEXT NOT NULL CHECK (content_type IN ('text', 'url', 'image')),
                        text TEXT NOT NULL,
                        content_hash TEXT NOT NULL,
                        created_at_ms INTEGER NOT NULL,
                        is_pinned INTEGER NOT NULL,
                        is_deleted INTEGER NOT NULL,
                        deleted_at_ms INTEGER NULL,
                        updated_at_ms INTEGER NOT NULL,
                        media_id TEXT NULL,
                        mime_type TEXT NULL,
                        byte_size INTEGER NOT NULL DEFAULT 0,
                        width INTEGER NOT NULL DEFAULT 0,
                        height INTEGER NOT NULL DEFAULT 0
                    );

                    INSERT INTO items_v2 (
                        id, origin_device_id, seq, content_type, text, content_hash,
                        created_at_ms, is_pinned, is_deleted, deleted_at_ms, updated_at_ms,
                        media_id, mime_type, byte_size, width, height
                    )
                    SELECT
                        id, origin_device_id, seq, content_type, text, content_hash,
                        created_at_ms, is_pinned, is_deleted, deleted_at_ms, updated_at_ms,
                        {mediaIdSelect}, {mimeTypeSelect}, {byteSizeSelect}, {widthSelect}, {heightSelect}
                    FROM items;

                    DROP TABLE items;
                    ALTER TABLE items_v2 RENAME TO items;
                    """;
                migrateCmd.ExecuteNonQuery();
            }
            else if (!hasAllMediaCols)
            {
                AddColumnIfMissing(conn, tx, existingColumns, "media_id", "TEXT NULL");
                AddColumnIfMissing(conn, tx, existingColumns, "mime_type", "TEXT NULL");
                AddColumnIfMissing(conn, tx, existingColumns, "byte_size", "INTEGER NOT NULL DEFAULT 0");
                AddColumnIfMissing(conn, tx, existingColumns, "width", "INTEGER NOT NULL DEFAULT 0");
                AddColumnIfMissing(conn, tx, existingColumns, "height", "INTEGER NOT NULL DEFAULT 0");
            }
        }

        using var idxCmd = conn.CreateCommand();
        idxCmd.Transaction = tx;
        idxCmd.CommandText = """
            CREATE UNIQUE INDEX IF NOT EXISTS ix_items_origin_seq
                ON items (origin_device_id, seq);

            CREATE INDEX IF NOT EXISTS ix_items_deleted_pinned_created
                ON items (is_deleted, is_pinned, created_at_ms DESC);

            CREATE INDEX IF NOT EXISTS ix_items_origin_updated
                ON items (origin_device_id, updated_at_ms);

            CREATE TABLE IF NOT EXISTS sync_state (
                peer_device_id TEXT PRIMARY KEY,
                last_acked_seq INTEGER NOT NULL,
                last_cleared_before_ms INTEGER NOT NULL
            );

            CREATE TABLE IF NOT EXISTS local_meta (
                key TEXT PRIMARY KEY,
                int_value INTEGER NOT NULL
            );
            """;
        idxCmd.ExecuteNonQuery();
    }

    private static HashSet<string> GetTableColumns(SqliteConnection conn, SqliteTransaction tx, string tableName)
    {
        var cols = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = $"PRAGMA table_info({tableName});";
        using var reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            cols.Add(reader.GetString(1));
        }

        return cols;
    }

    private static void AddColumnIfMissing(
        SqliteConnection conn,
        SqliteTransaction tx,
        HashSet<string> existingColumns,
        string name,
        string definition)
    {
        if (existingColumns.Contains(name))
        {
            return;
        }

        using var cmd = conn.CreateCommand();
        cmd.Transaction = tx;
        cmd.CommandText = $"ALTER TABLE items ADD COLUMN {name} {definition};";
        cmd.ExecuteNonQuery();
    }

    private static HashSet<string> ReadStringSet(SqliteCommand cmd)
    {
        var set = new HashSet<string>(StringComparer.OrdinalIgnoreCase);
        using var reader = cmd.ExecuteReader();
        while (reader.Read())
        {
            set.Add(reader.GetString(0));
        }

        return set;
    }

    private static ClipItem ReadClipItem(SqliteDataReader reader)
    {
        var contentTypeStr = reader.GetString(3);
        var contentType = contentTypeStr switch
        {
            "text" => ContentType.Text,
            "url" => ContentType.Url,
            "image" => ContentType.Image,
            _ => throw new InvalidOperationException($"Unsupported persisted content_type '{contentTypeStr}'.")
        };

        return new ClipItem(
            Id: reader.GetString(0),
            OriginDeviceId: reader.GetString(1),
            Seq: reader.GetInt64(2),
            ContentType: contentType,
            Text: reader.GetString(4),
            ContentHash: reader.GetString(5),
            CreatedAtMs: reader.GetInt64(6),
            IsPinned: reader.GetInt64(7) != 0,
            IsDeleted: reader.GetInt64(8) != 0,
            DeletedAtMs: reader.IsDBNull(9) ? null : reader.GetInt64(9),
            UpdatedAtMs: reader.GetInt64(10),
            MediaId: reader.IsDBNull(11) ? null : reader.GetString(11),
            MimeType: reader.IsDBNull(12) ? null : reader.GetString(12),
            ByteSize: reader.IsDBNull(13) ? 0 : reader.GetInt64(13),
            Width: reader.IsDBNull(14) ? 0 : reader.GetInt32(14),
            Height: reader.IsDBNull(15) ? 0 : reader.GetInt32(15));
    }

    private static string ToDbContentType(ContentType contentType) => contentType switch
    {
        ContentType.Text => "text",
        ContentType.Url => "url",
        ContentType.Image => "image",
        _ => throw new ArgumentOutOfRangeException(nameof(contentType), contentType, "Only Text, Url, and Image items may be persisted.")
    };
}
