using System.Net;
using System.Net.Http;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;
using ClipBridge.Core;
using Microsoft.Data.Sqlite;

namespace ClipBridge.Core.Tests;

public sealed class WsServerIntegrationTests : IDisposable
{
    private const string LaptopId = "laptop-ws-1";
    private const string PhoneId = "phone-ws-1";

    private readonly string _tempDir;
    private readonly string _secretBase64;
    private long _nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();

    public WsServerIntegrationTests()
    {
        _tempDir = Path.Combine(Path.GetTempPath(), $"clipbridge-ws-tests-{Guid.NewGuid():N}");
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

    private (ClipBridgeWsServer Server, SyncEngine Engine, HistoryStore Store, LocalMediaStore MediaStore) CreateServerHarness()
    {
        var store = new HistoryStore(Path.Combine(_tempDir, $"ws-{Guid.NewGuid():N}.db"));
        store.Initialize();
        var mediaStore = new LocalMediaStore(Path.Combine(_tempDir, $"media-{Guid.NewGuid():N}"));
        var suppressor = new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000);
        var log = new DiagnosticLog(Path.Combine(_tempDir, $"ws-{Guid.NewGuid():N}.log"));
        var engine = new SyncEngine(LaptopId, _secretBase64, store, suppressor, () => _nowMs, log, mediaStore);
        var server = new ClipBridgeWsServer(engine, log, allowLoopbackForTesting: true, defaultPort: 0, mediaStore: mediaStore);
        return (server, engine, store, mediaStore);
    }

    private static async Task SendTextAsync(ClientWebSocket ws, string text, CancellationToken ct)
    {
        var bytes = Encoding.UTF8.GetBytes(text);
        await ws.SendAsync(bytes, WebSocketMessageType.Text, endOfMessage: true, ct);
    }

    private static async Task<string> ReceiveTextAsync(ClientWebSocket ws, CancellationToken ct)
    {
        var buffer = new byte[8192];
        using var ms = new MemoryStream();
        while (true)
        {
            var result = await ws.ReceiveAsync(buffer, ct);
            if (result.MessageType == WebSocketMessageType.Close)
            {
                throw new InvalidOperationException($"Unexpected close: {(int?)result.CloseStatus} {result.CloseStatusDescription}");
            }

            ms.Write(buffer, 0, result.Count);
            if (result.EndOfMessage)
            {
                return Encoding.UTF8.GetString(ms.ToArray());
            }
        }
    }

    private static async Task<WebSocketCloseStatus?> WaitForCloseCodeAsync(ClientWebSocket ws, CancellationToken ct)
    {
        var buffer = new byte[1024];
        while (true)
        {
            var result = await ws.ReceiveAsync(buffer, ct);
            if (result.MessageType == WebSocketMessageType.Close)
            {
                return result.CloseStatus;
            }
        }
    }

    private async Task<string> AuthenticateClientAsync(ClientWebSocket ws, int port, CancellationToken ct)
    {
        await ws.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/ws"), ct);
        var challengeJson = await ReceiveTextAsync(ws, ct);
        using var challengeDoc = JsonDocument.Parse(challengeJson);
        var nonce = challengeDoc.RootElement.GetProperty("nonce").GetString()!;
        var ts = _nowMs;
        var proof = PairingAuth.ComputeHmacHex(_secretBase64, PhoneId, ts, nonce);
        var hello = JsonSerializer.Serialize(new
        {
            v = 1,
            type = "hello",
            device_id = PhoneId,
            device_name = "Test Phone",
            timestamp_ms = ts,
            nonce,
            auth_proof = proof,
            last_seen_seq_by_peer = new Dictionary<string, long> { [LaptopId] = 0 },
            last_cleared_before_ms = 0
        });
        await SendTextAsync(ws, hello, ct);
        return await ReceiveTextAsync(ws, ct);
    }

    [Fact]
    public async Task StartAsync_RejectsAnyAndLanAddresses_EvenWhenLoopbackTestingAllowed()
    {
        var (server, _, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;

        await Assert.ThrowsAsync<ArgumentException>(() => server.StartAsync(IPAddress.Any, 0));
        await Assert.ThrowsAsync<ArgumentException>(() => server.StartAsync(IPAddress.Parse("192.168.1.5"), 0));
    }

    [Fact]
    public async Task FullHandshake_AndLiveClipPushRoundTrip_WorkOverRealWebSocket()
    {
        var (server, engine, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        // Seed one missed laptop item to verify catch-up arrives right after hello_ack.
        var seq = store.AllocateNextSeq(LaptopId);
        store.UpsertItem(new ClipItem("l-1", LaptopId, seq, ContentType.Text, "missed item", TextClassifier.ComputeHash("missed item"), _nowMs - 1000, false, false, null, _nowMs - 1000));

        var applied = new List<string>();
        engine.RemoteClipboardApplyRequested += (text, _) => applied.Add(text);

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var client = new ClientWebSocket();
        var helloAckJson = await AuthenticateClientAsync(client, port, cts.Token);

        using (var ackDoc = JsonDocument.Parse(helloAckJson))
        {
            Assert.Equal("hello_ack", ackDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal(LaptopId, ackDoc.RootElement.GetProperty("device_id").GetString());
        }

        var batchJson = await ReceiveTextAsync(client, cts.Token);
        using (var batchDoc = JsonDocument.Parse(batchJson))
        {
            Assert.Equal("history_batch", batchDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal("missed item", batchDoc.RootElement.GetProperty("items")[0].GetProperty("text").GetString());
        }

        Assert.Empty(applied);

        var pushJson = JsonSerializer.Serialize(new
        {
            v = 1,
            type = "clip_push",
            id = "p-live-1",
            seq = 1,
            origin_device_id = PhoneId,
            content_type = "text",
            persist_in_history = true,
            text = "hello over ws",
            content_hash = TextClassifier.ComputeHash("hello over ws"),
            created_at_ms = _nowMs
        });
        await SendTextAsync(client, pushJson, cts.Token);

        var pushAckJson = await ReceiveTextAsync(client, cts.Token);
        using (var pushAckDoc = JsonDocument.Parse(pushAckJson))
        {
            Assert.Equal("ack", pushAckDoc.RootElement.GetProperty("type").GetString());
            Assert.Equal("p-live-1", pushAckDoc.RootElement.GetProperty("id").GetString());
            Assert.Equal(1, pushAckDoc.RootElement.GetProperty("seq").GetInt64());
        }

        Assert.Equal(new[] { "hello over ws" }, applied);
    }

    [Fact]
    public async Task BadHmac_ClosesWith4001_WithoutDisturbingActivePeer()
    {
        var (server, _, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var goodClient = new ClientWebSocket();
        await AuthenticateClientAsync(goodClient, port, cts.Token);

        using var badClient = new ClientWebSocket();
        await badClient.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/ws"), cts.Token);
        var challengeJson = await ReceiveTextAsync(badClient, cts.Token);
        using var challengeDoc = JsonDocument.Parse(challengeJson);
        var nonce = challengeDoc.RootElement.GetProperty("nonce").GetString()!;

        var badHello = JsonSerializer.Serialize(new
        {
            v = 1,
            type = "hello",
            device_id = PhoneId,
            device_name = "Rogue",
            timestamp_ms = _nowMs,
            nonce,
            auth_proof = "0000"
        });
        await SendTextAsync(badClient, badHello, cts.Token);

        var closeCode = await WaitForCloseCodeAsync(badClient, cts.Token);
        Assert.Equal((WebSocketCloseStatus)4001, closeCode);

        // Existing authenticated peer remains alive and receives server pushes.
        await server.SendJsonAsync("""{"v":1,"type":"ack","id":"probe","origin_device_id":"laptop","seq":1}""", cts.Token);
        var probe = await ReceiveTextAsync(goodClient, cts.Token);
        Assert.Contains("\"probe\"", probe);
    }

    [Fact]
    public async Task WrongVersion_ClosesWith4002_AndMalformedJson_ClosesWith4004()
    {
        var (server, _, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using (var wsVer = new ClientWebSocket())
        {
            await wsVer.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/ws"), cts.Token);
            _ = await ReceiveTextAsync(wsVer, cts.Token);
            await SendTextAsync(wsVer, """{"v":2,"type":"hello"}""", cts.Token);
            Assert.Equal((WebSocketCloseStatus)4002, await WaitForCloseCodeAsync(wsVer, cts.Token));
        }

        using (var wsBadJson = new ClientWebSocket())
        {
            await wsBadJson.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/ws"), cts.Token);
            _ = await ReceiveTextAsync(wsBadJson, cts.Token);
            await SendTextAsync(wsBadJson, "{not valid json", cts.Token);
            Assert.Equal((WebSocketCloseStatus)4004, await WaitForCloseCodeAsync(wsBadJson, cts.Token));
        }
    }

    [Fact]
    public async Task OversizedFrame_AndOversizedClipText_CloseWith4003()
    {
        var (server, _, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        // > 1 MB raw WebSocket frame.
        using (var wsBigFrame = new ClientWebSocket())
        {
            await wsBigFrame.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/ws"), cts.Token);
            _ = await ReceiveTextAsync(wsBigFrame, cts.Token);
            var huge = new string('x', ClipBridgeWsServer.MaxFrameBytes + 1024);
            await SendTextAsync(wsBigFrame, huge, cts.Token);
            Assert.Equal((WebSocketCloseStatus)4003, await WaitForCloseCodeAsync(wsBigFrame, cts.Token));
        }

        // Valid frame < 1 MB carrying > 512 KB UTF-8 clip_push text.
        using (var wsBigText = new ClientWebSocket())
        {
            await AuthenticateClientAsync(wsBigText, port, cts.Token);
            var overLimitText = new string('z', TextClassifier.MaxBytes + 1);
            var pushJson = JsonSerializer.Serialize(new
            {
                v = 1,
                type = "clip_push",
                id = "big-text",
                seq = 1,
                origin_device_id = PhoneId,
                content_type = "text",
                persist_in_history = true,
                text = overLimitText,
                content_hash = TextClassifier.ComputeHash(overLimitText),
                created_at_ms = _nowMs
            });
            await SendTextAsync(wsBigText, pushJson, cts.Token);
            Assert.Equal((WebSocketCloseStatus)4003, await WaitForCloseCodeAsync(wsBigText, cts.Token));
        }
    }

    [Fact]
    public async Task SecondAuthenticatedConnection_SupersedesFirstWith4005()
    {
        var (server, _, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var first = new ClientWebSocket();
        await AuthenticateClientAsync(first, port, cts.Token);

        using var second = new ClientWebSocket();
        await AuthenticateClientAsync(second, port, cts.Token);

        Assert.Equal((WebSocketCloseStatus)4005, await WaitForCloseCodeAsync(first, cts.Token));

        await server.SendJsonAsync("""{"v":1,"type":"ack","id":"after-supersede","origin_device_id":"laptop","seq":2}""", cts.Token);
        var received = await ReceiveTextAsync(second, cts.Token);
        Assert.Contains("after-supersede", received);
    }

    [Fact]
    public async Task NonWsPath_Returns404()
    {
        var (server, _, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var http = new HttpClient();
        var response = await http.GetAsync($"http://127.0.0.1:{port}/other", cts.Token);
        Assert.Equal(HttpStatusCode.NotFound, response.StatusCode);
    }

    [Fact]
    public async Task HandshakeTimeout_SendsCloseCode4001()
    {
        var store = new HistoryStore(Path.Combine(_tempDir, $"ws-timeout-{Guid.NewGuid():N}.db"));
        store.Initialize();
        using var storeScope = store;

        var suppressor = new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000);
        var log = new DiagnosticLog(Path.Combine(_tempDir, $"ws-timeout-{Guid.NewGuid():N}.log"));
        var engine = new SyncEngine(LaptopId, _secretBase64, store, suppressor, () => _nowMs, log);
        await using var server = new ClipBridgeWsServer(
            engine,
            log,
            allowLoopbackForTesting: true,
            handshakeTimeout: TimeSpan.FromMilliseconds(200));

        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(5));
        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var silentClient = new ClientWebSocket();
        await silentClient.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/ws"), cts.Token);
        _ = await ReceiveTextAsync(silentClient, cts.Token); // challenge

        var closeCode = await WaitForCloseCodeAsync(silentClient, cts.Token);
        Assert.Equal((WebSocketCloseStatus)4001, closeCode);
    }

    [Fact]
    public async Task ConcurrentSendDuringSupersedeAndDispose_ThrowsNoUncaughtException_AndCleansUp()
    {
        var (server, _, store, _) = CreateServerHarness();
        using var storeScope = store;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var first = new ClientWebSocket();
        await AuthenticateClientAsync(first, port, cts.Token);

        // Spam concurrent sends while a second client supersedes the first and while disposing.
        var sendTasks = Enumerable.Range(0, 40)
            .Select(i => Task.Run(async () =>
            {
                try
                {
                    await server.SendJsonAsync(
                        $$"""{"v":1,"type":"ack","id":"spam-{{i}}","origin_device_id":"laptop","seq":{{i}}}""",
                        cts.Token);
                }
                catch (Exception ex) when (ex is OperationCanceledException or IOException or WebSocketException or ObjectDisposedException)
                {
                }
            }, cts.Token))
            .ToArray();

        using var second = new ClientWebSocket();
        await AuthenticateClientAsync(second, port, cts.Token);

        var firstClose = await WaitForCloseCodeAsync(first, cts.Token);
        Assert.Equal((WebSocketCloseStatus)4005, firstClose);

        // Trigger network subscription too, then dispose concurrently with remaining sends.
        await server.RebindOnNetworkChangeAsync(cts.Token);
        await server.DisposeAsync();
        await Task.WhenAll(sendTasks);
    }

    [Fact]
    public async Task ClosingSession_DoesNotLosePinItemOnReconnect()
    {
        var (server, engine, store, _) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var first = new ClientWebSocket();
        _ = await AuthenticateClientAsync(first, port, cts.Token); // hello_ack

        engine.HandleLocalClipboardText("pin-across-close");
        var item = store.Search(string.Empty, HistoryFilter.All).Single();
        var pushedJson = await ReceiveTextAsync(first, cts.Token);
        Assert.Contains(item.Id, pushedJson);

        // Trigger server-initiated 4004 close and immediately pin the item while session is closing/closed.
        await SendTextAsync(first, "{malformed", cts.Token);
        var pinTask = engine.PinItemAsync(item.Id, true);

        // Capture whether client1 happened to receive the pin before closing.
        var receivedOnFirst = false;
        var closeCode = (WebSocketCloseStatus?)null;
        var buf = new byte[4096];
        while (closeCode is null)
        {
            var res = await first.ReceiveAsync(buf, cts.Token);
            if (res.MessageType == WebSocketMessageType.Close)
            {
                closeCode = res.CloseStatus;
            }
            else if (res.MessageType == WebSocketMessageType.Text)
            {
                var msg = Encoding.UTF8.GetString(buf, 0, res.Count);
                if (msg.Contains("\"item_pin\"", StringComparison.Ordinal) && msg.Contains(item.Id, StringComparison.Ordinal))
                {
                    receivedOnFirst = true;
                }
            }
        }

        await pinTask;
        Assert.Equal((WebSocketCloseStatus)4004, closeCode);

        // Wait briefly so the server has finished deactivating client1, then reconnect as client2.
        await Task.Delay(50, cts.Token);
        using var second = new ClientWebSocket();
        await second.ConnectAsync(new Uri($"ws://127.0.0.1:{port}/ws"), cts.Token);
        var challengeJson = await ReceiveTextAsync(second, cts.Token);
        using var challengeDoc = JsonDocument.Parse(challengeJson);
        var nonce = challengeDoc.RootElement.GetProperty("nonce").GetString()!;
        var ts = _nowMs;
        var hello = JsonSerializer.Serialize(new
        {
            v = 1,
            type = "hello",
            device_id = PhoneId,
            device_name = "Test Phone",
            timestamp_ms = ts,
            nonce,
            auth_proof = PairingAuth.ComputeHmacHex(_secretBase64, PhoneId, ts, nonce),
            last_seen_seq_by_peer = new Dictionary<string, long> { [LaptopId] = item.Seq },
            last_cleared_before_ms = 0
        });
        await SendTextAsync(second, hello, cts.Token);
        _ = await ReceiveTextAsync(second, cts.Token); // hello_ack

        if (!receivedOnFirst)
        {
            var catchUpMsg = await ReceiveTextAsync(second, cts.Token);
            using var doc = JsonDocument.Parse(catchUpMsg);
            Assert.Equal("item_pin", doc.RootElement.GetProperty("type").GetString());
            Assert.Equal(item.Id, doc.RootElement.GetProperty("id").GetString());
            Assert.True(doc.RootElement.GetProperty("is_pinned").GetBoolean());
        }
    }

    [Fact]
    public async Task MediaLane_PutAndGetRoundTrip_ValidatesHmacTraversalAndSizeCap()
    {
        var (server, engine, store, mediaStore) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;
        using var cts = new CancellationTokenSource(TimeSpan.FromSeconds(10));

        await server.StartAsync(IPAddress.Loopback, 0, cts.Token);
        var port = server.BoundPort!.Value;

        using var http = new HttpClient();
        var mediaId = Guid.NewGuid().ToString();
        var path = $"/media/{mediaId}";
        var bytes = Encoding.UTF8.GetBytes("png-binary-test-payload-0123456789");
        var hash = LocalMediaStore.ComputeHashHex(bytes);

        void AttachAuth(HttpRequestMessage req, string method, string reqPath, long timestampMs, string? overrideProof = null)
        {
            var proof = overrideProof ?? PairingAuth.ComputeHttpHmacHex(_secretBase64, PhoneId, method, reqPath, timestampMs);
            req.Headers.Add("X-ClipBridge-Device", PhoneId);
            req.Headers.Add("X-ClipBridge-Timestamp", timestampMs.ToString(System.Globalization.CultureInfo.InvariantCulture));
            req.Headers.Add("X-ClipBridge-Auth", proof);
        }

        // 1. Valid PUT /media/{id}
        using (var putReq = new HttpRequestMessage(HttpMethod.Put, $"http://127.0.0.1:{port}{path}"))
        {
            AttachAuth(putReq, "PUT", path, _nowMs);
            putReq.Content = new ByteArrayContent(bytes);
            putReq.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("image/png");
            putReq.Headers.Add("X-ClipBridge-Hash", hash);

            using var putResp = await http.SendAsync(putReq, cts.Token);
            Assert.Equal(HttpStatusCode.OK, putResp.StatusCode);
            var body = await putResp.Content.ReadAsStringAsync(cts.Token);
            using var doc = JsonDocument.Parse(body);
            Assert.Equal(mediaId, doc.RootElement.GetProperty("media_id").GetString());
            Assert.Equal(bytes.LongLength, doc.RootElement.GetProperty("byte_size").GetInt64());
            Assert.Equal(hash, doc.RootElement.GetProperty("content_hash").GetString());
        }

        // 2. Valid GET /media/{id}
        using (var getReq = new HttpRequestMessage(HttpMethod.Get, $"http://127.0.0.1:{port}{path}"))
        {
            AttachAuth(getReq, "GET", path, _nowMs);
            using var getResp = await http.SendAsync(getReq, cts.Token);
            Assert.Equal(HttpStatusCode.OK, getResp.StatusCode);
            Assert.Equal("image/png", getResp.Content.Headers.ContentType?.MediaType);
            Assert.Equal(bytes, await getResp.Content.ReadAsByteArrayAsync(cts.Token));
        }

        // 3. Bad HMAC -> 401
        using (var badHmacReq = new HttpRequestMessage(HttpMethod.Get, $"http://127.0.0.1:{port}{path}"))
        {
            AttachAuth(badHmacReq, "GET", path, _nowMs, overrideProof: new string('0', 64));
            using var resp = await http.SendAsync(badHmacReq, cts.Token);
            Assert.Equal(HttpStatusCode.Unauthorized, resp.StatusCode);
        }

        // 4. Expired timestamp -> 401
        using (var expiredReq = new HttpRequestMessage(HttpMethod.Get, $"http://127.0.0.1:{port}{path}"))
        {
            AttachAuth(expiredReq, "GET", path, _nowMs - 400_000);
            using var resp = await http.SendAsync(expiredReq, cts.Token);
            Assert.Equal(HttpStatusCode.Unauthorized, resp.StatusCode);
        }

        // 5. Raw path traversal -> 400 (use raw TcpClient so HttpClient doesn't normalize "..")
        using (var tcp = new System.Net.Sockets.TcpClient())
        {
            await tcp.ConnectAsync(IPAddress.Loopback, port, cts.Token);
            await using var stream = tcp.GetStream();
            var rawReq = Encoding.ASCII.GetBytes("GET /media/../secret.dat HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n");
            await stream.WriteAsync(rawReq, cts.Token);
            using var reader = new StreamReader(stream, Encoding.ASCII);
            var statusLine = await reader.ReadLineAsync(cts.Token);
            Assert.NotNull(statusLine);
            Assert.Contains("400", statusLine);
        }

        // 6. Oversized PUT (> 15 MB Content-Length) -> 413
        using (var tcp = new System.Net.Sockets.TcpClient())
        {
            var bigId = Guid.NewGuid().ToString();
            var bigPath = $"/media/{bigId}";
            var proof = PairingAuth.ComputeHttpHmacHex(_secretBase64, PhoneId, "PUT", bigPath, _nowMs);
            await tcp.ConnectAsync(IPAddress.Loopback, port, cts.Token);
            await using var stream = tcp.GetStream();
            var header =
                $"PUT {bigPath} HTTP/1.1\r\n" +
                "Host: 127.0.0.1\r\n" +
                "Content-Type: image/png\r\n" +
                $"Content-Length: {LocalMediaStore.MaxBytes + 1}\r\n" +
                $"X-ClipBridge-Device: {PhoneId}\r\n" +
                $"X-ClipBridge-Timestamp: {_nowMs}\r\n" +
                $"X-ClipBridge-Auth: {proof}\r\n" +
                "Connection: close\r\n\r\n";
            await stream.WriteAsync(Encoding.ASCII.GetBytes(header), cts.Token);
            using var reader = new StreamReader(stream, Encoding.ASCII);
            var statusLine = await reader.ReadLineAsync(cts.Token);
            Assert.NotNull(statusLine);
            Assert.Contains("413", statusLine);
        }

        // 7. Image clip_push WS round-trip + replay idempotency
        var appliedImages = new List<ClipItem>();
        engine.RemoteImageApplyRequested += (item, _) => appliedImages.Add(item);

        using var ws = new ClientWebSocket();
        _ = await AuthenticateClientAsync(ws, port, cts.Token);

        var imgPush = JsonSerializer.Serialize(new
        {
            v = 1,
            type = "clip_push",
            id = "ws-img-1",
            seq = 1,
            origin_device_id = PhoneId,
            content_type = "image",
            persist_in_history = true,
            text = string.Empty,
            media_id = mediaId,
            mime_type = "image/png",
            byte_size = bytes.LongLength,
            width = 320,
            height = 240,
            content_hash = hash,
            created_at_ms = _nowMs
        });

        await SendTextAsync(ws, imgPush, cts.Token);
        var ack1 = await ReceiveTextAsync(ws, cts.Token);
        await SendTextAsync(ws, imgPush, cts.Token);
        var ack2 = await ReceiveTextAsync(ws, cts.Token);

        Assert.Contains("\"ack\"", ack1);
        Assert.Contains("\"ack\"", ack2);
        Assert.Single(appliedImages);
        Assert.Equal(mediaId, appliedImages[0].MediaId);
        Assert.NotNull(mediaStore.TryGetPath(mediaId));

        // 8. Missing media GET -> 404 Not Found
        var missingPath = $"/media/{Guid.NewGuid()}";
        using var missingReq = new HttpRequestMessage(HttpMethod.Get, $"http://127.0.0.1:{port}{missingPath}");
        AttachAuth(missingReq, "GET", missingPath, _nowMs);
        using var missingResp = await http.SendAsync(missingReq, cts.Token);
        Assert.Equal(HttpStatusCode.NotFound, missingResp.StatusCode);
    }
}
