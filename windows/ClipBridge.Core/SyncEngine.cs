using System.Security.Cryptography;
using System.Text;
using System.Text.Encodings.Web;
using System.Text.Json;

namespace ClipBridge.Core;

/// <summary>
/// Exception raised when an incoming protocol message violates the v1 schema contract.
/// </summary>
public sealed class ProtocolViolationException(int closeCode, string message) : Exception(message)
{
    /// <summary>WebSocket application close code (<c>4001</c>–<c>4005</c>).</summary>
    public int CloseCode { get; } = closeCode;
}

/// <summary>
/// Validated metadata extracted from a client <c>hello</c> handshake message.
/// </summary>
public sealed record HelloInfo(
    string DeviceId,
    long PeerLastAckedSeq,
    long PeerClearedBeforeMs);

/// <summary>
/// Coordinates clipboard classification, echo suppression, SQLite history persistence,
/// protocol authentication, live sync, and offline catch-up.
/// </summary>
public sealed class SyncEngine
{
    private const int ProtocolVersion = 1;
    private const int MaxBatchItems = 50;
    private const int MaxBatchBytes = 768 * 1024;
    private const int MaxRecentSeenEntries = 1024;

    private static readonly byte[] HistoryBatchPrefixUtf8 =
        Encoding.UTF8.GetBytes("""{"v":1,"type":"history_batch","items":[""");
    private static readonly byte[] HistoryBatchSuffixUtf8 =
        Encoding.UTF8.GetBytes("]}");

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = false,
        Encoder = JavaScriptEncoder.UnsafeRelaxedJsonEscaping
    };

    private readonly string _localDeviceId;
    private readonly string _pairingSecretBase64;
    private readonly HistoryStore _historyStore;
    private readonly EchoSuppressor _echoSuppressor;
    private readonly Func<long> _clockMs;
    private readonly DiagnosticLog? _log;
    private readonly LocalMediaStore? _mediaStore;
    private readonly Lock _stateGate = new();
    private readonly HashSet<string> _recentSeenIds = new(StringComparer.Ordinal);
    private readonly HashSet<(string OriginDeviceId, long Seq)> _recentSeenOriginSeqs = [];
    private readonly Queue<(string Id, string OriginDeviceId, long Seq)> _recentSeenOrder = new();
    private readonly Dictionary<string, SentMetadataCursor> _lastSentMetadataByPeer = new(StringComparer.Ordinal);

    private Func<string, Task>? _activeSender;
    private string? _pendingChallengeNonce;
    private string? _connectedPeerDeviceId;
    private long _latestSessionEpoch;
    private bool _catchUpCompleted;
    private bool _isPaused;
    private ConnectionStatus _underlyingStatus = ConnectionStatus.TailscaleOff;
    private string _underlyingDetail = "Tailscale off";

    private readonly record struct MetadataKey(string Id, bool IsDeleted, bool IsPinned);

    private sealed class SentMetadataCursor
    {
        public long UpdatedMs { get; set; }
        public HashSet<MetadataKey> KeysAtUpdatedMs { get; } = [];
    }

    /// <summary>
    /// Initializes a new <see cref="SyncEngine"/>.
    /// </summary>
    public SyncEngine(
        string localDeviceId,
        string pairingSecretBase64,
        HistoryStore historyStore,
        EchoSuppressor echoSuppressor,
        Func<long>? clockMs = null,
        DiagnosticLog? log = null,
        LocalMediaStore? mediaStore = null)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(localDeviceId);
        ArgumentException.ThrowIfNullOrWhiteSpace(pairingSecretBase64);
        ArgumentNullException.ThrowIfNull(historyStore);
        ArgumentNullException.ThrowIfNull(echoSuppressor);

        _localDeviceId = localDeviceId;
        _pairingSecretBase64 = pairingSecretBase64;
        _historyStore = historyStore;
        _echoSuppressor = echoSuppressor;
        _clockMs = clockMs ?? (() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());
        _log = log;
        _mediaStore = mediaStore;
    }

    /// <summary>
    /// Raised when a live remote clip should be written to the local OS clipboard (<c>text</c>, <c>isLive</c>).
    /// </summary>
    public event Action<string, bool>? RemoteClipboardApplyRequested;

    /// <summary>
    /// Raised when a live remote image clip should be written to the local OS clipboard (<c>item</c>, <c>isLive</c>).
    /// </summary>
    public event Action<ClipItem, bool>? RemoteImageApplyRequested;

    /// <summary>
    /// Raised whenever persisted clipboard history changes locally or from the remote peer.
    /// </summary>
    public event Action? HistoryChanged;

    /// <summary>
    /// Raised when effective connection status or its user-facing detail changes.
    /// </summary>
    public event Action<ConnectionStatus, string>? StatusChanged;

    /// <summary>
    /// Raised for non-fatal local notices (such as skipping text larger than 512 KiB).
    /// </summary>
    public event Action<string>? NoticeRaised;

    /// <summary>Local persistent UUID representing this Windows host.</summary>
    public string LocalDeviceId => _localDeviceId;

    /// <summary>
    /// Verifies HMAC headers on an incoming HTTP <c>/media/{media_id}</c> request in constant time.
    /// </summary>
    public bool VerifyHttpRequestAuth(
        string? deviceId,
        string? method,
        string? path,
        string? timestampHeader,
        string? authHeader)
    {
        if (string.IsNullOrEmpty(deviceId) ||
            string.IsNullOrEmpty(method) ||
            string.IsNullOrEmpty(path) ||
            string.IsNullOrEmpty(timestampHeader) ||
            string.IsNullOrEmpty(authHeader))
        {
            return false;
        }

        if (!long.TryParse(timestampHeader, System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out var timestampMs))
        {
            return false;
        }

        return PairingAuth.VerifyHttpHmacConstantTime(
            _pairingSecretBase64,
            deviceId,
            method,
            path,
            timestampMs,
            authHeader,
            _clockMs());
    }

    /// <summary>
    /// Prunes expired/oversized non-pinned images and orphaned files older than the grace window.
    /// </summary>
    public int PruneMedia(long nowMs)
    {
        if (_mediaStore is null)
        {
            return 0;
        }

        var pinned = _historyStore.GetPinnedMediaIds();
        var removed = _mediaStore.Prune(nowMs, pinned);
        var referenced = _historyStore.GetReferencedMediaIds();
        removed += _mediaStore.PruneUnreferenced(referenced, nowMs);
        return removed;
    }

    /// <summary>
    /// When <c>true</c>, pauses outgoing local clipboard capture/send and incoming OS clipboard overwrites,
    /// while still persisting incoming history items and replying with <c>ack</c>.
    /// </summary>
    public bool IsPaused
    {
        get
        {
            lock (_stateGate)
            {
                return _isPaused;
            }
        }
        set
        {
            ConnectionStatus statusToEmit;
            string detailToEmit;
            lock (_stateGate)
            {
                if (_isPaused == value)
                {
                    return;
                }

                _isPaused = value;
                if (value)
                {
                    statusToEmit = ConnectionStatus.Paused;
                    detailToEmit = "Paused";
                }
                else
                {
                    statusToEmit = _underlyingStatus;
                    detailToEmit = _underlyingDetail;
                }
            }

            _log?.Info(value ? "Sync paused by user." : "Sync resumed by user.");
            StatusChanged?.Invoke(statusToEmit, detailToEmit);
        }
    }

    /// <summary>
    /// Updates the underlying transport connection status and emits <see cref="StatusChanged"/>
    /// unless sync is currently paused.
    /// </summary>
    public void SetConnectionStatus(ConnectionStatus status, string detail)
    {
        ArgumentNullException.ThrowIfNull(detail);

        bool shouldEmit;
        lock (_stateGate)
        {
            if (status == ConnectionStatus.Paused)
            {
                _isPaused = true;
                shouldEmit = true;
            }
            else
            {
                _underlyingStatus = status;
                _underlyingDetail = detail;
                shouldEmit = !_isPaused;
            }
        }

        if (shouldEmit)
        {
            StatusChanged?.Invoke(status, detail);
        }
    }

    /// <summary>
    /// Sets the active outbound sender delegate for live pushes and metadata updates.
    /// </summary>
    public void SetActiveSender(Func<string, Task>? sendAsync)
    {
        lock (_stateGate)
        {
            _activeSender = sendAsync;
        }
    }

    /// <summary>
    /// Clears the active sender and peer state only if <paramref name="sendAsync"/> is still the current sender,
    /// preventing a closing superseded socket from disturbing a newer authenticated session.
    /// </summary>
    public void DeactivatePeer(Func<string, Task> sendAsync, ConnectionStatus fallbackStatus, string detail)
    {
        ArgumentNullException.ThrowIfNull(sendAsync);

        bool wasCurrent;
        bool shouldEmit;
        lock (_stateGate)
        {
            wasCurrent = ReferenceEquals(_activeSender, sendAsync);
            if (wasCurrent)
            {
                _activeSender = null;
                _connectedPeerDeviceId = null;
                _underlyingStatus = fallbackStatus;
                _underlyingDetail = detail;
            }

            shouldEmit = wasCurrent && !_isPaused;
        }

        if (shouldEmit)
        {
            StatusChanged?.Invoke(fallbackStatus, detail);
        }
    }

    /// <summary>
    /// Builds a fresh <c>challenge</c> JSON frame and outputs its single-use nonce without mutating engine session state.
    /// Used by <see cref="ClipBridgeWsServer"/> so concurrent unauthenticated connections cannot interfere with the active peer.
    /// </summary>
    public string BuildChallengeJson(out string nonce)
    {
        nonce = PairingAuth.GenerateNonceBase64();
        return JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "challenge",
            nonce,
            server_time_ms = _clockMs()
        }, JsonOptions);
    }

    /// <summary>
    /// Generates and records a single-use challenge nonce on this engine instance for direct
    /// <see cref="HandleIncomingMessage"/> authentication flows.
    /// </summary>
    public string CreateChallenge(out string nonce)
    {
        var json = BuildChallengeJson(out nonce);
        lock (_stateGate)
        {
            _pendingChallengeNonce = nonce;
        }

        return json;
    }

    /// <summary>
    /// Validates an incoming <c>hello</c> message against <paramref name="expectedNonce"/> without mutating session state.
    /// Throws <see cref="ProtocolViolationException"/> with close code <c>4001</c>, <c>4002</c>, or <c>4004</c> on failure.
    /// </summary>
    public HelloInfo ValidateHello(string json, string expectedNonce)
    {
        ArgumentNullException.ThrowIfNull(json);
        ArgumentException.ThrowIfNullOrEmpty(expectedNonce);

        using var doc = ParseAndValidateEnvelope(json, out var type);
        if (!string.Equals(type, "hello", StringComparison.Ordinal))
        {
            throw new ProtocolViolationException(4004, "Expected hello message before authentication.");
        }

        return ParseAndVerifyHello(doc.RootElement, expectedNonce);
    }

    /// <summary>
    /// Allocates and records the next monotonic session epoch so superseded or stopped
    /// connections cannot overwrite a newer active sender.
    /// </summary>
    public long AdvanceSessionEpoch()
    {
        lock (_stateGate)
        {
            return ++_latestSessionEpoch;
        }
    }

    /// <summary>
    /// Activates an authenticated peer, sends <c>hello_ack</c>, and streams offline catch-up messages.
    /// When <paramref name="sessionEpoch"/> is supplied and is already older than the latest epoch,
    /// activation is silently skipped to prevent split-brain overwrite of a newer session.
    /// </summary>
    public async Task ActivateAuthenticatedPeerAsync(HelloInfo hello, Func<string, Task> sendAsync, long? sessionEpoch = null)
    {
        ArgumentNullException.ThrowIfNull(hello);
        ArgumentNullException.ThrowIfNull(sendAsync);

        long activeEpoch;
        bool shouldEmitConnected;
        lock (_stateGate)
        {
            if (sessionEpoch.HasValue && sessionEpoch.Value < _latestSessionEpoch)
            {
                return;
            }

            activeEpoch = sessionEpoch ?? ++_latestSessionEpoch;
            if (activeEpoch > _latestSessionEpoch)
            {
                _latestSessionEpoch = activeEpoch;
            }

            _activeSender = sendAsync;
            _connectedPeerDeviceId = hello.DeviceId;
            _pendingChallengeNonce = null;
            _catchUpCompleted = false;
            _underlyingStatus = ConnectionStatus.Connected;
            _underlyingDetail = "Connected";
            shouldEmitConnected = !_isPaused;
        }

        if (shouldEmitConnected)
        {
            StatusChanged?.Invoke(ConnectionStatus.Connected, "Connected");
        }

        var helloAckJson = BuildHelloAckJson(hello.DeviceId);
        await sendAsync(helloAckJson).ConfigureAwait(false);

        var catchUp = BuildCatchUpMessagesCore(
            hello.DeviceId,
            hello.PeerLastAckedSeq,
            hello.PeerClearedBeforeMs,
            out var sentMetadataEntries);

        foreach (var message in catchUp)
        {
            if (!IsSessionEpochCurrent(activeEpoch))
            {
                return;
            }

            await sendAsync(message).ConfigureAwait(false);
        }

        lock (_stateGate)
        {
            if (_latestSessionEpoch != activeEpoch)
            {
                return;
            }

            RecordSentMetadataLocked(hello.DeviceId, sentMetadataEntries);
            _catchUpCompleted = true;
        }

        _log?.Info($"Authenticated peer {hello.DeviceId}; queued {catchUp.Count} catch-up message(s).");
    }

    /// <summary>
    /// Processes a local OS clipboard text change (or explicit History re-push), persists non-OTP items,
    /// and dispatches a <c>clip_push</c> message if a peer is connected.
    /// </summary>
    public void HandleLocalClipboardText(string rawText, bool forcePushFromHistory = false)
    {
        ArgumentNullException.ThrowIfNull(rawText);

        if (IsPaused)
        {
            return;
        }

        var classified = TextClassifier.Classify(rawText);
        if (classified.Kind == ClassifyResultKind.Ignore)
        {
            return;
        }

        if (classified.Kind == ClassifyResultKind.TooLarge)
        {
            _log?.Warn($"Skipped clipboard item exceeding {TextClassifier.MaxBytes} UTF-8 bytes.");
            NoticeRaised?.Invoke("Clipboard text exceeded 512 KB and was not synced.");
            return;
        }

        if (!forcePushFromHistory && _echoSuppressor.ShouldIgnoreLocalChange(classified.ContentHash))
        {
            return;
        }

        _echoSuppressor.RecordLocalCopy(classified.ContentHash);
        var nowMs = _clockMs();

        if (!classified.PersistInHistory)
        {
            var otpJson = BuildClipPushJson(
                id: Guid.NewGuid().ToString(),
                seq: null,
                originDeviceId: _localDeviceId,
                contentType: ContentType.Otp,
                persistInHistory: false,
                text: classified.NormalizedText,
                contentHash: classified.ContentHash,
                createdAtMs: nowMs);

            DispatchSend(otpJson);
            return;
        }

        var seq = _historyStore.AllocateNextSeq(_localDeviceId);
        var item = new ClipItem(
            Id: Guid.NewGuid().ToString(),
            OriginDeviceId: _localDeviceId,
            Seq: seq,
            ContentType: classified.ContentType!.Value,
            Text: classified.NormalizedText,
            ContentHash: classified.ContentHash,
            CreatedAtMs: nowMs,
            IsPinned: false,
            IsDeleted: false,
            DeletedAtMs: null,
            UpdatedAtMs: nowMs);

        var upsert = _historyStore.UpsertItem(item);
        if (upsert.Inserted || upsert.Deduplicated)
        {
            HistoryChanged?.Invoke();
        }

        if (upsert.SkippedByWatermark)
        {
            return;
        }

        var pushJson = BuildClipPushJson(
            id: item.Id,
            seq: item.Seq,
            originDeviceId: item.OriginDeviceId,
            contentType: item.ContentType,
            persistInHistory: true,
            text: item.Text,
            contentHash: item.ContentHash,
            createdAtMs: item.CreatedAtMs);

        DispatchSend(pushJson);
    }

    /// <summary>
    /// Processes a local OS clipboard image change (or explicit History re-push), persists bytes to
    /// <see cref="LocalMediaStore"/> and metadata to <see cref="HistoryStore"/>, and dispatches a
    /// WS <c>clip_push</c> with <c>content_type: "image"</c> (zero inline base64).
    /// </summary>
    public void HandleLocalClipboardImage(
        byte[] imageBytes,
        string mimeType,
        int width,
        int height,
        bool forcePushFromHistory = false)
    {
        ArgumentNullException.ThrowIfNull(imageBytes);

        if (IsPaused)
        {
            return;
        }

        if (_mediaStore is null)
        {
            _log?.Warn("Skipped local clipboard image because LocalMediaStore is not configured.");
            return;
        }

        if (imageBytes.LongLength == 0)
        {
            return;
        }

        if (imageBytes.LongLength > LocalMediaStore.MaxBytes)
        {
            _log?.Warn($"Skipped clipboard image exceeding {LocalMediaStore.MaxBytes} bytes.");
            NoticeRaised?.Invoke("Clipboard image exceeded 15 MB and was not synced.");
            return;
        }

        if (!LocalMediaStore.TryNormalizeMimeType(mimeType, out var normalizedMime, out _))
        {
            _log?.Warn($"Skipped clipboard image with unsupported MIME type '{mimeType}'.");
            return;
        }

        var hash = LocalMediaStore.ComputeHashHex(imageBytes);
        if (!forcePushFromHistory && _echoSuppressor.ShouldIgnoreLocalChange(hash))
        {
            return;
        }

        _echoSuppressor.RecordLocalCopy(hash);
        var nowMs = _clockMs();
        var mediaId = Guid.NewGuid().ToString();

        var saved = _mediaStore.Save(mediaId, normalizedMime, imageBytes, hash);

        var seq = _historyStore.AllocateNextSeq(_localDeviceId);
        var item = new ClipItem(
            Id: Guid.NewGuid().ToString(),
            OriginDeviceId: _localDeviceId,
            Seq: seq,
            ContentType: ContentType.Image,
            Text: string.Empty,
            ContentHash: saved.ContentHash,
            CreatedAtMs: nowMs,
            IsPinned: false,
            IsDeleted: false,
            DeletedAtMs: null,
            UpdatedAtMs: nowMs,
            MediaId: saved.MediaId,
            MimeType: saved.MimeType,
            ByteSize: saved.ByteSize,
            Width: Math.Max(0, width),
            Height: Math.Max(0, height));

        var upsert = _historyStore.UpsertItem(item);
        if (upsert.SkippedByWatermark)
        {
            DeleteMediaIfUnreferenced(saved.MediaId);
            return;
        }

        var pushItem = item;
        if (upsert.Deduplicated &&
            upsert.Item is not null &&
            !string.Equals(upsert.Item.MediaId, saved.MediaId, StringComparison.Ordinal))
        {
            if (!string.IsNullOrEmpty(upsert.Item.MediaId) &&
                _mediaStore.TryGetPath(upsert.Item.MediaId) is not null)
            {
                DeleteMediaIfUnreferenced(saved.MediaId);
                pushItem = upsert.Item;
            }
            else
            {
                _historyStore.UpdateItemMedia(
                    upsert.Item.Id,
                    saved.MediaId,
                    saved.MimeType,
                    saved.ByteSize,
                    item.Width,
                    item.Height,
                    upsert.Item.UpdatedAtMs);
                pushItem = upsert.Item with
                {
                    MediaId = saved.MediaId,
                    MimeType = saved.MimeType,
                    ByteSize = saved.ByteSize,
                    Width = item.Width,
                    Height = item.Height
                };
            }
        }

        if (upsert.Inserted || upsert.Deduplicated)
        {
            HistoryChanged?.Invoke();
        }

        var pushJson = BuildImageClipPushJson(pushItem);
        DispatchSend(pushJson);
    }

    /// <summary>
    /// Validates and handles an incoming v1 JSON protocol message.
    /// Throws <see cref="ProtocolViolationException"/> (<c>4001</c>–<c>4004</c>) on contract violations.
    /// </summary>
    public async Task HandleIncomingMessage(string json, Func<string, Task> sendAsync)
    {
        ArgumentNullException.ThrowIfNull(json);
        ArgumentNullException.ThrowIfNull(sendAsync);

        using var doc = ParseAndValidateEnvelope(json, out var type);
        var root = doc.RootElement;

        if (!string.Equals(type, "hello", StringComparison.Ordinal))
        {
            bool awaitingHello;
            lock (_stateGate)
            {
                awaitingHello = _pendingChallengeNonce is not null;
            }

            if (awaitingHello)
            {
                throw new ProtocolViolationException(4004, "Expected hello message before authentication.");
            }
        }

        switch (type)
        {
            case "hello":
            {
                string? expectedNonce;
                lock (_stateGate)
                {
                    expectedNonce = _pendingChallengeNonce;
                    _pendingChallengeNonce = null;
                }

                if (string.IsNullOrEmpty(expectedNonce))
                {
                    throw new ProtocolViolationException(4004, "Unexpected hello message.");
                }

                var hello = ParseAndVerifyHello(root, expectedNonce);
                await ActivateAuthenticatedPeerAsync(hello, sendAsync).ConfigureAwait(false);
                break;
            }
            case "clip_push":
                await HandleClipPushAsync(root, sendAsync).ConfigureAwait(false);
                break;
            case "ack":
                HandleAck(root);
                break;
            case "history_batch":
                await HandleHistoryBatchAsync(root, sendAsync).ConfigureAwait(false);
                break;
            case "item_pin":
                HandleItemPin(root);
                break;
            case "item_delete":
                HandleItemDelete(root);
                break;
            case "clear_unpinned":
                HandleClearUnpinned(root);
                break;
            default:
                throw new ProtocolViolationException(4004, $"Unknown message type '{type}'.");
        }
    }

    /// <summary>
    /// Builds catch-up messages (<c>clear_unpinned</c>, chunked <c>history_batch</c>, offline <c>item_pin</c>/<c>item_delete</c>)
    /// for a peer reconnecting with <paramref name="peerLastAckedSeq"/> and <paramref name="peerClearedBeforeMs"/>.
    /// </summary>
    public IReadOnlyList<string> BuildCatchUpMessages(string peerDeviceId, long peerLastAckedSeq, long peerClearedBeforeMs)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(peerDeviceId);
        return BuildCatchUpMessagesCore(peerDeviceId, peerLastAckedSeq, peerClearedBeforeMs, out _);
    }

    private IReadOnlyList<string> BuildCatchUpMessagesCore(
        string peerDeviceId,
        long peerLastAckedSeq,
        long peerClearedBeforeMs,
        out List<(MetadataKey Key, long UpdatedMs)> sentMetadataEntries)
    {
        var messages = new List<string>();
        sentMetadataEntries = [];

        long queryAfterUpdatedMs;
        long cursorUpdatedMs;
        HashSet<MetadataKey>? keysAtCursor;
        lock (_stateGate)
        {
            if (_lastSentMetadataByPeer.TryGetValue(peerDeviceId, out var cursor))
            {
                cursorUpdatedMs = cursor.UpdatedMs;
                queryAfterUpdatedMs = Math.Max(0, cursor.UpdatedMs - 1);
                keysAtCursor = [.. cursor.KeysAtUpdatedMs];
            }
            else
            {
                cursorUpdatedMs = 0;
                queryAfterUpdatedMs = 0;
                keysAtCursor = null;
            }
        }

        var localWatermark = _historyStore.GetLastClearedBeforeMs();
        if (localWatermark > peerClearedBeforeMs)
        {
            messages.Add(BuildClearUnpinnedJson(localWatermark, _localDeviceId));
        }

        var missedLocal = _historyStore.GetMissedItemsSince(_localDeviceId, peerLastAckedSeq);
        var activeMissed = new List<ClipItem>();
        var missedTombstones = new List<ClipItem>();

        foreach (var item in missedLocal)
        {
            if (item.ContentType == ContentType.Otp)
            {
                continue;
            }

            if (item.IsDeleted)
            {
                if (ShouldEmitCatchUpDelete(item, localWatermark))
                {
                    missedTombstones.Add(item);
                }
            }
            else
            {
                activeMissed.Add(item);
            }
        }

        AppendHistoryBatches(messages, activeMissed, sentMetadataEntries);

        foreach (var deleted in missedTombstones)
        {
            messages.Add(BuildItemDeleteJson(deleted.Id, deleted.DeletedAtMs ?? deleted.UpdatedAtMs, deleted.OriginDeviceId));
            sentMetadataEntries.Add((new MetadataKey(deleted.Id, IsDeleted: true, IsPinned: deleted.IsPinned), deleted.UpdatedAtMs));
        }

        // Offline pin/delete mutations on previously synced local items and on peer-originated items since last successful send.
        AppendOfflineMetadataUpdates(
            messages,
            _localDeviceId,
            localWatermark,
            queryAfterUpdatedMs,
            cursorUpdatedMs,
            keysAtCursor,
            skipMissedAboveSeq: peerLastAckedSeq,
            sentMetadataEntries);
        if (!string.Equals(peerDeviceId, _localDeviceId, StringComparison.Ordinal))
        {
            AppendOfflineMetadataUpdates(
                messages,
                peerDeviceId,
                localWatermark,
                queryAfterUpdatedMs,
                cursorUpdatedMs,
                keysAtCursor,
                skipMissedAboveSeq: null,
                sentMetadataEntries);
        }

        return messages;
    }

    /// <summary>
    /// Updates an item's pin state locally and sends <c>item_pin</c> to the active peer if connected.
    /// </summary>
    public async Task PinItemAsync(string id, bool pinned)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(id);

        var nowMs = _clockMs();
        if (!_historyStore.SetPinned(id, pinned, nowMs))
        {
            return;
        }

        HistoryChanged?.Invoke();
        var (sent, peerDeviceId, epoch) = await SendIfConnectedAsync(BuildItemPinJson(id, pinned, nowMs, _localDeviceId)).ConfigureAwait(false);
        if (sent && peerDeviceId is not null)
        {
            RecordLiveSentMetadataIfCompleted(peerDeviceId, epoch, new MetadataKey(id, IsDeleted: false, IsPinned: pinned), nowMs);
        }
    }

    /// <summary>
    /// Tombstones an item locally and sends <c>item_delete</c> to the active peer if connected.
    /// </summary>
    public async Task DeleteItemAsync(string id)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(id);

        var mediaId = _historyStore.GetMediaId(id);
        var nowMs = _clockMs();
        if (!_historyStore.DeleteItem(id, nowMs))
        {
            return;
        }

        if (mediaId is not null)
        {
            DeleteMediaIfUnreferenced(mediaId);
        }

        HistoryChanged?.Invoke();
        var (sent, peerDeviceId, epoch) = await SendIfConnectedAsync(BuildItemDeleteJson(id, nowMs, _localDeviceId)).ConfigureAwait(false);
        if (sent && peerDeviceId is not null)
        {
            RecordLiveSentMetadataIfCompleted(peerDeviceId, epoch, new MetadataKey(id, IsDeleted: true, IsPinned: false), nowMs);
        }
    }

    /// <summary>
    /// Tombstones all unpinned items at or before the current timestamp locally, advances the clear watermark,
    /// and sends <c>clear_unpinned</c> to the active peer if connected.
    /// </summary>
    public async Task ClearUnpinnedAsync()
    {
        var nowMs = _clockMs();
        var candidateMediaIds = _historyStore.GetUnpinnedMediaIdsAtOrBefore(nowMs);
        _historyStore.ApplyClearUnpinned(nowMs, _localDeviceId);
        DeleteMediaListIfUnreferenced(candidateMediaIds);
        HistoryChanged?.Invoke();
        _ = await SendIfConnectedAsync(BuildClearUnpinnedJson(nowMs, _localDeviceId)).ConfigureAwait(false);
    }

    private async Task HandleClipPushAsync(JsonElement root, Func<string, Task> sendAsync)
    {
        var id = GetRequiredNonEmptyString(root, "id");
        var originDeviceId = GetRequiredNonEmptyString(root, "origin_device_id");
        var contentTypeStr = GetRequiredNonEmptyString(root, "content_type");
        var persistInHistory = GetRequiredBoolean(root, "persist_in_history");
        var createdAtMs = GetRequiredInt64(root, "created_at_ms");

        if (!TryParseWireContentType(contentTypeStr, out var contentType))
        {
            // Schema v1 Section 8: safely ignore unknown future content types without dropping the socket.
            _log?.Info($"Ignored clip_push '{id}' with unsupported content_type '{contentTypeStr}'.");
            return;
        }

        if (contentType == ContentType.Image)
        {
            await HandleImageClipPushAsync(root, id, originDeviceId, createdAtMs, sendAsync).ConfigureAwait(false);
            return;
        }

        var rawText = GetRequiredString(root, "text");
        var normalized = TextClassifier.NormalizeNewlines(rawText);
        if (Encoding.UTF8.GetByteCount(normalized) > TextClassifier.MaxBytes)
        {
            throw new ProtocolViolationException(4003, $"clip_push text exceeded {TextClassifier.MaxBytes} UTF-8 bytes.");
        }

        var hash = TextClassifier.ComputeHash(normalized);

        // Defense in depth: OTPs are never persisted and never emit persistence acks.
        if (contentType == ContentType.Otp || !persistInHistory)
        {
            if (!IsPaused)
            {
                _echoSuppressor.RecordRemoteWrite(hash);
                RemoteClipboardApplyRequested?.Invoke(normalized, true);
            }

            return;
        }

        var seq = GetRequiredInt64(root, "seq");
        if (seq <= 0)
        {
            throw new ProtocolViolationException(4004, "Persisted clip_push requires a positive seq.");
        }

        var item = new ClipItem(
            Id: id,
            OriginDeviceId: originDeviceId,
            Seq: seq,
            ContentType: contentType,
            Text: normalized,
            ContentHash: hash,
            CreatedAtMs: createdAtMs,
            IsPinned: false,
            IsDeleted: false,
            DeletedAtMs: null,
            UpdatedAtMs: createdAtMs);

        var prevAckedSeq = _historyStore.GetLastAckedSeq(originDeviceId);
        var seenInRecentRing = WasRecentlySeen(id, originDeviceId, seq);

        var result = _historyStore.UpsertItem(item);
        _historyStore.AdvanceAckedSeq(originDeviceId, seq);
        RecordRecentlySeen(id, originDeviceId, seq);

        var matchesExistingRow =
            result.Deduplicated &&
            result.Item is not null &&
            (string.Equals(result.Item.Id, item.Id, StringComparison.Ordinal) ||
             (string.Equals(result.Item.OriginDeviceId, item.OriginDeviceId, StringComparison.Ordinal) &&
              result.Item.Seq == item.Seq));

        // Treat replay of a top-item-deduped push as an exact replay using the bounded seen ring
        // and the pre-advance acked sequence cursor from SQLite.
        var isExactReplay =
            matchesExistingRow ||
            seenInRecentRing ||
            (result.Deduplicated && seq <= prevAckedSeq);

        if (result.Inserted || (result.Deduplicated && !isExactReplay))
        {
            HistoryChanged?.Invoke();
        }

        if (!IsPaused && !isExactReplay && !result.SkippedByWatermark)
        {
            _echoSuppressor.RecordRemoteWrite(hash);
            RemoteClipboardApplyRequested?.Invoke(normalized, true);
        }

        await sendAsync(BuildAckJson(item.Id, item.OriginDeviceId, item.Seq)).ConfigureAwait(false);
    }

    private async Task HandleImageClipPushAsync(
        JsonElement root,
        string id,
        string originDeviceId,
        long createdAtMs,
        Func<string, Task> sendAsync)
    {
        var seq = GetRequiredInt64(root, "seq");
        if (seq <= 0)
        {
            throw new ProtocolViolationException(4004, "Persisted image clip_push requires a positive seq.");
        }

        var mediaId = GetRequiredNonEmptyString(root, "media_id");
        if (!LocalMediaStore.ValidateMediaId(mediaId))
        {
            throw new ProtocolViolationException(4004, "Invalid media_id format.");
        }

        var rawMime = GetRequiredNonEmptyString(root, "mime_type");
        if (!LocalMediaStore.TryNormalizeMimeType(rawMime, out var mimeType, out _))
        {
            throw new ProtocolViolationException(4004, $"Unsupported image mime_type '{rawMime}'.");
        }

        var byteSize = GetRequiredInt64(root, "byte_size");
        if (byteSize <= 0)
        {
            throw new ProtocolViolationException(4004, "Image byte_size must be positive.");
        }

        if (byteSize > LocalMediaStore.MaxBytes)
        {
            throw new ProtocolViolationException(4003, $"Image byte_size exceeded {LocalMediaStore.MaxBytes} bytes.");
        }

        var width = GetOptionalNonNegativeInt32(root, "width");
        var height = GetOptionalNonNegativeInt32(root, "height");
        var hash = GetRequiredNonEmptyString(root, "content_hash").ToLowerInvariant();
        if (!IsSha256Hex(hash))
        {
            throw new ProtocolViolationException(4004, "Invalid image content_hash.");
        }

        var item = new ClipItem(
            Id: id,
            OriginDeviceId: originDeviceId,
            Seq: seq,
            ContentType: ContentType.Image,
            Text: string.Empty,
            ContentHash: hash,
            CreatedAtMs: createdAtMs,
            IsPinned: false,
            IsDeleted: false,
            DeletedAtMs: null,
            UpdatedAtMs: createdAtMs,
            MediaId: mediaId,
            MimeType: mimeType,
            ByteSize: byteSize,
            Width: width,
            Height: height);

        var prevAckedSeq = _historyStore.GetLastAckedSeq(originDeviceId);
        var seenInRecentRing = WasRecentlySeen(id, originDeviceId, seq);

        var result = _historyStore.UpsertItem(item);
        _historyStore.AdvanceAckedSeq(originDeviceId, seq);
        RecordRecentlySeen(id, originDeviceId, seq);

        var matchesExistingRow =
            result.Deduplicated &&
            result.Item is not null &&
            (string.Equals(result.Item.Id, item.Id, StringComparison.Ordinal) ||
             (string.Equals(result.Item.OriginDeviceId, item.OriginDeviceId, StringComparison.Ordinal) &&
              result.Item.Seq == item.Seq));

        var isExactReplay =
            matchesExistingRow ||
            seenInRecentRing ||
            (result.Deduplicated && seq <= prevAckedSeq);

        if (result.Inserted || (result.Deduplicated && !isExactReplay))
        {
            HistoryChanged?.Invoke();
        }

        if (!IsPaused && !isExactReplay && !result.SkippedByWatermark)
        {
            _echoSuppressor.RecordRemoteWrite(hash);
            RemoteImageApplyRequested?.Invoke(item, true);
        }

        await sendAsync(BuildAckJson(item.Id, item.OriginDeviceId, item.Seq)).ConfigureAwait(false);
    }

    private void HandleAck(JsonElement root)
    {
        var originDeviceId = GetRequiredNonEmptyString(root, "origin_device_id");
        var seq = GetRequiredInt64(root, "seq");
        if (seq < 0)
        {
            throw new ProtocolViolationException(4004, "ack seq must be non-negative.");
        }

        _historyStore.AdvanceAckedSeq(originDeviceId, seq);
    }

    private async Task HandleHistoryBatchAsync(JsonElement root, Func<string, Task> sendAsync)
    {
        if (!root.TryGetProperty("items", out var itemsElement) || itemsElement.ValueKind != JsonValueKind.Array)
        {
            throw new ProtocolViolationException(4004, "history_batch requires an items array.");
        }

        var anyChanged = false;
        var highestByOrigin = new Dictionary<string, (string Id, long Seq)>(StringComparer.Ordinal);

        foreach (var entry in itemsElement.EnumerateArray())
        {
            if (entry.ValueKind != JsonValueKind.Object)
            {
                throw new ProtocolViolationException(4004, "history_batch item must be an object.");
            }

            var id = GetRequiredNonEmptyString(entry, "id");
            var originDeviceId = GetRequiredNonEmptyString(entry, "origin_device_id");
            var seq = GetRequiredInt64(entry, "seq");
            if (seq <= 0)
            {
                throw new ProtocolViolationException(4004, "history_batch item seq must be positive.");
            }

            var contentTypeStr = GetRequiredNonEmptyString(entry, "content_type");
            var createdAtMs = GetRequiredInt64(entry, "created_at_ms");
            var isPinned = GetRequiredBoolean(entry, "is_pinned");

            if (!TryParseWireContentType(contentTypeStr, out var contentType))
            {
                continue;
            }

            if (contentType == ContentType.Otp)
            {
                // OTPs must never be persisted even if mistakenly included in a history_batch.
                continue;
            }

            ClipItem item;
            if (contentType == ContentType.Image)
            {
                var mediaId = GetRequiredNonEmptyString(entry, "media_id");
                if (!LocalMediaStore.ValidateMediaId(mediaId))
                {
                    throw new ProtocolViolationException(4004, "Invalid media_id format in history_batch.");
                }

                var rawMime = GetRequiredNonEmptyString(entry, "mime_type");
                if (!LocalMediaStore.TryNormalizeMimeType(rawMime, out var mimeType, out _))
                {
                    throw new ProtocolViolationException(4004, $"Unsupported image mime_type '{rawMime}' in history_batch.");
                }

                var byteSize = GetRequiredInt64(entry, "byte_size");
                if (byteSize <= 0)
                {
                    throw new ProtocolViolationException(4004, "Image byte_size must be positive in history_batch.");
                }

                if (byteSize > LocalMediaStore.MaxBytes)
                {
                    throw new ProtocolViolationException(4003, $"history_batch image byte_size exceeded {LocalMediaStore.MaxBytes} bytes.");
                }

                var hash = GetRequiredNonEmptyString(entry, "content_hash").ToLowerInvariant();
                if (!IsSha256Hex(hash))
                {
                    throw new ProtocolViolationException(4004, "Invalid image content_hash in history_batch.");
                }

                item = new ClipItem(
                    Id: id,
                    OriginDeviceId: originDeviceId,
                    Seq: seq,
                    ContentType: ContentType.Image,
                    Text: string.Empty,
                    ContentHash: hash,
                    CreatedAtMs: createdAtMs,
                    IsPinned: isPinned,
                    IsDeleted: false,
                    DeletedAtMs: null,
                    UpdatedAtMs: createdAtMs,
                    MediaId: mediaId,
                    MimeType: mimeType,
                    ByteSize: byteSize,
                    Width: GetOptionalNonNegativeInt32(entry, "width"),
                    Height: GetOptionalNonNegativeInt32(entry, "height"));
            }
            else
            {
                var rawText = GetRequiredString(entry, "text");
                var normalized = TextClassifier.NormalizeNewlines(rawText);
                if (Encoding.UTF8.GetByteCount(normalized) > TextClassifier.MaxBytes)
                {
                    throw new ProtocolViolationException(4003, $"history_batch item text exceeded {TextClassifier.MaxBytes} UTF-8 bytes.");
                }

                item = new ClipItem(
                    Id: id,
                    OriginDeviceId: originDeviceId,
                    Seq: seq,
                    ContentType: contentType,
                    Text: normalized,
                    ContentHash: TextClassifier.ComputeHash(normalized),
                    CreatedAtMs: createdAtMs,
                    IsPinned: isPinned,
                    IsDeleted: false,
                    DeletedAtMs: null,
                    UpdatedAtMs: createdAtMs);
            }

            var result = _historyStore.UpsertItem(item);
            if (result.Inserted || result.Deduplicated)
            {
                anyChanged = true;
            }

            if (!highestByOrigin.TryGetValue(originDeviceId, out var current) || seq > current.Seq)
            {
                highestByOrigin[originDeviceId] = (id, seq);
            }
        }

        if (anyChanged)
        {
            HistoryChanged?.Invoke();
        }

        foreach (var (originDeviceId, highest) in highestByOrigin)
        {
            _historyStore.AdvanceAckedSeq(originDeviceId, highest.Seq);
            await sendAsync(BuildAckJson(highest.Id, originDeviceId, highest.Seq)).ConfigureAwait(false);
        }
    }

    private void HandleItemPin(JsonElement root)
    {
        var id = GetRequiredNonEmptyString(root, "id");
        var isPinned = GetRequiredBoolean(root, "is_pinned");
        var updatedAtMs = GetRequiredInt64(root, "updated_at_ms");

        if (_historyStore.SetPinned(id, isPinned, updatedAtMs))
        {
            HistoryChanged?.Invoke();
        }
    }

    private void HandleItemDelete(JsonElement root)
    {
        var id = GetRequiredNonEmptyString(root, "id");
        var deletedAtMs = GetRequiredInt64(root, "deleted_at_ms");
        var mediaId = _historyStore.GetMediaId(id);

        if (_historyStore.DeleteItem(id, deletedAtMs))
        {
            if (mediaId is not null)
            {
                DeleteMediaIfUnreferenced(mediaId);
            }

            HistoryChanged?.Invoke();
        }
    }

    private void HandleClearUnpinned(JsonElement root)
    {
        var clearedBeforeMs = GetRequiredInt64(root, "cleared_before_ms");
        var originDeviceId = GetRequiredNonEmptyString(root, "origin_device_id");
        var candidateMediaIds = _historyStore.GetUnpinnedMediaIdsAtOrBefore(clearedBeforeMs);

        _historyStore.ApplyClearUnpinned(clearedBeforeMs, originDeviceId);
        DeleteMediaListIfUnreferenced(candidateMediaIds);
        HistoryChanged?.Invoke();
    }

    private HelloInfo ParseAndVerifyHello(JsonElement root, string expectedNonce)
    {
        var deviceId = GetRequiredNonEmptyString(root, "device_id");
        var timestampMs = GetRequiredInt64(root, "timestamp_ms");
        var nonce = GetRequiredNonEmptyString(root, "nonce");
        var authProof = GetRequiredNonEmptyString(root, "auth_proof");

        var expectedNonceBytes = Encoding.UTF8.GetBytes(expectedNonce);
        var actualNonceBytes = Encoding.UTF8.GetBytes(nonce);
        if (!CryptographicOperations.FixedTimeEquals(expectedNonceBytes, actualNonceBytes))
        {
            throw new ProtocolViolationException(4001, "Challenge nonce mismatch.");
        }

        if (!PairingAuth.VerifyHmacConstantTime(
                _pairingSecretBase64,
                deviceId,
                timestampMs,
                nonce,
                authProof,
                _clockMs()))
        {
            throw new ProtocolViolationException(4001, "Invalid authentication proof or expired timestamp.");
        }

        long peerLastAckedSeq = 0;
        if (root.TryGetProperty("last_seen_seq_by_peer", out var seqMap))
        {
            if (seqMap.ValueKind != JsonValueKind.Object)
            {
                throw new ProtocolViolationException(4004, "last_seen_seq_by_peer must be an object.");
            }

            if (seqMap.TryGetProperty(_localDeviceId, out var seqVal))
            {
                if (seqVal.ValueKind != JsonValueKind.Number || !seqVal.TryGetInt64(out peerLastAckedSeq) || peerLastAckedSeq < 0)
                {
                    throw new ProtocolViolationException(4004, "Invalid last_seen_seq_by_peer cursor.");
                }
            }
        }

        long peerClearedBeforeMs = 0;
        if (root.TryGetProperty("last_cleared_before_ms", out var clearedEl) && clearedEl.ValueKind != JsonValueKind.Null)
        {
            if (clearedEl.ValueKind != JsonValueKind.Number || !clearedEl.TryGetInt64(out peerClearedBeforeMs))
            {
                throw new ProtocolViolationException(4004, "Invalid last_cleared_before_ms value.");
            }
        }

        return new HelloInfo(deviceId, peerLastAckedSeq, peerClearedBeforeMs);
    }

    private void AppendOfflineMetadataUpdates(
        List<string> messages,
        string originDeviceId,
        long localWatermark,
        long queryAfterUpdatedMs,
        long cursorUpdatedMs,
        HashSet<MetadataKey>? keysAtCursor,
        long? skipMissedAboveSeq,
        List<(MetadataKey Key, long UpdatedMs)> sentMetadataEntries)
    {
        var modified = _historyStore.GetModifiedItemsSince(originDeviceId, queryAfterUpdatedMs);
        foreach (var item in modified)
        {
            if (skipMissedAboveSeq.HasValue && item.Seq > skipMissedAboveSeq.Value)
            {
                continue;
            }

            if (item.UpdatedAtMs < cursorUpdatedMs)
            {
                continue;
            }

            var key = new MetadataKey(item.Id, item.IsDeleted, item.IsPinned);
            if (item.UpdatedAtMs == cursorUpdatedMs && keysAtCursor is not null && keysAtCursor.Contains(key))
            {
                continue;
            }

            if (item.IsDeleted)
            {
                if (ShouldEmitCatchUpDelete(item, localWatermark))
                {
                    messages.Add(BuildItemDeleteJson(item.Id, item.DeletedAtMs ?? item.UpdatedAtMs, _localDeviceId));
                    sentMetadataEntries.Add((key, item.UpdatedAtMs));
                }
            }
            else if (item.IsPinned || item.UpdatedAtMs > item.CreatedAtMs)
            {
                messages.Add(BuildItemPinJson(item.Id, item.IsPinned, item.UpdatedAtMs, _localDeviceId));
                sentMetadataEntries.Add((key, item.UpdatedAtMs));
            }
        }
    }

    private static bool ShouldEmitCatchUpDelete(ClipItem item, long localWatermark) =>
        item.IsPinned ||
        item.CreatedAtMs > localWatermark ||
        item.DeletedAtMs != localWatermark;

    private void AppendHistoryBatches(
        List<string> messages,
        List<ClipItem> activeItems,
        List<(MetadataKey Key, long UpdatedMs)> sentMetadataEntries)
    {
        if (activeItems.Count == 0)
        {
            return;
        }

        var chunk = new List<byte[]>(Math.Min(activeItems.Count, MaxBatchItems));
        var chunkMetadata = new List<(MetadataKey Key, long UpdatedMs)>(Math.Min(activeItems.Count, MaxBatchItems));
        var chunkBytes = HistoryBatchPrefixUtf8.Length + HistoryBatchSuffixUtf8.Length;

        foreach (var item in activeItems)
        {
            var wireItemBytes = item.ContentType == ContentType.Image
                ? JsonSerializer.SerializeToUtf8Bytes(new
                {
                    id = item.Id,
                    origin_device_id = item.OriginDeviceId,
                    seq = item.Seq,
                    content_type = "image",
                    text = string.Empty,
                    media_id = item.MediaId,
                    mime_type = item.MimeType,
                    byte_size = item.ByteSize,
                    width = item.Width,
                    height = item.Height,
                    content_hash = item.ContentHash,
                    created_at_ms = item.CreatedAtMs,
                    is_pinned = item.IsPinned
                }, JsonOptions)
                : JsonSerializer.SerializeToUtf8Bytes(new
                {
                    id = item.Id,
                    origin_device_id = item.OriginDeviceId,
                    seq = item.Seq,
                    content_type = ToWireContentType(item.ContentType),
                    text = item.Text,
                    content_hash = item.ContentHash,
                    created_at_ms = item.CreatedAtMs,
                    is_pinned = item.IsPinned
                }, JsonOptions);

            var singleMessageBytes = HistoryBatchPrefixUtf8.Length + wireItemBytes.Length + HistoryBatchSuffixUtf8.Length;
            if (singleMessageBytes > ClipBridgeWsServer.MaxFrameBytes)
            {
                // Avoid emitting an unsendable frame that would trip 4003 on heavily escaped payloads.
                _log?.Warn($"Skipped history_batch item '{item.Id}' because JSON-encoded size ({singleMessageBytes} bytes) exceeds frame limit.");
                continue;
            }

            var separatorBytes = chunk.Count > 0 ? 1 : 0;
            if (chunk.Count > 0 && (chunk.Count >= MaxBatchItems || chunkBytes + separatorBytes + wireItemBytes.Length > MaxBatchBytes))
            {
                messages.Add(AssembleHistoryBatchJson(chunk));
                sentMetadataEntries.AddRange(chunkMetadata);
                chunk.Clear();
                chunkMetadata.Clear();
                chunkBytes = HistoryBatchPrefixUtf8.Length + HistoryBatchSuffixUtf8.Length;
                separatorBytes = 0;
            }

            chunk.Add(wireItemBytes);
            chunkMetadata.Add((new MetadataKey(item.Id, IsDeleted: false, IsPinned: item.IsPinned), item.UpdatedAtMs));
            chunkBytes += separatorBytes + wireItemBytes.Length;
        }

        if (chunk.Count > 0)
        {
            messages.Add(AssembleHistoryBatchJson(chunk));
            sentMetadataEntries.AddRange(chunkMetadata);
        }
    }

    private static string AssembleHistoryBatchJson(List<byte[]> encodedItems)
    {
        var total = HistoryBatchPrefixUtf8.Length + HistoryBatchSuffixUtf8.Length + Math.Max(0, encodedItems.Count - 1);
        foreach (var item in encodedItems)
        {
            total += item.Length;
        }

        var buffer = new byte[total];
        var offset = 0;
        HistoryBatchPrefixUtf8.CopyTo(buffer, offset);
        offset += HistoryBatchPrefixUtf8.Length;

        for (var i = 0; i < encodedItems.Count; i++)
        {
            if (i > 0)
            {
                buffer[offset++] = (byte)',';
            }

            encodedItems[i].CopyTo(buffer, offset);
            offset += encodedItems[i].Length;
        }

        HistoryBatchSuffixUtf8.CopyTo(buffer, offset);
        return Encoding.UTF8.GetString(buffer);
    }

    private bool IsSessionEpochCurrent(long epoch)
    {
        lock (_stateGate)
        {
            return _latestSessionEpoch == epoch;
        }
    }

    private void RecordSentMetadataLocked(string peerDeviceId, List<(MetadataKey Key, long UpdatedMs)> entries)
    {
        if (entries.Count == 0)
        {
            return;
        }

        if (!_lastSentMetadataByPeer.TryGetValue(peerDeviceId, out var cursor))
        {
            cursor = new SentMetadataCursor();
            _lastSentMetadataByPeer[peerDeviceId] = cursor;
        }

        foreach (var (key, updatedMs) in entries)
        {
            if (updatedMs > cursor.UpdatedMs)
            {
                cursor.UpdatedMs = updatedMs;
                cursor.KeysAtUpdatedMs.Clear();
                cursor.KeysAtUpdatedMs.Add(key);
            }
            else if (updatedMs == cursor.UpdatedMs)
            {
                cursor.KeysAtUpdatedMs.Add(key);
            }
        }
    }

    private void RecordLiveSentMetadataIfCompleted(string peerDeviceId, long sentEpoch, MetadataKey key, long updatedMs)
    {
        lock (_stateGate)
        {
            if (_latestSessionEpoch != sentEpoch || !_catchUpCompleted)
            {
                return;
            }

            if (!_lastSentMetadataByPeer.TryGetValue(peerDeviceId, out var cursor))
            {
                cursor = new SentMetadataCursor();
                _lastSentMetadataByPeer[peerDeviceId] = cursor;
            }

            if (updatedMs > cursor.UpdatedMs)
            {
                cursor.UpdatedMs = updatedMs;
                cursor.KeysAtUpdatedMs.Clear();
                cursor.KeysAtUpdatedMs.Add(key);
            }
            else if (updatedMs == cursor.UpdatedMs)
            {
                cursor.KeysAtUpdatedMs.Add(key);
            }
        }
    }

    private bool WasRecentlySeen(string id, string originDeviceId, long seq)
    {
        lock (_stateGate)
        {
            return _recentSeenIds.Contains(id) || _recentSeenOriginSeqs.Contains((originDeviceId, seq));
        }
    }

    private void RecordRecentlySeen(string id, string originDeviceId, long seq)
    {
        lock (_stateGate)
        {
            var key = (originDeviceId, seq);
            if (_recentSeenIds.Contains(id) || _recentSeenOriginSeqs.Contains(key))
            {
                return;
            }

            if (_recentSeenOrder.Count >= MaxRecentSeenEntries)
            {
                var evicted = _recentSeenOrder.Dequeue();
                _recentSeenIds.Remove(evicted.Id);
                _recentSeenOriginSeqs.Remove((evicted.OriginDeviceId, evicted.Seq));
            }

            _recentSeenIds.Add(id);
            _recentSeenOriginSeqs.Add(key);
            _recentSeenOrder.Enqueue((id, originDeviceId, seq));
        }
    }

    private string BuildHelloAckJson(string peerDeviceId)
    {
        var lastSeen = new Dictionary<string, long>(StringComparer.Ordinal)
        {
            [peerDeviceId] = _historyStore.GetLastAckedSeq(peerDeviceId)
        };

        return JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "hello_ack",
            device_id = _localDeviceId,
            server_time_ms = _clockMs(),
            last_seen_seq_by_peer = lastSeen,
            last_cleared_before_ms = _historyStore.GetLastClearedBeforeMs()
        }, JsonOptions);
    }

    private static string BuildClipPushJson(
        string id,
        long? seq,
        string originDeviceId,
        ContentType contentType,
        bool persistInHistory,
        string text,
        string contentHash,
        long createdAtMs) =>
        JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "clip_push",
            id,
            seq,
            origin_device_id = originDeviceId,
            content_type = ToWireContentType(contentType),
            persist_in_history = persistInHistory,
            text,
            content_hash = contentHash,
            created_at_ms = createdAtMs
        }, JsonOptions);

    private static string BuildAckJson(string id, string originDeviceId, long seq) =>
        JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "ack",
            id,
            origin_device_id = originDeviceId,
            seq
        }, JsonOptions);

    private static string BuildItemPinJson(string id, bool isPinned, long updatedAtMs, string originDeviceId) =>
        JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "item_pin",
            id,
            is_pinned = isPinned,
            updated_at_ms = updatedAtMs,
            origin_device_id = originDeviceId
        }, JsonOptions);

    private static string BuildItemDeleteJson(string id, long deletedAtMs, string originDeviceId) =>
        JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "item_delete",
            id,
            deleted_at_ms = deletedAtMs,
            origin_device_id = originDeviceId
        }, JsonOptions);

    private static string BuildClearUnpinnedJson(long clearedBeforeMs, string originDeviceId) =>
        JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "clear_unpinned",
            cleared_before_ms = clearedBeforeMs,
            origin_device_id = originDeviceId
        }, JsonOptions);

    private void DispatchSend(string json)
    {
        Func<string, Task>? sender;
        lock (_stateGate)
        {
            sender = _activeSender;
        }

        if (sender is null)
        {
            return;
        }

        try
        {
            var task = sender(json);
            if (!task.IsCompleted)
            {
                _ = ObserveSendAsync(task);
            }
            else if (task.IsFaulted)
            {
                _log?.Warn($"Outbound sync send failed: {task.Exception?.GetBaseException().Message}");
            }
        }
        catch (Exception ex)
        {
            _log?.Warn($"Outbound sync send failed: {ex.Message}");
        }
    }

    private async Task ObserveSendAsync(Task sendTask)
    {
        try
        {
            await sendTask.ConfigureAwait(false);
        }
        catch (Exception ex)
        {
            _log?.Warn($"Outbound sync send failed: {ex.Message}");
        }
    }

    private async Task<(bool Sent, string? PeerDeviceId, long Epoch)> SendIfConnectedAsync(string json)
    {
        Func<string, Task>? sender;
        string? peerDeviceId;
        long epoch;
        lock (_stateGate)
        {
            sender = _activeSender;
            peerDeviceId = _connectedPeerDeviceId;
            epoch = _latestSessionEpoch;
        }

        if (sender is null)
        {
            return (false, null, 0);
        }

        try
        {
            await sender(json).ConfigureAwait(false);
            return (true, peerDeviceId, epoch);
        }
        catch (Exception ex)
        {
            _log?.Warn($"Outbound sync send failed: {ex.Message}");
            return (false, null, 0);
        }
    }

    private static JsonDocument ParseAndValidateEnvelope(string json, out string type)
    {
        JsonDocument doc;
        try
        {
            doc = JsonDocument.Parse(json);
        }
        catch (JsonException)
        {
            throw new ProtocolViolationException(4004, "Malformed JSON payload.");
        }

        try
        {
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object)
            {
                throw new ProtocolViolationException(4004, "Protocol message must be a JSON object.");
            }

            if (!root.TryGetProperty("v", out var versionEl) ||
                versionEl.ValueKind != JsonValueKind.Number ||
                !versionEl.TryGetInt32(out var version) ||
                version != ProtocolVersion)
            {
                throw new ProtocolViolationException(4002, "Unsupported or missing protocol version.");
            }

            type = GetRequiredNonEmptyString(root, "type");
            return doc;
        }
        catch
        {
            doc.Dispose();
            throw;
        }
    }

    private static string GetRequiredNonEmptyString(JsonElement element, string propertyName)
    {
        if (!element.TryGetProperty(propertyName, out var prop) ||
            prop.ValueKind != JsonValueKind.String)
        {
            throw new ProtocolViolationException(4004, $"Missing or invalid string field '{propertyName}'.");
        }

        var value = prop.GetString();
        if (string.IsNullOrWhiteSpace(value))
        {
            throw new ProtocolViolationException(4004, $"Field '{propertyName}' must not be empty.");
        }

        return value;
    }

    private static string GetRequiredString(JsonElement element, string propertyName)
    {
        if (!element.TryGetProperty(propertyName, out var prop) ||
            prop.ValueKind != JsonValueKind.String)
        {
            throw new ProtocolViolationException(4004, $"Missing or invalid string field '{propertyName}'.");
        }

        return prop.GetString() ?? string.Empty;
    }

    private static long GetRequiredInt64(JsonElement element, string propertyName)
    {
        if (!element.TryGetProperty(propertyName, out var prop) ||
            prop.ValueKind != JsonValueKind.Number ||
            !prop.TryGetInt64(out var value))
        {
            throw new ProtocolViolationException(4004, $"Missing or invalid integer field '{propertyName}'.");
        }

        return value;
    }

    private static bool GetRequiredBoolean(JsonElement element, string propertyName)
    {
        if (!element.TryGetProperty(propertyName, out var prop) ||
            prop.ValueKind is not (JsonValueKind.True or JsonValueKind.False))
        {
            throw new ProtocolViolationException(4004, $"Missing or invalid boolean field '{propertyName}'.");
        }

        return prop.GetBoolean();
    }

    private static string BuildImageClipPushJson(ClipItem item) =>
        JsonSerializer.Serialize(new
        {
            v = ProtocolVersion,
            type = "clip_push",
            id = item.Id,
            seq = item.Seq,
            origin_device_id = item.OriginDeviceId,
            content_type = "image",
            persist_in_history = true,
            text = string.Empty,
            media_id = item.MediaId,
            mime_type = item.MimeType,
            byte_size = item.ByteSize,
            width = item.Width,
            height = item.Height,
            content_hash = item.ContentHash,
            created_at_ms = item.CreatedAtMs
        }, JsonOptions);

    private void DeleteMediaIfUnreferenced(string mediaId)
    {
        if (_mediaStore is null || !LocalMediaStore.ValidateMediaId(mediaId))
        {
            return;
        }

        var referenced = _historyStore.GetReferencedMediaIds();
        if (!referenced.Contains(mediaId))
        {
            _mediaStore.Delete(mediaId);
        }
    }

    private void DeleteMediaListIfUnreferenced(IReadOnlyList<string> candidateMediaIds)
    {
        if (_mediaStore is null || candidateMediaIds.Count == 0)
        {
            return;
        }

        var referenced = _historyStore.GetReferencedMediaIds();
        foreach (var mediaId in candidateMediaIds)
        {
            if (!referenced.Contains(mediaId))
            {
                _mediaStore.Delete(mediaId);
            }
        }
    }

    private static int GetOptionalNonNegativeInt32(JsonElement element, string propertyName)
    {
        if (!element.TryGetProperty(propertyName, out var prop) || prop.ValueKind == JsonValueKind.Null)
        {
            return 0;
        }

        if (prop.ValueKind != JsonValueKind.Number || !prop.TryGetInt32(out var value) || value < 0)
        {
            throw new ProtocolViolationException(4004, $"Invalid non-negative integer field '{propertyName}'.");
        }

        return value;
    }

    private static bool IsSha256Hex(string value)
    {
        if (value.Length != 64)
        {
            return false;
        }

        foreach (var ch in value)
        {
            if (!char.IsAsciiHexDigitLower(ch))
            {
                return false;
            }
        }

        return true;
    }

    private static string ToWireContentType(ContentType contentType) => contentType switch
    {
        ContentType.Text => "text",
        ContentType.Url => "url",
        ContentType.Otp => "otp",
        ContentType.Image => "image",
        _ => throw new ArgumentOutOfRangeException(nameof(contentType), contentType, "Unsupported content type.")
    };

    private static bool TryParseWireContentType(string value, out ContentType contentType)
    {
        switch (value)
        {
            case "text":
                contentType = ContentType.Text;
                return true;
            case "url":
                contentType = ContentType.Url;
                return true;
            case "otp":
                contentType = ContentType.Otp;
                return true;
            case "image":
                contentType = ContentType.Image;
                return true;
            default:
                contentType = default;
                return false;
        }
    }
}
