using System.Collections.Concurrent;
using System.IO;
using System.Runtime.InteropServices;
using System.Windows;
using System.Windows.Interop;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using ClipBridge.Core;

namespace ClipBridge.App;

/// <summary>
/// Event-driven Win32 clipboard watcher using a hidden message-only window and <c>AddClipboardFormatListener</c>.
/// Reads and writes <c>CF_UNICODETEXT</c>, registered <c>"PNG"</c>, and <c>CF_DIB</c> directly via Win32
/// clipboard APIs (never clears peer clipboard on unsupported/empty formats), and performs writes on a
/// dedicated STA thread with retries on lock contention.
/// </summary>
public sealed class Win32ClipboardWatcher : IDisposable
{
    private const int WmClipboardUpdate = 0x031D;
    private const uint CfDib = 8;
    private const uint CfUnicodeText = 13;
    private const uint GmemMoveable = 0x0002;
    private const int MaxReadChars = 4 * 1024 * 1024; // 8 MiB UTF-16 safety cap before TextClassifier enforces 512 KiB.
    private const int MaxResizedEdge = 2560;
    private const int JpegFallbackQuality = 88;
    private const long MaxRawClipboardImageBytes = 64L * 1024 * 1024; // safety cap before decode/resize

    private static readonly IntPtr HwndMessage = new(-3);
    private static readonly int[] RetryDelaysMs = [10, 20, 30, 50, 75, 100, 125, 150, 200, 250];
    private static readonly byte[] PngSignature = [0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A];

    private readonly DiagnosticLog? _log;
    private readonly uint _cfPng;
    private readonly BlockingCollection<WriteRequest> _writeQueue = new();
    private readonly Thread _staWriterThread;
    private readonly CancellationTokenSource _disposeCts = new();

    private HwndSource? _hwndSource;
    private IntPtr _hwnd;
    private bool _listenerAdded;
    private long _readGeneration;
    private bool _disposed;

    private sealed record WriteRequest(
        string? Text,
        byte[]? ImageBytes,
        Action<string>? OnBeforeClipboardWrite,
        TaskCompletionSource<bool> Done);

    private sealed record ClipboardReadResult(
        ReadOutcome Outcome,
        string? Text = null,
        byte[]? ImageBytes = null,
        bool IsPng = false);

    public Win32ClipboardWatcher(DiagnosticLog? log = null)
    {
        _log = log;
        _cfPng = RegisterClipboardFormat("PNG");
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
    /// Raised when an image (<c>"PNG"</c> or <c>CF_DIB</c>) is copied to the local Windows clipboard.
    /// Arguments: <c>(imageBytes, mimeType, width, height)</c>.
    /// </summary>
    public event Action<byte[], string, int, int>? ClipboardImageChanged;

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
            _log?.Info("Win32 clipboard listener registered (event-driven, text + image).");
        }
    }

    /// <summary>
    /// Queues a text clipboard write onto the dedicated STA writer thread without blocking the caller.
    /// </summary>
    public void WriteText(string text)
    {
        ArgumentNullException.ThrowIfNull(text);
        _ = WriteTextAsync(text);
    }

    /// <summary>
    /// Queues a text clipboard write onto the dedicated STA writer thread with retries on lock contention.
    /// </summary>
    public Task<bool> WriteTextAsync(string text)
    {
        ArgumentNullException.ThrowIfNull(text);
        return EnqueueWrite(new WriteRequest(Text: text, ImageBytes: null, OnBeforeClipboardWrite: null, Done: NewTcs()));
    }

    /// <summary>
    /// Queues an image clipboard write onto the dedicated STA writer thread, writing BOTH
    /// registered <c>"PNG"</c> format and <c>CF_DIB</c> for broad app compatibility.
    /// </summary>
    public Task<bool> WriteImageAsync(byte[] imageBytes, Action<string>? onBeforeClipboardWrite = null)
    {
        ArgumentNullException.ThrowIfNull(imageBytes);
        if (imageBytes.Length == 0)
        {
            return Task.FromResult(false);
        }

        return EnqueueWrite(new WriteRequest(
            Text: null,
            ImageBytes: imageBytes,
            OnBeforeClipboardWrite: onBeforeClipboardWrite,
            Done: NewTcs()));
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

    private static TaskCompletionSource<bool> NewTcs() =>
        new(TaskCreationOptions.RunContinuationsAsynchronously);

    private Task<bool> EnqueueWrite(WriteRequest request)
    {
        if (_disposed || _writeQueue.IsAddingCompleted)
        {
            return Task.FromResult(false);
        }

        try
        {
            _writeQueue.Add(request);
            return request.Done.Task;
        }
        catch (InvalidOperationException)
        {
            return Task.FromResult(false);
        }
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

        var result = TryReadClipboard();
        if (result.Outcome == ReadOutcome.Text)
        {
            if (!string.IsNullOrWhiteSpace(result.Text))
            {
                ClipboardTextChanged?.Invoke(result.Text!);
            }

            return;
        }

        if (result.Outcome == ReadOutcome.Image && result.ImageBytes is not null)
        {
            var rawBytes = result.ImageBytes;
            var isPng = result.IsPng;
            _ = Task.Run(() => ProcessAndRaiseImage(rawBytes, isPng, generation));
            return;
        }

        if (result.Outcome != ReadOutcome.Locked)
        {
            return;
        }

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

                var result = TryReadClipboard();
                if (result.Outcome == ReadOutcome.Text)
                {
                    if (!string.IsNullOrWhiteSpace(result.Text))
                    {
                        ClipboardTextChanged?.Invoke(result.Text!);
                    }

                    return;
                }

                if (result.Outcome == ReadOutcome.Image && result.ImageBytes is not null)
                {
                    ProcessAndRaiseImage(result.ImageBytes, result.IsPng, generation);
                    return;
                }

                if (result.Outcome != ReadOutcome.Locked)
                {
                    return;
                }
            }

            _log?.Warn("Clipboard read remained locked after retries.");
        }
        catch (OperationCanceledException)
        {
        }
    }

    private void ProcessAndRaiseImage(byte[] rawBytes, bool isPng, long generation)
    {
        if (_disposed || Interlocked.Read(ref _readGeneration) != generation)
        {
            return;
        }

        try
        {
            byte[] encodedBytes;
            string mimeType;
            int width;
            int height;

            if (isPng)
            {
                if (!TryReadPngDimensions(rawBytes, out width, out height))
                {
                    var decoded = DecodeBitmap(rawBytes);
                    if (decoded is null)
                    {
                        return;
                    }

                    width = decoded.PixelWidth;
                    height = decoded.PixelHeight;
                }

                if (width <= 0 || height <= 0)
                {
                    return;
                }

                encodedBytes = rawBytes;
                mimeType = "image/png";
            }
            else
            {
                var bmpBytes = WrapDibAsBmp(rawBytes);
                if (bmpBytes is null)
                {
                    return;
                }

                var decoded = DecodeBitmap(bmpBytes);
                if (decoded is null || decoded.PixelWidth <= 0 || decoded.PixelHeight <= 0)
                {
                    return;
                }

                width = decoded.PixelWidth;
                height = decoded.PixelHeight;
                encodedBytes = EncodePng(decoded);
                mimeType = "image/png";
            }

            if (encodedBytes.LongLength > LocalMediaStore.MaxBytes)
            {
                var source = DecodeBitmap(isPng ? rawBytes : WrapDibAsBmp(rawBytes)!);
                if (source is null)
                {
                    return;
                }

                var resized = ResizeLongestEdgeIfNeeded(source, MaxResizedEdge);
                width = resized.PixelWidth;
                height = resized.PixelHeight;
                encodedBytes = EncodePng(resized);
                mimeType = "image/png";

                if (encodedBytes.LongLength > LocalMediaStore.MaxBytes)
                {
                    encodedBytes = EncodeJpeg(resized, JpegFallbackQuality);
                    mimeType = "image/jpeg";
                }

                if (encodedBytes.LongLength > LocalMediaStore.MaxBytes)
                {
                    _log?.Warn($"Skipped clipboard image ({encodedBytes.LongLength} bytes exceeds 15 MB limit even after resize/JPEG).");
                    return;
                }
            }

            if (_disposed || Interlocked.Read(ref _readGeneration) != generation)
            {
                return;
            }

            ClipboardImageChanged?.Invoke(encodedBytes, mimeType, width, height);
        }
        catch (Exception ex)
        {
            _log?.Warn($"Failed to process clipboard image: {ex.Message}");
        }
    }

    private enum ReadOutcome
    {
        Text,
        Image,
        EmptyOrUnsupported,
        Locked
    }

    private ClipboardReadResult TryReadClipboard()
    {
        var hasText = IsClipboardFormatAvailable(CfUnicodeText);
        var hasPng = _cfPng != 0 && IsClipboardFormatAvailable(_cfPng);
        var hasDib = IsClipboardFormatAvailable(CfDib);

        if (!hasText && !hasPng && !hasDib)
        {
            return new ClipboardReadResult(ReadOutcome.EmptyOrUnsupported);
        }

        if (!OpenClipboard(_hwnd))
        {
            return new ClipboardReadResult(ReadOutcome.Locked);
        }

        try
        {
            // Text takes precedence when apps place both CF_UNICODETEXT and an image on clipboard.
            if (hasText)
            {
                var textOutcome = ReadUnicodeTextFromOpenClipboard(out var text);
                if (textOutcome == ReadOutcome.Text)
                {
                    return new ClipboardReadResult(ReadOutcome.Text, Text: text);
                }

                if (textOutcome == ReadOutcome.Locked)
                {
                    return new ClipboardReadResult(ReadOutcome.Locked);
                }
            }

            if (hasPng)
            {
                var pngBytes = ReadGlobalBytes(_cfPng, MaxRawClipboardImageBytes, out var locked);
                if (locked)
                {
                    return new ClipboardReadResult(ReadOutcome.Locked);
                }

                if (pngBytes is not null && pngBytes.Length > 0)
                {
                    return new ClipboardReadResult(ReadOutcome.Image, ImageBytes: pngBytes, IsPng: true);
                }
            }

            if (hasDib)
            {
                var dibBytes = ReadGlobalBytes(CfDib, MaxRawClipboardImageBytes, out var locked);
                if (locked)
                {
                    return new ClipboardReadResult(ReadOutcome.Locked);
                }

                if (dibBytes is not null && dibBytes.Length > 0)
                {
                    return new ClipboardReadResult(ReadOutcome.Image, ImageBytes: dibBytes, IsPng: false);
                }
            }

            return new ClipboardReadResult(ReadOutcome.EmptyOrUnsupported);
        }
        finally
        {
            _ = CloseClipboard();
        }
    }

    private static ReadOutcome ReadUnicodeTextFromOpenClipboard(out string? text)
    {
        text = null;
        var handle = GetClipboardData(CfUnicodeText);
        if (handle == IntPtr.Zero)
        {
            return ReadOutcome.EmptyOrUnsupported;
        }

        var sizeBytes = GlobalSize(handle).ToUInt64();
        if (sizeBytes < 2)
        {
            return ReadOutcome.EmptyOrUnsupported;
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
                return ReadOutcome.EmptyOrUnsupported;
            }

            text = new string(buffer, 0, length);
            return ReadOutcome.Text;
        }
        finally
        {
            _ = GlobalUnlock(handle);
        }
    }

    private static byte[]? ReadGlobalBytes(uint format, long maxBytes, out bool locked)
    {
        locked = false;
        var handle = GetClipboardData(format);
        if (handle == IntPtr.Zero)
        {
            return null;
        }

        var sizeBytes = GlobalSize(handle).ToUInt64();
        if (sizeBytes == 0 || sizeBytes > (ulong)maxBytes)
        {
            return null;
        }

        var ptr = GlobalLock(handle);
        if (ptr == IntPtr.Zero)
        {
            locked = true;
            return null;
        }

        try
        {
            var buffer = new byte[(int)sizeBytes];
            Marshal.Copy(ptr, buffer, 0, buffer.Length);
            return buffer;
        }
        finally
        {
            _ = GlobalUnlock(handle);
        }
    }

    private void RunStaWriterLoop()
    {
        try
        {
            foreach (var request in _writeQueue.GetConsumingEnumerable(_disposeCts.Token))
            {
                var ok = request.ImageBytes is not null
                    ? WriteImageWithRetries(request.ImageBytes, request.OnBeforeClipboardWrite)
                    : WriteTextWithRetries(request.Text ?? string.Empty);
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
                    hMem = AllocGlobalAndCopy(charBytes, ptr =>
                    {
                        var chars = winText.ToCharArray();
                        Marshal.Copy(chars, 0, ptr, chars.Length);
                        Marshal.WriteInt16(ptr, chars.Length * sizeof(char), 0);
                    });

                    if (hMem == IntPtr.Zero)
                    {
                        return false;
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

    private bool WriteImageWithRetries(byte[] imageBytes, Action<string>? onBeforeClipboardWrite)
    {
        byte[] pngBytes;
        byte[] dibBytes;
        try
        {
            var decoded = DecodeBitmap(imageBytes);
            if (decoded is null || decoded.PixelWidth <= 0 || decoded.PixelHeight <= 0)
            {
                _log?.Warn("Could not decode image bytes for clipboard write.");
                return false;
            }

            pngBytes = HasPngSignature(imageBytes) ? imageBytes : EncodePng(decoded);
            dibBytes = BuildDib32FromBitmap(decoded);
        }
        catch (Exception ex)
        {
            _log?.Warn($"Failed to prepare image formats for clipboard write: {ex.Message}");
            return false;
        }

        var pngHash = TextClassifier.ComputeSha256Hex(pngBytes);

        for (var attempt = 0; attempt <= RetryDelaysMs.Length; attempt++)
        {
            if (_disposed)
            {
                return false;
            }

            if (!OpenClipboard(IntPtr.Zero))
            {
                var err = Marshal.GetLastWin32Error();
                if (attempt == RetryDelaysMs.Length)
                {
                    _log?.Warn($"Clipboard OpenClipboard failed for image write after retries (win32={err}).");
                    return false;
                }

                Thread.Sleep(RetryDelaysMs[attempt]);
                continue;
            }

            IntPtr hPng = IntPtr.Zero;
            IntPtr hDib = IntPtr.Zero;
            var pngOwned = false;
            var dibOwned = false;
            try
            {
                if (!EmptyClipboard())
                {
                    var err = Marshal.GetLastWin32Error();
                    if (attempt == RetryDelaysMs.Length)
                    {
                        _log?.Warn($"EmptyClipboard failed for image write (win32={err}).");
                        return false;
                    }
                }
                else
                {
                    onBeforeClipboardWrite?.Invoke(pngHash);

                    if (_cfPng != 0)
                    {
                        hPng = AllocGlobalAndCopy(pngBytes);
                        if (hPng != IntPtr.Zero && SetClipboardData(_cfPng, hPng) != IntPtr.Zero)
                        {
                            pngOwned = true;
                        }
                    }

                    hDib = AllocGlobalAndCopy(dibBytes);
                    if (hDib != IntPtr.Zero && SetClipboardData(CfDib, hDib) != IntPtr.Zero)
                    {
                        dibOwned = true;
                    }

                    if (pngOwned || dibOwned)
                    {
                        return true;
                    }

                    if (attempt == RetryDelaysMs.Length)
                    {
                        _log?.Warn($"SetClipboardData failed for both PNG and CF_DIB (win32={Marshal.GetLastWin32Error()}).");
                        return false;
                    }
                }
            }
            catch (Exception ex)
            {
                _log?.Warn($"Unexpected clipboard image write error: {ex.Message}");
                return false;
            }
            finally
            {
                if (!pngOwned && hPng != IntPtr.Zero)
                {
                    _ = GlobalFree(hPng);
                }

                if (!dibOwned && hDib != IntPtr.Zero)
                {
                    _ = GlobalFree(hDib);
                }

                _ = CloseClipboard();
            }

            Thread.Sleep(RetryDelaysMs[attempt]);
        }

        return false;
    }

    private IntPtr AllocGlobalAndCopy(byte[] bytes) =>
        AllocGlobalAndCopy(bytes.Length, ptr => Marshal.Copy(bytes, 0, ptr, bytes.Length));

    private IntPtr AllocGlobalAndCopy(int byteCount, Action<IntPtr> copyAction)
    {
        var hMem = GlobalAlloc(GmemMoveable, (UIntPtr)byteCount);
        if (hMem == IntPtr.Zero)
        {
            _log?.Warn($"GlobalAlloc failed ({byteCount} bytes, win32={Marshal.GetLastWin32Error()}).");
            return IntPtr.Zero;
        }

        var ptr = GlobalLock(hMem);
        if (ptr == IntPtr.Zero)
        {
            _log?.Warn($"GlobalLock failed (win32={Marshal.GetLastWin32Error()}).");
            _ = GlobalFree(hMem);
            return IntPtr.Zero;
        }

        try
        {
            try
            {
                copyAction(ptr);
            }
            finally
            {
                _ = GlobalUnlock(hMem);
            }

            return hMem;
        }
        catch
        {
            _ = GlobalFree(hMem);
            throw;
        }
    }

    private static bool HasPngSignature(byte[] bytes)
    {
        if (bytes.Length < PngSignature.Length)
        {
            return false;
        }

        return bytes.AsSpan(0, PngSignature.Length).SequenceEqual(PngSignature);
    }

    private static bool TryReadPngDimensions(byte[] bytes, out int width, out int height)
    {
        width = 0;
        height = 0;
        if (bytes.Length < 24 || !HasPngSignature(bytes))
        {
            return false;
        }

        // IHDR chunk starts at offset 8: length(4), "IHDR"(4), width(4 BE), height(4 BE).
        if (bytes[12] != 'I' || bytes[13] != 'H' || bytes[14] != 'D' || bytes[15] != 'R')
        {
            return false;
        }

        width = (bytes[16] << 24) | (bytes[17] << 16) | (bytes[18] << 8) | bytes[19];
        height = (bytes[20] << 24) | (bytes[21] << 16) | (bytes[22] << 8) | bytes[23];
        return width > 0 && height > 0;
    }

    private static byte[]? WrapDibAsBmp(byte[] dibBytes)
    {
        if (dibBytes.Length < 40)
        {
            return null;
        }

        var biSize = BitConverter.ToInt32(dibBytes, 0);
        if (biSize < 12 || biSize > dibBytes.Length)
        {
            return null;
        }

        int bitCount;
        int compression = 0;
        uint clrUsed = 0;
        if (biSize >= 40)
        {
            bitCount = BitConverter.ToUInt16(dibBytes, 14);
            compression = BitConverter.ToInt32(dibBytes, 16);
            clrUsed = BitConverter.ToUInt32(dibBytes, 32);
        }
        else
        {
            bitCount = BitConverter.ToUInt16(dibBytes, 10);
        }

        var paletteEntries = clrUsed != 0
            ? (int)clrUsed
            : (bitCount <= 8 ? (1 << bitCount) : 0);

        var maskBytes = (biSize == 40 && compression == 3) ? 12 : 0; // BI_BITFIELDS
        var pixelOffset = 14 + biSize + maskBytes + (paletteEntries * 4);
        var fileSize = 14 + dibBytes.Length;

        var bmp = new byte[fileSize];
        bmp[0] = (byte)'B';
        bmp[1] = (byte)'M';
        BitConverter.TryWriteBytes(bmp.AsSpan(2, 4), fileSize);
        BitConverter.TryWriteBytes(bmp.AsSpan(10, 4), pixelOffset);
        Buffer.BlockCopy(dibBytes, 0, bmp, 14, dibBytes.Length);
        return bmp;
    }

    private static BitmapSource? DecodeBitmap(byte[] bytes)
    {
        using var ms = new MemoryStream(bytes, writable: false);
        var decoder = BitmapDecoder.Create(ms, BitmapCreateOptions.PreservePixelFormat, BitmapCacheOption.OnLoad);
        if (decoder.Frames.Count == 0)
        {
            return null;
        }

        var frame = decoder.Frames[0];
        frame.Freeze();
        return frame;
    }

    private static BitmapSource ResizeLongestEdgeIfNeeded(BitmapSource source, int maxEdge)
    {
        var longest = Math.Max(source.PixelWidth, source.PixelHeight);
        if (longest <= maxEdge)
        {
            return source;
        }

        var scale = (double)maxEdge / longest;
        var scaled = new TransformedBitmap(source, new ScaleTransform(scale, scale));
        scaled.Freeze();
        return scaled;
    }

    private static byte[] EncodePng(BitmapSource source)
    {
        var encoder = new PngBitmapEncoder();
        encoder.Frames.Add(BitmapFrame.Create(source));
        using var ms = new MemoryStream();
        encoder.Save(ms);
        return ms.ToArray();
    }

    private static byte[] EncodeJpeg(BitmapSource source, int quality)
    {
        var encoder = new JpegBitmapEncoder { QualityLevel = quality };
        encoder.Frames.Add(BitmapFrame.Create(source));
        using var ms = new MemoryStream();
        encoder.Save(ms);
        return ms.ToArray();
    }

    private static byte[] BuildDib32FromBitmap(BitmapSource source)
    {
        var bgra = source.Format == PixelFormats.Bgra32
            ? source
            : new FormatConvertedBitmap(source, PixelFormats.Bgra32, null, 0);
        if (bgra.CanFreeze && !bgra.IsFrozen)
        {
            bgra.Freeze();
        }

        var width = bgra.PixelWidth;
        var height = bgra.PixelHeight;
        var stride = width * 4;
        var pixelBytesLength = stride * height;
        var topDown = new byte[pixelBytesLength];
        bgra.CopyPixels(topDown, stride, 0);

        const int headerSize = 40;
        var dib = new byte[headerSize + pixelBytesLength];
        BitConverter.TryWriteBytes(dib.AsSpan(0, 4), headerSize); // biSize
        BitConverter.TryWriteBytes(dib.AsSpan(4, 4), width); // biWidth
        BitConverter.TryWriteBytes(dib.AsSpan(8, 4), height); // biHeight (positive = bottom-up)
        BitConverter.TryWriteBytes(dib.AsSpan(12, 2), (short)1); // biPlanes
        BitConverter.TryWriteBytes(dib.AsSpan(14, 2), (short)32); // biBitCount
        BitConverter.TryWriteBytes(dib.AsSpan(16, 4), 0); // biCompression = BI_RGB
        BitConverter.TryWriteBytes(dib.AsSpan(20, 4), pixelBytesLength); // biSizeImage

        // Convert top-down rows into bottom-up rows for maximum CF_DIB compatibility (Paint/Word/Discord).
        for (var row = 0; row < height; row++)
        {
            var srcOffset = row * stride;
            var dstOffset = headerSize + ((height - 1 - row) * stride);
            Buffer.BlockCopy(topDown, srcOffset, dib, dstOffset, stride);
        }

        return dib;
    }

    [DllImport("user32.dll", CharSet = CharSet.Unicode, SetLastError = true)]
    private static extern uint RegisterClipboardFormat(string lpszFormat);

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
