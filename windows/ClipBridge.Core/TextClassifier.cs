using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;

namespace ClipBridge.Core;

/// <summary>
/// Pure text normalization, SHA-256 hashing, size checking, and content classification.
/// </summary>
public static partial class TextClassifier
{
    /// <summary>
    /// Maximum allowed UTF-8 byte length for synchronized clipboard text (512 KiB).
    /// </summary>
    public const int MaxBytes = 524_288;

    [GeneratedRegex(@"\A(?:[0-9]{4,8}|[0-9]{1,4}[ -][0-9]{1,4})\z", RegexOptions.CultureInvariant)]
    private static partial Regex OtpPattern();

    /// <summary>
    /// Normalizes CRLF and standalone CR line endings to LF.
    /// </summary>
    public static string NormalizeNewlines(string raw)
    {
        ArgumentNullException.ThrowIfNull(raw);
        return raw.Replace("\r\n", "\n", StringComparison.Ordinal)
                  .Replace("\r", "\n", StringComparison.Ordinal);
    }

    /// <summary>
    /// Computes the lowercase hexadecimal SHA-256 hash of UTF-8 encoded normalized text.
    /// </summary>
    public static string ComputeHash(string normalized)
    {
        ArgumentNullException.ThrowIfNull(normalized);
        return ComputeSha256Hex(Encoding.UTF8.GetBytes(normalized));
    }

    /// <summary>
    /// Computes the lowercase hexadecimal SHA-256 hash of raw bytes.
    /// </summary>
    public static string ComputeSha256Hex(byte[] bytes)
    {
        ArgumentNullException.ThrowIfNull(bytes);
        return Convert.ToHexStringLower(SHA256.HashData(bytes));
    }

    /// <summary>
    /// Normalizes, hashes, validates size limits, and classifies raw clipboard text.
    /// </summary>
    public static ClassifiedText Classify(string raw)
    {
        var normalized = NormalizeNewlines(raw);
        var hash = ComputeHash(normalized);
        var trimmed = normalized.Trim();

        if (trimmed.Length == 0)
        {
            return new ClassifiedText(
                ClassifyResultKind.Ignore,
                ContentType: null,
                PersistInHistory: false,
                NormalizedText: normalized,
                ContentHash: hash);
        }

        if (Encoding.UTF8.GetByteCount(normalized) > MaxBytes)
        {
            return new ClassifiedText(
                ClassifyResultKind.TooLarge,
                ContentType: null,
                PersistInHistory: false,
                NormalizedText: normalized,
                ContentHash: hash);
        }

        if (IsOtp(trimmed))
        {
            return new ClassifiedText(
                ClassifyResultKind.Accept,
                ContentType.Otp,
                PersistInHistory: false,
                NormalizedText: normalized,
                ContentHash: hash);
        }

        if (IsUrl(trimmed))
        {
            return new ClassifiedText(
                ClassifyResultKind.Accept,
                ContentType.Url,
                PersistInHistory: true,
                NormalizedText: normalized,
                ContentHash: hash);
        }

        return new ClassifiedText(
            ClassifyResultKind.Accept,
            ContentType.Text,
            PersistInHistory: true,
            NormalizedText: normalized,
            ContentHash: hash);
    }

    private static bool IsOtp(string trimmed)
    {
        if (!OtpPattern().IsMatch(trimmed))
        {
            return false;
        }

        var digitCount = 0;
        foreach (var ch in trimmed)
        {
            if (ch is >= '0' and <= '9')
            {
                digitCount++;
            }
        }

        return digitCount is >= 4 and <= 8;
    }

    private static bool IsUrl(string trimmed)
    {
        foreach (var ch in trimmed)
        {
            if (char.IsWhiteSpace(ch))
            {
                return false;
            }
        }

        if (!trimmed.StartsWith("http://", StringComparison.OrdinalIgnoreCase) &&
            !trimmed.StartsWith("https://", StringComparison.OrdinalIgnoreCase))
        {
            return false;
        }

        return Uri.TryCreate(trimmed, UriKind.Absolute, out var uri) &&
               (uri.Scheme == Uri.UriSchemeHttp || uri.Scheme == Uri.UriSchemeHttps) &&
               !string.IsNullOrEmpty(uri.Host);
    }
}
