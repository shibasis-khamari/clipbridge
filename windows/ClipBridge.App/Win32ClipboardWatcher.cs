using System.Collections.Concurrent;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using ClipBridge.Core;

namespace ClipBridge.App;

/// <summary>
/// Event-driven Win32 clipboard watcher using a hidden message-only window and <c>AddClipboardFormatListener</c>.
/// Reads and writes <c>CF_UNICODETEXT</c> directly via Win32 clipboard APIs (never clears peer clipboard
/// on images/files/empty), does not filter <c>ExcludeClipboardContentFromMonitorProcessing</c>, and performs
/// writes on a dedicated STA thread with retries on lock contention.
/// </summary>
public sealed class Win32ClipboardWatcher : IDisposable
{
    private const int WmClipboardUpdate = 0x031D;
    private const uint CfUnicodeText = 13;
    private const uint GmemMoveable = 0x0002;
    private static readonly IntPtr HwndMessage = new(-3);
    private static readonly int[] RetryDelaysMs = [10, 20, 30, 50, 75, 100, 125, 150, 200, 250];
    private const int MaxReadChars = 4 * 1024 * 1024; // 8 MiB UTF-16 safety cap before TextClassifier enforces 512 KiB.

    private readonly DiagnosticLog? _log;
    private readonly BlockingCollection<WriteRequest> _writeQueue = new();
    private readonly Thread _staWriterThread;
    private readonly CancellationTokenSource _disposeCts = new();

    private HwndSource? _hwndSource;
    private IntPtr _hwnd;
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
        _hwnd = _hwndSource.Handle;
        _hwndSource.AddHook(WndProc);

        _listenerAdded = AddClipboardFormatListener(_hwnd);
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
            _hwnd = IntPtr.Zero;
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

        var owner = _hwnd;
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
        // Convert normalized LF to Windows CRLF so Notepad and native controls preserve line breaks.
        var winText = text.Replace("\r\n", "\n", StringComparison.Ordinal)
            .Replace("\r", "\n", StringComparison.Ordinal)
            .Replace("\n", "\r\n", StringComparison.Ordinal);

        var charBytes = (winText.Length + 1) * sizeof(char);

        for (var attempt = 0; attempt <= RetryDelaysMs.Length; attempt++)
        {
            if (_disposed)
            {
                return false;
            }

            // Use direct Win32 OpenClipboard/SetClipboardData with IntPtr.Zero owner (safe on background
            // STA thread without OLE message pump, avoids WPF Clipboard.SetText 0x800401D0 errors).
            if (!OpenClipboard(IntPtr.Zero))
            {
                var err = Marshal.GetLastWin32Error();
                if (attempt == RetryDelaysMs.Length)
                {
                    var holder = GetOpenClipboardWindow();
                    _ = GetWindowThreadProcessId(holder, out var holderPid);
                    _log?.Warn($"Clipboard OpenClipboard failed after {RetryDelaysMs.Length} retries (win32={err}, holderHwnd=0x{holder:X}, holderPid={holderPid}).");
                    return false;
                }

                Thread.Sleep(RetryDelaysMs[attempt]);
                continue;
            }

            IntPtr hMem = IntPtr.Zero;
            var ownershipTransferred = false;
            try
            {
                if (!EmptyClipboard())
                {
                    var err = Marshal.GetLastWin32Error();
                    if (attempt == RetryDelaysMs.Length)
                    {
                        _log?.Warn($"EmptyClipboard failed (win32={err}).");
                        return false;
                    }
                }
                else
                {
                    hMem = GlobalAlloc(GmemMoveable, (UIntPtr)charBytes);
                    if (hMem == IntPtr.Zero)
                    {
                        _log?.Warn($"GlobalAlloc failed for clipboard write ({charBytes} bytes, win32={Marshal.GetLastWin32Error()}).");
                        return false;
                    }

                    var ptr = GlobalLock(hMem);
                    if (ptr == IntPtr.Zero)
                    {
                        _log?.Warn($"GlobalLock failed for clipboard write (win32={Marshal.GetLastWin32Error()}).");
                        return false;
                    }

                    try
                    {
                        var chars = winText.ToCharArray();
                        Marshal.Copy(chars, 0, ptr, chars.Length);
                        Marshal.WriteInt16(ptr, chars.Length * sizeof(char), 0);
                    }
                    finally
                    {
                        _ = GlobalUnlock(hMem);
                    }

                    if (SetClipboardData(CfUnicodeText, hMem) == IntPtr.Zero)
                    {
                        var err = Marshal.GetLastWin32Error();
                        _log?.Warn($"SetClipboardData failed (win32={err}).");
                        if (attempt == RetryDelaysMs.Length)
                        {
                            return false;
                        }
                    }
                    else
                    {
                        ownershipTransferred = true;
                        return true;
                    }
                }
            }
            catch (Exception ex)
            {
                _log?.Warn($"Unexpected clipboard write error: {ex.Message}");
                return false;
            }
            finally
            {
                if (!ownershipTransferred && hMem != IntPtr.Zero)
                {
                    _ = GlobalFree(hMem);
                }

                _ = CloseClipboard();
            }

            Thread.Sleep(RetryDelaysMs[attempt]);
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
    private static extern bool EmptyClipboard();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr SetClipboardData(uint uFormat, IntPtr hMem);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool CloseClipboard();

    [DllImport("user32.dll", SetLastError = true)]
    private static extern IntPtr GetClipboardData(uint uFormat);

    [DllImport("user32.dll")]
    private static extern IntPtr GetOpenClipboardWindow();

    [DllImport("user32.dll")]
    private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GlobalAlloc(uint uFlags, UIntPtr dwBytes);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GlobalFree(IntPtr hMem);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern IntPtr GlobalLock(IntPtr hMem);

    [DllImport("kernel32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool GlobalUnlock(IntPtr hMem);

    [DllImport("kernel32.dll", SetLastError = true)]
    private static extern UIntPtr GlobalSize(IntPtr hMem);
}
