using System.Runtime.InteropServices;
using System.Windows.Interop;
using ClipBridge.Core;

namespace ClipBridge.App;

/// <summary>
/// Registers the global <c>Ctrl + Shift + Alt + V</c> hotkey to open ClipBridge History.
/// Logs gracefully if another application already owns the shortcut.
/// </summary>
public sealed class GlobalHotkeyManager : IDisposable
{
    private const int WmHotkey = 0x0312;
    private const int HotkeyId = 0x4342; // "CB"
    private const uint ModAlt = 0x0001;
    private const uint ModControl = 0x0002;
    private const uint ModShift = 0x0004;
    private const uint ModNoRepeat = 0x4000;
    private const uint VkV = 0x56;
    private static readonly IntPtr HwndMessage = new(-3);

    private readonly DiagnosticLog? _log;
    private HwndSource? _hwndSource;
    private bool _registered;
    private bool _disposed;

    public GlobalHotkeyManager(DiagnosticLog? log = null)
    {
        _log = log;
    }

    /// <summary>
    /// Raised when the user presses <c>Ctrl + Shift + Alt + V</c>.
    /// </summary>
    public event Action? HotkeyPressed;

    /// <summary>
    /// Creates a hidden message-only window and registers the global hotkey.
    /// Must be called on the WPF UI thread.
    /// </summary>
    public bool Start()
    {
        ObjectDisposedException.ThrowIf(_disposed, this);
        if (_hwndSource is not null)
        {
            return _registered;
        }

        var parameters = new HwndSourceParameters("ClipBridgeHotkeyHost")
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

        _registered = RegisterHotKey(_hwndSource.Handle, HotkeyId, ModControl | ModShift | ModAlt | ModNoRepeat, VkV);
        if (!_registered)
        {
            _log?.Warn($"Could not register global hotkey Ctrl+Shift+Alt+V (Win32 error {Marshal.GetLastWin32Error()}); it may already be in use.");
        }
        else
        {
            _log?.Info("Registered global hotkey Ctrl+Shift+Alt+V.");
        }

        return _registered;
    }

    /// <inheritdoc />
    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        if (_hwndSource is not null)
        {
            if (_registered)
            {
                _ = UnregisterHotKey(_hwndSource.Handle, HotkeyId);
                _registered = false;
            }

            _hwndSource.RemoveHook(WndProc);
            _hwndSource.Dispose();
            _hwndSource = null;
        }
    }

    private IntPtr WndProc(IntPtr hwnd, int msg, IntPtr wParam, IntPtr lParam, ref bool handled)
    {
        if (msg == WmHotkey && wParam.ToInt32() == HotkeyId)
        {
            handled = true;
            HotkeyPressed?.Invoke();
        }

        return IntPtr.Zero;
    }

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool RegisterHotKey(IntPtr hWnd, int id, uint fsModifiers, uint vk);

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool UnregisterHotKey(IntPtr hWnd, int id);
}
