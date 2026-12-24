using System.Text;
using ClipBridge.Core;

namespace ClipBridge.Core.Tests;

public sealed class LocalMediaStoreTests : IDisposable
{
    private readonly string _tempDir;
    private readonly LocalMediaStore _store;

    public LocalMediaStoreTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"clipbridge-media-tests-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _store = new LocalMediaStore(_tempDir);
    }

    public void Dispose()
    {
        if (Directory.Exists(_tempDir))
        {
            Directory.Delete(_tempDir, recursive: true);
        }
    }

    [Fact]
    public void SaveAndRead_AtomicRoundTrip_AndLeavesNoTempFiles()
    {
        var mediaId = Guid.NewGuid().ToString();
        var payload = Encoding.UTF8.GetBytes("fake-png-bytes-123456");
        var expectedHash = LocalMediaStore.ComputeHashHex(payload);

        var saved = _store.Save(mediaId, "image/png", payload, expectedHash);

        Assert.Equal(mediaId, saved.MediaId);
        Assert.Equal("image/png", saved.MimeType);
        Assert.Equal(payload.LongLength, saved.ByteSize);
        Assert.Equal(expectedHash, saved.ContentHash);
        Assert.Equal(payload, _store.ReadBytes(mediaId));
        Assert.Equal("image/png", _store.TryGetMimeType(mediaId));
        Assert.NotNull(_store.TryGetPath(mediaId));
        Assert.EndsWith(".png", _store.TryGetPath(mediaId), StringComparison.OrdinalIgnoreCase);
        Assert.DoesNotContain(Directory.GetFiles(_tempDir), f => f.Contains(".tmp.", StringComparison.Ordinal));
    }

    [Fact]
    public async Task SaveStreamAsync_ValidatesHashAndRejectsMismatchWithoutSaving()
    {
        var mediaId = Guid.NewGuid().ToString();
        var payload = Encoding.UTF8.GetBytes("stream-image-data");
        using var ms = new MemoryStream(payload);

        var ex = await Assert.ThrowsAsync<MediaValidationException>(() =>
            _store.SaveStreamAsync(mediaId, "image/jpeg", ms, payload.Length, expectedHash: new string('0', 64)));

        Assert.True(ex.IsHashMismatch);
        Assert.Null(_store.TryGetPath(mediaId));
        Assert.Empty(Directory.GetFiles(_tempDir));
    }

    [Theory]
    [InlineData("../escape")]
    [InlineData("..\\escape")]
    [InlineData("short")]
    [InlineData("not-hex-zzzzzzzz")]
    [InlineData("12345678/sub")]
    [InlineData("")]
    public void ValidateMediaId_AndSave_RejectTraversalAndInvalidIds(string badId)
    {
        Assert.False(LocalMediaStore.ValidateMediaId(badId));
        Assert.Throws<MediaValidationException>(() => _store.Save(badId, "image/png", [1, 2, 3]));
        Assert.Null(_store.TryGetPath(badId));
        Assert.Null(_store.ReadBytes(badId));
        Assert.False(_store.Delete(badId));
    }

    [Fact]
    public void Save_RejectsOversizedPayload()
    {
        var mediaId = Guid.NewGuid().ToString();
        var oversized = new byte[LocalMediaStore.MaxBytes + 1];

        var ex = Assert.Throws<MediaValidationException>(() => _store.Save(mediaId, "image/png", oversized));
        Assert.True(ex.IsOversized);
        Assert.Null(_store.TryGetPath(mediaId));
    }

    [Fact]
    public void Prune_RemovesExpiredAndOverBudgetNonPinned_PreservingPinned()
    {
        var nowUtc = new DateTimeOffset(2026, 6, 1, 12, 0, 0, TimeSpan.Zero);
        var nowMs = nowUtc.ToUnixTimeMilliseconds();

        var pinnedOldId = Guid.NewGuid().ToString();
        var expiredId = Guid.NewGuid().ToString();
        var oldestRecentId = Guid.NewGuid().ToString();
        var midRecentId = Guid.NewGuid().ToString();
        var newestRecentId = Guid.NewGuid().ToString();

        var data100 = new byte[100];
        Array.Fill(data100, (byte)7);

        var pPinned = _store.Save(pinnedOldId, "image/png", data100).Path;
        var pExpired = _store.Save(expiredId, "image/png", data100).Path;
        var pOldest = _store.Save(oldestRecentId, "image/jpeg", data100).Path;
        var pMid = _store.Save(midRecentId, "image/webp", data100).Path;
        var pNewest = _store.Save(newestRecentId, "image/png", data100).Path;

        File.SetLastWriteTimeUtc(pPinned, nowUtc.AddDays(-60).UtcDateTime);
        File.SetLastWriteTimeUtc(pExpired, nowUtc.AddDays(-31).UtcDateTime);
        File.SetLastWriteTimeUtc(pOldest, nowUtc.AddDays(-10).UtcDateTime);
        File.SetLastWriteTimeUtc(pMid, nowUtc.AddDays(-5).UtcDateTime);
        File.SetLastWriteTimeUtc(pNewest, nowUtc.AddDays(-1).UtcDateTime);

        var protectedIds = new HashSet<string>(StringComparer.OrdinalIgnoreCase) { pinnedOldId };

        // maxBytes = 200: 1 expired removed first, then oldest recent removed to fit 200 bytes (mid + newest = 200).
        // Pinned old file is exempt from both age and size caps.
        var removed = _store.Prune(nowMs, protectedIds, maxBytes: 200, maxAgeDays: 30);

        Assert.Equal(2, removed);
        Assert.NotNull(_store.TryGetPath(pinnedOldId));
        Assert.Null(_store.TryGetPath(expiredId));
        Assert.Null(_store.TryGetPath(oldestRecentId));
        Assert.NotNull(_store.TryGetPath(midRecentId));
        Assert.NotNull(_store.TryGetPath(newestRecentId));
    }

    [Fact]
    public void Delete_RemovesStoredFile()
    {
        var mediaId = Guid.NewGuid().ToString();
        _store.Save(mediaId, "image/webp", [10, 20, 30, 40]);

        Assert.True(_store.Delete(mediaId));
        Assert.False(_store.Delete(mediaId));
        Assert.Null(_store.TryGetPath(mediaId));
    }
}
