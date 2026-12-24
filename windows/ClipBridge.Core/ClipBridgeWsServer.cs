using System.Collections.Concurrent;
using System.Net;
using System.Net.NetworkInformation;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;
using System.Threading.Channels;

namespace ClipBridge.Core;

/// <summary>
/// Lightweight RFC 6455 WebSocket server built on <see cref="TcpListener"/> and
/// <see cref="WebSocket.CreateFromStream(Stream, WebSocketCreationOptions)"/>.
/// Requires no admin privileges, no <c>netsh</c> URL ACL, and no Kestrel dependency,
/// and binds strictly to the configured Tailscale IPv4 address (never <c>0.0.0.0</c>).
/// </summary>
public sealed class ClipBridgeWsServer : IAsyncDisposable
{
    /// <summary>Default WebSocket port specified by schema v1.</summary>
    public const int DefaultPort = 47651;

    /// <summary>Maximum allowed inbound WebSocket message size in bytes (1 MiB envelope cap).</summary>
    public const int MaxFrameBytes = 1024 * 1024;

    private const int MaxHttpHeaderBytes = 16 * 1024;
    private const string WebSocketGuid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";

    private static readonly TimeSpan HandshakeTimeout = TimeSpan.FromSeconds(10);
    private static readonly TimeSpan KeepAliveInterval = TimeSpan.FromSeconds(25);
    private static readonly TimeSpan CloseTimeout = TimeSpan.FromSeconds(2);
    private static readonly UTF8Encoding StrictUtf8 = new(encoderShouldEmitUTF8Identifier: false, throwOnInvalidBytes: true);

    private readonly SyncEngine _syncEngine;
    private readonly DiagnosticLog? _log;
    private readonly LocalMediaStore? _mediaStore;
    private readonly bool _allowLoopbackForTesting;
    private readonly Lock _sessionGate = new();
    private readonly SemaphoreSlim _lifecycleGate = new(1, 1);
    private readonly ConcurrentDictionary<long, Task> _clientTasks = new();
    private readonly TimeSpan _handshakeTimeout;

    private TcpListener? _listener;
    private CancellationTokenSource? _acceptCts;
    private Task? _acceptTask;
    private PeerSession? _activeSession;
    private long _nextClientId;
    private int _configuredPort;
    private IPAddress? _boundAddress;
    private bool _networkSubscribed;
    private bool _disposed;

    /// <summary>
    /// Creates a new <see cref="ClipBridgeWsServer"/> delegating protocol handling to <paramref name="syncEngine"/>.
    /// </summary>
    /// <param name="syncEngine">Sync engine handling authentication, catch-up, and live sync.</param>
    /// <param name="log">Optional diagnostic logger.</param>
    /// <param name="allowLoopbackForTesting">Permits binding to <c>127.0.0.1</c>/<c>::1</c> in automated tests only; wildcard/LAN binds remain forbidden.</param>
    /// <param name="defaultPort">Default port used by <see cref="RebindOnNetworkChangeAsync"/> before <see cref="StartAsync"/> sets one.</param>
    /// <param name="handshakeTimeout">Optional override for the authentication handshake timeout (defaults to 10 seconds).</param>
    public ClipBridgeWsServer(
        SyncEngine syncEngine,
        DiagnosticLog? log = null,
        bool allowLoopbackForTesting = false,
        int defaultPort = DefaultPort,
        TimeSpan? handshakeTimeout = null,
        LocalMediaStore? mediaStore = null)
    {
        ArgumentNullException.ThrowIfNull(syncEngine);
        ArgumentOutOfRangeException.ThrowIfLessThan(defaultPort, 0);
        ArgumentOutOfRangeException.ThrowIfGreaterThan(defaultPort, 65535);
        if (handshakeTimeout.HasValue && handshakeTimeout.Value <= TimeSpan.Zero)
        {
            throw new ArgumentOutOfRangeException(nameof(handshakeTimeout), "Handshake timeout must be positive.");
        }

        _syncEngine = syncEngine;
        _log = log;
        _mediaStore = mediaStore;
        _allowLoopbackForTesting = allowLoopbackForTesting;
        _configuredPort = defaultPort;
        _handshakeTimeout = handshakeTimeout ?? HandshakeTimeout;
    }

    /// <summary>The currently bound endpoint, or <c>null</c> when stopped.</summary>
    public IPEndPoint? BoundEndPoint { get; private set; }

    /// <summary>The currently bound TCP port, or <c>null</c> when stopped.</summary>
    public int? BoundPort => BoundEndPoint?.Port;

    /// <summary>
    /// Validates <paramref name="bindAddress"/>, binds strictly to <c>bindAddress:port</c>,
    /// and begins accepting WebSocket connections on <c>/ws</c>.
    /// </summary>
    public async Task StartAsync(IPAddress bindAddress, int port, CancellationToken ct = default)
    {
        ValidateBindAddress(bindAddress);
        ArgumentOutOfRangeException.ThrowIfLessThan(port, 0);
        ArgumentOutOfRangeException.ThrowIfGreaterThan(port, 65535);

        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            ObjectDisposedException.ThrowIf(_disposed, this);
            await StopListenerCoreAsync().ConfigureAwait(false);

            var listener = new TcpListener(bindAddress, port);
            listener.Start();

            var localEndpoint = (IPEndPoint)listener.LocalEndpoint;
            _listener = listener;
            _boundAddress = bindAddress;
            BoundEndPoint = localEndpoint;
            if (port > 0)
            {
                _configuredPort = port;
            }
            else if (_configuredPort == 0)
            {
                _configuredPort = localEndpoint.Port;
            }

            var cts = new CancellationTokenSource();
            _acceptCts = cts;
            _syncEngine.SetConnectionStatus(ConnectionStatus.Reconnecting, "Waiting for phone connection");
            _log?.Info($"WebSocket server listening on ws://{localEndpoint}/ws");

            _acceptTask = Task.Run(() => RunAcceptLoopAsync(listener, cts.Token));
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    /// <summary>
    /// Sends a JSON text message to the currently authenticated peer in strict FIFO order.
    /// No-ops if no authenticated peer is currently connected.
    /// </summary>
    public Task SendJsonAsync(string json, CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(json);

        PeerSession? session;
        lock (_sessionGate)
        {
            session = _activeSession;
        }

        return session is null ? Task.CompletedTask : session.SendJsonAsync(json, ct);
    }

    /// <summary>
    /// Subscribes to <see cref="NetworkChange.NetworkAddressChanged"/> and immediately checks the
    /// current Tailscale IPv4 address, rebinding if it appears or changes and stopping if Tailscale goes off.
    /// Never falls back to <c>0.0.0.0</c>.
    /// </summary>
    public Task RebindOnNetworkChangeAsync(CancellationToken ct = default) =>
        RebindCoreAsync(subscribeToNetworkChanges: true, ct);

    /// <inheritdoc />
    public async ValueTask DisposeAsync()
    {
        try
        {
            await _lifecycleGate.WaitAsync().ConfigureAwait(false);
        }
        catch (ObjectDisposedException)
        {
            return;
        }

        try
        {
            if (_disposed)
            {
                return;
            }

            _disposed = true;
            if (_networkSubscribed)
            {
                NetworkChange.NetworkAddressChanged -= OnNetworkAddressChanged;
                _networkSubscribed = false;
            }

            await StopListenerCoreAsync().ConfigureAwait(false);
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    private void ValidateBindAddress(IPAddress bindAddress)
    {
        ArgumentNullException.ThrowIfNull(bindAddress);

        if (bindAddress.Equals(IPAddress.Any) ||
            bindAddress.Equals(IPAddress.IPv6Any) ||
            bindAddress.Equals(IPAddress.Broadcast) ||
            bindAddress.Equals(IPAddress.None))
        {
            throw new ArgumentException("Wildcard or broadcast bind addresses are forbidden.", nameof(bindAddress));
        }

        if (TailscaleDetector.IsTailscaleAddress(bindAddress))
        {
            return;
        }

        if (_allowLoopbackForTesting && IPAddress.IsLoopback(bindAddress))
        {
            return;
        }

        throw new ArgumentException(
            "ClipBridgeWsServer must bind exclusively to a Tailscale IPv4 address (100.64.0.0/10).",
            nameof(bindAddress));
    }

    private void OnNetworkAddressChanged(object? sender, EventArgs e)
    {
        _ = Task.Run(async () =>
        {
            try
            {
                await RebindCoreAsync(subscribeToNetworkChanges: false, CancellationToken.None).ConfigureAwait(false);
            }
            catch (ObjectDisposedException)
            {
            }
            catch (Exception ex)
            {
                _log?.Warn($"Network-change rebind failed: {ex.Message}");
            }
        });
    }

    private async Task RebindCoreAsync(bool subscribeToNetworkChanges, CancellationToken ct)
    {
        await _lifecycleGate.WaitAsync(ct).ConfigureAwait(false);
        try
        {
            if (_disposed)
            {
                return;
            }

            if (subscribeToNetworkChanges && !_networkSubscribed)
            {
                NetworkChange.NetworkAddressChanged += OnNetworkAddressChanged;
                _networkSubscribed = true;
            }

            var detected = TailscaleDetector.DetectTailscaleIpv4();
            if (detected is null)
            {
                if (_boundAddress is not null && !(_allowLoopbackForTesting && IPAddress.IsLoopback(_boundAddress)))
                {
                    await StopListenerCoreAsync().ConfigureAwait(false);
                }

                _syncEngine.SetConnectionStatus(ConnectionStatus.TailscaleOff, "Tailscale off");
                _log?.Warn("Tailscale IPv4 address unavailable; server not bound.");
                return;
            }

            var tailscaleIp = IPAddress.Parse(detected);
            if (_listener is not null && Equals(_boundAddress, tailscaleIp))
            {
                return;
            }

            await StopListenerCoreAsync().ConfigureAwait(false);

            var listener = new TcpListener(tailscaleIp, _configuredPort);
            listener.Start();

            var localEndpoint = (IPEndPoint)listener.LocalEndpoint;
            _listener = listener;
            _boundAddress = tailscaleIp;
            BoundEndPoint = localEndpoint;
            var cts = new CancellationTokenSource();
            _acceptCts = cts;
            _syncEngine.SetConnectionStatus(ConnectionStatus.Reconnecting, "Waiting for phone connection");
            _log?.Info($"Rebound WebSocket server to ws://{localEndpoint}/ws");
            _acceptTask = Task.Run(() => RunAcceptLoopAsync(listener, cts.Token));
        }
        finally
        {
            _lifecycleGate.Release();
        }
    }

    private async Task StopListenerCoreAsync()
    {
        var cts = _acceptCts;
        _acceptCts = null;

        var listener = _listener;
        _listener = null;
        _boundAddress = null;
        BoundEndPoint = null;

        var acceptTask = _acceptTask;
        _acceptTask = null;

        if (cts is not null)
        {
            await cts.CancelAsync().ConfigureAwait(false);
        }

        listener?.Stop();

        PeerSession? active;
        lock (_sessionGate)
        {
            active = _activeSession;
            _activeSession = null;
            _syncEngine.AdvanceSessionEpoch();
        }

        if (active is not null)
        {
            _syncEngine.DeactivatePeer(active.SendJsonAsync, ConnectionStatus.Reconnecting, "Waiting for phone connection");
            await CloseAndDisposeSessionAsync(active, (int)WebSocketCloseStatus.NormalClosure, "Server stopping.").ConfigureAwait(false);
        }

        if (acceptTask is not null)
        {
            try
            {
                await acceptTask.ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is OperationCanceledException or SocketException or ObjectDisposedException)
            {
            }
        }

        var remainingClients = _clientTasks.Values.ToArray();
        if (remainingClients.Length > 0)
        {
            try
            {
                await Task.WhenAll(remainingClients).WaitAsync(CloseTimeout).ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is TimeoutException or OperationCanceledException)
            {
            }
        }

        cts?.Dispose();
    }

    private async Task RunAcceptLoopAsync(TcpListener listener, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            TcpClient client;
            try
            {
                client = await listener.AcceptTcpClientAsync(ct).ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is OperationCanceledException or SocketException or ObjectDisposedException)
            {
                break;
            }

            client.NoDelay = true;
            var clientId = Interlocked.Increment(ref _nextClientId);
            var clientTask = HandleClientAsync(clientId, client, ct);
            _clientTasks[clientId] = clientTask;
            _ = clientTask.ContinueWith(
                (_, state) => _clientTasks.TryRemove((long)state!, out Task? _),
                clientId,
                CancellationToken.None,
                TaskContinuationOptions.ExecuteSynchronously,
                TaskScheduler.Default);
        }
    }

    private async Task HandleClientAsync(long clientId, TcpClient client, CancellationToken serverCt)
    {
        WebSocket? webSocket = null;
        PeerSession? session = null;

        try
        {
            using var _ = client;
            using var stream = client.GetStream();
            using var handshakeCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
            handshakeCts.CancelAfter(_handshakeTimeout);

            var acceptValue = await PerformHttpRequestOrUpgradeAsync(stream, handshakeCts.Token, serverCt).ConfigureAwait(false);
            if (acceptValue is null)
            {
                return;
            }

            webSocket = WebSocket.CreateFromStream(stream, new WebSocketCreationOptions
            {
                IsServer = true,
                KeepAliveInterval = KeepAliveInterval
            });

            var challengeJson = _syncEngine.BuildChallengeJson(out var nonce);
            var challengeBytes = Encoding.UTF8.GetBytes(challengeJson);
            await webSocket.SendAsync(challengeBytes, WebSocketMessageType.Text, endOfMessage: true, handshakeCts.Token)
                .ConfigureAwait(false);

            // Race ReceiveAsync against Task.Delay without cancelling ReceiveAsync itself so ManagedWebSocket
            // stays Open and can emit the RFC 6455 close code 4001 frame on timeout.
            string? helloJson;
            using (var delayCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt))
            {
                var receiveTask = ReceiveMessageAsync(webSocket, CancellationToken.None);
                var delayTask = Task.Delay(_handshakeTimeout, delayCts.Token);
                var completed = await Task.WhenAny(receiveTask, delayTask).ConfigureAwait(false);

                if (completed != receiveTask)
                {
                    var closeCode = serverCt.IsCancellationRequested
                        ? (int)WebSocketCloseStatus.NormalClosure
                        : 4001;
                    var reason = serverCt.IsCancellationRequested
                        ? "Server stopping."
                        : "Authentication handshake timed out.";
                    await TryCloseSocketAsync(webSocket, closeCode, reason).ConfigureAwait(false);
                    ObserveBackgroundTask(receiveTask);
                    return;
                }

                await delayCts.CancelAsync().ConfigureAwait(false);
                try
                {
                    helloJson = await receiveTask.ConfigureAwait(false);
                }
                catch (ProtocolViolationException ex)
                {
                    await TryCloseSocketAsync(webSocket, ex.CloseCode, ex.Message).ConfigureAwait(false);
                    return;
                }
            }

            if (helloJson is null)
            {
                return;
            }

            HelloInfo hello;
            try
            {
                hello = _syncEngine.ValidateHello(helloJson, nonce);
            }
            catch (ProtocolViolationException ex)
            {
                _log?.Warn($"Rejected client #{clientId} during handshake ({ex.CloseCode}): {ex.Message}");
                await TryCloseSocketAsync(webSocket, ex.CloseCode, ex.Message).ConfigureAwait(false);
                return;
            }

            session = new PeerSession(webSocket, _log);
            // Own lifecycle now via PeerSession; prevent fallback dispose below from closing early.
            webSocket = null;

            PeerSession? previous;
            long sessionEpoch;
            lock (_sessionGate)
            {
                if (_disposed || serverCt.IsCancellationRequested)
                {
                    sessionEpoch = -1;
                    previous = null;
                }
                else
                {
                    previous = _activeSession;
                    _activeSession = session;
                    sessionEpoch = _syncEngine.AdvanceSessionEpoch();
                }
            }

            if (sessionEpoch < 0)
            {
                await CloseAndDisposeSessionAsync(session, (int)WebSocketCloseStatus.NormalClosure, "Server stopping.").ConfigureAwait(false);
                return;
            }

            // Activate new session with monotonic epoch before closing previous so status stays Connected without flicker
            // and stale superseded/stopped sessions can never clobber SyncEngine._activeSender.
            try
            {
                await _syncEngine.ActivateAuthenticatedPeerAsync(hello, session.SendJsonAsync, sessionEpoch).ConfigureAwait(false);
            }
            finally
            {
                if (previous is not null)
                {
                    _log?.Info("Superseding previous authenticated peer connection with close code 4005.");
                    await CloseAndDisposeSessionAsync(previous, 4005, "Superseded by newer authenticated connection.").ConfigureAwait(false);
                }
            }

            while (!session.Cts.IsCancellationRequested && session.Socket.State == WebSocketState.Open)
            {
                string? messageJson;
                try
                {
                    messageJson = await ReceiveMessageAsync(session.Socket, session.Cts.Token).ConfigureAwait(false);
                }
                catch (ProtocolViolationException ex)
                {
                    _log?.Warn($"Closing peer connection ({ex.CloseCode}): {ex.Message}");
                    DeactivateIfCurrentSession(session);
                    await CloseAndDisposeSessionAsync(session, ex.CloseCode, ex.Message).ConfigureAwait(false);
                    return;
                }

                if (messageJson is null)
                {
                    break;
                }

                try
                {
                    await _syncEngine.HandleIncomingMessage(messageJson, session.SendJsonAsync).ConfigureAwait(false);
                }
                catch (ProtocolViolationException ex)
                {
                    _log?.Warn($"Closing peer connection ({ex.CloseCode}): {ex.Message}");
                    DeactivateIfCurrentSession(session);
                    await CloseAndDisposeSessionAsync(session, ex.CloseCode, ex.Message).ConfigureAwait(false);
                    return;
                }
            }
        }
        catch (Exception ex) when (ex is OperationCanceledException or IOException or WebSocketException or SocketException or ObjectDisposedException)
        {
            // Normal disconnect or shutdown path.
        }
        catch (Exception ex)
        {
            _log?.Error($"Unexpected client handler error: {ex.Message}");
        }
        finally
        {
            if (session is not null)
            {
                DeactivateIfCurrentSession(session);
                await session.DisposeAsync().ConfigureAwait(false);
            }
            else
            {
                webSocket?.Dispose();
            }
        }
    }

    private void DeactivateIfCurrentSession(PeerSession session)
    {
        var wasCurrent = false;
        lock (_sessionGate)
        {
            if (ReferenceEquals(_activeSession, session))
            {
                _activeSession = null;
                _syncEngine.AdvanceSessionEpoch();
                wasCurrent = true;
            }
        }

        if (wasCurrent)
        {
            _syncEngine.DeactivatePeer(session.SendJsonAsync, ConnectionStatus.Reconnecting, "Waiting for phone connection");
        }
    }

    private async Task<string?> PerformHttpRequestOrUpgradeAsync(
        NetworkStream stream,
        CancellationToken headerCt,
        CancellationToken serverCt)
    {
        var headerText = await ReadHttpHeaderAsync(stream, headerCt).ConfigureAwait(false);
        if (headerText is null)
        {
            return null;
        }

        var lines = headerText.Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
        if (lines.Length == 0)
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", headerCt).ConfigureAwait(false);
            return null;
        }

        var requestParts = lines[0].Split(' ');
        if (requestParts.Length != 3 || !string.Equals(requestParts[2], "HTTP/1.1", StringComparison.Ordinal))
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", headerCt).ConfigureAwait(false);
            return null;
        }

        var method = requestParts[0];
        var rawTarget = requestParts[1];
        var queryIndex = rawTarget.IndexOf('?');
        var path = queryIndex >= 0 ? rawTarget[..queryIndex] : rawTarget;

        var headers = new Dictionary<string, string>(StringComparer.OrdinalIgnoreCase);
        for (var i = 1; i < lines.Length; i++)
        {
            var colon = lines[i].IndexOf(':');
            if (colon <= 0)
            {
                await SendHttpErrorAsync(stream, "400 Bad Request", headerCt).ConfigureAwait(false);
                return null;
            }

            var name = lines[i][..colon].Trim();
            var value = lines[i][(colon + 1)..].Trim();
            headers[name] = value;
        }

        if (path.StartsWith("/media/", StringComparison.Ordinal))
        {
            await HandleMediaHttpRequestAsync(stream, method, path, headers, serverCt).ConfigureAwait(false);
            return null;
        }

        if (!string.Equals(method, "GET", StringComparison.Ordinal))
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", headerCt).ConfigureAwait(false);
            return null;
        }

        if (!string.Equals(path, "/ws", StringComparison.Ordinal))
        {
            await SendHttpErrorAsync(stream, "404 Not Found", headerCt).ConfigureAwait(false);
            return null;
        }

        if (!headers.TryGetValue("Upgrade", out var upgrade) ||
            !string.Equals(upgrade, "websocket", StringComparison.OrdinalIgnoreCase) ||
            !headers.TryGetValue("Connection", out var connection) ||
            !ContainsHeaderToken(connection, "upgrade") ||
            !headers.TryGetValue("Sec-WebSocket-Version", out var wsVersion) ||
            !string.Equals(wsVersion, "13", StringComparison.Ordinal) ||
            !headers.TryGetValue("Sec-WebSocket-Key", out var wsKey) ||
            string.IsNullOrWhiteSpace(wsKey) ||
            wsKey.Length > 64)
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", headerCt).ConfigureAwait(false);
            return null;
        }

        // SHA-1 is mandated by RFC 6455 Section 1.3 for Sec-WebSocket-Accept derivation (not used for authentication).
        var acceptInput = Encoding.ASCII.GetBytes(wsKey.Trim() + WebSocketGuid);
        var acceptValue = Convert.ToBase64String(SHA1.HashData(acceptInput));

        var response =
            "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            $"Sec-WebSocket-Accept: {acceptValue}\r\n" +
            "\r\n";

        var responseBytes = Encoding.ASCII.GetBytes(response);
        await stream.WriteAsync(responseBytes, headerCt).ConfigureAwait(false);
        await stream.FlushAsync(headerCt).ConfigureAwait(false);
        return acceptValue;
    }

    private async Task HandleMediaHttpRequestAsync(
        NetworkStream stream,
        string method,
        string rawPath,
        Dictionary<string, string> headers,
        CancellationToken serverCt)
    {
        using var transferCts = CancellationTokenSource.CreateLinkedTokenSource(serverCt);
        transferCts.CancelAfter(TimeSpan.FromSeconds(60));
        var ct = transferCts.Token;

        if (!string.Equals(method, "PUT", StringComparison.Ordinal) &&
            !string.Equals(method, "GET", StringComparison.Ordinal))
        {
            await SendHttpErrorAsync(stream, "405 Method Not Allowed", ct).ConfigureAwait(false);
            return;
        }

        var mediaId = rawPath["/media/".Length..];
        if (!LocalMediaStore.ValidateMediaId(mediaId))
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", ct).ConfigureAwait(false);
            return;
        }

        var exactPath = "/media/" + mediaId;
        headers.TryGetValue("X-ClipBridge-Device", out var deviceId);
        headers.TryGetValue("X-ClipBridge-Timestamp", out var timestampHeader);
        headers.TryGetValue("X-ClipBridge-Auth", out var authHeader);

        if (!_syncEngine.VerifyHttpRequestAuth(deviceId, method, exactPath, timestampHeader, authHeader))
        {
            await SendHttpErrorAsync(stream, "401 Unauthorized", ct).ConfigureAwait(false);
            return;
        }

        if (_mediaStore is null)
        {
            await SendHttpErrorAsync(stream, "404 Not Found", ct).ConfigureAwait(false);
            return;
        }

        if (string.Equals(method, "GET", StringComparison.Ordinal))
        {
            var filePath = _mediaStore.TryGetPath(mediaId);
            var mimeType = _mediaStore.TryGetMimeType(mediaId);
            if (filePath is null || mimeType is null || !File.Exists(filePath))
            {
                await SendHttpErrorAsync(stream, "404 Not Found", ct).ConfigureAwait(false);
                return;
            }

            FileStream fs;
            try
            {
                fs = new FileStream(
                    filePath,
                    FileMode.Open,
                    FileAccess.Read,
                    FileShare.Read,
                    bufferSize: 64 * 1024,
                    options: FileOptions.Asynchronous | FileOptions.SequentialScan);
            }
            catch (Exception ex) when (ex is FileNotFoundException or DirectoryNotFoundException)
            {
                await SendHttpErrorAsync(stream, "404 Not Found", ct).ConfigureAwait(false);
                return;
            }

            await using (fs)
            {
                var responseHeader =
                    "HTTP/1.1 200 OK\r\n" +
                    $"Content-Type: {mimeType}\r\n" +
                    $"Content-Length: {fs.Length}\r\n" +
                    "Connection: close\r\n\r\n";
                var headerBytes = Encoding.ASCII.GetBytes(responseHeader);
                await stream.WriteAsync(headerBytes, ct).ConfigureAwait(false);
                await fs.CopyToAsync(stream, 64 * 1024, ct).ConfigureAwait(false);
                await stream.FlushAsync(ct).ConfigureAwait(false);
                return;
            }
        }

        // PUT /media/{media_id}
        if (!headers.TryGetValue("Content-Type", out var rawContentType) ||
            !LocalMediaStore.TryNormalizeMimeType(rawContentType, out var normalizedMime, out _))
        {
            await SendHttpErrorAsync(stream, "415 Unsupported Media Type", ct).ConfigureAwait(false);
            return;
        }

        if (!headers.TryGetValue("Content-Length", out var contentLengthHeader) ||
            string.IsNullOrWhiteSpace(contentLengthHeader))
        {
            await SendHttpErrorAsync(stream, "411 Length Required", ct).ConfigureAwait(false);
            return;
        }

        if (!long.TryParse(contentLengthHeader.Trim(), System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out var contentLength) ||
            contentLength <= 0)
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", ct).ConfigureAwait(false);
            return;
        }

        if (contentLength > LocalMediaStore.MaxBytes)
        {
            await SendHttpErrorAsync(stream, "413 Payload Too Large", ct).ConfigureAwait(false);
            return;
        }

        string? expectedHash = null;
        if (headers.TryGetValue("X-ClipBridge-Hash", out var hashHeader) && !string.IsNullOrWhiteSpace(hashHeader))
        {
            expectedHash = hashHeader.Trim().ToLowerInvariant();
        }

        if (headers.TryGetValue("Expect", out var expect) &&
            string.Equals(expect, "100-continue", StringComparison.OrdinalIgnoreCase))
        {
            var cont = Encoding.ASCII.GetBytes("HTTP/1.1 100 Continue\r\n\r\n");
            await stream.WriteAsync(cont, ct).ConfigureAwait(false);
            await stream.FlushAsync(ct).ConfigureAwait(false);
        }

        MediaSaveResult saved;
        try
        {
            saved = await _mediaStore.SaveStreamAsync(mediaId, normalizedMime, stream, contentLength, expectedHash, ct)
                .ConfigureAwait(false);
        }
        catch (MediaValidationException ex) when (ex.IsOversized)
        {
            await SendHttpErrorAsync(stream, "413 Payload Too Large", ct).ConfigureAwait(false);
            return;
        }
        catch (MediaValidationException ex) when (ex.IsHashMismatch)
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", ct).ConfigureAwait(false);
            return;
        }
        catch (MediaValidationException)
        {
            await SendHttpErrorAsync(stream, "400 Bad Request", ct).ConfigureAwait(false);
            return;
        }

        var jsonBody = System.Text.Json.JsonSerializer.SerializeToUtf8Bytes(new
        {
            media_id = saved.MediaId,
            byte_size = saved.ByteSize,
            content_hash = saved.ContentHash
        });

        var okHeader =
            "HTTP/1.1 200 OK\r\n" +
            "Content-Type: application/json\r\n" +
            $"Content-Length: {jsonBody.Length}\r\n" +
            "Connection: close\r\n\r\n";
        await stream.WriteAsync(Encoding.ASCII.GetBytes(okHeader), ct).ConfigureAwait(false);
        await stream.WriteAsync(jsonBody, ct).ConfigureAwait(false);
        await stream.FlushAsync(ct).ConfigureAwait(false);
    }

    private static async Task<string?> ReadHttpHeaderAsync(NetworkStream stream, CancellationToken ct)
    {
        using var headerBytes = new MemoryStream(1024);
        var single = new byte[1];
        var matchState = 0;

        while (headerBytes.Length < MaxHttpHeaderBytes)
        {
            var read = await stream.ReadAsync(single, ct).ConfigureAwait(false);
            if (read == 0)
            {
                return null;
            }

            var b = single[0];
            headerBytes.WriteByte(b);

            matchState = matchState switch
            {
                0 => b == '\r' ? 1 : 0,
                1 => b == '\n' ? 2 : (b == '\r' ? 1 : 0),
                2 => b == '\r' ? 3 : 0,
                3 => b == '\n' ? 4 : (b == '\r' ? 1 : 0),
                _ => 0
            };

            if (matchState == 4)
            {
                return Encoding.ASCII.GetString(headerBytes.GetBuffer(), 0, (int)headerBytes.Length - 4);
            }
        }

        await SendHttpErrorAsync(stream, "431 Request Header Fields Too Large", ct).ConfigureAwait(false);
        return null;
    }

    private static bool ContainsHeaderToken(string headerValue, string expectedToken)
    {
        foreach (var part in headerValue.Split(',', StringSplitOptions.TrimEntries | StringSplitOptions.RemoveEmptyEntries))
        {
            if (string.Equals(part, expectedToken, StringComparison.OrdinalIgnoreCase))
            {
                return true;
            }
        }

        return false;
    }

    private static async Task SendHttpErrorAsync(NetworkStream stream, string status, CancellationToken ct)
    {
        var response = $"HTTP/1.1 {status}\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
        var bytes = Encoding.ASCII.GetBytes(response);
        try
        {
            await stream.WriteAsync(bytes, ct).ConfigureAwait(false);
            await stream.FlushAsync(ct).ConfigureAwait(false);
        }
        catch (IOException)
        {
        }
    }

    private static async Task<string?> ReceiveMessageAsync(WebSocket ws, CancellationToken ct)
    {
        var buffer = new byte[8192];
        using var messageStream = new MemoryStream();
        var totalBytes = 0;

        while (true)
        {
            var result = await ws.ReceiveAsync(buffer, ct).ConfigureAwait(false);
            if (result.MessageType == WebSocketMessageType.Close)
            {
                return null;
            }

            if (result.MessageType == WebSocketMessageType.Binary)
            {
                throw new ProtocolViolationException(4004, "Binary WebSocket frames are not supported in protocol v1.");
            }

            totalBytes += result.Count;
            if (totalBytes > MaxFrameBytes)
            {
                throw new ProtocolViolationException(4003, $"WebSocket message exceeded {MaxFrameBytes} bytes.");
            }

            messageStream.Write(buffer, 0, result.Count);
            if (result.EndOfMessage)
            {
                try
                {
                    return StrictUtf8.GetString(messageStream.GetBuffer(), 0, (int)messageStream.Length);
                }
                catch (DecoderFallbackException)
                {
                    throw new ProtocolViolationException(4004, "WebSocket text frame contained invalid UTF-8.");
                }
            }
        }
    }

    private static void ObserveBackgroundTask(Task task) =>
        _ = task.ContinueWith(
            static t => _ = t.Exception,
            CancellationToken.None,
            TaskContinuationOptions.OnlyOnFaulted | TaskContinuationOptions.ExecuteSynchronously,
            TaskScheduler.Default);

    private static async Task CloseAndDisposeSessionAsync(PeerSession session, int closeCode, string reason)
    {
        await session.CloseOutputSerializedAsync(closeCode, reason).ConfigureAwait(false);
        await session.DisposeAsync().ConfigureAwait(false);
    }

    private static async Task TryCloseSocketAsync(WebSocket ws, int closeCode, string reason)
    {
        if (ws.State is not (WebSocketState.Open or WebSocketState.CloseReceived))
        {
            return;
        }

        using var timeoutCts = new CancellationTokenSource(CloseTimeout);
        try
        {
            await ws.CloseOutputAsync((WebSocketCloseStatus)closeCode, reason, timeoutCts.Token).ConfigureAwait(false);
        }
        catch (Exception ex) when (ex is OperationCanceledException or WebSocketException or IOException or ObjectDisposedException or InvalidOperationException)
        {
        }
    }

    private sealed class PeerSession : IAsyncDisposable
    {
        private readonly Channel<(string Json, TaskCompletionSource Done)> _outbound =
            Channel.CreateUnbounded<(string, TaskCompletionSource)>(new UnboundedChannelOptions
            {
                SingleReader = true,
                SingleWriter = false
            });

        private readonly SemaphoreSlim _socketWriteGate = new(1, 1);
        private readonly Lock _disposeGate = new();
        private readonly DiagnosticLog? _log;
        private readonly Task _writerTask;

        private Task? _closeTask;
        private Task? _disposeTask;
        private Exception? _terminalError;
        private int _closeRequested;
        private bool _disposed;

        public PeerSession(WebSocket socket, DiagnosticLog? log)
        {
            Socket = socket;
            _log = log;
            Cts = new CancellationTokenSource();
            _writerTask = Task.Run(RunWriterLoopAsync);
        }

        public WebSocket Socket { get; }

        public CancellationTokenSource Cts { get; }

        public Task SendJsonAsync(string json) => SendJsonAsync(json, CancellationToken.None);

        public Task SendJsonAsync(string json, CancellationToken ct)
        {
            if (ct.IsCancellationRequested)
            {
                return Task.FromCanceled(ct);
            }

            if (Volatile.Read(ref _closeRequested) != 0)
            {
                return Task.FromException(
                    Volatile.Read(ref _terminalError) ??
                    new ObjectDisposedException(nameof(PeerSession), "Peer session is closing or closed."));
            }

            var tcs = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            if (!_outbound.Writer.TryWrite((json, tcs)))
            {
                return Task.FromException(
                    Volatile.Read(ref _terminalError) ??
                    new ObjectDisposedException(nameof(PeerSession), "Peer session is closing or closed."));
            }

            if (ct.CanBeCanceled)
            {
                var reg = ct.Register(static state => ((TaskCompletionSource)state!).TrySetCanceled(), tcs);
                _ = tcs.Task.ContinueWith(
                    static (_, state) => ((CancellationTokenRegistration)state!).Dispose(),
                    reg,
                    CancellationToken.None,
                    TaskContinuationOptions.ExecuteSynchronously,
                    TaskScheduler.Default);
            }

            return tcs.Task;
        }

        public Task CloseOutputSerializedAsync(int closeCode, string reason)
        {
            Task task;
            lock (_disposeGate)
            {
                if (_disposed)
                {
                    return Task.CompletedTask;
                }

                Volatile.Write(ref _closeRequested, 1);
                _outbound.Writer.TryComplete();
                task = _closeTask ??= CloseOutputCoreAsync(closeCode, reason);
            }

            return task;
        }

        public ValueTask DisposeAsync()
        {
            Task task;
            lock (_disposeGate)
            {
                Volatile.Write(ref _closeRequested, 1);
                _disposed = true;
                task = _disposeTask ??= DisposeCoreAsync();
            }

            return new ValueTask(task);
        }

        private async Task CloseOutputCoreAsync(int closeCode, string reason)
        {
            using var timeoutCts = new CancellationTokenSource(CloseTimeout);
            var acquired = false;
            try
            {
                await _socketWriteGate.WaitAsync(timeoutCts.Token).ConfigureAwait(false);
                acquired = true;
                await TryCloseSocketAsync(Socket, closeCode, reason).ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is OperationCanceledException or ObjectDisposedException)
            {
                // A SendAsync is stalled past CloseTimeout; DisposeCoreAsync will cancel Cts to abort it.
            }
            finally
            {
                if (acquired)
                {
                    _socketWriteGate.Release();
                }
            }
        }

        private async Task DisposeCoreAsync()
        {
            Task? closeTask;
            lock (_disposeGate)
            {
                closeTask = _closeTask;
            }

            _outbound.Writer.TryComplete();

            if (closeTask is not null)
            {
                await closeTask.ConfigureAwait(false);
            }

            await Cts.CancelAsync().ConfigureAwait(false);

            try
            {
                await _writerTask.ConfigureAwait(false);
            }
            catch (Exception ex) when (ex is OperationCanceledException or IOException or WebSocketException or ObjectDisposedException)
            {
            }

            DrainPendingOutbound(Volatile.Read(ref _terminalError));

            Socket.Dispose();
            Cts.Dispose();
            _socketWriteGate.Dispose();
        }

        private void DrainPendingOutbound(Exception? error)
        {
            while (_outbound.Reader.TryRead(out var pending))
            {
                if (error is not null)
                {
                    pending.Done.TrySetException(error);
                }
                else
                {
                    pending.Done.TrySetCanceled();
                }
            }
        }

        private async Task RunWriterLoopAsync()
        {
            Exception? failure = null;
            try
            {
                await foreach (var (json, done) in _outbound.Reader.ReadAllAsync(Cts.Token).ConfigureAwait(false))
                {
                    if (done.Task.IsCanceled)
                    {
                        continue;
                    }

                    if (Volatile.Read(ref _closeRequested) != 0 || Socket.State != WebSocketState.Open)
                    {
                        var closedEx = Volatile.Read(ref _terminalError) ??
                                       new OperationCanceledException("Peer session closed before send.");
                        failure ??= closedEx;
                        done.TrySetException(closedEx);
                        break;
                    }

                    var acquired = false;
                    try
                    {
                        await _socketWriteGate.WaitAsync(Cts.Token).ConfigureAwait(false);
                        acquired = true;

                        if (Volatile.Read(ref _closeRequested) != 0 || Socket.State != WebSocketState.Open)
                        {
                            var closedEx = Volatile.Read(ref _terminalError) ??
                                           new OperationCanceledException("Peer session closed before send.");
                            failure ??= closedEx;
                            done.TrySetException(closedEx);
                            break;
                        }

                        var bytes = Encoding.UTF8.GetBytes(json);
                        await Socket.SendAsync(bytes, WebSocketMessageType.Text, endOfMessage: true, Cts.Token)
                            .ConfigureAwait(false);
                        done.TrySetResult();
                    }
                    catch (OperationCanceledException) when (Cts.IsCancellationRequested)
                    {
                        done.TrySetCanceled();
                        break;
                    }
                    catch (Exception ex)
                    {
                        failure = ex;
                        Volatile.Write(ref _terminalError, ex);
                        done.TrySetException(ex);
                        _log?.Warn($"WebSocket write failed: {ex.Message}");
                        break;
                    }
                    finally
                    {
                        if (acquired)
                        {
                            _socketWriteGate.Release();
                        }
                    }
                }
            }
            catch (OperationCanceledException)
            {
            }
            finally
            {
                _outbound.Writer.TryComplete();
                DrainPendingOutbound(failure);
                if (failure is not null)
                {
                    try
                    {
                        Cts.Cancel();
                    }
                    catch (ObjectDisposedException)
                    {
                    }
                }
            }
        }
    }
}
