using System.Net;
using System.Text;
using System.Text.Json;
using ClipBridge.Core;
using Microsoft.Data.Sqlite;

namespace ClipBridge.Core.Tests;

public sealed class SyncEngineTests : IDisposable
{
    private const string LaptopId = "laptop-uuid-1";
    private const string PhoneId = "phone-uuid-1";

    private readonly string _tempDir;
    private readonly string _secretBase64;
    private long _nowMs = 1_735_000_000_000;

    public SyncEngineTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"clipbridge-sync-tests-{Guid.NewGuid():N}");
        Directory.CreateDirectory(_tempDir);
        _secretBase64 = PairingAuth.GenerateSecretBase64();
    }

    public void Dispose()
    {
        SqliteConnection.ClearAllPools();
        if (Directory.Exists(_tempDir))
        {
            Directory.Delete(_tempDir, recursive: true);
        }
    }

    private (SyncEngine Engine, HistoryStore Store, EchoSuppressor Suppressor, DiagnosticLog Log) CreateHarness(string dbName = "history.db")
    {
        var store = new HistoryStore(Path.Combine(_tempDir, dbName));
        store.Initialize();
        var suppressor = new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000);
        var log = new DiagnosticLog(Path.Combine(_tempDir, "clipbridge.log"), maxLines: 5);
        var engine = new SyncEngine(LaptopId, _secretBase64, store, suppressor, () => _nowMs, log);
        return (engine, store, suppressor, log);
    }

    private string BuildHelloJson(
        string nonce,
        string? authProofOverride = null,
        long? timestampMsOverride = null,
        int version = 1,
        Dictionary<string, long>? lastSeenByPeer = null,
        long? lastClearedBeforeMs = null,
        string deviceId = PhoneId)
    {
        var ts = timestampMsOverride ?? _nowMs;
        var proof = authProofOverride ?? PairingAuth.ComputeHmacHex(_secretBase64, deviceId, ts, nonce);
        var payload = new Dictionary<string, object?>
        {
            ["v"] = version,
            ["type"] = "hello",
            ["device_id"] = deviceId,
            ["device_name"] = "Motorola Edge 50 Neo",
            ["timestamp_ms"] = ts,
            ["nonce"] = nonce,
            ["auth_proof"] = proof
        };

        if (lastSeenByPeer is not null)
        {
            payload["last_seen_seq_by_peer"] = lastSeenByPeer;
        }

        if (lastClearedBeforeMs.HasValue)
        {
            payload["last_cleared_before_ms"] = lastClearedBeforeMs.Value;
        }

        return JsonSerializer.Serialize(payload);
    }

    private static string BuildClipPushJson(
        string id,
        string originDeviceId,
        long? seq,
        string contentType,
        bool persistInHistory,
        string text,
        long createdAtMs,
        int version = 1)
    {
        var normalized = TextClassifier.NormalizeNewlines(text);
        var payload = new Dictionary<string, object?>
        {
            ["v"] = version,
            ["type"] = "clip_push",
            ["id"] = id,
            ["seq"] = seq,
            ["origin_device_id"] = originDeviceId,
            ["content_type"] = contentType,
            ["persist_in_history"] = persistInHistory,
            ["text"] = text,
            ["content_hash"] = TextClassifier.ComputeHash(normalized),
            ["created_at_ms"] = createdAtMs
        };

        return JsonSerializer.Serialize(payload);
    }

    private static JsonDocument Parse(string json) => JsonDocument.Parse(json);

    [Fact]
    public async Task ChallengeAndHello_SendsHelloAckAndCatchUp_WithoutApplyingClipboard()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        // Seed 2 persisted laptop items, 1 phone item, and confirm seq tracking.
        var seq1 = store.AllocateNextSeq(LaptopId);
        store.UpsertItem(new ClipItem("l-1", LaptopId, seq1, ContentType.Text, "already synced", TextClassifier.ComputeHash("already synced"), _nowMs - 5000, false, false, null, _nowMs - 5000));
        var seq2 = store.AllocateNextSeq(LaptopId);
        store.UpsertItem(new ClipItem("l-2", LaptopId, seq2, ContentType.Url, "https://example.com", TextClassifier.ComputeHash("https://example.com"), _nowMs - 4000, true, false, null, _nowMs - 4000));
        store.AdvanceAckedSeq(PhoneId, 17);

        var applied = new List<(string Text, bool IsLive)>();
        engine.RemoteClipboardApplyRequested += (text, isLive) => applied.Add((text, isLive));

        var challengeJson = engine.CreateChallenge(out var nonce);
        using (var challengeDoc = Parse(challengeJson))
        {
            Assert.Equal(1, challengeDoc.RootElement.GetProperty("v").GetInt32());
            Assert.Equal("challenge", challengeDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal(nonce, challengeDoc.RootElement.GetProperty("nonce").GetString());
            Assert.Equal(_nowMs, challengeDoc.RootElement.GetProperty("server_time_ms").GetInt64());
        }

        var sent = new List<string>();
        var helloJson = BuildHelloJson(
            nonce,
            lastSeenByPeer: new Dictionary<string, long> { [LaptopId] = 1 });

        await engine.HandleIncomingMessage(helloJson, msg =>
        {
            sent.Add(msg);
            return Task.CompletedTask;
        });

        Assert.Empty(applied);
        Assert.Equal(2, sent.Count);

        using var ackDoc = Parse(sent[0]);
        Assert.Equal(1, ackDoc.RootElement.GetProperty("v").GetInt32());
        Assert.Equal("hello_ack", ackDoc.RootElement.GetProperty("type").GetString());
        Assert.Equal(LaptopId, ackDoc.RootElement.GetProperty("device_id").GetString());
        Assert.Equal(0, ackDoc.RootElement.GetProperty("last_cleared_before_ms").GetInt64());
        Assert.Equal(17, ackDoc.RootElement.GetProperty("last_seen_seq_by_peer").GetProperty(PhoneId).GetInt64());

        using var batchDoc = Parse(sent[1]);
        Assert.Equal("history_batch", batchDoc.RootElement.GetProperty("type").GetString());
        var items = batchDoc.RootElement.GetProperty("items");
        Assert.Equal(1, items.GetArrayLength());
        Assert.Equal("l-2", items[0].GetProperty("id").GetString());
        Assert.Equal("https://example.com", items[0].GetProperty("text").GetString());
        Assert.True(items[0].GetProperty("is_pinned").GetBoolean());
    }

    [Fact]
    public async Task HistoryBatch_MergesIdempotently_RespectsWatermark_AcksHighestSeq_NeverAppliesClipboard()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        store.ApplyClearUnpinned(_nowMs - 2000, LaptopId);

        var applied = new List<string>();
        var historyChangedCount = 0;
        engine.RemoteClipboardApplyRequested += (text, _) => applied.Add(text);
        engine.HistoryChanged += () => historyChangedCount++;

        var batchJson = JsonSerializer.Serialize(new
        {
            v = 1,
            type = "history_batch",
            items = new object[]
            {
                new
                {
                    id = "p-old",
                    origin_device_id = PhoneId,
                    seq = 5,
                    content_type = "text",
                    text = "cleared old",
                    content_hash = TextClassifier.ComputeHash("cleared old"),
                    created_at_ms = _nowMs - 3000,
                    is_pinned = false
                },
                new
                {
                    id = "p-pinned",
                    origin_device_id = PhoneId,
                    seq = 6,
                    content_type = "url",
                    text = "https://pinned.example",
                    content_hash = TextClassifier.ComputeHash("https://pinned.example"),
                    created_at_ms = _nowMs - 3000,
                    is_pinned = true
                },
                new
                {
                    id = "p-new",
                    origin_device_id = PhoneId,
                    seq = 7,
                    content_type = "text",
                    text = "fresh from phone",
                    content_hash = TextClassifier.ComputeHash("fresh from phone"),
                    created_at_ms = _nowMs - 1000,
                    is_pinned = false
                },
                new
                {
                    id = "p-otp-sneaky",
                    origin_device_id = PhoneId,
                    seq = 8,
                    content_type = "otp",
                    text = "123456",
                    content_hash = TextClassifier.ComputeHash("123456"),
                    created_at_ms = _nowMs - 500,
                    is_pinned = false
                }
            }
        });

        var sent = new List<string>();
        await engine.HandleIncomingMessage(batchJson, msg =>
        {
            sent.Add(msg);
            return Task.CompletedTask;
        });

        Assert.Empty(applied);
        Assert.Equal(1, historyChangedCount);
        Assert.Single(sent);

        using var ackDoc = Parse(sent[0]);
        Assert.Equal("ack", ackDoc.RootElement.GetProperty("type").GetString());
        Assert.Equal("p-new", ackDoc.RootElement.GetProperty("id").GetString());
        Assert.Equal(PhoneId, ackDoc.RootElement.GetProperty("origin_device_id").GetString());
        Assert.Equal(7, ackDoc.RootElement.GetProperty("seq").GetInt64());
        Assert.Equal(7, store.GetLastAckedSeq(PhoneId));

        var all = store.Search(string.Empty, HistoryFilter.All);
        Assert.Equal(2, all.Count);
        Assert.Contains(all, i => i.Id == "p-new");
        Assert.Contains(all, i => i.Id == "p-pinned" && i.IsPinned);
        Assert.DoesNotContain(all, i => i.Id == "p-old");
        Assert.DoesNotContain(all, i => i.Text == "123456");
    }

    [Fact]
    public async Task LiveClipPush_Persisted_SavesEmitsAckAppliesClipboardAndSuppressesEcho()
    {
        var (engine, store, suppressor, _) = CreateHarness();
        using var _ = store;

        var applied = new List<(string Text, bool IsLive)>();
        var historyChangedCount = 0;
        engine.RemoteClipboardApplyRequested += (text, isLive) => applied.Add((text, isLive));
        engine.HistoryChanged += () => historyChangedCount++;

        var sent = new List<string>();
        var pushJson = BuildClipPushJson(
            "p-10",
            PhoneId,
            seq: 10,
            contentType: "text",
            persistInHistory: true,
            text: "line1\r\nline2",
            createdAtMs: _nowMs);

        await engine.HandleIncomingMessage(pushJson, msg =>
        {
            sent.Add(msg);
            return Task.CompletedTask;
        });

        Assert.Single(applied);
        Assert.Equal(("line1\nline2", true), applied[0]);
        Assert.Equal(1, historyChangedCount);
        Assert.True(suppressor.ShouldIgnoreLocalChange(TextClassifier.ComputeHash("line1\nline2")));

        Assert.Single(sent);
        using (var ackDoc = Parse(sent[0]))
        {
            Assert.Equal("ack", ackDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal("p-10", ackDoc.RootElement.GetProperty("id").GetString());
            Assert.Equal(PhoneId, ackDoc.RootElement.GetProperty("origin_device_id").GetString());
            Assert.Equal(10, ackDoc.RootElement.GetProperty("seq").GetInt64());
        }

        var rows = store.Search(string.Empty, HistoryFilter.All);
        Assert.Single(rows);
        Assert.Equal("line1\nline2", rows[0].Text);

        // Replaying the exact same id & seq sends ack again, does NOT duplicate DB row, and does NOT re-apply clipboard.
        sent.Clear();
        await engine.HandleIncomingMessage(pushJson, msg =>
        {
            sent.Add(msg);
            return Task.CompletedTask;
        });

        Assert.Single(applied);
        Assert.Equal(1, historyChangedCount);
        Assert.Single(store.Search(string.Empty, HistoryFilter.All));
        Assert.Single(sent);
        using (var replayAck = Parse(sent[0]))
        {
            Assert.Equal("ack", replayAck.RootElement.GetProperty("type").GetString());
            Assert.Equal(10, replayAck.RootElement.GetProperty("seq").GetInt64());
        }
    }

    [Fact]
    public async Task LiveClipPush_TopItemHashDedupWithNewIdAndSeq_StillAppliesClipboard()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        var applied = new List<string>();
        engine.RemoteClipboardApplyRequested += (text, _) => applied.Add(text);

        Task NoOpSend(string _) => Task.CompletedTask;

        await engine.HandleIncomingMessage(
            BuildClipPushJson("p-1", PhoneId, 1, "text", true, "same text", _nowMs),
            NoOpSend);
        await engine.HandleIncomingMessage(
            BuildClipPushJson("p-2", PhoneId, 2, "text", true, "same text", _nowMs + 5000),
            NoOpSend);

        Assert.Equal(2, applied.Count);
        Assert.Single(store.Search(string.Empty, HistoryFilter.All));
        Assert.Equal(2, store.GetLastAckedSeq(PhoneId));
    }

    [Fact]
    public async Task RapidOtpThenText_BothApplyInOrder_OnlyTextPersistedAndInCatchUp()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        var applied = new List<(string Text, bool IsLive)>();
        engine.RemoteClipboardApplyRequested += (text, isLive) => applied.Add((text, isLive));

        var sent = new List<string>();
        Task CaptureSend(string msg)
        {
            sent.Add(msg);
            return Task.CompletedTask;
        }

        // Incoming phone OTP followed 200 ms later by regular text.
        await engine.HandleIncomingMessage(
            BuildClipPushJson("otp-1", PhoneId, seq: null, "otp", persistInHistory: false, "482910", _nowMs),
            CaptureSend);

        Assert.Empty(sent); // OTPs do not emit persistence ack.
        _nowMs += 200;

        await engine.HandleIncomingMessage(
            BuildClipPushJson("txt-1", PhoneId, seq: 1, "text", persistInHistory: true, "hello", _nowMs),
            CaptureSend);

        Assert.Equal(new[] { ("482910", true), ("hello", true) }, applied);
        Assert.Single(sent); // Only "hello" acked.

        var stored = store.Search(string.Empty, HistoryFilter.All);
        Assert.Single(stored);
        Assert.Equal("hello", stored[0].Text);

        // Outgoing local OTP followed by local text.
        var outbound = new List<string>();
        engine.SetActiveSender(msg =>
        {
            outbound.Add(msg);
            return Task.CompletedTask;
        });

        engine.HandleLocalClipboardText("991122");
        _nowMs += 200;
        engine.HandleLocalClipboardText("world");

        Assert.Equal(2, outbound.Count);
        using (var otpDoc = Parse(outbound[0]))
        {
            Assert.Equal("otp", otpDoc.RootElement.GetProperty("content_type").GetString());
            Assert.False(otpDoc.RootElement.GetProperty("persist_in_history").GetBoolean());
            Assert.Equal(JsonValueKind.Null, otpDoc.RootElement.GetProperty("seq").ValueKind);
        }

        using (var worldDoc = Parse(outbound[1]))
        {
            Assert.Equal("text", worldDoc.RootElement.GetProperty("content_type").GetString());
            Assert.True(worldDoc.RootElement.GetProperty("persist_in_history").GetBoolean());
            Assert.Equal(1, worldDoc.RootElement.GetProperty("seq").GetInt64());
        }

        var catchUp = engine.BuildCatchUpMessages(PhoneId, peerLastAckedSeq: 0, peerClearedBeforeMs: 0);
        Assert.Single(catchUp);
        using var batchDoc = Parse(catchUp[0]);
        var batchItems = batchDoc.RootElement.GetProperty("items");
        Assert.Equal(1, batchItems.GetArrayLength());
        Assert.Equal("world", batchItems[0].GetProperty("text").GetString());
    }

    [Fact]
    public async Task Paused_IgnoresLocalCapture_SuppressesLiveApply_AllowsHistoryPersistenceAndCatchUp()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        var outbound = new List<string>();
        engine.SetActiveSender(msg =>
        {
            outbound.Add(msg);
            return Task.CompletedTask;
        });

        var statuses = new List<ConnectionStatus>();
        engine.StatusChanged += (status, _) => statuses.Add(status);

        var applied = new List<string>();
        engine.RemoteClipboardApplyRequested += (text, _) => applied.Add(text);

        engine.SetConnectionStatus(ConnectionStatus.Connected, "Connected");
        engine.IsPaused = true;

        Assert.Contains(ConnectionStatus.Paused, statuses);

        // Local capture ignored (neither saved nor sent).
        engine.HandleLocalClipboardText("should not sync");
        Assert.Empty(outbound);
        Assert.Empty(store.Search(string.Empty, HistoryFilter.All));

        // Live persisted incoming item saved to history and acked, without overwriting OS clipboard.
        var replies = new List<string>();
        await engine.HandleIncomingMessage(
            BuildClipPushJson("p-paused", PhoneId, 5, "text", true, "saved while paused", _nowMs),
            msg =>
            {
                replies.Add(msg);
                return Task.CompletedTask;
            });

        Assert.Empty(applied);
        Assert.Single(replies);
        Assert.Single(store.Search(string.Empty, HistoryFilter.All));

        // Live OTP incoming while paused neither saved nor applied.
        replies.Clear();
        await engine.HandleIncomingMessage(
            BuildClipPushJson("p-otp", PhoneId, null, "otp", false, "112233", _nowMs + 100),
            msg =>
            {
                replies.Add(msg);
                return Task.CompletedTask;
            });
        Assert.Empty(applied);
        Assert.Empty(replies);

        // Resume restores underlying Connected status and allows backlog catch-up.
        engine.IsPaused = false;
        Assert.Equal(ConnectionStatus.Connected, statuses[^1]);
        Assert.Empty(applied);
    }

    [Fact]
    public async Task ClearUnpinnedPinAndDelete_PersistLocallyAndEmitWireMessagesAndCatchUp()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        var sent = new List<string>();
        engine.SetActiveSender(msg =>
        {
            sent.Add(msg);
            return Task.CompletedTask;
        });

        engine.HandleLocalClipboardText("keep me");
        _nowMs += 100;
        engine.HandleLocalClipboardText("clear me");
        _nowMs += 100;
        engine.HandleLocalClipboardText("delete me");

        var items = store.Search(string.Empty, HistoryFilter.All);
        var keep = items.Single(i => i.Text == "keep me");
        var del = items.Single(i => i.Text == "delete me");

        sent.Clear();
        _nowMs += 100;
        await engine.PinItemAsync(keep.Id, true);
        _nowMs += 100;
        await engine.DeleteItemAsync(del.Id);
        _nowMs += 100;
        await engine.ClearUnpinnedAsync();

        Assert.Equal(3, sent.Count);
        using (var pinDoc = Parse(sent[0]))
        {
            Assert.Equal("item_pin", pinDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal(keep.Id, pinDoc.RootElement.GetProperty("id").GetString());
            Assert.True(pinDoc.RootElement.GetProperty("is_pinned").GetBoolean());
        }

        using (var delDoc = Parse(sent[1]))
        {
            Assert.Equal("item_delete", delDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal(del.Id, delDoc.RootElement.GetProperty("id").GetString());
        }

        using (var clearDoc = Parse(sent[2]))
        {
            Assert.Equal("clear_unpinned", clearDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal(_nowMs, clearDoc.RootElement.GetProperty("cleared_before_ms").GetInt64());
        }

        var remaining = store.Search(string.Empty, HistoryFilter.All);
        Assert.Single(remaining);
        Assert.Equal("keep me", remaining[0].Text);

        // Offline peer with old watermark and already-acked seqs receives clear_unpinned + item_pin + item_delete.
        var catchUp = engine.BuildCatchUpMessages(PhoneId, peerLastAckedSeq: 3, peerClearedBeforeMs: 0);
        Assert.Contains(catchUp, m => Parse(m).RootElement.GetProperty("type").GetString() == "clear_unpinned");
        Assert.Contains(catchUp, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_pin");
        Assert.Contains(catchUp, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_delete");
    }

    [Fact]
    public void HandleLocalClipboardText_TooLarge_RaisesNoticeAndSkipsStoreAndSend()
    {
        var (engine, store, _, log) = CreateHarness();
        using var _ = store;

        var notices = new List<string>();
        var sent = new List<string>();
        engine.NoticeRaised += msg => notices.Add(msg);
        engine.SetActiveSender(msg =>
        {
            sent.Add(msg);
            return Task.CompletedTask;
        });

        var oversized = new string('a', TextClassifier.MaxBytes + 1);
        engine.HandleLocalClipboardText(oversized);

        Assert.Single(notices);
        Assert.Empty(sent);
        Assert.Empty(store.Search(string.Empty, HistoryFilter.All));
        Assert.Contains(log.GetRecentLines(), l => l.Contains("WARN", StringComparison.Ordinal));
    }

    [Fact]
    public async Task IncomingProtocolErrors_ThrowExpectedCloseCodes_AndUnknownContentTypeIsIgnored()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        Task NoOp(string _) => Task.CompletedTask;

        // Non-hello before authentication.
        engine.CreateChallenge(out var initialNonce);
        var nonHelloEx = await Assert.ThrowsAsync<ProtocolViolationException>(() =>
            engine.HandleIncomingMessage(BuildClipPushJson("x", PhoneId, 1, "text", true, "hi", _nowMs), NoOp));
        Assert.Equal(4004, nonHelloEx.CloseCode);

        // Wrong version.
        var verEx = await Assert.ThrowsAsync<ProtocolViolationException>(() =>
            engine.HandleIncomingMessage("""{"v":2,"type":"hello"}""", NoOp));
        Assert.Equal(4002, verEx.CloseCode);

        // Bad HMAC (consumes pending challenge nonce).
        var badAuthEx = await Assert.ThrowsAsync<ProtocolViolationException>(() =>
            engine.HandleIncomingMessage(BuildHelloJson(initialNonce, authProofOverride: "deadbeef"), NoOp));
        Assert.Equal(4001, badAuthEx.CloseCode);

        // Malformed JSON.
        var malformedEx = await Assert.ThrowsAsync<ProtocolViolationException>(() =>
            engine.HandleIncomingMessage("{not-json", NoOp));
        Assert.Equal(4004, malformedEx.CloseCode);

        // Oversized text inside clip_push.
        var bigText = new string('b', TextClassifier.MaxBytes + 1);
        var bigEx = await Assert.ThrowsAsync<ProtocolViolationException>(() =>
            engine.HandleIncomingMessage(BuildClipPushJson("big", PhoneId, 1, "text", true, bigText, _nowMs), NoOp));
        Assert.Equal(4003, bigEx.CloseCode);

        // Unknown future content_type is safely ignored without throwing.
        await engine.HandleIncomingMessage(
            BuildClipPushJson("vid-1", PhoneId, 99, "future_video", true, "placeholder", _nowMs),
            NoOp);
        Assert.Empty(store.Search(string.Empty, HistoryFilter.All));
    }

    [Fact]
    public async Task LocalAndRemoteImage_SyncsMetadata_DeletesUnreferencedMedia_AndRespectsReplay()
    {
        var mediaDir = Path.Combine(_tempDir, "engine-media");
        var mediaStore = new LocalMediaStore(mediaDir);
        var (engine, store, _, _) = CreateHarness("img-sync.db");
        using var _ = store;

        var imgSuppressor = new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000);
        var imgEngine = new SyncEngine(LaptopId, _secretBase64, store, imgSuppressor, () => _nowMs, mediaStore: mediaStore);

        var outbound = new List<string>();
        imgEngine.SetActiveSender(msg =>
        {
            outbound.Add(msg);
            return Task.CompletedTask;
        });

        var appliedImages = new List<ClipItem>();
        imgEngine.RemoteImageApplyRequested += (item, _) => appliedImages.Add(item);

        // 1. Local image copy saves file + metadata + sends WS clip_push without base64.
        var pngBytes = Encoding.UTF8.GetBytes("synthetic-png-payload");
        imgEngine.HandleLocalClipboardImage(pngBytes, "image/png", 800, 600);

        Assert.Single(outbound);
        string localMediaId;
        using (var pushDoc = Parse(outbound[0]))
        {
            var root = pushDoc.RootElement;
            Assert.Equal("image", root.GetProperty("content_type").GetString());
            Assert.Equal(string.Empty, root.GetProperty("text").GetString());
            Assert.True(root.GetProperty("persist_in_history").GetBoolean());
            Assert.Equal("image/png", root.GetProperty("mime_type").GetString());
            Assert.Equal(pngBytes.LongLength, root.GetProperty("byte_size").GetInt64());
            Assert.Equal(800, root.GetProperty("width").GetInt32());
            Assert.Equal(600, root.GetProperty("height").GetInt32());
            Assert.Equal(LocalMediaStore.ComputeHashHex(pngBytes), root.GetProperty("content_hash").GetString());
            localMediaId = root.GetProperty("media_id").GetString()!;
        }

        Assert.NotNull(mediaStore.TryGetPath(localMediaId));

        // Deleting local image removes unreferenced media file.
        var storedLocal = store.Search(string.Empty, HistoryFilter.Images).Single();
        await imgEngine.DeleteItemAsync(storedLocal.Id);
        Assert.Null(mediaStore.TryGetPath(localMediaId));

        // 2. Remote image clip_push applies once, acks on replay without re-applying.
        var remoteBytes = Encoding.UTF8.GetBytes("remote-phone-image");
        var remoteMediaId = Guid.NewGuid().ToString();
        var remoteHash = LocalMediaStore.ComputeHashHex(remoteBytes);
        mediaStore.Save(remoteMediaId, "image/jpeg", remoteBytes, remoteHash);

        var inboundPush = JsonSerializer.Serialize(new
        {
            v = 1,
            type = "clip_push",
            id = "p-img-1",
            seq = 1,
            origin_device_id = PhoneId,
            content_type = "image",
            persist_in_history = true,
            text = string.Empty,
            media_id = remoteMediaId,
            mime_type = "image/jpeg",
            byte_size = remoteBytes.LongLength,
            width = 1080,
            height = 2400,
            content_hash = remoteHash,
            created_at_ms = _nowMs + 100
        });

        var replies = new List<string>();
        await imgEngine.HandleIncomingMessage(inboundPush, msg =>
        {
            replies.Add(msg);
            return Task.CompletedTask;
        });
        await imgEngine.HandleIncomingMessage(inboundPush, msg =>
        {
            replies.Add(msg);
            return Task.CompletedTask;
        });

        Assert.Single(appliedImages);
        Assert.Equal(remoteMediaId, appliedImages[0].MediaId);
        Assert.Equal(2, replies.Count);
        Assert.Equal("ack", Parse(replies[0]).RootElement.GetProperty("type").GetString());
        Assert.Equal("ack", Parse(replies[1]).RootElement.GetProperty("type").GetString());
    }

    [Theory]
    [InlineData("100.64.0.1", true)]
    [InlineData("100.127.255.254", true)]
    [InlineData("100.63.255.255", false)]
    [InlineData("100.128.0.0", false)]
    [InlineData("192.168.1.5", false)]
    [InlineData("0.0.0.0", false)]
    [InlineData("127.0.0.1", false)]
    [InlineData("::1", false)]
    public void TailscaleDetector_IsTailscaleAddress_ValidatesCgnatRange(string ipText, bool expected)
    {
        var ip = IPAddress.Parse(ipText);
        Assert.Equal(expected, TailscaleDetector.IsTailscaleAddress(ip));
    }

    [Fact]
    public void DiagnosticLog_CapsRingBufferAndPersistsToFile()
    {
        var logPath = Path.Combine(_tempDir, "diag.log");
        var log = new DiagnosticLog(logPath, maxLines: 3);

        log.Info("one");
        log.Warn("two");
        log.Error("three");
        log.Info("four");

        var recent = log.GetRecentLines();
        Assert.Equal(3, recent.Count);
        Assert.Contains("two", recent[0]);
        Assert.Contains("three", recent[1]);
        Assert.Contains("four", recent[2]);
        Assert.True(File.Exists(logPath));
        Assert.Contains("four", File.ReadAllText(logPath));
    }

    [Fact]
    public async Task LiveClipPush_ReplayOfDedupedPush_AcksWithoutReapplyingClipboard()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        var applied = new List<string>();
        var historyChanged = 0;
        engine.RemoteClipboardApplyRequested += (text, _) => applied.Add(text);
        engine.HistoryChanged += () => historyChanged++;

        var replies = new List<string>();
        Task CaptureSend(string msg)
        {
            replies.Add(msg);
            return Task.CompletedTask;
        }

        var push1 = BuildClipPushJson("p-1", PhoneId, 1, "text", true, "same text", _nowMs);
        var push2 = BuildClipPushJson("p-2", PhoneId, 2, "text", true, "same text", _nowMs + 1000);

        await engine.HandleIncomingMessage(push1, CaptureSend);
        await engine.HandleIncomingMessage(push2, CaptureSend);
        Assert.Equal(2, applied.Count);
        Assert.Equal(2, historyChanged);

        // Replaying p-2 (which top-item deduped into p-1) must ack without re-applying clipboard.
        replies.Clear();
        await engine.HandleIncomingMessage(push2, CaptureSend);

        Assert.Equal(2, applied.Count);
        Assert.Equal(2, historyChanged);
        Assert.Single(replies);
        using var ackDoc = Parse(replies[0]);
        Assert.Equal("ack", ackDoc.RootElement.GetProperty("type").GetString());
        Assert.Equal("p-2", ackDoc.RootElement.GetProperty("id").GetString());
        Assert.Equal(2, ackDoc.RootElement.GetProperty("seq").GetInt64());
        Assert.Single(store.Search(string.Empty, HistoryFilter.All));
    }

    [Fact]
    public void BuildCatchUpMessages_HeavilyEscapedHistoryBatch_SplitsBelowMaxFrameBytes()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        // Each item is ~220 KB raw quotes, which expands to ~440 KB once JSON-escaped.
        // Putting 2 or 3 together would exceed 768 KiB (and 3 exceeds 1 MiB).
        for (var i = 1; i <= 3; i++)
        {
            var payload = new string('"', 220_000) + i;
            var seq = store.AllocateNextSeq(LaptopId);
            store.UpsertItem(new ClipItem(
                $"esc-{i}",
                LaptopId,
                seq,
                ContentType.Text,
                payload,
                TextClassifier.ComputeHash(payload),
                _nowMs + i,
                IsPinned: false,
                IsDeleted: false,
                DeletedAtMs: null,
                UpdatedAtMs: _nowMs + i));
        }

        var catchUp = engine.BuildCatchUpMessages(PhoneId, peerLastAckedSeq: 0, peerClearedBeforeMs: 0);
        Assert.Equal(3, catchUp.Count);
        foreach (var msg in catchUp)
        {
            Assert.True(Encoding.UTF8.GetByteCount(msg) < ClipBridgeWsServer.MaxFrameBytes);
            using var doc = Parse(msg);
            Assert.Equal("history_batch", doc.RootElement.GetProperty("type").GetString());
            Assert.Equal(1, doc.RootElement.GetProperty("items").GetArrayLength());
        }
    }

    [Fact]
    public async Task ReconnectWithNoNewMetadataChanges_DoesNotReEmitOldPinOrDelete_AndNewMutationStillSyncs()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        engine.HandleLocalClipboardText("item-a");
        _nowMs += 100;
        engine.HandleLocalClipboardText("item-b");

        var items = store.Search(string.Empty, HistoryFilter.All);
        var itemA = items.Single(i => i.Text == "item-a");
        var itemB = items.Single(i => i.Text == "item-b");

        _nowMs += 100;
        await engine.PinItemAsync(itemA.Id, true);
        _nowMs += 100;
        await engine.DeleteItemAsync(itemB.Id);

        // First reconnect delivers item_pin and item_delete.
        var firstSent = new List<string>();
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, PeerLastAckedSeq: 2, PeerClearedBeforeMs: 0),
            msg => { firstSent.Add(msg); return Task.CompletedTask; });

        Assert.Contains(firstSent, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_pin");
        Assert.Contains(firstSent, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_delete");

        // Second reconnect with no new metadata changes must not re-emit old pin/delete.
        var secondSent = new List<string>();
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, PeerLastAckedSeq: 2, PeerClearedBeforeMs: 0),
            msg => { secondSent.Add(msg); return Task.CompletedTask; });

        Assert.DoesNotContain(secondSent, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_pin");
        Assert.DoesNotContain(secondSent, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_delete");

        // A later offline mutation IS emitted on the next reconnect.
        engine.DeactivatePeer(msg => Task.CompletedTask, ConnectionStatus.Reconnecting, "Disconnected");
        engine.SetActiveSender(null);
        _nowMs += 100;
        await engine.PinItemAsync(itemA.Id, false);

        var thirdSent = new List<string>();
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, PeerLastAckedSeq: 2, PeerClearedBeforeMs: 0),
            msg => { thirdSent.Add(msg); return Task.CompletedTask; });

        var newPin = thirdSent
            .Select(m => Parse(m).RootElement.Clone())
            .Single(e => e.GetProperty("type").GetString() == "item_pin");
        Assert.False(newPin.GetProperty("is_pinned").GetBoolean());
    }

    [Fact]
    public async Task Mutations_WhenSenderThrows_PersistLocallyWithoutThrowing()
    {
        var (engine, store, _, log) = CreateHarness();
        using var _ = store;

        engine.HandleLocalClipboardText("keep");
        _nowMs += 100;
        engine.HandleLocalClipboardText("remove-me");

        var items = store.Search(string.Empty, HistoryFilter.All);
        var keep = items.Single(i => i.Text == "keep");
        var remove = items.Single(i => i.Text == "remove-me");

        engine.SetActiveSender(_ => Task.FromException(new InvalidOperationException("socket dropped")));

        _nowMs += 100;
        await engine.PinItemAsync(keep.Id, true);
        _nowMs += 100;
        await engine.DeleteItemAsync(remove.Id);
        _nowMs += 100;
        await engine.ClearUnpinnedAsync();

        var remaining = store.Search(string.Empty, HistoryFilter.All);
        Assert.Single(remaining);
        Assert.Equal(keep.Id, remaining[0].Id);
        Assert.True(remaining[0].IsPinned);
        Assert.Contains(log.GetRecentLines(), l => l.Contains("WARN", StringComparison.Ordinal));
    }

    [Fact]
    public async Task ActivateAuthenticatedPeerAsync_StaleSessionEpoch_DoesNotOverwriteActiveSender()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        var epoch1 = engine.AdvanceSessionEpoch();
        var epoch2 = engine.AdvanceSessionEpoch();

        var sent1 = new List<string>();
        var sent2 = new List<string>();

        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, 0, 0),
            msg => { sent2.Add(msg); return Task.CompletedTask; },
            epoch2);

        // Stale epoch 1 must be ignored completely.
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, 0, 0),
            msg => { sent1.Add(msg); return Task.CompletedTask; },
            epoch1);

        Assert.NotEmpty(sent2);
        Assert.Empty(sent1);

        engine.HandleLocalClipboardText("goes to epoch 2");
        Assert.Contains(sent2, m => m.Contains("goes to epoch 2", StringComparison.Ordinal));
        Assert.Empty(sent1);
    }

    [Fact]
    public async Task Mutations_WhenSenderCancelsOrDisposes_DoNotAdvanceMetadataCursor_AndNextReconnectEmitsThem()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        engine.HandleLocalClipboardText("pin-target");
        _nowMs += 100;
        engine.HandleLocalClipboardText("del-target");

        var items = store.Search(string.Empty, HistoryFilter.All);
        var pinTarget = items.Single(i => i.Text == "pin-target");
        var delTarget = items.Single(i => i.Text == "del-target");

        // Authenticate first so _connectedPeerDeviceId is set and _catchUpCompleted is true.
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, PeerLastAckedSeq: 2, PeerClearedBeforeMs: 0),
            _ => Task.CompletedTask);

        // Replace sender with one that fails with OperationCanceledException / ObjectDisposedException (dropped send).
        var call = 0;
        engine.SetActiveSender(_ => ++call == 1
            ? Task.FromException(new OperationCanceledException("Peer session closed before send."))
            : Task.FromException(new ObjectDisposedException("PeerSession", "Peer session is closing or closed.")));

        _nowMs += 100;
        await engine.PinItemAsync(pinTarget.Id, true);
        _nowMs += 100;
        await engine.DeleteItemAsync(delTarget.Id);

        // Neither mutation may have advanced _lastSentMetadataByPeer; next reconnect must emit both.
        var catchUp = engine.BuildCatchUpMessages(PhoneId, peerLastAckedSeq: 2, peerClearedBeforeMs: 0);
        Assert.Contains(catchUp, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_pin" &&
                                      Parse(m).RootElement.GetProperty("id").GetString() == pinTarget.Id);
        Assert.Contains(catchUp, m => Parse(m).RootElement.GetProperty("type").GetString() == "item_delete" &&
                                      Parse(m).RootElement.GetProperty("id").GetString() == delTarget.Id);
    }

    [Fact]
    public async Task ActivateAuthenticatedPeerAsync_EpochInvalidatedMidCatchUp_DoesNotAdvanceMetadataCursor()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        engine.HandleLocalClipboardText("a");
        _nowMs += 100;
        engine.HandleLocalClipboardText("b");

        var items = store.Search(string.Empty, HistoryFilter.All);
        _nowMs += 100;
        await engine.PinItemAsync(items[0].Id, true);
        _nowMs += 100;
        await engine.PinItemAsync(items[1].Id, true);

        var epoch1 = engine.AdvanceSessionEpoch();
        var count = 0;
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, PeerLastAckedSeq: 2, PeerClearedBeforeMs: 0),
            _ =>
            {
                // Supersede epoch right after hello_ack + first item_pin so catch-up aborts before completion.
                if (++count == 2)
                {
                    engine.AdvanceSessionEpoch();
                }

                return Task.CompletedTask;
            },
            epoch1);

        var catchUp = engine.BuildCatchUpMessages(PhoneId, peerLastAckedSeq: 2, peerClearedBeforeMs: 0);
        var pinIds = catchUp
            .Select(m => Parse(m).RootElement.Clone())
            .Where(e => e.GetProperty("type").GetString() == "item_pin")
            .Select(e => e.GetProperty("id").GetString())
            .ToHashSet();

        Assert.Contains(items[0].Id, pinIds);
        Assert.Contains(items[1].Id, pinIds);
    }

    [Fact]
    public async Task MetadataCursor_SameMillisecondTie_EmitsSecondOfflineEditWithoutReEmittingFirst()
    {
        var (engine, store, _, _) = CreateHarness();
        using var _ = store;

        engine.HandleLocalClipboardText("first");
        _nowMs += 100;
        engine.HandleLocalClipboardText("second");

        var items = store.Search(string.Empty, HistoryFilter.All);
        var first = items.Single(i => i.Text == "first");
        var second = items.Single(i => i.Text == "second");

        // Pin first at tieMs and deliver on reconnect.
        _nowMs += 100;
        var tieMs = _nowMs;
        await engine.PinItemAsync(first.Id, true);

        var sent1 = new List<string>();
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, PeerLastAckedSeq: 2, PeerClearedBeforeMs: 0),
            msg => { sent1.Add(msg); return Task.CompletedTask; });
        Assert.Contains(sent1, m => m.Contains(first.Id, StringComparison.Ordinal));

        // Edit second offline at the EXACT SAME timestamp tieMs.
        engine.SetActiveSender(null);
        Assert.Equal(tieMs, _nowMs);
        await engine.PinItemAsync(second.Id, true);

        var sent2 = new List<string>();
        await engine.ActivateAuthenticatedPeerAsync(
            new HelloInfo(PhoneId, PeerLastAckedSeq: 2, PeerClearedBeforeMs: 0),
            msg => { sent2.Add(msg); return Task.CompletedTask; });

        var pins2 = sent2
            .Select(m => Parse(m).RootElement.Clone())
            .Where(e => e.GetProperty("type").GetString() == "item_pin")
            .Select(e => e.GetProperty("id").GetString())
            .ToList();

        Assert.DoesNotContain(first.Id, pins2);
        Assert.Contains(second.Id, pins2);
    }

    [Fact]
    public void HandleLocalClipboardImage_TopItemDedup_DeletesStagedDuplicateWhenOldBlobExists()
    {
        var mediaStore = new LocalMediaStore(Path.Combine(_tempDir, "dedup-exists-media"));
        var store = new HistoryStore(Path.Combine(_tempDir, "dedup-exists.db"));
        store.Initialize();
        using var _ = store;

        var suppressor = new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000);
        var engine = new SyncEngine(LaptopId, _secretBase64, store, suppressor, () => _nowMs, mediaStore: mediaStore);

        var outbound = new List<string>();
        engine.SetActiveSender(msg =>
        {
            outbound.Add(msg);
            return Task.CompletedTask;
        });

        var imageBytes = Encoding.UTF8.GetBytes("synthetic-jpeg-payload-for-dedup");
        engine.HandleLocalClipboardImage(imageBytes, "image/jpeg", 800, 600);

        Assert.Single(outbound);
        string firstItemId;
        long firstSeq;
        string oldMediaId;
        using (var firstDoc = Parse(outbound[0]))
        {
            var root = firstDoc.RootElement;
            firstItemId = root.GetProperty("id").GetString()!;
            firstSeq = root.GetProperty("seq").GetInt64();
            oldMediaId = root.GetProperty("media_id").GetString()!;
        }

        Assert.NotNull(mediaStore.TryGetPath(oldMediaId));
        Assert.Single(Directory.GetFiles(mediaStore.RootDirectory));

        // Re-push the same image (e.g. from Windows History): top-item dedup must delete the newly staged duplicate
        // and emit clip_push referencing the existing item's id, seq, and media_id.
        _nowMs += 500;
        engine.HandleLocalClipboardImage(imageBytes, "image/jpeg", 800, 600, forcePushFromHistory: true);

        Assert.Equal(2, outbound.Count);
        using (var secondDoc = Parse(outbound[1]))
        {
            var root = secondDoc.RootElement;
            Assert.Equal(firstItemId, root.GetProperty("id").GetString());
            Assert.Equal(firstSeq, root.GetProperty("seq").GetInt64());
            Assert.Equal(oldMediaId, root.GetProperty("media_id").GetString());
            Assert.Equal("image/jpeg", root.GetProperty("mime_type").GetString());
            Assert.Equal(imageBytes.LongLength, root.GetProperty("byte_size").GetInt64());
            Assert.Equal(800, root.GetProperty("width").GetInt32());
            Assert.Equal(600, root.GetProperty("height").GetInt32());
        }

        var stored = store.Search(string.Empty, HistoryFilter.Images);
        Assert.Single(stored);
        Assert.Equal(firstItemId, stored[0].Id);
        Assert.Equal(oldMediaId, stored[0].MediaId);
        Assert.Single(Directory.GetFiles(mediaStore.RootDirectory));
        Assert.NotNull(mediaStore.TryGetPath(oldMediaId));
    }

    [Fact]
    public void HandleLocalClipboardImage_TopItemDedup_RetainsNewBlobAndUpdatesDbWhenOldBlobPruned()
    {
        var mediaStore = new LocalMediaStore(Path.Combine(_tempDir, "dedup-pruned-media"));
        var store = new HistoryStore(Path.Combine(_tempDir, "dedup-pruned.db"));
        store.Initialize();
        using var _ = store;

        var suppressor = new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000);
        var engine = new SyncEngine(LaptopId, _secretBase64, store, suppressor, () => _nowMs, mediaStore: mediaStore);

        var outbound = new List<string>();
        engine.SetActiveSender(msg =>
        {
            outbound.Add(msg);
            return Task.CompletedTask;
        });

        var imageBytes = Encoding.UTF8.GetBytes("synthetic-image-pruned-earlier");
        engine.HandleLocalClipboardImage(imageBytes, "image/jpeg", 800, 600);

        Assert.Single(outbound);
        string firstItemId;
        long firstSeq;
        string oldMediaId;
        using (var firstDoc = Parse(outbound[0]))
        {
            var root = firstDoc.RootElement;
            firstItemId = root.GetProperty("id").GetString()!;
            firstSeq = root.GetProperty("seq").GetInt64();
            oldMediaId = root.GetProperty("media_id").GetString()!;
        }

        // Simulate cache pruning removing the blob from disk while the DB row persists,
        // and a subsequent session (or remote clipboard overwrite) clearing in-memory EchoSuppressor.
        Assert.True(mediaStore.Delete(oldMediaId));
        Assert.Null(mediaStore.TryGetPath(oldMediaId));
        Assert.Empty(Directory.GetFiles(mediaStore.RootDirectory));

        _nowMs += 3000;
        var restartedEngine = new SyncEngine(
            LaptopId,
            _secretBase64,
            store,
            new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000),
            () => _nowMs,
            mediaStore: mediaStore);
        restartedEngine.SetActiveSender(msg =>
        {
            outbound.Add(msg);
            return Task.CompletedTask;
        });

        // Copying the same image again triggers top-item dedup with missing old blob:
        // must keep newMediaId on disk, update DB row, and emit clip_push with newMediaId and updated metadata.
        restartedEngine.HandleLocalClipboardImage(imageBytes, "image/png", 1024, 768);

        Assert.Equal(2, outbound.Count);
        string newMediaId;
        using (var secondDoc = Parse(outbound[1]))
        {
            var root = secondDoc.RootElement;
            newMediaId = root.GetProperty("media_id").GetString()!;
            Assert.NotEqual(oldMediaId, newMediaId);
            Assert.Equal(firstItemId, root.GetProperty("id").GetString());
            Assert.Equal(firstSeq, root.GetProperty("seq").GetInt64());
            Assert.Equal("image/png", root.GetProperty("mime_type").GetString());
            Assert.Equal(imageBytes.LongLength, root.GetProperty("byte_size").GetInt64());
            Assert.Equal(1024, root.GetProperty("width").GetInt32());
            Assert.Equal(768, root.GetProperty("height").GetInt32());
        }

        var stored = store.Search(string.Empty, HistoryFilter.Images);
        Assert.Single(stored);
        Assert.Equal(firstItemId, stored[0].Id);
        Assert.Equal(newMediaId, stored[0].MediaId);
        Assert.Equal("image/png", stored[0].MimeType);
        Assert.Equal(imageBytes.LongLength, stored[0].ByteSize);
        Assert.Equal(1024, stored[0].Width);
        Assert.Equal(768, stored[0].Height);
        Assert.Equal(_nowMs, stored[0].UpdatedAtMs);
        Assert.NotNull(mediaStore.TryGetPath(newMediaId));
        Assert.Single(Directory.GetFiles(mediaStore.RootDirectory));
    }

    [Fact]
    public void VerifyHttpRequestAuth_RejectsLeadingOrTrailingWhitespaceAndSigns()
    {
        var (engine, store, _, _) = CreateHarness("http-auth.db");
        using var _ = store;

        const string method = "GET";
        const string path = "/media/11111111-2222-3333-4444-555555555555";
        var proof = PairingAuth.ComputeHttpHmacHex(_secretBase64, PhoneId, method, path, _nowMs);

        Assert.True(engine.VerifyHttpRequestAuth(PhoneId, method, path, _nowMs.ToString(System.Globalization.CultureInfo.InvariantCulture), proof));
        Assert.False(engine.VerifyHttpRequestAuth(PhoneId, method, path, $"+{_nowMs}", proof));
        Assert.False(engine.VerifyHttpRequestAuth(PhoneId, method, path, $"-{_nowMs}", proof));
        Assert.False(engine.VerifyHttpRequestAuth(PhoneId, method, path, $" {_nowMs}", proof));
        Assert.False(engine.VerifyHttpRequestAuth(PhoneId, method, path, $"{_nowMs} ", proof));
    }
}
