using System.Collections.Concurrent;
using System.Diagnostics;
using System.IO;
using System.Windows;
using System.Windows.Threading;
using ClipBridge.Core;

namespace ClipBridge.App;

/// <summary>
/// Application composition root managing single-instance guard, DPAPI secrets, SQLite history,
/// event-driven clipboard watching, WebSocket server, global hotkey, tray icon, and windows.
/// </summary>
public partial class App : Application
{
    private const string SingleInstanceMutexName = "ClipBridge.SingleInstance";
    private const long SensitiveSuppressDurationMs = 10_000;

    private readonly SemaphoreSlim _regenerateGate = new(1, 1);
    private readonly ConcurrentDictionary<string, long> _suppressedSensitiveHashes = new(StringComparer.Ordinal);

    private Mutex? _singleInstanceMutex;
    private DiagnosticLog? _log;
    private string? _logPath;
    private SecretStore? _secretStore;
    private AutoStartManager? _autoStartManager;
    private DeviceCredentials? _credentials;
    private HistoryStore? _historyStore;
    private LocalMediaStore? _mediaStore;
    private EchoSuppressor? _echoSuppressor;
    private SyncEngine? _syncEngine;
    private ClipBridgeWsServer? _wsServer;
    private Win32ClipboardWatcher? _clipboardWatcher;
    private GlobalHotkeyManager? _hotkeyManager;
    private TrayController? _trayController;
    private HistoryWindow? _historyWindow;
    private PairingWindow? _pairingWindow;
    private DispatcherTimer? _retentionTimer;

    private ConnectionStatus _currentStatus = ConnectionStatus.TailscaleOff;
    private string _currentDetail = "Tailscale off";
    private volatile bool _isShuttingDown;
    private bool _ownsMutex;

    protected override async void OnStartup(StartupEventArgs e)
    {
        base.OnStartup(e);

        _singleInstanceMutex = new Mutex(initiallyOwned: true, SingleInstanceMutexName, out var createdNew);
        if (!createdNew)
        {
            _singleInstanceMutex.Dispose();
            _singleInstanceMutex = null;
            Shutdown(0);
            return;
        }

        _ownsMutex = true;
        SessionEnding += OnSessionEnding;

        try
        {
            var dataDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "ClipBridge");
            Directory.CreateDirectory(dataDir);

            _logPath = Path.Combine(dataDir, "diagnostics.log");
            var dbPath = Path.Combine(dataDir, "history.db");
            var mediaDir = Path.Combine(dataDir, "media");
            var secretsPath = Path.Combine(dataDir, "secrets.dat");
            var autoStartMarkerPath = Path.Combine(dataDir, "autostart.initialized");

            _log = new DiagnosticLog(_logPath);
            _log.Info("ClipBridge starting up.");

            _secretStore = new SecretStore(secretsPath, _log);
            _credentials = _secretStore.LoadOrCreate();

            _autoStartManager = new AutoStartManager(autoStartMarkerPath, _log);
            _autoStartManager.EnsureFirstRunDefault();

            _mediaStore = new LocalMediaStore(mediaDir);
            _historyStore = new HistoryStore(dbPath);
            _historyStore.Initialize();
            PruneRetentionSafe();

            _retentionTimer = new DispatcherTimer
            {
                Interval = TimeSpan.FromHours(24)
            };
            _retentionTimer.Tick += (_, _) => PruneRetentionSafe();
            _retentionTimer.Start();

            _echoSuppressor = new EchoSuppressor(() => DateTimeOffset.UtcNow.ToUnixTimeMilliseconds());

            _clipboardWatcher = new Win32ClipboardWatcher(_log);
            _clipboardWatcher.ClipboardTextChanged += OnLocalClipboardChanged;
            _clipboardWatcher.ClipboardImageChanged += OnLocalClipboardImageChanged;
            _clipboardWatcher.Start();

            _hotkeyManager = new GlobalHotkeyManager(_log);
            _hotkeyManager.HotkeyPressed += ShowHistoryWindow;
            _hotkeyManager.Start();

            _trayController = new TrayController(
                initialPaused: false,
                initialAutoStart: _autoStartManager.IsEnabled,
                onOpenHistory: ShowHistoryWindow,
                onTogglePause: paused =>
                {
                    if (_syncEngine is not null)
                    {
                        _syncEngine.IsPaused = paused;
                        _trayController?.SetPausedChecked(paused);
                    }
                },
                onOpenPairing: () => _ = ShowPairingWindowAsync(),
                onToggleAutoStart: enabled => _autoStartManager.SetEnabled(enabled),
                onOpenDiagnostics: OpenDiagnosticsLog,
                onQuit: () => _ = QuitAsync());

            await InitializeSyncStackAsync(initialPaused: false);
        }
        catch (Exception ex)
        {
            _log?.Error($"Fatal startup error: {ex}");
            MessageBox.Show(
                $"ClipBridge failed to start:\n\n{ex.Message}",
                "ClipBridge",
                MessageBoxButton.OK,
                MessageBoxImage.Error);
            await QuitAsync();
        }
    }

    private async Task InitializeSyncStackAsync(bool initialPaused)
    {
        if (_isShuttingDown || _credentials is null || _historyStore is null || _echoSuppressor is null)
        {
            return;
        }

        var engine = new SyncEngine(
            localDeviceId: _credentials.DeviceId,
            pairingSecretBase64: _credentials.PairingSecretBase64,
            historyStore: _historyStore,
            echoSuppressor: _echoSuppressor,
            log: _log,
            mediaStore: _mediaStore);

        engine.IsPaused = initialPaused;
        engine.RemoteClipboardApplyRequested += OnRemoteClipboardApplyRequested;
        engine.RemoteImageApplyRequested += OnRemoteImageApplyRequested;
        engine.HistoryChanged += OnHistoryChanged;
        engine.StatusChanged += OnStatusChanged;
        engine.NoticeRaised += OnNoticeRaised;

        var server = new ClipBridgeWsServer(engine, _log, mediaStore: _mediaStore);

        if (_isShuttingDown)
        {
            DetachEngineEvents(engine);
            await DisposeServerWithTimeoutAsync(server);
            return;
        }

        _syncEngine = engine;
        _wsServer = server;

        await server.RebindOnNetworkChangeAsync();

        if (_isShuttingDown)
        {
            DetachEngineEvents(engine);
            if (ReferenceEquals(_syncEngine, engine))
            {
                _syncEngine = null;
            }

            if (ReferenceEquals(_wsServer, server))
            {
                _wsServer = null;
            }

            await DisposeServerWithTimeoutAsync(server);
        }
    }

    private async Task RegeneratePairingSecretAsync()
    {
        if (_isShuttingDown || _secretStore is null || _credentials is null || _historyStore is null || _echoSuppressor is null)
        {
            return;
        }

        if (!_regenerateGate.Wait(0))
        {
            return;
        }

        try
        {
            if (_isShuttingDown)
            {
                return;
            }

            // Persist the new secret BEFORE tearing down the active engine/server so write failures leave sync alive.
            var newCredentials = _secretStore.RegenerateSecret(_credentials.DeviceId);
            if (_isShuttingDown)
            {
                return;
            }

            _credentials = newCredentials;

            var preservedPaused = _syncEngine?.IsPaused ?? false;
            var oldEngine = _syncEngine;
            var oldServer = Interlocked.Exchange(ref _wsServer, null);

            if (oldEngine is not null)
            {
                DetachEngineEvents(oldEngine);
                if (ReferenceEquals(_syncEngine, oldEngine))
                {
                    _syncEngine = null;
                }
            }

            if (oldServer is not null)
            {
                await DisposeServerWithTimeoutAsync(oldServer);
            }

            if (_isShuttingDown)
            {
                return;
            }

            await InitializeSyncStackAsync(preservedPaused);
        }
        finally
        {
            _regenerateGate.Release();
        }
    }

    private void DetachEngineEvents(SyncEngine engine)
    {
        engine.RemoteClipboardApplyRequested -= OnRemoteClipboardApplyRequested;
        engine.RemoteImageApplyRequested -= OnRemoteImageApplyRequested;
        engine.HistoryChanged -= OnHistoryChanged;
        engine.StatusChanged -= OnStatusChanged;
        engine.NoticeRaised -= OnNoticeRaised;
    }

    private void OnLocalClipboardChanged(string text)
    {
        try
        {
            if (!_suppressedSensitiveHashes.IsEmpty)
            {
                var normalized = TextClassifier.NormalizeNewlines(text);
                var hash = TextClassifier.ComputeHash(normalized);
                if (ShouldSuppressSensitiveCapture(hash))
                {
                    return;
                }
            }

            _syncEngine?.HandleLocalClipboardText(text);
        }
        catch (Exception ex)
        {
            _log?.Error($"Error processing local clipboard change: {ex.Message}");
        }
    }

    private void OnLocalClipboardImageChanged(byte[] imageBytes, string mimeType, int width, int height)
    {
        try
        {
            _syncEngine?.HandleLocalClipboardImage(imageBytes, mimeType, width, height);
        }
        catch (Exception ex)
        {
            _log?.Error($"Error processing local clipboard image: {ex.Message}");
        }
    }

    private void OnRemoteClipboardApplyRequested(string text, bool isLive)
    {
        _clipboardWatcher?.WriteText(text);
    }

    private void OnRemoteImageApplyRequested(ClipItem item, bool isLive)
    {
        if (string.IsNullOrWhiteSpace(item.MediaId) || _mediaStore is null || _clipboardWatcher is null)
        {
            return;
        }

        _ = Task.Run(async () =>
        {
            try
            {
                byte[]? bytes = null;
                for (var attempt = 0; attempt < 5; attempt++)
                {
                    bytes = _mediaStore.ReadBytes(item.MediaId);
                    if (bytes is not null)
                    {
                        break;
                    }

                    await Task.Delay(150).ConfigureAwait(false);
                }

                if (bytes is null)
                {
                    _log?.Warn($"Image media '{item.MediaId}' was not found in LocalMediaStore.");
                    return;
                }

                var ok = await _clipboardWatcher.WriteImageAsync(
                    bytes,
                    onBeforeClipboardWrite: pngHash =>
                    {
                        _echoSuppressor?.RecordRemoteWrite(item.ContentHash);
                        _echoSuppressor?.RecordRemoteWrite(pngHash);
                    }).ConfigureAwait(false);
                if (!ok)
                {
                    _log?.Warn($"Failed to apply remote image '{item.MediaId}' to Windows clipboard.");
                }
            }
            catch (Exception ex)
            {
                _log?.Warn($"Error applying remote image '{item.MediaId}': {ex.Message}");
            }
        });
    }

    private void OnHistoryChanged() => PostToUi(() => _historyWindow?.NotifyHistoryChanged());

    private void OnStatusChanged(ConnectionStatus status, string detail)
    {
        PostToUi(() =>
        {
            _currentStatus = status;
            _currentDetail = detail;
            _trayController?.UpdateStatus(status, detail);
            _historyWindow?.UpdateStatus(status, detail);
        });
    }

    private void OnNoticeRaised(string message) => PostToUi(() => _trayController?.ShowNoticeBalloon(message));

    private void ShowHistoryWindow()
    {
        if (_isShuttingDown || _historyStore is null || _credentials is null)
        {
            return;
        }

        if (_historyWindow is null)
        {
            _historyWindow = new HistoryWindow(
                historyStore: _historyStore,
                localDeviceId: _credentials.DeviceId,
                onCopyAndPush: CopyAndPushFromHistory,
                onCopyImageAndPush: CopyImageAndPushFromHistory,
                onPinAsync: (id, pinned) => _syncEngine?.PinItemAsync(id, pinned) ?? Task.CompletedTask,
                onDeleteAsync: id => _syncEngine?.DeleteItemAsync(id) ?? Task.CompletedTask,
                onClearUnpinnedAsync: () => _syncEngine?.ClearUnpinnedAsync() ?? Task.CompletedTask,
                onOpenPairing: () => _ = ShowPairingWindowAsync(),
                mediaStore: _mediaStore);
            _historyWindow.UpdateStatus(_currentStatus, _currentDetail);
        }

        _historyWindow.ShowAndFocus();
    }

    private async Task ShowPairingWindowAsync()
    {
        if (_isShuttingDown || _credentials is null)
        {
            return;
        }

        try
        {
            if (_pairingWindow is null)
            {
                _pairingWindow = new PairingWindow(
                    getCredentials: () => _credentials!,
                    getPort: () => _wsServer?.BoundPort ?? ClipBridgeWsServer.DefaultPort,
                    onRefreshNetworkAsync: () => _wsServer?.RebindOnNetworkChangeAsync() ?? Task.CompletedTask,
                    onCopySetupJsonLocalOnly: CopySensitiveLocalOnly,
                    onRegenerateSecretAsync: RegeneratePairingSecretAsync);
            }

            await _pairingWindow.ShowAndRefreshAsync();
        }
        catch (Exception ex)
        {
            _log?.Error($"Failed to open pairing window: {ex.Message}");
            MessageBox.Show(
                $"Could not open pairing dialog:\n\n{ex.Message}",
                "ClipBridge",
                MessageBoxButton.OK,
                MessageBoxImage.Error);
        }
    }

    private void CopyAndPushFromHistory(string text)
    {
        try
        {
            // Record local copy in EchoSuppressor before writing OS clipboard so WM_CLIPBOARDUPDATE doesn't duplicate.
            _syncEngine?.HandleLocalClipboardText(text, forcePushFromHistory: true);
            _clipboardWatcher?.WriteText(text);
        }
        catch (Exception ex)
        {
            _log?.Error($"Error copying item from history: {ex.Message}");
        }
    }

    private void CopyImageAndPushFromHistory(ClipItem item)
    {
        try
        {
            if (string.IsNullOrWhiteSpace(item.MediaId) || _mediaStore is null)
            {
                return;
            }

            var bytes = _mediaStore.ReadBytes(item.MediaId);
            if (bytes is null)
            {
                _log?.Warn($"Cannot copy image '{item.MediaId}': file missing from local cache.");
                return;
            }

            var mime = item.MimeType ?? _mediaStore.TryGetMimeType(item.MediaId) ?? "image/png";
            _syncEngine?.HandleLocalClipboardImage(bytes, mime, item.Width, item.Height, forcePushFromHistory: true);
            _ = _clipboardWatcher?.WriteImageAsync(
                bytes,
                onBeforeClipboardWrite: pngHash => _echoSuppressor?.RecordLocalCopy(pngHash));
        }
        catch (Exception ex)
        {
            _log?.Error($"Error copying image from history: {ex.Message}");
        }
    }

    private void CopySensitiveLocalOnly(string secretJson)
    {
        try
        {
            // Record in an expiring local-only map BEFORE writing OS clipboard so EchoSuppressor.RecordRemoteWrite
            // can never clear it and delayed WM_CLIPBOARDUPDATE events never leak the pairing secret.
            var normalized = TextClassifier.NormalizeNewlines(secretJson);
            var hash = TextClassifier.ComputeHash(normalized);
            RecordSensitiveLocalHash(hash);
            _clipboardWatcher?.WriteText(secretJson);
        }
        catch (Exception ex)
        {
            _log?.Warn($"Failed to copy pairing JSON locally: {ex.Message}");
        }
    }

    private void RecordSensitiveLocalHash(string hash)
    {
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        PruneExpiredSensitiveHashes(nowMs);
        var expiryMs = nowMs + SensitiveSuppressDurationMs;
        _suppressedSensitiveHashes.AddOrUpdate(
            hash,
            expiryMs,
            (_, existingExpiry) => Math.Max(existingExpiry, expiryMs));
    }

    private bool ShouldSuppressSensitiveCapture(string hash)
    {
        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        PruneExpiredSensitiveHashes(nowMs);
        return _suppressedSensitiveHashes.TryGetValue(hash, out var expiryMs) && nowMs <= expiryMs;
    }

    private void PruneExpiredSensitiveHashes(long nowMs)
    {
        foreach (var entry in _suppressedSensitiveHashes)
        {
            if (nowMs > entry.Value)
            {
                _suppressedSensitiveHashes.TryRemove(entry);
            }
        }
    }

    private void OpenDiagnosticsLog()
    {
        if (string.IsNullOrWhiteSpace(_logPath))
        {
            return;
        }

        try
        {
            if (!File.Exists(_logPath))
            {
                _log?.Info("Diagnostics log opened.");
            }

            Process.Start(new ProcessStartInfo(_logPath) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            _log?.Warn($"Could not open diagnostics log: {ex.Message}");
            MessageBox.Show(
                $"Could not open diagnostics log:\n{_logPath}",
                "ClipBridge",
                MessageBoxButton.OK,
                MessageBoxImage.Information);
        }
    }

    private void PruneRetentionSafe()
    {
        try
        {
            var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
            var pruned = _historyStore?.PruneRetention(nowMs) ?? 0;
            if (pruned > 0)
            {
                _log?.Info($"Pruned {pruned} expired clipboard history item(s).");
            }

            if (_historyStore is not null && _mediaStore is not null)
            {
                var pinnedMedia = _historyStore.GetPinnedMediaIds();
                var removedMedia = _mediaStore.Prune(nowMs, pinnedMedia);
                var referencedMedia = _historyStore.GetReferencedMediaIds();
                removedMedia += _mediaStore.PruneUnreferenced(referencedMedia, nowMs);
                if (removedMedia > 0)
                {
                    _log?.Info($"Pruned {removedMedia} expired or unreferenced media file(s).");
                }
            }
        }
        catch (Exception ex)
        {
            _log?.Warn($"History retention prune failed: {ex.Message}");
        }
    }

    private void OnSessionEnding(object sender, SessionEndingCancelEventArgs e)
    {
        _ = QuitAsync();
    }

    private void PostToUi(Action action)
    {
        if (_isShuttingDown || Dispatcher.HasShutdownStarted || Dispatcher.HasShutdownFinished)
        {
            return;
        }

        Dispatcher.BeginInvoke(action);
    }

    private async Task QuitAsync()
    {
        if (_isShuttingDown)
        {
            return;
        }

        _isShuttingDown = true;
        _log?.Info("ClipBridge shutting down.");

        _retentionTimer?.Stop();
        _retentionTimer = null;

        _pairingWindow?.CloseForShutdown();
        _pairingWindow = null;

        _historyWindow?.CloseForShutdown();
        _historyWindow = null;

        _hotkeyManager?.Dispose();
        _hotkeyManager = null;

        if (_clipboardWatcher is not null)
        {
            _clipboardWatcher.ClipboardTextChanged -= OnLocalClipboardChanged;
            _clipboardWatcher.ClipboardImageChanged -= OnLocalClipboardImageChanged;
            _clipboardWatcher.Dispose();
            _clipboardWatcher = null;
        }

        _trayController?.Dispose();
        _trayController = null;

        var activeEngine = _syncEngine;
        _syncEngine = null;
        if (activeEngine is not null)
        {
            DetachEngineEvents(activeEngine);
        }

        var activeServer = Interlocked.Exchange(ref _wsServer, null);
        if (activeServer is not null)
        {
            await DisposeServerWithTimeoutAsync(activeServer);
        }

        _historyStore?.Dispose();
        _historyStore = null;

        if (_singleInstanceMutex is not null)
        {
            if (_ownsMutex)
            {
                try
                {
                    _singleInstanceMutex.ReleaseMutex();
                }
                catch (ApplicationException)
                {
                }
            }

            _singleInstanceMutex.Dispose();
            _singleInstanceMutex = null;
        }

        Shutdown(0);
    }

    private async Task DisposeServerWithTimeoutAsync(ClipBridgeWsServer server)
    {
        try
        {
            await server.DisposeAsync().AsTask().WaitAsync(TimeSpan.FromSeconds(3));
        }
        catch (TimeoutException)
        {
            _log?.Warn("WebSocket server shutdown timed out after 3 seconds.");
        }
        catch (Exception ex)
        {
            _log?.Warn($"WebSocket server shutdown error: {ex.Message}");
        }
    }
}
