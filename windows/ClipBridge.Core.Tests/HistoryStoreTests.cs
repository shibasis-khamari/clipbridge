using ClipBridge.Core;
using Microsoft.Data.Sqlite;

namespace ClipBridge.Core.Tests;

public sealed class HistoryStoreTests : IDisposable
{
    private readonly string _tempDir;

    public HistoryStoreTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"clipbridge-tests-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
    }

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        if (Directory.Exists(_tempDir))
        {
            Directory.Delete(_tempDir, recursive: true);
        }
    }

    private string CreateDbPath(string name = "history.db") => Path.Combine(_tempDir, name);

    private static ClipItem MakeItem(
        string id,
        string originDeviceId = "laptop-1",
        long seq = 1,
        ContentType contentType = ContentType.Text,
        string text = "hello",
        long createdAtMs = 1_000,
        bool isPinned = false,
        bool isDeleted = false,
        long? deletedAtMs = null,
        long? updatedAtMs = null)
    {
        var normalized = TextClassifier.NormalizeNewlines(text);
        return new ClipItem(
            Id: id,
            OriginDeviceId: originDeviceId,
            Seq: seq,
            ContentType: contentType,
            Text: normalized,
            ContentHash: TextClassifier.ComputeHash(normalized),
            CreatedAtMs: createdAtMs,
            IsPinned: isPinned,
            IsDeleted: isDeleted,
            DeletedAtMs: deletedAtMs,
            UpdatedAtMs: updatedAtMs ?? createdAtMs);
    }

    [Fact]
    public void Persistence_SurvivesReopen_AndAllocateNextSeqSurvivesRestarts()
    {
        var dbPath = CreateDbPath();

        using (var store = new HistoryStore(dbPath))
        {
            store.Initialize();
            var seq1 = store.AllocateNextSeq("laptop-1");
            var seq2 = store.AllocateNextSeq("laptop-1");
            var phoneSeq1 = store.AllocateNextSeq("phone-1");

            Assert.Equal(1, seq1);
            Assert.Equal(2, seq2);
            Assert.Equal(1, phoneSeq1);

            Assert.True(store.UpsertItem(MakeItem("id-1", "laptop-1", seq1, text: "first", createdAtMs: 1000)).Inserted);
            Assert.True(store.UpsertItem(MakeItem("id-2", "laptop-1", seq2, text: "second", createdAtMs: 2000)).Inserted);
            Assert.True(store.UpsertItem(MakeItem("id-p10", "phone-1", 10, text: "from phone", createdAtMs: 2500)).Inserted);
        }

        using (var reopened = new HistoryStore(dbPath))
        {
            reopened.Initialize();

            Assert.Equal(3, reopened.AllocateNextSeq("laptop-1"));
            Assert.Equal(11, reopened.AllocateNextSeq("phone-1"));

            var items = reopened.Search(string.Empty, HistoryFilter.All);
            Assert.Equal(3, items.Count);
            Assert.Equal("from phone", items[0].Text);
            Assert.Equal("second", items[1].Text);
            Assert.Equal("first", items[2].Text);
        }
    }

    [Fact]
    public void TopItemDedup_UpdatesTimestampsWithoutDuplicating_WhileOlderIdenticalCopyInserts()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        var first = MakeItem("id-1", "laptop-1", 1, text: "alpha", createdAtMs: 1000, isPinned: true);
        Assert.True(store.UpsertItem(first).Inserted);

        // Identical to latest item: deduplicated, updates timestamps, preserves pinned state.
        var duplicateTop = MakeItem("id-2", "phone-1", 1, text: "alpha", createdAtMs: 2000, isPinned: false, updatedAtMs: 2500);
        var dedupResult = store.UpsertItem(duplicateTop);

        Assert.False(dedupResult.Inserted);
        Assert.True(dedupResult.Deduplicated);
        Assert.False(dedupResult.SkippedByWatermark);
        Assert.NotNull(dedupResult.Item);
        Assert.Equal("id-1", dedupResult.Item!.Id);
        Assert.Equal(2000, dedupResult.Item.CreatedAtMs);
        Assert.Equal(2500, dedupResult.Item.UpdatedAtMs);
        Assert.True(dedupResult.Item.IsPinned);
        Assert.Single(store.Search(string.Empty, HistoryFilter.All));

        // Different item becomes latest.
        Assert.True(store.UpsertItem(MakeItem("id-3", "laptop-1", 2, text: "beta", createdAtMs: 3000)).Inserted);

        // Copying "alpha" again when "beta" is latest inserts a new row.
        var olderCopyAgain = MakeItem("id-4", "laptop-1", 3, text: "alpha", createdAtMs: 4000);
        var insertResult = store.UpsertItem(olderCopyAgain);

        Assert.True(insertResult.Inserted);
        Assert.False(insertResult.Deduplicated);
        Assert.Equal(3, store.Search(string.Empty, HistoryFilter.All).Count);
        Assert.Equal("id-4", store.GetLatestItem()?.Id);
    }

    [Fact]
    public void Replay_SameIdOrSameOriginSeq_IsIdempotent_AndDoesNotModifyCreatedAt()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        var original = MakeItem("id-1", "phone-1", 7, text: "payload", createdAtMs: 1000, updatedAtMs: 1000);
        Assert.True(store.UpsertItem(original).Inserted);

        var replaySameId = MakeItem("id-1", "phone-1", 7, text: "payload", createdAtMs: 5000, updatedAtMs: 5000);
        var resultById = store.UpsertItem(replaySameId);
        Assert.False(resultById.Inserted);
        Assert.True(resultById.Deduplicated);
        Assert.False(resultById.SkippedByWatermark);
        Assert.Equal(1000, resultById.Item?.CreatedAtMs);

        var replaySameOriginSeq = MakeItem("id-different", "phone-1", 7, text: "payload", createdAtMs: 9000, updatedAtMs: 9000);
        var resultByOriginSeq = store.UpsertItem(replaySameOriginSeq);
        Assert.False(resultByOriginSeq.Inserted);
        Assert.True(resultByOriginSeq.Deduplicated);
        Assert.False(resultByOriginSeq.SkippedByWatermark);
        Assert.Equal("id-1", resultByOriginSeq.Item?.Id);
        Assert.Equal(1000, resultByOriginSeq.Item?.CreatedAtMs);

        Assert.Single(store.Search(string.Empty, HistoryFilter.All));
    }

    [Fact]
    public void ClearUnpinned_RespectsWatermarkBoundaries_PreservesPinned_AndPreventsResurrection()
    {
        var dbPath = CreateDbPath();

        using (var store = new HistoryStore(dbPath))
        {
            store.Initialize();
            Assert.Equal(0, store.GetLastClearedBeforeMs());

            store.UpsertItem(MakeItem("u-old", "laptop-1", 1, text: "old unpinned", createdAtMs: 1000));
            store.UpsertItem(MakeItem("u-eq", "phone-1", 1, text: "boundary unpinned", createdAtMs: 2000));
            store.UpsertItem(MakeItem("p-eq", "laptop-1", 2, text: "boundary pinned", createdAtMs: 2000, isPinned: true));
            store.UpsertItem(MakeItem("u-new", "laptop-1", 3, text: "after boundary", createdAtMs: 2001));

            var clearedCount = store.ApplyClearUnpinned(2000, "laptop-1");
            Assert.Equal(2, clearedCount);
            Assert.Equal(2000, store.GetLastClearedBeforeMs());

            // Older clear timestamp never rolls back watermark.
            Assert.Equal(0, store.ApplyClearUnpinned(1500, "phone-1"));
            Assert.Equal(2000, store.GetLastClearedBeforeMs());

            var remaining = store.Search(string.Empty, HistoryFilter.All);
            Assert.Equal(2, remaining.Count);
            Assert.Contains(remaining, x => x.Id == "p-eq");
            Assert.Contains(remaining, x => x.Id == "u-new");
        }

        // Reopen with zero peer rows in sync_state: watermark still persists!
        using (var reopened = new HistoryStore(dbPath))
        {
            reopened.Initialize();
            Assert.Equal(2000, reopened.GetLastClearedBeforeMs());

            // Offline peer tries to send old unpinned items (at and below watermark).
            var skippedAtBoundary = reopened.UpsertItem(MakeItem("offline-eq", "phone-1", 2, text: "resurrect?", createdAtMs: 2000));
            Assert.False(skippedAtBoundary.Inserted);
            Assert.False(skippedAtBoundary.Deduplicated);
            Assert.True(skippedAtBoundary.SkippedByWatermark);
            Assert.Null(skippedAtBoundary.Item);

            var skippedBelow = reopened.UpsertItem(MakeItem("offline-old", "phone-1", 3, text: "old?", createdAtMs: 1500));
            Assert.True(skippedBelow.SkippedByWatermark);

            // Pinned items and tombstones are NOT blocked by watermark.
            var pinnedOld = reopened.UpsertItem(MakeItem("offline-pinned", "phone-1", 4, text: "keep pinned", createdAtMs: 1500, isPinned: true));
            Assert.True(pinnedOld.Inserted);
            Assert.False(pinnedOld.SkippedByWatermark);

            var tombstoneOld = reopened.UpsertItem(MakeItem("offline-tomb", "phone-1", 5, text: "deleted item", createdAtMs: 1500, isDeleted: true, deletedAtMs: 1800, updatedAtMs: 1800));
            Assert.True(tombstoneOld.Inserted);
            Assert.False(tombstoneOld.SkippedByWatermark);
        }
    }

    [Fact]
    public void UpsertItem_RefusesOtpContentType()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        var otpItem = MakeItem("otp-1", "laptop-1", 1, ContentType.Otp, "482910", 1000);

        Assert.Throws<ArgumentException>(() => store.UpsertItem(otpItem));
        Assert.Empty(store.Search(string.Empty, HistoryFilter.All));
    }

    [Fact]
    public void PruneRetention_RemovesExcessAndExpiredNonPinned_WhileKeepingAllPinned()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        const long dayMs = 86_400_000L;
        long nowMs = 200 * dayMs;

        // 3 pinned items well over 90 days old: must never be pruned.
        for (int i = 1; i <= 3; i++)
        {
            Assert.True(store.UpsertItem(MakeItem($"pin-{i}", "laptop-1", i, text: $"pinned-{i}", createdAtMs: i * 1000, isPinned: true)).Inserted);
        }

        // 2 expired non-pinned items (91 days old).
        Assert.True(store.UpsertItem(MakeItem("exp-1", "laptop-1", 10, text: "expired-1", createdAtMs: nowMs - (91 * dayMs))).Inserted);
        Assert.True(store.UpsertItem(MakeItem("exp-2", "laptop-1", 11, text: "expired-2", createdAtMs: nowMs - (95 * dayMs))).Inserted);

        // 1005 recent non-pinned items (within 90 days).
        for (int i = 1; i <= 1005; i++)
        {
            var ts = nowMs - (10 * dayMs) + i;
            Assert.True(store.UpsertItem(MakeItem($"rec-{i}", "laptop-1", 100 + i, text: $"recent-{i}", createdAtMs: ts)).Inserted);
        }

        // Should prune the 2 expired + oldest 5 recent non-pinned = 7 items total.
        var pruned = store.PruneRetention(nowMs, maxNonPinned: 1000, maxAgeDays: 90);
        Assert.Equal(7, pruned);

        var all = store.Search(string.Empty, HistoryFilter.All, limit: 2000);
        Assert.Equal(1003, all.Count);
        Assert.Equal(3, store.Search(string.Empty, HistoryFilter.Pinned, limit: 100).Count);
        Assert.DoesNotContain(all, x => x.Id is "exp-1" or "exp-2" or "rec-1" or "rec-2" or "rec-3" or "rec-4" or "rec-5");
        Assert.Contains(all, x => x.Id == "rec-6");
    }

    [Fact]
    public void PruneRetention_AgePruningWorksIndependentlyOfCountLimit()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        const long dayMs = 86_400_000L;
        long nowMs = 200 * dayMs;

        // 1 expired pinned item (120 days old): must be preserved.
        Assert.True(store.UpsertItem(MakeItem("pin-old", "laptop-1", 1, text: "pinned old", createdAtMs: nowMs - (120 * dayMs), isPinned: true)).Inserted);

        // 2 expired non-pinned items (91 and 95 days old): must be pruned even though total count << maxNonPinned.
        Assert.True(store.UpsertItem(MakeItem("exp-1", "laptop-1", 2, text: "expired-1", createdAtMs: nowMs - (91 * dayMs))).Inserted);
        Assert.True(store.UpsertItem(MakeItem("exp-2", "laptop-1", 3, text: "expired-2", createdAtMs: nowMs - (95 * dayMs))).Inserted);

        // 3 recent non-pinned items (within 90 days): must be kept.
        Assert.True(store.UpsertItem(MakeItem("rec-1", "laptop-1", 4, text: "recent-1", createdAtMs: nowMs - (89 * dayMs))).Inserted);
        Assert.True(store.UpsertItem(MakeItem("rec-2", "laptop-1", 5, text: "recent-2", createdAtMs: nowMs - (10 * dayMs))).Inserted);
        Assert.True(store.UpsertItem(MakeItem("rec-3", "laptop-1", 6, text: "recent-3", createdAtMs: nowMs)).Inserted);

        var pruned = store.PruneRetention(nowMs, maxNonPinned: 1000, maxAgeDays: 90);
        Assert.Equal(2, pruned);

        var remaining = store.Search(string.Empty, HistoryFilter.All, limit: 100);
        Assert.Equal(4, remaining.Count);
        Assert.Contains(remaining, x => x.Id == "pin-old");
        Assert.Contains(remaining, x => x.Id == "rec-1");
        Assert.Contains(remaining, x => x.Id == "rec-2");
        Assert.Contains(remaining, x => x.Id == "rec-3");
        Assert.DoesNotContain(remaining, x => x.Id is "exp-1" or "exp-2");
    }

    [Fact]
    public void Search_AppliesFiltersAndCaseInsensitiveLiteralSubstringMatching()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        store.UpsertItem(MakeItem("t1", "laptop-1", 1, ContentType.Text, "Save 100% on snacks", createdAtMs: 1000));
        store.UpsertItem(MakeItem("u1", "phone-1", 1, ContentType.Url, "https://Example.COM/path_1", createdAtMs: 2000));
        store.UpsertItem(MakeItem("p1", "laptop-1", 2, ContentType.Text, "Secret Key", createdAtMs: 3000, isPinned: true));
        store.UpsertItem(MakeItem("d1", "laptop-1", 3, ContentType.Text, "Deleted Secret", createdAtMs: 4000, isDeleted: true, deletedAtMs: 4100, updatedAtMs: 4100));

        var all = store.Search(string.Empty, HistoryFilter.All);
        Assert.Equal(3, all.Count);
        Assert.Equal("p1", all[0].Id);
        Assert.Equal("u1", all[1].Id);
        Assert.Equal("t1", all[2].Id);

        var links = store.Search(string.Empty, HistoryFilter.Links);
        Assert.Single(links);
        Assert.Equal("u1", links[0].Id);

        var pinned = store.Search(string.Empty, HistoryFilter.Pinned);
        Assert.Single(pinned);
        Assert.Equal("p1", pinned[0].Id);

        // Case-insensitive + literal % / _ (not SQL LIKE wildcards).
        var percentMatches = store.Search("100%", HistoryFilter.All);
        Assert.Single(percentMatches);
        Assert.Equal("t1", percentMatches[0].Id);

        var underscoreMatches = store.Search("example.com/path_1", HistoryFilter.Links);
        Assert.Single(underscoreMatches);
        Assert.Equal("u1", underscoreMatches[0].Id);

        var caseMatches = store.Search("secret", HistoryFilter.All);
        Assert.Single(caseMatches);
        Assert.Equal("p1", caseMatches[0].Id);

        Assert.Equal("p1", store.GetLatestItem()?.Id);
    }

    [Fact]
    public void SyncStateAndMutations_TrackAckedSeq_Pin_Delete_MissedAndModifiedItems()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        Assert.Equal(0, store.GetLastAckedSeq("phone-1"));
        store.AdvanceAckedSeq("phone-1", 5);
        Assert.Equal(5, store.GetLastAckedSeq("phone-1"));
        store.AdvanceAckedSeq("phone-1", 3);
        Assert.Equal(5, store.GetLastAckedSeq("phone-1"));

        store.UpsertItem(MakeItem("l1", "laptop-1", 1, text: "one", createdAtMs: 1000, updatedAtMs: 1000));
        store.UpsertItem(MakeItem("l2", "laptop-1", 2, text: "two", createdAtMs: 2000, updatedAtMs: 2000));
        store.UpsertItem(MakeItem("l3", "laptop-1", 3, text: "three", createdAtMs: 3000, updatedAtMs: 3000));
        store.UpsertItem(MakeItem("p1", "phone-1", 1, text: "phone", createdAtMs: 3500, updatedAtMs: 3500));

        // Offline pin on l1 and delete on l2.
        Assert.True(store.SetPinned("l1", true, updatedAtMs: 5000));
        Assert.True(store.DeleteItem("l2", deletedAtMs: 6000));
        Assert.False(store.DeleteItem("l2", deletedAtMs: 6500));
        Assert.False(store.DeleteItem("missing", deletedAtMs: 6500));
        Assert.False(store.SetPinned("l2", true, updatedAtMs: 7000));

        // Missed items by seq include tombstones (l2) as well as live items (l3), ordered by seq ASC, excluding other origins.
        var missed = store.GetMissedItemsSince("laptop-1", afterSeq: 1);
        Assert.Equal(2, missed.Count);
        Assert.Equal("l2", missed[0].Id);
        Assert.True(missed[0].IsDeleted);
        Assert.Equal(6000, missed[0].DeletedAtMs);
        Assert.Equal("l3", missed[1].Id);
        Assert.False(missed[1].IsDeleted);

        // Modified items since updated_at_ms > 2500 include l3 (created), l1 (pinned), and l2 (tombstoned).
        var modified = store.GetModifiedItemsSince("laptop-1", afterUpdatedMs: 2500);
        Assert.Equal(3, modified.Count);
        Assert.Equal("l3", modified[0].Id);
        Assert.Equal("l1", modified[1].Id);
        Assert.True(modified[1].IsPinned);
        Assert.Equal("l2", modified[2].Id);
        Assert.True(modified[2].IsDeleted);
        Assert.Equal(6000, modified[2].DeletedAtMs);

        // Unpin works and stale SetPinned timestamp is ignored.
        Assert.False(store.SetPinned("l1", false, updatedAtMs: 4999));
        Assert.True(store.SetPinned("l1", false, updatedAtMs: 7000));
        Assert.Empty(store.Search(string.Empty, HistoryFilter.Pinned));
    }

    [Fact]
    public void Initialize_EnablesWalModeAndBusyTimeout_AndCreatesExpectedIndexes()
    {
        var dbPath = CreateDbPath();
        using var store = new HistoryStore(dbPath);
        store.Initialize();
        store.Initialize(); // idempotent

        Assert.Null(store.GetLatestItem());

        using var conn = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = dbPath, Pooling = false }.ToString());
        conn.Open();

        using (var journalCmd = conn.CreateCommand())
        {
            journalCmd.CommandText = "PRAGMA journal_mode;";
            Assert.Equal("wal", Convert.ToString(journalCmd.ExecuteScalar())?.ToLowerInvariant());
        }

        using var idxCmd = conn.CreateCommand();
        idxCmd.CommandText = "SELECT name FROM sqlite_master WHERE type = 'index' AND tbl_name = 'items';";
        var indexNames = new List<string>();
        using var reader = idxCmd.ExecuteReader();
        while (reader.Read())
        {
            indexNames.Add(reader.GetString(0));
        }

        Assert.Contains("ix_items_origin_seq", indexNames);
        Assert.Contains("ix_items_deleted_pinned_created", indexNames);
        Assert.Contains("ix_items_origin_updated", indexNames);
    }

    [Fact]
    public void MigrateV1ToV2_PreservesExistingRows_AllowsImageInsert_AndFiltersImages()
    {
        var dbPath = CreateDbPath("v1-legacy.db");

        // Seed a strict v1 schema with CHECK (content_type IN ('text', 'url')) and no media columns.
        using (var conn = new SqliteConnection(new SqliteConnectionStringBuilder { DataSource = dbPath, Pooling = false }.ToString()))
        {
            conn.Open();
            using var cmd = conn.CreateCommand();
            cmd.CommandText = """
                CREATE TABLE items (
                    id TEXT PRIMARY KEY,
                    origin_device_id TEXT NOT NULL,
                    seq INTEGER NOT NULL,
                    content_type TEXT NOT NULL CHECK (content_type IN ('text', 'url')),
                    text TEXT NOT NULL,
                    content_hash TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL,
                    is_pinned INTEGER NOT NULL,
                    is_deleted INTEGER NOT NULL,
                    deleted_at_ms INTEGER NULL,
                    updated_at_ms INTEGER NOT NULL
                );
                INSERT INTO items VALUES (
                    'legacy-1', 'laptop-1', 1, 'text', 'hello v1', 'hash-v1',
                    1000, 1, 0, NULL, 1000
                );
                INSERT INTO items VALUES (
                    'legacy-2', 'phone-1', 1, 'url', 'https://example.com', 'hash-v2',
                    2000, 0, 0, NULL, 2000
                );
                """;
            cmd.ExecuteNonQuery();
        }

        using var store = new HistoryStore(dbPath);
        store.Initialize();

        var mediaId = Guid.NewGuid().ToString();
        var pinnedMediaId = Guid.NewGuid().ToString();
        var imageItem = new ClipItem(
            Id: "img-1",
            OriginDeviceId: "phone-1",
            Seq: 2,
            ContentType: ContentType.Image,
            Text: string.Empty,
            ContentHash: new string('a', 64),
            CreatedAtMs: 3000,
            IsPinned: false,
            IsDeleted: false,
            DeletedAtMs: null,
            UpdatedAtMs: 3000,
            MediaId: mediaId,
            MimeType: "image/png",
            ByteSize: 4096,
            Width: 1080,
            Height: 2400);
        var pinnedImage = imageItem with
        {
            Id = "img-2",
            Seq = 3,
            ContentHash = new string('b', 64),
            CreatedAtMs = 4000,
            UpdatedAtMs = 4000,
            IsPinned = true,
            MediaId = pinnedMediaId
        };

        Assert.True(store.UpsertItem(imageItem).Inserted);
        Assert.True(store.UpsertItem(pinnedImage).Inserted);

        var all = store.Search(string.Empty, HistoryFilter.All);
        Assert.Equal(4, all.Count);
        Assert.Contains(all, x => x.Id == "legacy-1" && x.Text == "hello v1" && x.IsPinned);
        Assert.Contains(all, x => x.Id == "legacy-2" && x.ContentType == ContentType.Url);

        var images = store.Search(string.Empty, HistoryFilter.Images);
        Assert.Equal(2, images.Count);
        Assert.Equal(pinnedMediaId, images[0].MediaId);
        Assert.Equal("image/png", images[0].MimeType);
        Assert.Equal(4096, images[0].ByteSize);
        Assert.Equal(1080, images[0].Width);
        Assert.Equal(2400, images[0].Height);

        Assert.Equal([pinnedMediaId], store.GetPinnedMediaIds());
        Assert.Equal(2, store.GetReferencedMediaIds().Count);
        Assert.Equal(mediaId, store.GetMediaId("img-1"));
    }

    [Fact]
    public void UpdateItemMedia_UpdatesMediaColumns_AndReturnsFalseForMissingItem()
    {
        var dbPath = CreateDbPath("update-media.db");
        using var store = new HistoryStore(dbPath);
        store.Initialize();

        var oldMediaId = Guid.NewGuid().ToString();
        var newMediaId = Guid.NewGuid().ToString();
        var item = new ClipItem(
            Id: "img-update-1",
            OriginDeviceId: "laptop-1",
            Seq: 1,
            ContentType: ContentType.Image,
            Text: string.Empty,
            ContentHash: new string('c', 64),
            CreatedAtMs: 1000,
            IsPinned: true,
            IsDeleted: false,
            DeletedAtMs: null,
            UpdatedAtMs: 1000,
            MediaId: oldMediaId,
            MimeType: "image/jpeg",
            ByteSize: 1024,
            Width: 640,
            Height: 480);

        Assert.True(store.UpsertItem(item).Inserted);

        Assert.True(store.UpdateItemMedia(
            id: "img-update-1",
            mediaId: newMediaId,
            mimeType: "image/png",
            byteSize: 2048,
            width: 1280,
            height: 960,
            updatedAtMs: 2500));

        var latest = store.GetLatestItem();
        Assert.NotNull(latest);
        Assert.Equal("img-update-1", latest!.Id);
        Assert.Equal(newMediaId, latest.MediaId);
        Assert.Equal("image/png", latest.MimeType);
        Assert.Equal(2048, latest.ByteSize);
        Assert.Equal(1280, latest.Width);
        Assert.Equal(960, latest.Height);
        Assert.Equal(2500, latest.UpdatedAtMs);
        Assert.True(latest.IsPinned);
        Assert.Equal(newMediaId, store.GetMediaId("img-update-1"));

        Assert.False(store.UpdateItemMedia(
            id: "missing-id",
            mediaId: newMediaId,
            mimeType: "image/png",
            byteSize: 100,
            width: 10,
            height: 10,
            updatedAtMs: 3000));
    }
}
