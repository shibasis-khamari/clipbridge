using System.Windows;
using System.Windows.Media;
using Microsoft.Win32;

namespace ClipBridge.App;

/// <summary>
/// Applies a crisp Windows light/dark aware palette to a WPF window's local resource dictionary.
/// </summary>
internal static class ThemeHelper
{
    public static bool IsLightTheme()
    {
        try
        {
            using var key = Registry.CurrentUser.OpenSubKey(
                @"Software\Microsoft\Windows\CurrentVersion\Themes\Personalize",
                writable: false);
            var value = key?.GetValue("AppsUseLightTheme");
            return value is not int intValue || intValue != 0;
        }
        catch
        {
            return true;
        }
    }

    public static void ApplyPalette(ResourceDictionary resources)
    {
        var light = IsLightTheme();

        SetBrush(resources, "WindowBg", light ? "#F8FAFC" : "#0F172A");
        SetBrush(resources, "SurfaceBg", light ? "#FFFFFF" : "#1E293B");
        SetBrush(resources, "SurfaceHoverBg", light ? "#F1F5F9" : "#273549");
        SetBrush(resources, "BorderBrush", light ? "#E2E8F0" : "#334155");
        SetBrush(resources, "PrimaryText", light ? "#0F172A" : "#F1F5F9");
        SetBrush(resources, "SecondaryText", light ? "#475569" : "#94A3B8");
        SetBrush(resources, "MutedText", light ? "#64748B" : "#64748B");
        SetBrush(resources, "AccentBg", light ? "#2563EB" : "#3B82F6");
        SetBrush(resources, "AccentHoverBg", light ? "#1D4ED8" : "#2563EB");
        SetBrush(resources, "AccentText", "#FFFFFF");
        SetBrush(resources, "AccentSoftBg", light ? "#EFF6FF" : "#1E3A5F");
        SetBrush(resources, "AccentSoftText", light ? "#1D4ED8" : "#93C5FD");
        SetBrush(resources, "PhoneBadgeBg", light ? "#CCFBF1" : "#134E4A");
        SetBrush(resources, "PhoneBadgeText", light ? "#0F766E" : "#5EEAD4");
        SetBrush(resources, "PhoneAccent", light ? "#0D9488" : "#2DD4BF");
        SetBrush(resources, "PhoneCardBg", light ? "#F0FDFA" : "#152B2B");
        SetBrush(resources, "LaptopBadgeBg", light ? "#E0E7FF" : "#312E81");
        SetBrush(resources, "LaptopBadgeText", light ? "#4338CA" : "#A5B4FC");
        SetBrush(resources, "LaptopAccent", light ? "#4F46E5" : "#818CF8");
        SetBrush(resources, "LaptopCardBg", light ? "#EEF2FF" : "#1B203A");
        SetBrush(resources, "LinkText", light ? "#0284C7" : "#38BDF8");
        SetBrush(resources, "ImageBadgeBg", light ? "#EDE9FE" : "#4C1D95");
        SetBrush(resources, "ImageBadgeText", light ? "#6D28D9" : "#DDD6FE");
        SetBrush(resources, "PinnedBadgeBg", light ? "#FEF3C7" : "#78350F");
        SetBrush(resources, "PinnedBadgeText", light ? "#B45309" : "#FCD34D");
        SetBrush(resources, "DangerText", light ? "#DC2626" : "#F87171");
        SetBrush(resources, "DangerHoverBg", light ? "#FEF2F2" : "#450A0A");
    }

    public static SolidColorBrush StatusColorBrush(Core.ConnectionStatus status) => status switch
    {
        Core.ConnectionStatus.Connected => Freeze(Color.FromRgb(0x22, 0xC5, 0x5E)),
        Core.ConnectionStatus.Reconnecting => Freeze(Color.FromRgb(0xF5, 0x9E, 0x0B)),
        Core.ConnectionStatus.TailscaleOff => Freeze(Color.FromRgb(0xF5, 0x9E, 0x0B)),
        Core.ConnectionStatus.Paused => Freeze(Color.FromRgb(0x6B, 0x72, 0x80)),
        _ => Freeze(Color.FromRgb(0x6B, 0x72, 0x80))
    };

    public static string ShortStatusText(Core.ConnectionStatus status) => status switch
    {
        Core.ConnectionStatus.Connected => "Connected",
        Core.ConnectionStatus.Reconnecting => "Phone unreachable",
        Core.ConnectionStatus.TailscaleOff => "Tailscale off",
        Core.ConnectionStatus.Paused => "Paused",
        _ => "Offline"
    };

    private static void SetBrush(ResourceDictionary resources, string key, string hex)
    {
        var color = (Color)ColorConverter.ConvertFromString(hex);
        resources[key] = Freeze(color);
    }

    private static SolidColorBrush Freeze(Color color)
    {
        var brush = new SolidColorBrush(color);
        brush.Freeze();
        return brush;
    }
}
