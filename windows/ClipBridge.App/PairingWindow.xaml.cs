using System.ComponentModel;
using System.IO;
using System.Windows;
using System.Windows.Input;
using System.Windows.Media;
using System.Windows.Media.Imaging;
using ClipBridge.Core;
using QRCoder;

namespace ClipBridge.App;

/// <summary>
/// Displays the Tailscale endpoint, pairing QR code, manual setup JSON copy button,
/// and pairing secret regeneration control.
/// </summary>
public partial class PairingWindow : Window
{
    private readonly Func<DeviceCredentials> _getCredentials;
    private readonly Func<int> _getPort;
    private readonly Func<Task> _onRefreshNetworkAsync;
    private readonly Action<string> _onCopySetupJsonLocalOnly;
    private readonly Func<Task> _onRegenerateSecretAsync;

    private string? _currentPayloadJson;
    private bool _allowClose;

    public PairingWindow(
        Func<DeviceCredentials> getCredentials,
        Func<int> getPort,
        Func<Task> onRefreshNetworkAsync,
        Action<string> onCopySetupJsonLocalOnly,
        Func<Task> onRegenerateSecretAsync)
    {
        InitializeComponent();

        _getCredentials = getCredentials;
        _getPort = getPort;
        _onRefreshNetworkAsync = onRefreshNetworkAsync;
        _onCopySetupJsonLocalOnly = onCopySetupJsonLocalOnly;
        _onRegenerateSecretAsync = onRegenerateSecretAsync;

        ThemeHelper.ApplyPalette(Resources);
        PreviewKeyDown += OnPreviewKeyDown;
    }

    public async Task ShowAndRefreshAsync()
    {
        ThemeHelper.ApplyPalette(Resources);
        FeedbackText.Text = string.Empty;

        if (!IsVisible)
        {
            Show();
        }

        if (WindowState == WindowState.Minimized)
        {
            WindowState = WindowState.Normal;
        }

        Activate();
        await RefreshAsync();
    }

    public void CloseForShutdown()
    {
        _allowClose = true;
        Close();
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (!_allowClose)
        {
            e.Cancel = true;
            Hide();
            return;
        }

        base.OnClosing(e);
    }

    private void OnPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Escape)
        {
            e.Handled = true;
            Hide();
        }
    }

    private async Task RefreshAsync()
    {
        await _onRefreshNetworkAsync();

        var tailscaleIp = TailscaleDetector.DetectTailscaleIpv4();
        if (string.IsNullOrWhiteSpace(tailscaleIp))
        {
            _currentPayloadJson = null;
            QrImage.Source = null;
            QrPanel.Visibility = Visibility.Collapsed;
            TailscaleOffPanel.Visibility = Visibility.Visible;
            TailscaleDot.Fill = new SolidColorBrush(Color.FromRgb(0xF5, 0x9E, 0x0B));
            TailscaleStatusText.Text = "Tailscale off";
            EndpointText.Text = "No Tailscale IPv4 address (100.64.0.0/10) detected";
            return;
        }

        var port = _getPort();
        var credentials = _getCredentials();
        var payload = new PairingPayload(
            V: 1,
            Host: tailscaleIp,
            Port: port,
            LaptopDeviceId: credentials.DeviceId,
            PairingSecret: credentials.PairingSecretBase64);

        _currentPayloadJson = PairingAuth.SerializePairingPayload(payload);
        QrImage.Source = RenderQrBitmap(_currentPayloadJson);
        DeviceIdText.Text = $"Device ID: {credentials.DeviceId}";

        TailscaleDot.Fill = new SolidColorBrush(Color.FromRgb(0x22, 0xC5, 0x5E));
        TailscaleStatusText.Text = $"Tailscale connected · {tailscaleIp}";
        EndpointText.Text = $"ws://{tailscaleIp}:{port}/ws";
        TailscaleOffPanel.Visibility = Visibility.Collapsed;
        QrPanel.Visibility = Visibility.Visible;
    }

    private async void OnRefreshClicked(object sender, RoutedEventArgs e)
    {
        FeedbackText.Text = string.Empty;
        RefreshButton.IsEnabled = false;
        try
        {
            await RefreshAsync();
        }
        catch (Exception ex)
        {
            FeedbackText.Text = $"Refresh failed: {ex.Message}";
        }
        finally
        {
            RefreshButton.IsEnabled = true;
        }
    }

    private void OnCopyJsonClicked(object sender, RoutedEventArgs e)
    {
        if (string.IsNullOrEmpty(_currentPayloadJson))
        {
            return;
        }

        _onCopySetupJsonLocalOnly(_currentPayloadJson);
        FeedbackText.Text = "Setup JSON copied locally (not saved to history).";
    }

    private async void OnRegenerateClicked(object sender, RoutedEventArgs e)
    {
        var confirm = MessageBox.Show(
            this,
            "Regenerate the pairing secret? Your phone will be disconnected and will need to scan the new QR code.",
            "Regenerate pairing secret",
            MessageBoxButton.YesNo,
            MessageBoxImage.Warning);

        if (confirm != MessageBoxResult.Yes)
        {
            return;
        }

        RegenerateButton.IsEnabled = false;
        RefreshButton.IsEnabled = false;
        CopyJsonButton.IsEnabled = false;
        try
        {
            await _onRegenerateSecretAsync();
            await RefreshAsync();
            FeedbackText.Text = "New pairing secret active. Scan the updated QR code on your phone.";
        }
        catch (Exception ex)
        {
            FeedbackText.Text = $"Could not regenerate secret: {ex.Message}";
        }
        finally
        {
            RegenerateButton.IsEnabled = true;
            RefreshButton.IsEnabled = true;
            CopyJsonButton.IsEnabled = true;
        }
    }

    private static BitmapImage RenderQrBitmap(string content)
    {
        using var generator = new QRCodeGenerator();
        using var qrData = generator.CreateQrCode(content, QRCodeGenerator.ECCLevel.Q);
        using var pngQr = new PngByteQRCode(qrData);
        var bytes = pngQr.GetGraphic(8);

        using var stream = new MemoryStream(bytes);
        var bitmap = new BitmapImage();
        bitmap.BeginInit();
        bitmap.CacheOption = BitmapCacheOption.OnLoad;
        bitmap.StreamSource = stream;
        bitmap.EndInit();
        bitmap.Freeze();
        return bitmap;
    }
}
