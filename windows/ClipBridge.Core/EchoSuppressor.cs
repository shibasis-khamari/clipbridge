namespace ClipBridge.Core;

/// <summary>
/// Prevents remote-to-local clipboard echo loops and suppresses duplicate local clipboard events.
/// </summary>
public sealed class EchoSuppressor
{
    private readonly Func<long> _clockMs;
    private readonly long _suppressWindowMs;
    private readonly Lock _gate = new();

    private string? _lastRemoteHash;
    private long _suppressUntilMs;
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
            _lastRemoteHash = hash;
            _suppressUntilMs = _clockMs() + _suppressWindowMs;
            // Remote write overwrote the OS clipboard, so the prior local hash is no longer current.
            _lastLocalHash = null;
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
            _lastLocalHash = hash;
            if (!string.Equals(_lastRemoteHash, hash, StringComparison.Ordinal))
            {
                _lastRemoteHash = null;
            }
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
            if (_lastRemoteHash is not null)
            {
                if (nowMs <= _suppressUntilMs)
                {
                    if (string.Equals(_lastRemoteHash, hash, StringComparison.Ordinal))
                    {
                        return true;
                    }
                }
                else
                {
                    _lastRemoteHash = null;
                }
            }

            return _lastLocalHash is not null &&
                   string.Equals(_lastLocalHash, hash, StringComparison.Ordinal);
        }
    }
}
