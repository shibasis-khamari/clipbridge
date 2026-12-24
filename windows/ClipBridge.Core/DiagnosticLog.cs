namespace ClipBridge.Core;

/// <summary>
/// Thread-safe bounded diagnostic ring-buffer logger with optional file persistence.
/// </summary>
public sealed class DiagnosticLog
{
    private readonly string? _filePath;
    private readonly int _maxLines;
    private readonly Lock _gate = new();
    private readonly Queue<string> _lines;
    private int _fileLineCount;
    private bool _directoryEnsured;

    /// <summary>
    /// Creates a new <see cref="DiagnosticLog"/> retaining up to <paramref name="maxLines"/> lines in memory.
    /// </summary>
    public DiagnosticLog(string? filePath = null, int maxLines = 500)
    {
        ArgumentOutOfRangeException.ThrowIfNegativeOrZero(maxLines);

        _filePath = string.IsNullOrWhiteSpace(filePath) ? null : filePath;
        _maxLines = maxLines;
        _lines = new Queue<string>(Math.Min(maxLines, 128));
    }

    /// <summary>Logs an informational entry.</summary>
    public void Info(string message) => Write("INFO", message);

    /// <summary>Logs a warning entry.</summary>
    public void Warn(string message) => Write("WARN", message);

    /// <summary>Logs an error entry.</summary>
    public void Error(string message) => Write("ERROR", message);

    /// <summary>
    /// Returns up to <paramref name="count"/> of the most recent log lines in chronological order.
    /// </summary>
    public IReadOnlyList<string> GetRecentLines(int count = 100)
    {
        if (count <= 0)
        {
            return [];
        }

        lock (_gate)
        {
            if (_lines.Count == 0)
            {
                return [];
            }

            if (count >= _lines.Count)
            {
                return _lines.ToArray();
            }

            var skip = _lines.Count - count;
            return _lines.Skip(skip).ToArray();
        }
    }

    private void Write(string level, string message)
    {
        var entry = $"{DateTimeOffset.UtcNow:yyyy-MM-ddTHH:mm:ss.fffZ} [{level}] {message}";

        lock (_gate)
        {
            if (_lines.Count >= _maxLines)
            {
                _lines.Dequeue();
            }

            _lines.Enqueue(entry);

            if (_filePath is not null)
            {
                PersistLineLocked(entry);
            }
        }
    }

    private void PersistLineLocked(string entry)
    {
        try
        {
            if (!_directoryEnsured)
            {
                var directory = Path.GetDirectoryName(_filePath);
                if (!string.IsNullOrWhiteSpace(directory))
                {
                    Directory.CreateDirectory(directory);
                }

                _directoryEnsured = true;
            }

            if (_fileLineCount >= _maxLines * 2)
            {
                File.WriteAllLines(_filePath!, _lines);
                _fileLineCount = _lines.Count;
            }
            else
            {
                File.AppendAllText(_filePath!, entry + Environment.NewLine);
                _fileLineCount++;
            }
        }
        catch (Exception ex) when (ex is IOException or UnauthorizedAccessException)
        {
            // Logging failures must never interrupt clipboard syncing.
        }
    }
}
