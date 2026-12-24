using System.IO;
using System.Security;
using ClipBridge.Core;
using Microsoft.Win32;

namespace ClipBridge.App;

/// <summary>
/// Manages per-user Windows auto-start via <c>HKCU\Software\Microsoft\Windows\CurrentVersion\Run\ClipBridge</c>.
/// Defaults to enabled once on first run and respects subsequent user toggles.
/// </summary>
public sealed class AutoStartManager
{
    private const string RunKeyPath = @"Software\Microsoft\Windows\CurrentVersion\Run";
    private const string ValueName = "ClipBridge";

    private readonly string _markerFilePath;
    private readonly DiagnosticLog? _log;

    public AutoStartManager(string markerFilePath, DiagnosticLog? log = null)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(markerFilePath);
        _markerFilePath = markerFilePath;
        _log = log;
    }

    /// <summary>
    /// Returns <c>true</c> if the per-user Run registry value is currently present.
    /// </summary>
    public bool IsEnabled
    {
        get
        {
            try
            {
                using var key = Registry.CurrentUser.OpenSubKey(RunKeyPath, writable: false);
                var value = key?.GetValue(ValueName) as string;
                return !string.IsNullOrWhiteSpace(value);
            }
            catch (Exception ex) when (ex is SecurityException or UnauthorizedAccessException or IOException)
            {
                _log?.Warn($"Could not read auto-start registry key: {ex.Message}");
                return false;
            }
        }
    }

    /// <summary>
    /// Enables auto-start once on first run (when the marker file does not yet exist).
    /// </summary>
    public void EnsureFirstRunDefault()
    {
        if (File.Exists(_markerFilePath))
        {
            return;
        }

        if (SetEnabled(true))
        {
            WriteMarker();
        }
    }

    /// <summary>
    /// Enables or disables starting ClipBridge with Windows for the current user.
    /// </summary>
    public bool SetEnabled(bool enabled)
    {
        try
        {
            using var key = Registry.CurrentUser.CreateSubKey(RunKeyPath, writable: true);
            if (key is null)
            {
                _log?.Warn("Could not open HKCU Run key for writing.");
                return false;
            }

            if (enabled)
            {
                var exePath = Environment.ProcessPath;
                if (string.IsNullOrWhiteSpace(exePath))
                {
                    _log?.Warn("Could not determine executable path for auto-start.");
                    return false;
                }

                key.SetValue(ValueName, $"\"{exePath}\"", RegistryValueKind.String);
                _log?.Info("Auto-start with Windows enabled.");
            }
            else
            {
                key.DeleteValue(ValueName, throwOnMissingValue: false);
                _log?.Info("Auto-start with Windows disabled.");
            }

            WriteMarker();
            return true;
        }
        catch (Exception ex) when (ex is SecurityException or UnauthorizedAccessException or IOException)
        {
            _log?.Warn($"Could not update auto-start setting: {ex.Message}");
            return false;
        }
    }

    private void WriteMarker()
    {
        try
        {
            var directory = Path.GetDirectoryName(_markerFilePath);
            if (!string.IsNullOrWhiteSpace(directory))
            {
                Directory.CreateDirectory(directory);
            }

            if (!File.Exists(_markerFilePath))
            {
                File.WriteAllText(_markerFilePath, DateTimeOffset.UtcNow.ToString("O"));
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            _log?.Warn($"Could not write auto-start marker file: {ex.Message}");
        }
    }
}
