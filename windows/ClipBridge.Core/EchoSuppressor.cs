namespace ClipBridge.Core;

/// <summary>
/// Prevents remote-to-local clipboard echo loops and suppresses duplicate local clipboard events.
/// </summary>
public sealed class EchoSuppressor
{
    private const int MaxRecentEntries = 64;

    private readonly Func<long> _clockMs;
    private readonly long _suppressWindowMs;
    private readonly Lock _gate = new();
    private readonly Dictionary<string, long> _recentRemoteHashes = new(StringComparer.Ordinal);
    private readonly Dictionary<string, long> _recentLocalHashes = new(StringComparer.Ordinal);

    private string? _lastLocalHash;

    public EchoSuppressor(Func<long> clockMs, long suppressWindowMs = 2000)
    {
        ArgumentNullException.ThrowIfNull(clockMs);
        ArgumentOutOfRangeException.ThrowIfNegative(suppressWindowMs);

        _clockMs = clockMs;
        _suppressWindowMs = suppressWindowMs;
    }

    /// <summary>
    /// Records a hash written to the local OS clipboard from a remote peer so subsequent OS events
    /// for that hash are ignored during the suppression window.
    /// </summary>
    public void RecordRemoteWrite(string hash)
    {
        ArgumentException.ThrowIfNullOrEmpty(hash);

        lock (_gate)
        {
            var nowMs = _clockMs();
            RecordBoundedLocked(_recentRemoteHashes, hash, nowMs, ComputeExpiryMs(nowMs));
            // Remote write overwrote the OS clipboard, so the prior local hash is no longer current.
            _lastLocalHash = null;
            _recentLocalHashes.Clear();
        }
    }

    /// <summary>
    /// Records a hash captured from a local user copy to suppress duplicate OS notifications.
    /// </summary>
    public void RecordLocalCopy(string hash)
    {
        ArgumentException.ThrowIfNullOrEmpty(hash);

        lock (_gate)
        {
            var nowMs = _clockMs();
            _lastLocalHash = hash;
            RecordBoundedLocked(_recentLocalHashes, hash, nowMs, ComputeExpiryMs(nowMs));
            ClearOtherEntriesLocked(_recentRemoteHashes, keepHash: hash);
        }
    }

    /// <summary>
    /// Returns true if a local clipboard-changed event with the given hash should be ignored.
    /// </summary>
    public bool ShouldIgnoreLocalChange(string hash)
    {
        ArgumentException.ThrowIfNullOrEmpty(hash);

        lock (_gate)
        {
            var nowMs = _clockMs();
            if (ContainsActiveHashLocked(_recentRemoteHashes, hash, nowMs))
            {
                return true;
            }

            if (ContainsActiveHashLocked(_recentLocalHashes, hash, nowMs))
            {
                return true;
            }

            return _lastLocalHash is not null &&
                   string.Equals(_lastLocalHash, hash, StringComparison.Ordinal);
        }
    }

    private long ComputeExpiryMs(long nowMs) =>
        nowMs > long.MaxValue - _suppressWindowMs
            ? long.MaxValue
            : nowMs + _suppressWindowMs;

    private static void RecordBoundedLocked(
        Dictionary<string, long> map,
        string hash,
        long nowMs,
        long expiresAtMs)
    {
        PruneExpiredLocked(map, nowMs);

        if (!map.ContainsKey(hash) && map.Count >= MaxRecentEntries)
        {
            string? oldestKey = null;
            var oldestExpiry = long.MaxValue;
            foreach (var (key, expiry) in map)
            {
                if (expiry <= oldestExpiry)
                {
                    oldestExpiry = expiry;
                    oldestKey = key;
                }
            }

            if (oldestKey is not null)
            {
                map.Remove(oldestKey);
            }
        }

        map[hash] = map.TryGetValue(hash, out var existing)
            ? Math.Max(existing, expiresAtMs)
            : expiresAtMs;
    }

    private static bool ContainsActiveHashLocked(Dictionary<string, long> map, string hash, long nowMs)
    {
        PruneExpiredLocked(map, nowMs);
        return map.TryGetValue(hash, out var expiresAtMs) && nowMs <= expiresAtMs;
    }

    private static void PruneExpiredLocked(Dictionary<string, long> map, long nowMs)
    {
        if (map.Count == 0)
        {
            return;
        }

        List<string>? expired = null;
        foreach (var (key, expiresAtMs) in map)
        {
            if (nowMs > expiresAtMs)
            {
                expired ??= [];
                expired.Add(key);
            }
        }

        if (expired is not null)
        {
            foreach (var key in expired)
            {
                map.Remove(key);
            }
        }
    }

    private static void ClearOtherEntriesLocked(Dictionary<string, long> map, string keepHash)
    {
        if (map.Count == 0)
        {
            return;
        }

        if (map.TryGetValue(keepHash, out var keepExpiry))
        {
            map.Clear();
            map[keepHash] = keepExpiry;
        }
        else
        {
            map.Clear();
        }
    }
}
