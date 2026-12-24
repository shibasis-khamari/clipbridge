using System.Globalization;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json;

namespace ClipBridge.Core;

/// <summary>
/// Cryptographic helpers for pairing payload serialization and HMAC-SHA256 handshake authentication.
/// </summary>
public static class PairingAuth
{
    private const int KeyByteLength = 32;

    private static readonly JsonSerializerOptions JsonOptions = new()
    {
        WriteIndented = false
    };

    /// <summary>
    /// Generates a 256-bit (32-byte) base64-encoded pairing secret.
    /// </summary>
    public static string GenerateSecretBase64() =>
        Convert.ToBase64String(RandomNumberGenerator.GetBytes(KeyByteLength));

    /// <summary>
    /// Generates a 256-bit (32-byte) base64-encoded handshake challenge nonce.
    /// </summary>
    public static string GenerateNonceBase64() =>
        Convert.ToBase64String(RandomNumberGenerator.GetBytes(KeyByteLength));

    /// <summary>
    /// Computes the lowercase hex HMAC-SHA256 over "deviceId:timestampMs:nonceBase64".
    /// </summary>
    public static string ComputeHmacHex(
        string secretBase64,
        string deviceId,
        long timestampMs,
        string nonceBase64)
    {
        ArgumentException.ThrowIfNullOrEmpty(secretBase64);
        ArgumentException.ThrowIfNullOrEmpty(deviceId);
        ArgumentException.ThrowIfNullOrEmpty(nonceBase64);

        var key = Convert.FromBase64String(secretBase64);
        return ComputeHmacHexFromKey(key, deviceId, timestampMs, nonceBase64);
    }

    /// <summary>
    /// Verifies an incoming handshake HMAC proof in constant time within the allowed clock skew window.
    /// </summary>
    public static bool VerifyHmacConstantTime(
        string secretBase64,
        string deviceId,
        long timestampMs,
        string nonceBase64,
        string proofHex,
        long nowMs,
        long maxSkewMs = 300_000)
    {
        if (maxSkewMs < 0 ||
            string.IsNullOrEmpty(secretBase64) ||
            string.IsNullOrEmpty(deviceId) ||
            string.IsNullOrEmpty(nonceBase64) ||
            string.IsNullOrEmpty(proofHex))
        {
            return false;
        }

        var skew = nowMs >= timestampMs
            ? (ulong)nowMs - (ulong)timestampMs
            : (ulong)timestampMs - (ulong)nowMs;

        if (skew > (ulong)maxSkewMs)
        {
            return false;
        }

        byte[] key;
        try
        {
            key = Convert.FromBase64String(secretBase64);
        }
        catch (FormatException)
        {
            return false;
        }

        var expectedHex = ComputeHmacHexFromKey(key, deviceId, timestampMs, nonceBase64);
        var expectedBytes = Encoding.UTF8.GetBytes(expectedHex);
        var actualBytes = Encoding.UTF8.GetBytes(proofHex);

        return CryptographicOperations.FixedTimeEquals(expectedBytes, actualBytes);
    }

    /// <summary>
    /// Serializes a pairing payload using the v1 snake_case wire schema.
    /// </summary>
    public static string SerializePairingPayload(PairingPayload payload)
    {
        ArgumentNullException.ThrowIfNull(payload);
        return JsonSerializer.Serialize(payload, JsonOptions);
    }

    /// <summary>
    /// Parses and validates a v1 pairing payload JSON string.
    /// </summary>
    public static bool TryParsePairingPayload(string json, out PairingPayload? payload)
    {
        payload = null;
        if (string.IsNullOrWhiteSpace(json))
        {
            return false;
        }

        PairingPayload? parsed;
        try
        {
            parsed = JsonSerializer.Deserialize<PairingPayload>(json, JsonOptions);
        }
        catch (JsonException)
        {
            return false;
        }

        if (parsed is not { V: 1, Port: > 0 and <= 65535 } ||
            string.IsNullOrWhiteSpace(parsed.Host) ||
            string.IsNullOrWhiteSpace(parsed.LaptopDeviceId) ||
            string.IsNullOrWhiteSpace(parsed.PairingSecret) ||
            !IsValidNonEmptyBase64(parsed.PairingSecret))
        {
            return false;
        }

        payload = parsed;
        return true;
    }

    /// <summary>
    /// Computes the lowercase hex HMAC-SHA256 for an HTTP media request over
    /// "deviceId:METHOD:path:timestampMs".
    /// </summary>
    public static string ComputeHttpHmacHex(
        string secretBase64,
        string deviceId,
        string method,
        string path,
        long timestampMs)
    {
        ArgumentException.ThrowIfNullOrEmpty(secretBase64);
        ArgumentException.ThrowIfNullOrEmpty(deviceId);
        ArgumentException.ThrowIfNullOrEmpty(method);
        ArgumentException.ThrowIfNullOrEmpty(path);

        var key = Convert.FromBase64String(secretBase64);
        return ComputeHttpHmacHexFromKey(key, deviceId, method.ToUpperInvariant(), path, timestampMs);
    }

    /// <summary>
    /// Verifies an incoming HTTP media HMAC proof in constant time within the allowed clock skew window.
    /// </summary>
    public static bool VerifyHttpHmacConstantTime(
        string secretBase64,
        string deviceId,
        string method,
        string path,
        long timestampMs,
        string proofHex,
        long nowMs,
        long maxSkewMs = 300_000)
    {
        if (maxSkewMs < 0 ||
            string.IsNullOrEmpty(secretBase64) ||
            string.IsNullOrEmpty(deviceId) ||
            string.IsNullOrEmpty(method) ||
            string.IsNullOrEmpty(path) ||
            string.IsNullOrEmpty(proofHex))
        {
            return false;
        }

        var skew = nowMs >= timestampMs
            ? (ulong)nowMs - (ulong)timestampMs
            : (ulong)timestampMs - (ulong)nowMs;

        if (skew > (ulong)maxSkewMs)
        {
            return false;
        }

        byte[] key;
        try
        {
            key = Convert.FromBase64String(secretBase64);
        }
        catch (FormatException)
        {
            return false;
        }

        var expectedHex = ComputeHttpHmacHexFromKey(key, deviceId, method.ToUpperInvariant(), path, timestampMs);
        var expectedBytes = Encoding.UTF8.GetBytes(expectedHex);
        var actualBytes = Encoding.UTF8.GetBytes(proofHex);

        return CryptographicOperations.FixedTimeEquals(expectedBytes, actualBytes);
    }

    private static string ComputeHmacHexFromKey(
        byte[] key,
        string deviceId,
        long timestampMs,
        string nonceBase64)
    {
        var message = $"{deviceId}:{timestampMs.ToString(CultureInfo.InvariantCulture)}:{nonceBase64}";
        var mac = HMACSHA256.HashData(key, Encoding.UTF8.GetBytes(message));
        return Convert.ToHexStringLower(mac);
    }

    private static string ComputeHttpHmacHexFromKey(
        byte[] key,
        string deviceId,
        string methodUpper,
        string path,
        long timestampMs)
    {
        var message = $"{deviceId}:{methodUpper}:{path}:{timestampMs.ToString(CultureInfo.InvariantCulture)}";
        var mac = HMACSHA256.HashData(key, Encoding.UTF8.GetBytes(message));
        return Convert.ToHexStringLower(mac);
    }

    private static bool IsValidNonEmptyBase64(string value)
    {
        try
        {
            return Convert.FromBase64String(value).Length > 0;
        }
        catch (FormatException)
        {
            return false;
        }
    }
}
