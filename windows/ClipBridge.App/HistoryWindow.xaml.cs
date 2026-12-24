using System.ComponentModel;
using System.Diagnostics;
using System.Windows;
using System.Windows.Controls;
using System.Windows.Input;
using System.Windows.Media.Imaging;
using System.Windows.Threading;
using ClipBridge.Core;

namespace ClipBridge.App;

/// <summary>
/// Searchable, filterable clipboard history window with live sync actions.
/// Closing hides the window to the system tray instead of exiting the application.
/// </summary>
public partial class HistoryWindow : Window
{
    private readonly HistoryStore _historyStore;
    private readonly LocalMediaStore? _mediaStore;
    private readonly string _localDeviceId;
    private readonly Action<string> _onCopyAndPush;
    private readonly Action<ClipItem> _onCopyImageAndPush;
    private readonly Func<string, bool, Task> _onPinAsync;
    private readonly Func<string, Task> _onDeleteAsync;
    private readonly Func<Task> _onClearUnpinnedAsync;
    private readonly Action _onOpenPairing;
    private readonly DispatcherTimer _relativeTimeTimer;
    private readonly DispatcherTimer _toastTimer;
    private readonly Dictionary<string, BitmapImage?> _thumbnailCache = new(StringComparer.OrdinalIgnoreCase);

    private HistoryFilter _currentFilter = HistoryFilter.All;
    private bool _allowClose;
    private bool _dirtyWhileHidden;

    private sealed record HistoryRowViewModel(
        ClipItem Item,
        string PreviewText,
        string SourceBadge,
        bool IsPhone,
        string RelativeTime,
        bool IsUrl,
        bool IsImage,
        bool IsTextOrUrl,
        bool IsPinned,
        string PinLabel,
        BitmapImage? Thumbnail,
        string ImageMetaText);

    public HistoryWindow(
        HistoryStore historyStore,
        string localDeviceId,
        Action<string> onCopyAndPush,
        Action<ClipItem> onCopyImageAndPush,
        Func<string, bool, Task> onPinAsync,
        Func<string, Task> onDeleteAsync,
        Func<Task> onClearUnpinnedAsync,
        Action onOpenPairing,
        LocalMediaStore? mediaStore = null)
    {
        InitializeComponent();

        _historyStore = historyStore;
        _mediaStore = mediaStore;
        _localDeviceId = localDeviceId;
        _onCopyAndPush = onCopyAndPush;
        _onCopyImageAndPush = onCopyImageAndPush;
        _onPinAsync = onPinAsync;
        _onDeleteAsync = onDeleteAsync;
        _onClearUnpinnedAsync = onClearUnpinnedAsync;
        _onOpenPairing = onOpenPairing;

        ThemeHelper.ApplyPalette(Resources);

        _relativeTimeTimer = new DispatcherTimer
        {
            Interval = TimeSpan.FromSeconds(30)
        };
        _relativeTimeTimer.Tick += (_, _) =>
        {
            if (IsVisible)
            {
                RefreshItems();
            }
        };

        _toastTimer = new DispatcherTimer
        {
            Interval = TimeSpan.FromSeconds(2)
        };
        _toastTimer.Tick += (_, _) =>
        {
            _toastTimer.Stop();
            ToastText.Text = string.Empty;
        };

        PreviewKeyDown += OnPreviewKeyDown;
        IsVisibleChanged += OnWindowIsVisibleChanged;
    }

    public void ShowAndFocus()
    {
        ThemeHelper.ApplyPalette(Resources);
        RefreshItems();
        _dirtyWhileHidden = false;

        if (!IsVisible)
        {
            Show();
        }

        if (WindowState == WindowState.Minimized)
        {
            WindowState = WindowState.Normal;
        }

        _relativeTimeTimer.Start();
        Activate();
        SearchBox.Focus();
        SearchBox.SelectAll();
    }

    public void UpdateStatus(ConnectionStatus status, string detail)
    {
        StatusDot.Fill = ThemeHelper.StatusColorBrush(status);
        StatusLabel.Text = status == ConnectionStatus.Reconnecting
            ? ThemeHelper.ShortStatusText(status)
            : (string.IsNullOrWhiteSpace(detail) ? ThemeHelper.ShortStatusText(status) : detail);
    }

    public void NotifyHistoryChanged()
    {
        if (IsVisible)
        {
            RefreshItems();
        }
        else
        {
            _dirtyWhileHidden = true;
        }
    }

    public void CloseForShutdown()
    {
        _allowClose = true;
        _relativeTimeTimer.Stop();
        _toastTimer.Stop();
        Close();
    }

    protected override void OnClosing(CancelEventArgs e)
    {
        if (!_allowClose)
        {
            e.Cancel = true;
            _relativeTimeTimer.Stop();
            Hide();
            return;
        }

        base.OnClosing(e);
    }

    private void OnWindowIsVisibleChanged(object sender, DependencyPropertyChangedEventArgs e)
    {
        if (IsVisible && _dirtyWhileHidden)
        {
            _dirtyWhileHidden = false;
            RefreshItems();
        }
    }

    private void RefreshItems()
    {
        var query = SearchBox.Text ?? string.Empty;
        SearchPlaceholder.Visibility = string.IsNullOrEmpty(query) ? Visibility.Visible : Visibility.Collapsed;
        ClearSearchButton.Visibility = string.IsNullOrEmpty(query) ? Visibility.Collapsed : Visibility.Visible;

        var nowMs = DateTimeOffset.UtcNow.ToUnixTimeMilliseconds();
        var items = _historyStore.Search(query, _currentFilter, limit: 250);
        var rows = new List<HistoryRowViewModel>(items.Count);

        foreach (var item in items)
        {
            var isPhone = !string.Equals(item.OriginDeviceId, _localDeviceId, StringComparison.Ordinal);
            var isImage = item.ContentType == ContentType.Image;
            rows.Add(new HistoryRowViewModel(
                Item: item,
                PreviewText: isImage ? string.Empty : BuildPreview(item.Text),
                SourceBadge: isPhone ? "Phone" : "Laptop",
                IsPhone: isPhone,
                RelativeTime: FormatRelativeTime(item.CreatedAtMs, nowMs),
                IsUrl: item.ContentType == ContentType.Url,
                IsImage: isImage,
                IsTextOrUrl: !isImage,
                IsPinned: item.IsPinned,
                PinLabel: item.IsPinned ? "Unpin" : "Pin",
                Thumbnail: isImage ? LoadThumbnailCached(item.MediaId) : null,
                ImageMetaText: isImage ? FormatImageMeta(item) : string.Empty));
        }

        if (_thumbnailCache.Count > 250)
        {
            _thumbnailCache.Clear();
        }

        HistoryList.ItemsSource = rows;
        EmptyStateText.Visibility = rows.Count == 0 ? Visibility.Visible : Visibility.Collapsed;
        CountText.Text = rows.Count == 1 ? "1 item" : $"{rows.Count} items";
    }

    private void OnPreviewKeyDown(object sender, KeyEventArgs e)
    {
        if (e.Key == Key.Escape)
        {
            e.Handled = true;
            _relativeTimeTimer.Stop();
            Hide();
        }
    }

    private void OnSearchTextChanged(object sender, TextChangedEventArgs e) => RefreshItems();

    private void OnClearSearchClicked(object sender, RoutedEventArgs e)
    {
        SearchBox.Text = string.Empty;
        SearchBox.Focus();
    }

    private void OnFilterChanged(object sender, RoutedEventArgs e)
    {
        if (!IsLoaded)
        {
            return;
        }

        _currentFilter = FilterLinksRadio.IsChecked == true
            ? HistoryFilter.Links
            : FilterImagesRadio.IsChecked == true
                ? HistoryFilter.Images
                : FilterPinnedRadio.IsChecked == true
                    ? HistoryFilter.Pinned
                    : HistoryFilter.All;

        RefreshItems();
    }

    private void OnPairClicked(object sender, RoutedEventArgs e) => _onOpenPairing();

    private void OnCopyClicked(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ClipItem item })
        {
            if (item.ContentType == ContentType.Image)
            {
                _onCopyImageAndPush(item);
                ShowToast("Copied image & pushed to phone");
            }
            else
            {
                _onCopyAndPush(item.Text);
                ShowToast("Copied & pushed to phone");
            }
        }
    }

    private void OnPreviewTextClicked(object sender, MouseButtonEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ClipItem item } && item.ContentType == ContentType.Url)
        {
            e.Handled = true;
            OpenSafeUrl(item);
        }
    }

    private void OnOpenUrlClicked(object sender, RoutedEventArgs e)
    {
        if (sender is FrameworkElement { Tag: ClipItem item })
        {
            OpenSafeUrl(item);
        }
    }

    private void OpenSafeUrl(ClipItem item)
    {
        if (!Uri.TryCreate(item.Text.Trim(), UriKind.Absolute, out var uri) ||
            (uri.Scheme != Uri.UriSchemeHttp && uri.Scheme != Uri.UriSchemeHttps) ||
            string.IsNullOrEmpty(uri.Host))
        {
            ShowToast("Only http/https links can be opened");
            return;
        }

        try
        {
            Process.Start(new ProcessStartInfo(uri.AbsoluteUri) { UseShellExecute = true });
        }
        catch (Exception ex)
        {
            ShowToast($"Could not open URL: {ex.Message}");
        }
    }

    private async void OnPinClicked(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: ClipItem item })
        {
            return;
        }

        try
        {
            await _onPinAsync(item.Id, !item.IsPinned);
            RefreshItems();
        }
        catch (Exception ex)
        {
            ShowToast($"Could not update pin: {ex.Message}");
        }
    }

    private async void OnDeleteClicked(object sender, RoutedEventArgs e)
    {
        if (sender is not FrameworkElement { Tag: ClipItem item })
        {
            return;
        }

        try
        {
            await _onDeleteAsync(item.Id);
            if (!string.IsNullOrEmpty(item.MediaId))
            {
                _thumbnailCache.Remove(item.MediaId);
            }

            RefreshItems();
        }
        catch (Exception ex)
        {
            ShowToast($"Could not delete item: {ex.Message}");
        }
    }

    private async void OnClearUnpinnedClicked(object sender, RoutedEventArgs e)
    {
        var result = MessageBox.Show(
            this,
            "Clear all unpinned clipboard items on both this PC and your phone? Pinned items will be kept.",
            "Clear unpinned history",
            MessageBoxButton.YesNo,
            MessageBoxImage.Question);

        if (result != MessageBoxResult.Yes)
        {
            return;
        }

        try
        {
            await _onClearUnpinnedAsync();
            _thumbnailCache.Clear();
            RefreshItems();
            ShowToast("Cleared unpinned items");
        }
        catch (Exception ex)
        {
            ShowToast($"Could not clear history: {ex.Message}");
        }
    }

    private void ShowToast(string message)
    {
        ToastText.Text = message;
        _toastTimer.Stop();
        _toastTimer.Start();
    }

    private BitmapImage? LoadThumbnailCached(string? mediaId)
    {
        if (string.IsNullOrWhiteSpace(mediaId) || _mediaStore is null)
        {
            return null;
        }

        if (_thumbnailCache.TryGetValue(mediaId, out var cached) && cached is not null)
        {
            return cached;
        }

        var path = _mediaStore.TryGetPath(mediaId);
        if (path is null)
        {
            return null;
        }

        try
        {
            var bitmap = new BitmapImage();
            bitmap.BeginInit();
            bitmap.CacheOption = BitmapCacheOption.OnLoad;
            bitmap.DecodePixelWidth = 160;
            bitmap.UriSource = new Uri(path, UriKind.Absolute);
            bitmap.EndInit();
            bitmap.Freeze();
            _thumbnailCache[mediaId] = bitmap;
            return bitmap;
        }
        catch
        {
            return null;
        }
    }

    private static string FormatImageMeta(ClipItem item)
    {
        var sizeText = FormatByteSize(item.ByteSize);
        return item.Width > 0 && item.Height > 0
            ? $"{item.Width}×{item.Height} · {sizeText}"
            : sizeText;
    }

    private static string FormatByteSize(long bytes)
    {
        if (bytes < 1024)
        {
            return $"{bytes} B";
        }

        var kb = bytes / 1024.0;
        if (kb < 1024)
        {
            return $"{Math.Round(kb):0} KB";
        }

        return $"{kb / 1024.0:0.0} MB";
    }

    private static string BuildPreview(string text)
    {
        var normalized = text
            .Replace('\r', ' ')
            .Replace('\n', ' ')
            .Replace('\t', ' ')
            .Trim();

        while (normalized.Contains("  ", StringComparison.Ordinal))
        {
            normalized = normalized.Replace("  ", " ", StringComparison.Ordinal);
        }

        return normalized.Length <= 240 ? normalized : normalized[..240] + "…";
    }

    private static string FormatRelativeTime(long timestampMs, long nowMs)
    {
        var deltaMs = Math.Max(0, nowMs - timestampMs);
        var seconds = deltaMs / 1000;
        if (seconds < 45)
        {
            return "just now";
        }

        var minutes = seconds / 60;
        if (minutes < 60)
        {
            return $"{minutes}m ago";
        }

        var hours = minutes / 60;
        if (hours < 24)
        {
            return $"{hours}h ago";
        }

        var days = hours / 24;
        if (days == 1)
        {
            return "Yesterday";
        }

        if (days < 7)
        {
            return $"{days}d ago";
        }

        var local = DateTimeOffset.FromUnixTimeMilliseconds(timestampMs).ToLocalTime();
        return local.Year == DateTimeOffset.Now.Year
            ? local.ToString("MMM d")
            : local.ToString("MMM d, yyyy");
    }
}
