using System.Runtime.InteropServices;
using ClipBridge.Core;
using Drawing = System.Drawing;
using Drawing2D = System.Drawing.Drawing2D;
using Forms = System.Windows.Forms;

namespace ClipBridge.App;

/// <summary>
/// Manages the Windows system-tray <see cref="Forms.NotifyIcon"/>, dynamic status-dot icon rendering,
/// exact-cause tooltips, balloon notices, and context menu actions.
/// </summary>
public sealed class TrayController : IDisposable
{
    private const int MaxTooltipLength = 63;

    private readonly Forms.NotifyIcon _notifyIcon;
    private readonly Forms.ContextMenuStrip _contextMenu;
    private readonly Forms.ToolStripMenuItem _pauseMenuItem;
    private readonly Forms.ToolStripMenuItem _autoStartMenuItem;
    private readonly Action _onOpenHistory;
    private readonly Action<bool> _onTogglePause;
    private readonly Action _onOpenPairing;
    private readonly Func<bool, bool> _onToggleAutoStart;
    private readonly Action _onOpenDiagnostics;
    private readonly Action _onQuit;

    private Drawing.Icon? _currentIcon;
    private bool _disposed;

    public TrayController(
        bool initialPaused,
        bool initialAutoStart,
        Action onOpenHistory,
        Action<bool> onTogglePause,
        Action onOpenPairing,
        Func<bool, bool> onToggleAutoStart,
        Action onOpenDiagnostics,
        Action onQuit)
    {
        _onOpenHistory = onOpenHistory;
        _onTogglePause = onTogglePause;
        _onOpenPairing = onOpenPairing;
        _onToggleAutoStart = onToggleAutoStart;
        _onOpenDiagnostics = onOpenDiagnostics;
        _onQuit = onQuit;

        _contextMenu = new Forms.ContextMenuStrip();

        var openHistoryItem = new Forms.ToolStripMenuItem("Open History");
        openHistoryItem.Font = new Drawing.Font(openHistoryItem.Font, Drawing.FontStyle.Bold);
        openHistoryItem.Click += (_, _) => _onOpenHistory();

        _pauseMenuItem = new Forms.ToolStripMenuItem("Pause Sync")
        {
            Checked = initialPaused
        };
        _pauseMenuItem.Click += (_, _) => _onTogglePause(!_pauseMenuItem.Checked);

        var pairItem = new Forms.ToolStripMenuItem("Pair Phone (QR)");
        pairItem.Click += (_, _) => _onOpenPairing();

        _autoStartMenuItem = new Forms.ToolStripMenuItem("Start with Windows")
        {
            Checked = initialAutoStart
        };
        _autoStartMenuItem.Click += (_, _) =>
        {
            var desired = !_autoStartMenuItem.Checked;
            if (_onToggleAutoStart(desired))
            {
                _autoStartMenuItem.Checked = desired;
            }
        };

        var diagnosticsItem = new Forms.ToolStripMenuItem("Open Diagnostics Log");
        diagnosticsItem.Click += (_, _) => _onOpenDiagnostics();

        var quitItem = new Forms.ToolStripMenuItem("Quit");
        quitItem.Click += (_, _) => _onQuit();

        _contextMenu.Items.Add(openHistoryItem);
        _contextMenu.Items.Add(_pauseMenuItem);
        _contextMenu.Items.Add(pairItem);
        _contextMenu.Items.Add(new Forms.ToolStripSeparator());
        _contextMenu.Items.Add(_autoStartMenuItem);
        _contextMenu.Items.Add(diagnosticsItem);
        _contextMenu.Items.Add(new Forms.ToolStripSeparator());
        _contextMenu.Items.Add(quitItem);

        _currentIcon = RenderStatusIcon(initialPaused ? ConnectionStatus.Paused : ConnectionStatus.TailscaleOff);

        _notifyIcon = new Forms.NotifyIcon
        {
            Icon = _currentIcon,
            Text = FormatTooltip(initialPaused ? ConnectionStatus.Paused : ConnectionStatus.TailscaleOff),
            ContextMenuStrip = _contextMenu,
            Visible = true
        };

        _notifyIcon.MouseClick += (_, e) =>
        {
            if (e.Button == Forms.MouseButtons.Left)
            {
                _onOpenHistory();
            }
        };
        _notifyIcon.DoubleClick += (_, _) => _onOpenHistory();
    }

    /// <summary>
    /// Updates the tray icon status dot, tooltip text, and Pause menu checkmark.
    /// </summary>
    public void UpdateStatus(ConnectionStatus status, string detail)
    {
        if (_disposed)
        {
            return;
        }

        _pauseMenuItem.Checked = status == ConnectionStatus.Paused;

        var newIcon = RenderStatusIcon(status);
        var oldIcon = _currentIcon;
        _currentIcon = newIcon;
        _notifyIcon.Icon = newIcon;
        oldIcon?.Dispose();

        _notifyIcon.Text = FormatTooltip(status, detail);
    }

    /// <summary>
    /// Synchronizes the Pause Sync checkmark without changing the underlying status dot.
    /// </summary>
    public void SetPausedChecked(bool paused)
    {
        if (!_disposed)
        {
            _pauseMenuItem.Checked = paused;
        }
    }

    /// <summary>
    /// Synchronizes the Start with Windows checkmark.
    /// </summary>
    public void SetAutoStartChecked(bool enabled)
    {
        if (!_disposed)
        {
            _autoStartMenuItem.Checked = enabled;
        }
    }

    /// <summary>
    /// Shows a subtle informational tray balloon tip.
    /// </summary>
    public void ShowNoticeBalloon(string message)
    {
        if (_disposed || string.IsNullOrWhiteSpace(message))
        {
            return;
        }

        _notifyIcon.ShowBalloonTip(4000, "ClipBridge", message, Forms.ToolTipIcon.Info);
    }

    /// <inheritdoc />
    public void Dispose()
    {
        if (_disposed)
        {
            return;
        }

        _disposed = true;
        _notifyIcon.Visible = false;
        _notifyIcon.Dispose();
        _contextMenu.Dispose();
        _currentIcon?.Dispose();
        _currentIcon = null;
    }

    internal static string FormatTooltip(ConnectionStatus status, string? detail = null)
    {
        var text = status switch
        {
            ConnectionStatus.Connected => "ClipBridge · Connected",
            ConnectionStatus.Reconnecting => "ClipBridge · Reconnecting — phone unreachable",
            ConnectionStatus.TailscaleOff => "ClipBridge · Tailscale off",
            ConnectionStatus.Paused => "ClipBridge · Paused",
            _ => string.IsNullOrWhiteSpace(detail) ? "ClipBridge" : $"ClipBridge · {detail}"
        };

        return text.Length <= MaxTooltipLength ? text : text[..MaxTooltipLength];
    }

    private static Drawing.Icon RenderStatusIcon(ConnectionStatus status)
    {
        const int size = 32;
        using var bitmap = new Drawing.Bitmap(size, size, Drawing.Imaging.PixelFormat.Format32bppArgb);
        using (var g = Drawing.Graphics.FromImage(bitmap))
        {
            g.SmoothingMode = Drawing2D.SmoothingMode.AntiAlias;
            g.InterpolationMode = Drawing2D.InterpolationMode.HighQualityBicubic;
            g.PixelOffsetMode = Drawing2D.PixelOffsetMode.HighQuality;
            g.Clear(Drawing.Color.Transparent);

            using var baseImage = LoadTrayBaseBitmap();
            if (baseImage is not null)
            {
                g.DrawImage(baseImage, new Drawing.Rectangle(0, 0, size, size));
            }
            else
            {
                DrawFallbackClipboard(g);
            }

            // Status dot (Green = Connected, Amber = Reconnecting / TailscaleOff, Gray = Paused)
            var dotColor = status switch
            {
                ConnectionStatus.Connected => Drawing.Color.FromArgb(34, 197, 94),
                ConnectionStatus.Reconnecting => Drawing.Color.FromArgb(245, 158, 11),
                ConnectionStatus.TailscaleOff => Drawing.Color.FromArgb(245, 158, 11),
                ConnectionStatus.Paused => Drawing.Color.FromArgb(107, 114, 128),
                _ => Drawing.Color.FromArgb(107, 114, 128)
            };

            using var haloBrush = new Drawing.SolidBrush(Drawing.Color.FromArgb(255, 255, 255));
            using var dotBrush = new Drawing.SolidBrush(dotColor);
            g.FillEllipse(haloBrush, 18, 18, 13, 13);
            g.FillEllipse(dotBrush, 20, 20, 9, 9);
        }

        var hIcon = bitmap.GetHicon();
        try
        {
            using var tempIcon = Drawing.Icon.FromHandle(hIcon);
            return (Drawing.Icon)tempIcon.Clone();
        }
        finally
        {
            _ = DestroyIcon(hIcon);
        }
    }

    private static Drawing.Image? LoadTrayBaseBitmap()
    {
        var assembly = typeof(TrayController).Assembly;
        var resourceName = assembly
            .GetManifestResourceNames()
            .FirstOrDefault(name => name.EndsWith("clipbridge-tray.png", StringComparison.OrdinalIgnoreCase));
        if (resourceName is null)
        {
            return null;
        }

        using var stream = assembly.GetManifestResourceStream(resourceName);
        if (stream is null)
        {
            return null;
        }

        return Drawing.Image.FromStream(stream);
    }

    private static void DrawFallbackClipboard(Drawing.Graphics g)
    {
        // Clipboard body
        using var bodyPath = CreateRoundedRect(new Drawing.RectangleF(5, 6, 19, 22), 3.5f);
        using var bodyFill = new Drawing.SolidBrush(Drawing.Color.FromArgb(248, 250, 252));
        using var bodyBorder = new Drawing.Pen(Drawing.Color.FromArgb(30, 41, 59), 1.8f);
        g.FillPath(bodyFill, bodyPath);
        g.DrawPath(bodyBorder, bodyPath);

        // Clipboard top clip
        using var clipPath = CreateRoundedRect(new Drawing.RectangleF(10, 3, 9, 5), 2f);
        using var clipFill = new Drawing.SolidBrush(Drawing.Color.FromArgb(51, 65, 85));
        g.FillPath(clipFill, clipPath);

        // Faint text lines
        using var linePen = new Drawing.Pen(Drawing.Color.FromArgb(148, 163, 184), 1.6f)
        {
            StartCap = Drawing2D.LineCap.Round,
            EndCap = Drawing2D.LineCap.Round
        };
        g.DrawLine(linePen, 9, 13, 20, 13);
        g.DrawLine(linePen, 9, 18, 18, 18);
        g.DrawLine(linePen, 9, 23, 15, 23);
    }

    private static Drawing2D.GraphicsPath CreateRoundedRect(Drawing.RectangleF rect, float radius)
    {
        var path = new Drawing2D.GraphicsPath();
        var diameter = radius * 2;
        path.AddArc(rect.X, rect.Y, diameter, diameter, 180, 90);
        path.AddArc(rect.Right - diameter, rect.Y, diameter, diameter, 270, 90);
        path.AddArc(rect.Right - diameter, rect.Bottom - diameter, diameter, diameter, 0, 90);
        path.AddArc(rect.X, rect.Bottom - diameter, diameter, diameter, 90, 90);
        path.CloseFigure();
        return path;
    }

    [DllImport("user32.dll", SetLastError = true)]
    [return: MarshalAs(UnmanagedType.Bool)]
    private static extern bool DestroyIcon(IntPtr hIcon);
}
