using System.Text.Json.Serialization;

namespace ClipBridge.Core;

/// <summary>
/// Semantic kind of synchronized clipboard text.
/// </summary>
public enum ContentType
{
    Text,
    Url,
    Otp,
    Image
}

/// <summary>
/// Classification outcome for a captured clipboard string.
/// </summary>
public enum ClassifyResultKind
{
    Ignore,
    TooLarge,
    Accept
}

/// <summary>
/// Filter applied to the persisted clipboard history list.
/// </summary>
public enum HistoryFilter
{
    All,
    Links,
    Images,
    Pinned
}

/// <summary>
/// Overall sync connection state shared across Windows and Android.
/// </summary>
public enum ConnectionStatus
{
    Connected,
    Reconnecting,
    TailscaleOff,
    Paused
}

/// <summary>
/// Result of normalizing, hashing, and classifying raw clipboard text.
/// </summary>
public sealed record ClassifiedText(
    ClassifyResultKind Kind,
    ContentType? ContentType,
    bool PersistInHistory,
    string NormalizedText,
    string ContentHash);

/// <summary>
/// Persisted clipboard history entry synchronized between peers.
/// </summary>
public sealed record ClipItem(
    string Id,
    string OriginDeviceId,
    long Seq,
    ContentType ContentType,
    string Text,
    string ContentHash,
    long CreatedAtMs,
    bool IsPinned,
    bool IsDeleted,
    long? DeletedAtMs,
    long UpdatedAtMs,
    string? MediaId = null,
    string? MimeType = null,
    long ByteSize = 0,
    int Width = 0,
    int Height = 0);

/// <summary>
/// QR/JSON pairing payload generated on Windows and consumed by Android.
/// </summary>
public sealed record PairingPayload(
    [property: JsonPropertyName("v")] int V,
    [property: JsonPropertyName("host")] string Host,
    [property: JsonPropertyName("port")] int Port,
    [property: JsonPropertyName("laptop_device_id")] string LaptopDeviceId,
    [property: JsonPropertyName("pairing_secret")] string PairingSecret);
