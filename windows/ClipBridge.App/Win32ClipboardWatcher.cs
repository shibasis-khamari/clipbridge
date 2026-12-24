using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using ClipBridge.Core;

namespace ClipBridge.App;

/// <summary>
/// Event-driven Win32 clipboard watcher using a hidden message-only window and <c>AddClipboardFormatListener</c>.
/// Reads <c>CF_UNICODETEXT</c> only (never clears peer clipboard on images/files/empty), does not filter
/// <c>ExcludeClipboardContentFromMonitorProcessing</c>, and performs writes on a dedicated STA thread
/// with 5 retries (<c>10, 20, 40, 60, 80</c> ms backoff).
/// </summary>
public sealed class Win32ClipboardWatcher : IDisposable
{
    private const int WmClipboardUpdate = 0x031D;
    private const uint CfUnicodeText = 13;
    private static readonly IntPtr HwndMessage = new(-3);
    private static readonly int[] RetryDelaysMs = [10, 20, 40, 60, 80];
    private const int MaxReadChars = 4 * 1024 * 1024; // 8 MiB UTF-16 safety cap before TextClassifier enforces 512 KiB.

    private readonly DiagnosticLog? _log;
    private readonly BlockingCollection<WriteRequest> _writeQueue = new();
    private readonly Thread _staWriterThread;
    private readonly CancellationTokenSource _disposeCts = new();

    private HwndSource? _hwndSource;
    private bool _listenerAdded;
    private long _readGeneration;
    private bool _disposed;

    private sealed record WriteRequest(string Text, TaskCompletionSource<bool> Done);

    public Win32ClipboardWatcher(DiagnosticLog? log = null)
    {
        _log = log;
        _staWriterThread = new Thread(RunStaWriterLoop)
        {
            Name = "ClipBridge.ClipboardWriter",
            IsBackground = true
        };
        _staWriterThread.SetApartmentState(ApartmentState.STA);
        _staWriterThread.Start();
    }

    /// <summary>
    /// Raised when a non-empty <c>CF_UNICODETEXT</c> value is copied to the local Windows clipboard.
    /// </summary>
    public event Action<string>? ClipboardTextChanged;

    /// <summary>
    /// Creates the hidden <c>HWND_MESSAGE</c> window and registers for <c>WM_CLIPBOARDUPDATE</c>.
    /// Must be called on the WPF UI thread.
    /// </summary>
    public void Start()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (_hwndSource is not null)
        {
            return;
        }

        var parameters = new HwndSourceParameters("ClipBridgeClipboardWatcher")
        {
            Width = 0,
            Height = 0,
            PositionX = 0,
            PositionY = 0,
            WindowStyle = 0,
            ExtendedWindowStyle = 0,
            ParentWindow = HwndMessage
        };

        _hwndSource = new HwndSource(parameters);
        _hwndSource.AddHook(WndProc);

        _listenerAdded = AddClipboardFormatListener(_hwndSource.Handle);
        if (!_listenerAdded)
        {
            _log?.Warn($"AddClipboardFormatListener failed with Win32 error {Marshal.GetLastWin32Error()}.");
        }
        else
        {
            _log?.Info("Win32 clipboard listener registered (event-driven, zero polling).");
        }
    }

    /// <summary>
    /// Queues a clipboard write onto the dedicated STA writer thread without blocking the caller.
    /// </summary>
    public void WriteText(string text)
    {
        ArgumentNullException.ThrowIfNull(text);
        _ = WriteTextAsync(text);
    }

    /// <summary>
    /// Queues a clipboard write onto the dedicated STA writer thread with 5 retries on lock contention.
    /// </summary>
    public Task<bool> WriteTextAsync(string text)
    {
        ArgumentNullException.ThrowIfNull(text);

        if (_disposed || _writeQueue.IsAddingCompleted)
        {
            return Task.FromResult(false);
        }

        var tcs = new TaskCompletionSource<bool>(TaskCreationOptions.RunContinuationsAsynchronously);
        try
        {
            _writeQueue.Add(new WriteRequest(text, tcs));
            return tcs.Task;
        }
        catch (InvalidOperationException)
        {
            return Task.FromResult(false);
        }
    }

    /// <inheritdoc />
    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _disposeCts.Cancel();

        if (_hwndSource is not null)
        {
            if (_listenerAdded)
            {
                _ = RemoveClipboardFormatListener(_hwndSource.Handle);
                _listenerAdded = false;
            }

            _hwndSource.RemoveHook(WndProc);
            _hwndSource.Dispose();
            _hwndSource = null;
        }

        _writeQueue.CompleteAdding();
        if (!_staWriterThread.Join(TimeSpan.FromSeconds(2)))
        {
            _log?.Warn("Clipboard STA writer thread did not exit within 2 seconds.");
        }

        _writeQueue.Dispose();
        _disposeCts.Dispose();
    }

    private IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == WmClipboardUpdate)
        {
            handled = true;
            var generation = Interlocked.Increment(ref _readGeneration);
            HandleClipboardUpdate(generation);
        }

        return IntPtr.Zero;
    }

    private void HandleClipboardUpdate(long generation)
    {
        if (_disposed)
        {
            return;
        }

        var outcome = TryReadUnicodeText(out var text);
        if (outcome == ReadOutcome.Success)
        {
            if (!string.IsNullOrWhiteSpace(text))
            {
                ClipboardTextChanged?.Invoke(text!);
            }

            return;
        }

        if (outcome != ReadOutcome.Locked)
        {
            // Non-text format (image/files) or empty clipboard: ignore without clearing peer clipboard.
            return;
        }

        // Clipboard temporarily locked by source app: retry asynchronously without stalling WndProc.
        _ = RetryReadClipboardAsync(generation, _disposeCts.Token);
    }

    private async Task RetryReadClipboardAsync(long generation, CancellationToken ct)
    {
        try
        {
            foreach (var delayMs in RetryDelaysMs)
            {
                await Task.Delay(delayMs, ct).ConfigureAwait(false);
                if (Interlocked.Read(ref _readGeneration) != generation || _disposed)
                {
                    return;
                }

                var outcome = TryReadUnicodeText(out var text);
                if (outcome == ReadOutcome.Success)
                {
                    if (!string.IsNullOrWhiteSpace(text))
                    {
                        ClipboardTextChanged?.Invoke(text!);
                    }

                    return;
                }

                if (outcome != ReadOutcome.Locked)
                {
                    return;
                }
            }

            _log?.Warn("Clipboard read remained locked after 5 retries.");
        }
        catch (OperationCanceledException)
        {
        }
    }

    private enum ReadOutcome
    {
        Success,
        NotTextOrEmpty,
        Locked
    }

    private ReadOutcome TryReadUnicodeText(out string? text)
    {
        text = null;

        if (!IsClipboardFormatAvailable(CfUnicodeText))
        {
            return ReadOutcome.NotTextOrEmpty;
        }

        var owner = _hwndSource?.Handle ?? IntPtr.Zero;
        if (!OpenClipboard(owner))
        {
            return ReadOutcome.Locked;
        }

        try
        {
            var handle = GetClipboardData(CfUnicodeText);
            if (handle == IntPtr.Zero)
            {
                return ReadOutcome.NotTextOrEmpty;
            }

            var sizeBytes = GlobalSize(handle).ToUInt64();
            if (sizeBytes < 2)
            {
                return ReadOutcome.NotTextOrEmpty;
            }

            var ptr = GlobalLock(handle);
            if (ptr == IntPtr.Zero)
            {
                return ReadOutcome.Locked;
            }

            try
            {
                var availableChars = sizeBytes / 2;
                var copyChars = (int)Math.Min(availableChars, (ulong)MaxReadChars);
                var buffer = new char[copyChars];
                Marshal.Copy(ptr, buffer, 0, copyChars);

                var nullIndex = Array.IndexOf(buffer, '\0');
                var length = nullIndex >= 0 ? nullIndex : copyChars;
                if (length == 0)
                {
                    return ReadOutcome.NotTextOrEmpty;
                }

                text = new string(buffer, 0, length);
                return ReadOutcome.Success;
            }
            finally
            {
                _ = GlobalUnlock(handle);
            }
        }
        finally
        {
            _ = CloseClipboard();
        }
    }

    private void RunStaWriterLoop()
    {
        try
        {
            foreach (var request in _writeQueue.GetConsumingEnumerable(_disposeCts.Token))
            {
                var ok = WriteTextWithRetries(request.Text);
                request.Done.TrySetResult(ok);
            }
        }
        catch (OperationCanceledException)
        {
        }
        finally
        {
            while (_writeQueue.TryTake(out var pending))
            {
                pending.Done.TrySetResult(false);
            }
        }
    }

    private bool WriteTextWithRetries(string text)
    {
        for (var attempt = 0; attempt <= RetryDelaysMs.Length; attempt++)
        {
            try
            {
                Clipboard.SetText(text, TextDataFormat.UnicodeText);
                return true;
            }
            catch (ExternalException ex)
            {
                if (attempt == RetryDelaysMs.Length)
                {
                    _log?.Warn($"Clipboard write failed after {RetryDelaysMs.Length} retries ({ex.GetType().Name}: 0x{ex.ErrorCode:X8}).");
                    return false;
                }

                Thread.Sleep(RetryDelaysMs[attempt]);
            }
            catch (Exception ex)
            {
                _log?.Warn($"Unexpected clipboard write error: {ex.Message}");
                return false;
            }
        }

        return false;
    }

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool AddClipboardFormatListener(IntPtr hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool RemoveClipboardFormatListener(IntPtr hwnd);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool IsClipboardFormatAvailable(uint format);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool OpenClipboard(IntPtr hWndNewOwner);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CloseClipboard();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr GetClipboardData(uint uFormat);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GlobalLock(IntPtr hMem);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GlobalUnlock(IntPtr hMem);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern UIntPtr GlobalSize(IntPtr hMem);
}
