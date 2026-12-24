using System.Security.Cryptography;
using System.Text.RegularExpressions;

namespace ClipBridge.Core;

/// <summary>
/// Metadata returned when an image payload is persisted to <see cref="LocalMediaStore"/>.
/// </summary>
public sealed record MediaSaveResult(
    string MediaId,
    string MimeType,
    string Path,
    long ByteSize,
    string ContentHash);

/// <summary>
/// Exception thrown by <see cref="LocalMediaStore"/> when a media operation fails validation.
/// </summary>
public sealed class MediaValidationException(string message, bool isOversized = false, bool isHashMismatch = false)
    : Exception(message)
{
    public bool IsOversized { get; } = isOversized;
    public bool IsHashMismatch { get; } = isHashMismatch;
}

/// <summary>
/// Thread-safe local disk store for synchronized image blobs (PNG, JPEG, WebP).
/// Writes atomically via temp file rename, enforces strict <c>media_id</c> validation
/// to prevent path traversal, and prunes expired or oversized non-pinned caches.
/// </summary>
public sealed partial class LocalMediaStore
{
    /// <summary>Maximum allowed image payload size in bytes (15 MiB).</summary>
    public const long MaxBytes = 15L * 1024 * 1024;

    /// <summary>Default maximum total size of non-pinned cached images (200 MiB).</summary>
    public const long DefaultMaxCacheBytes = 200L * 1024 * 1024;

    /// <summary>Default maximum age of non-pinned cached images in days.</summary>
    public const long DefaultMaxAgeDays = 30;

    private const long MillisPerDay = 86_400_000L;
    private const long StaleTempFileAgeMs = 3_600_000L;
    private const long OrphanGraceMs = 600_000L;

    private static readonly (string MimeType, string Extension)[] SupportedTypes =
    [
        ("image/png", ".png"),
        ("image/jpeg", ".jpg"),
        ("image/webp", ".webp")
    ];

    private readonly string _rootDir;
    private readonly string _rootDirWithSeparator;
    private readonly Lock _gate = new();

    public LocalMediaStore(string rootDir)
    {
        ArgumentException.ThrowIfNullOrWhiteSpace(rootDir);
        _rootDir = Path.GetFullPath(rootDir);
        _rootDirWithSeparator = _rootDir.EndsWith(Path.DirectorySeparatorChar)
            ? _rootDir
            : _rootDir + Path.DirectorySeparatorChar;
        Directory.CreateDirectory(_rootDir);
    }

    /// <summary>Directory holding cached media files.</summary>
    public string RootDirectory => _rootDir;

    /// <summary>
    /// Validates that <paramref name="mediaId"/> matches <c>^[a-fA-F0-9-]{8,64}$</c>.
    /// </summary>
    public static bool ValidateMediaId(string? mediaId) =>
        !string.IsNullOrEmpty(mediaId) && MediaIdRegex().IsMatch(mediaId);

    /// <summary>
    /// Normalizes and validates an image MIME type (<c>image/png</c>, <c>image/jpeg</c>, <c>image/webp</c>).
    /// Strips any trailing MIME parameters such as <c>; charset=...</c>.
    /// </summary>
    public static bool TryNormalizeMimeType(string? rawMimeType, out string normalizedMimeType, out string extension)
    {
        normalizedMimeType = string.Empty;
        extension = string.Empty;

        if (string.IsNullOrWhiteSpace(rawMimeType))
        {
            return false;
        }

        var semi = rawMimeType.IndexOf(';');
        var core = (semi >= 0 ? rawMimeType[..semi] : rawMimeType).Trim().ToLowerInvariant();
        foreach (var (mime, ext) in SupportedTypes)
        {
            if (string.Equals(core, mime, StringComparison.Ordinal))
            {
                normalizedMimeType = mime;
                extension = ext;
                return true;
            }
        }

        return false;
    }

    /// <summary>Computes lowercase hex SHA-256 of raw bytes.</summary>
    public static string ComputeHashHex(ReadOnlySpan<byte> bytes) =>
        Convert.ToHexStringLower(SHA256.HashData(bytes));

    /// <summary>
    /// Atomically persists raw image bytes under <paramref name="mediaId"/>.
    /// </summary>
    public MediaSaveResult Save(string mediaId, string mimeType, byte[] bytes, string? expectedHash = null)
    {
        ArgumentNullException.ThrowIfNull(bytes);

        if (!ValidateMediaId(mediaId))
        {
            throw new MediaValidationException("Invalid media_id format.");
        }

        if (!TryNormalizeMimeType(mimeType, out var normalizedMime, out var ext))
        {
            throw new MediaValidationException($"Unsupported image mime type '{mimeType}'.");
        }

        if (bytes.LongLength == 0)
        {
            throw new MediaValidationException("Image payload must not be empty.");
        }

        if (bytes.LongLength > MaxBytes)
        {
            throw new MediaValidationException($"Image payload exceeds {MaxBytes} bytes.", isOversized: true);
        }

        var hash = ComputeHashHex(bytes);
        if (!string.IsNullOrEmpty(expectedHash) &&
            !string.Equals(hash, expectedHash, StringComparison.Ordinal))
        {
            throw new MediaValidationException("Image content hash mismatch.", isHashMismatch: true);
        }

        var targetPath = ResolveSafePath(mediaId, ext);
        var tempPath = Path.Combine(_rootDir, $"{mediaId}{ext}.tmp.{Guid.NewGuid():N}");

        try
        {
            lock (_gate)
            {
                Directory.CreateDirectory(_rootDir);
            }

            File.WriteAllBytes(tempPath, bytes);

            lock (_gate)
            {
                File.Move(tempPath, targetPath, overwrite: true);
                DeleteOtherExtensionsLocked(mediaId, ext);
            }

            return new MediaSaveResult(mediaId, normalizedMime, targetPath, bytes.LongLength, hash);
        }
        catch
        {
            TryDeleteFile(tempPath);
            throw;
        }
    }

    /// <summary>
    /// Streams exactly <paramref name="contentLength"/> bytes atomically to disk while computing SHA-256
    /// and enforcing <see cref="MaxBytes"/>.
    /// </summary>
    public async Task<MediaSaveResult> SaveStreamAsync(
        string mediaId,
        string mimeType,
        Stream source,
        long contentLength,
        string? expectedHash = null,
        CancellationToken ct = default)
    {
        ArgumentNullException.ThrowIfNull(source);

        if (!ValidateMediaId(mediaId))
        {
            throw new MediaValidationException("Invalid media_id format.");
        }

        if (!TryNormalizeMimeType(mimeType, out var normalizedMime, out var ext))
        {
            throw new MediaValidationException($"Unsupported image mime type '{mimeType}'.");
        }

        if (contentLength <= 0)
        {
            throw new MediaValidationException("Image Content-Length must be positive.");
        }

        if (contentLength > MaxBytes)
        {
            throw new MediaValidationException($"Image payload exceeds {MaxBytes} bytes.", isOversized: true);
        }

        var targetPath = ResolveSafePath(mediaId, ext);
        var tempPath = Path.Combine(_rootDir, $"{mediaId}{ext}.tmp.{Guid.NewGuid():N}");
        var buffer = new byte[64 * 1024];
        long totalWritten = 0;

        try
        {
            lock (_gate)
            {
                Directory.CreateDirectory(_rootDir);
            }

            using var hasher = IncrementalHash.CreateHash(HashAlgorithmName.SHA256);
            await using (var fs = new FileStream(
                             tempPath,
                             FileMode.CreateNew,
                             FileAccess.Write,
                             FileShare.None,
                             bufferSize: 64 * 1024,
                             options: FileOptions.Asynchronous | FileOptions.SequentialScan))
            {
                while (totalWritten < contentLength)
                {
                    var remaining = contentLength - totalWritten;
                    var toRead = (int)Math.Min(buffer.Length, remaining);
                    var read = await source.ReadAsync(buffer.AsMemory(0, toRead), ct).ConfigureAwait(false);
                    if (read == 0)
                    {
                        throw new MediaValidationException("Unexpected end of image upload stream.");
                    }

                    totalWritten += read;
                    if (totalWritten > MaxBytes)
                    {
                        throw new MediaValidationException($"Image payload exceeds {MaxBytes} bytes.", isOversized: true);
                    }

                    hasher.AppendData(buffer, 0, read);
                    await fs.WriteAsync(buffer.AsMemory(0, read), ct).ConfigureAwait(false);
                }

                await fs.FlushAsync(ct).ConfigureAwait(false);
            }

            var hash = Convert.ToHexStringLower(hasher.GetHashAndReset());
            if (!string.IsNullOrEmpty(expectedHash) &&
                !string.Equals(hash, expectedHash, StringComparison.Ordinal))
            {
                throw new MediaValidationException("Image content hash mismatch.", isHashMismatch: true);
            }

            lock (_gate)
            {
                File.Move(tempPath, targetPath, overwrite: true);
                DeleteOtherExtensionsLocked(mediaId, ext);
            }

            return new MediaSaveResult(mediaId, normalizedMime, targetPath, totalWritten, hash);
        }
        catch
        {
            TryDeleteFile(tempPath);
            throw;
        }
    }

    /// <summary>
    /// Returns the absolute file path for <paramref name="mediaId"/> if present on disk, or <c>null</c>.
    /// </summary>
    public string? TryGetPath(string mediaId)
    {
        if (!ValidateMediaId(mediaId))
        {
            return null;
        }

        lock (_gate)
        {
            foreach (var (_, ext) in SupportedTypes)
            {
                var candidate = ResolveSafePath(mediaId, ext);
                if (File.Exists(candidate))
                {
                    return candidate;
                }
            }

            return null;
        }
    }

    /// <summary>
    /// Returns the MIME type corresponding to the stored file for <paramref name="mediaId"/>, or <c>null</c>.
    /// </summary>
    public string? TryGetMimeType(string mediaId)
    {
        if (!ValidateMediaId(mediaId))
        {
            return null;
        }

        lock (_gate)
        {
            foreach (var (mime, ext) in SupportedTypes)
            {
                var candidate = ResolveSafePath(mediaId, ext);
                if (File.Exists(candidate))
                {
                    return mime;
                }
            }

            return null;
        }
    }

    /// <summary>
    /// Reads the raw bytes for <paramref name="mediaId"/>, or returns <c>null</c> if missing or invalid.
    /// </summary>
    public byte[]? ReadBytes(string mediaId)
    {
        var path = TryGetPath(mediaId);
        if (path is null)
        {
            return null;
        }

        try
        {
            return File.ReadAllBytes(path);
        }
        catch (FileNotFoundException)
        {
            return null;
        }
    }

    /// <summary>
    /// Deletes any stored file matching <paramref name="mediaId"/>. Returns <c>true</c> if a file was removed.
    /// </summary>
    public bool Delete(string mediaId)
    {
        if (!ValidateMediaId(mediaId))
        {
            return false;
        }

        var deleted = false;
        lock (_gate)
        {
            foreach (var (_, ext) in SupportedTypes)
            {
                var candidate = ResolveSafePath(mediaId, ext);
                if (TryDeleteFile(candidate))
                {
                    deleted = true;
                }
            }
        }

        return deleted;
    }

    /// <summary>
    /// Prunes non-pinned images older than <paramref name="maxAgeDays"/> or pushing total non-pinned
    /// cache size above <paramref name="maxBytes"/> (oldest first). Pinned IDs in
    /// <paramref name="protectedMediaIds"/> are never pruned.
    /// </summary>
    public int Prune(
        long nowMs,
        IReadOnlySet<string> protectedMediaIds,
        long maxBytes = DefaultMaxCacheBytes,
        long maxAgeDays = DefaultMaxAgeDays)
    {
        ArgumentNullException.ThrowIfNull(protectedMediaIds);
        ArgumentOutOfRangeException.ThrowIfNegative(maxBytes);
        ArgumentOutOfRangeException.ThrowIfNegative(maxAgeDays);

        var deletedCount = 0;
        var ageCutoffMs = maxAgeDays <= long.MaxValue / MillisPerDay && nowMs >= long.MinValue + (maxAgeDays * MillisPerDay)
            ? nowMs - (maxAgeDays * MillisPerDay)
            : long.MinValue;

        lock (_gate)
        {
            if (!Directory.Exists(_rootDir))
            {
                return 0;
            }

            var remainingNonPinned = new List<(string Path, long Size, long LastWriteMs, string Name)>();
            long nonPinnedBytes = 0;

            foreach (var filePath in Directory.EnumerateFiles(_rootDir))
            {
                var fileName = Path.GetFileName(filePath);
                var info = new FileInfo(filePath);
                var lastWriteMs = new DateTimeOffset(info.LastWriteTimeUtc).ToUnixTimeMilliseconds();

                if (fileName.Contains(".tmp.", StringComparison.Ordinal))
                {
                    if (nowMs - lastWriteMs > StaleTempFileAgeMs && TryDeleteFile(filePath))
                    {
                        deletedCount++;
                    }

                    continue;
                }

                var ext = Path.GetExtension(fileName).ToLowerInvariant();
                if (!IsSupportedExtension(ext))
                {
                    continue;
                }

                var mediaId = Path.GetFileNameWithoutExtension(fileName);
                if (protectedMediaIds.Contains(mediaId))
                {
                    continue;
                }

                if (lastWriteMs < ageCutoffMs)
                {
                    if (TryDeleteFile(filePath))
                    {
                        deletedCount++;
                    }

                    continue;
                }

                var length = info.Length;
                nonPinnedBytes += length;
                remainingNonPinned.Add((filePath, length, lastWriteMs, fileName));
            }

            if (nonPinnedBytes > maxBytes)
            {
                remainingNonPinned.Sort(static (a, b) =>
                {
                    var cmp = a.LastWriteMs.CompareTo(b.LastWriteMs);
                    return cmp != 0 ? cmp : StringComparer.Ordinal.Compare(a.Name, b.Name);
                });

                foreach (var entry in remainingNonPinned)
                {
                    if (nonPinnedBytes <= maxBytes)
                    {
                        break;
                    }

                    if (TryDeleteFile(entry.Path))
                    {
                        nonPinnedBytes -= entry.Size;
                        deletedCount++;
                    }
                }
            }
        }

        return deletedCount;
    }

    /// <summary>
    /// Removes media files not in <paramref name="referencedMediaIds"/> that are older than
    /// <paramref name="graceMs"/> (default 10 minutes so in-flight uploads before WS metadata are never dropped).
    /// </summary>
    public int PruneUnreferenced(IReadOnlySet<string> referencedMediaIds, long nowMs, long graceMs = OrphanGraceMs)
    {
        ArgumentNullException.ThrowIfNull(referencedMediaIds);

        var deletedCount = 0;
        lock (_gate)
        {
            if (!Directory.Exists(_rootDir))
            {
                return 0;
            }

            foreach (var filePath in Directory.EnumerateFiles(_rootDir))
            {
                var fileName = Path.GetFileName(filePath);
                var ext = Path.GetExtension(fileName).ToLowerInvariant();
                if (!IsSupportedExtension(ext))
                {
                    continue;
                }

                var mediaId = Path.GetFileNameWithoutExtension(fileName);
                if (referencedMediaIds.Contains(mediaId))
                {
                    continue;
                }

                var lastWriteMs = new DateTimeOffset(File.GetLastWriteTimeUtc(filePath)).ToUnixTimeMilliseconds();
                if (nowMs - lastWriteMs >= graceMs && TryDeleteFile(filePath))
                {
                    deletedCount++;
                }
            }
        }

        return deletedCount;
    }

    private string ResolveSafePath(string mediaId, string extension)
    {
        var full = Path.GetFullPath(Path.Combine(_rootDir, mediaId + extension));
        if (!full.StartsWith(_rootDirWithSeparator, StringComparison.OrdinalIgnoreCase))
        {
            throw new MediaValidationException("Resolved media path escapes storage root.");
        }

        return full;
    }

    private void DeleteOtherExtensionsLocked(string mediaId, string keepExtension)
    {
        foreach (var (_, ext) in SupportedTypes)
        {
            if (string.Equals(ext, keepExtension, StringComparison.Ordinal))
            {
                continue;
            }

            TryDeleteFile(ResolveSafePath(mediaId, ext));
        }
    }

    private static bool IsSupportedExtension(string ext)
    {
        foreach (var (_, supported) in SupportedTypes)
        {
            if (string.Equals(ext, supported, StringComparison.Ordinal))
            {
                return true;
            }
        }

        return false;
    }

    private static bool TryDeleteFile(string path)
    {
        try
        {
            if (File.Exists(path))
            {
                File.Delete(path);
                return true;
            }
        }
        catch (IOException)
        {
        }
        catch (UnauthorizedAccessException)
        {
        }

        return false;
    }

    [GeneratedRegex("^[a-fA-F0-9-]{8,64}$", RegexOptions.CultureInvariant)]
    private static partial Regex MediaIdRegex();
}
