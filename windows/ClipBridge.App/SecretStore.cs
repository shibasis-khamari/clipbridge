using System.IO;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using ClipBridge.Core;

namespace ClipBridge.App;

/// <summary>
/// Persisted Windows device identity and shared pairing secret.
/// </summary>
public sealed record DeviceCredentials(
    [property: JsonPropertyName("device_id")] string DeviceId,
    [property: JsonPropertyName("pairing_secret")] string PairingSecretBase64);

/// <summary>
/// Persists <see cref="DeviceCredentials"/> encrypted with DPAPI (<see cref="DataProtectionScope.CurrentUser"/>).
/// Secret values are never written to logs.
/// </summary>
public sealed class SecretStore
{
    private static readonly int[] LoadRetryDelaysMs = [50, 100, 150];
    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = false
    };

    private readonly string _filePath;
    private readonly DiagnosticLog? _log;
    private readonly Lock _gate = new();

    public SecretStore(string filePath, DiagnosticLog? log = null)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(filePath);
        _filePath = filePath;
        _log = log;
    }

    /// <summary>
    /// Loads existing DPAPI-protected credentials or generates and persists fresh ones.
    /// </summary>
    public DeviceCredentials LoadOrCreate()
    {
        lock (_gate)
        {
            if (File.Exists(_filePath))
            {
                var loaded = TryLoadLocked();
                if (loaded is not null)
                {
                    return loaded;
                }

                _log?.Warn("Stored credentials could not be read; regenerating fresh credentials.");
            }

            var created = new DeviceCredentials(
                DeviceId: Guid.NewGuid().ToString(),
                PairingSecretBase64: PairingAuth.GenerateSecretBase64());

            SaveLocked(created);
            _log?.Info($"Initialized device credentials for device {created.DeviceId}.");
            return created;
        }
    }

    /// <summary>
    /// Generates and persists a new 256-bit pairing secret while keeping the current device ID.
    /// </summary>
    public DeviceCredentials RegenerateSecret(string deviceId)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(deviceId);

        lock (_gate)
        {
            var updated = new DeviceCredentials(
                DeviceId: deviceId,
                PairingSecretBase64: PairingAuth.GenerateSecretBase64());

            SaveLocked(updated);
            _log?.Info("Regenerated pairing secret.");
            return updated;
        }
    }

    private DeviceCredentials? TryLoadLocked()
    {
        var protectedBytes = ReadAllBytesWithRetries();
        if (protectedBytes.Length == 0)
        {
            return null;
        }

        try
        {
            var plainBytes = ProtectedData.Unprotect(protectedBytes, optionalEntropy: null, DataProtectionScope.CurrentUser);
            try
            {
                var json = Encoding.UTF8.GetString(plainBytes);
                var credentials = JsonSerializer.Deserialize<DeviceCredentials>(json, JsonOptions);
                if (credentials is null ||
                    string.IsNullOrWhiteSpace(credentials.DeviceId) ||
                    !IsValidKeyBase64(credentials.PairingSecretBase64))
                {
                    return null;
                }

                return credentials;
            }
            finally
            {
                CryptographicOperations.ZeroMemory(plainBytes);
            }
        }
        catch (Exception ex) when (ex is CryptographicException or JsonException or FormatException)
        {
            _log?.Warn($"Failed to decrypt or parse credentials file ({ex.GetType().Name}).");
            return null;
        }
    }

    private byte[] ReadAllBytesWithRetries()
    {
        for (var attempt = 0; ; attempt++)
        {
            try
            {
                return File.ReadAllBytes(_filePath);
            }
            catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
            {
                if (attempt >= LoadRetryDelaysMs.Length)
                {
                    _log?.Error($"Failed to read credentials file after {LoadRetryDelaysMs.Length} retries ({ex.GetType().Name}).");
                    throw;
                }

                _log?.Warn($"Transient error reading credentials file ({ex.GetType().Name}); retrying in {LoadRetryDelaysMs[attempt]} ms.");
                Thread.Sleep(LoadRetryDelaysMs[attempt]);
            }
        }
    }

    private void SaveLocked(DeviceCredentials credentials)
    {
        var directory = Path.GetDirectoryName(_filePath);
        if (!string.IsNullOrWhiteSpace(directory))
        {
            Directory.CreateDirectory(directory);
        }

        var json = JsonSerializer.Serialize(credentials, JsonOptions);
        var plainBytes = Encoding.UTF8.GetBytes(json);
        byte[] protectedBytes;
        try
        {
            protectedBytes = ProtectedData.Protect(plainBytes, optionalEntropy: null, DataProtectionScope.CurrentUser);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(plainBytes);
        }

        var tempPath = $"{_filePath}.{Guid.NewGuid():N}.tmp";
        try
        {
            File.WriteAllBytes(tempPath, protectedBytes);
            File.Move(tempPath, _filePath, overwrite: true);
        }
        finally
        {
            if (File.Exists(tempPath))
            {
                try
                {
                    File.Delete(tempPath);
                }
                catch (IOException)
                {
                }
            }
        }
    }

    private static bool IsValidKeyBase64(string? value)
    {
        if (string.IsNullOrWhiteSpace(value))
        {
            return false;
        }

        try
        {
            return Convert.FromBase64String(value).Length == 32;
        }
        catch (FormatException)
        {
            return false;
        }
    }
}
