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

    private (ClipBridgeWsServer Server, SyncEngine Engine, HistoryStore Store) CreateServerHarness()
    {
        var store = new HistoryStore(Path.Combine(_tempDir, $"ws-{Guid.NewGuid():N}.db"));
        store.Initialize();
        var suppressor = new EchoSuppressor(() => _nowMs, suppressWindowMs: 2000);
        var log = new DiagnosticLog(Path.Combine(_tempDir, $"ws-{Guid.NewGuid():N}.log"));
        var engine = new SyncEngine(LaptopId, _secretBase64, store, suppressor, () => _nowMs, log);
        var server = new ClipBridgeWsServer(engine, log, allowLoopbackForTesting: true);
        return (server, engine, store);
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
        var (server, _, store) = CreateServerHarness();
        using var storeScope = store;
        await using var serverScope = server;

        await Assert.ThrowsAsync<ArgumentException>(() => server.StartAsync(IPAddress.Any, 0));
        await Assert.ThrowsAsync<ArgumentException>(() => server.StartAsync(IPAddress.Parse("192.168.1.5"), 0));
    }

    [Fact]
    public async Task FullHandshake_AndLiveClipPushRoundTrip_WorkOverRealWebSocket()
    {
        var (server, engine, store) = CreateServerHarness();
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
        var (server, _, store) = CreateServerHarness();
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
        var (server, _, store) = CreateServerHarness();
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
        var (server, _, store) = CreateServerHarness();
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
        var (server, _, store) = CreateServerHarness();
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
        var (server, _, store) = CreateServerHarness();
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
        var (server, _, store) = CreateServerHarness();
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
        var (server, engine, store) = CreateServerHarness();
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
}
