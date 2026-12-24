using System.Text;
using System.Text.Json;
using ClipBridge.Core;

namespace ClipBridge.Core.Tests;

public sealed class TextClassifierTests
{
    private static readonly JsonDocument Vectors = LoadVectors();

    private static JsonDocument LoadVectors()
    {
        var path = Path.Combine(AppContext.BaseDirectory, "test-vectors.json");
        Assert.True(File.Exists(path), $"Expected test-vectors.json at {path}");
        return JsonDocument.Parse(File.ReadAllText(path));
    }

    [Fact]
    public void MaxBytes_MatchesProtocolLimit()
    {
        Assert.Equal(524_288, TextClassifier.MaxBytes);
        Assert.Equal(TextClassifier.MaxBytes, Vectors.RootElement.GetProperty("max_utf8_bytes").GetInt32());
    }

    [Fact]
    public void NormalizeNewlines_MatchesAllTestVectors()
    {
        foreach (var entry in Vectors.RootElement.GetProperty("normalize_newlines").EnumerateArray())
        {
            var raw = entry.GetProperty("raw").GetString()!;
            var expected = entry.GetProperty("normalized").GetString()!;

            Assert.Equal(expected, TextClassifier.NormalizeNewlines(raw));
        }
    }

    [Fact]
    public void ComputeHash_MatchesAllTestVectors()
    {
        foreach (var entry in Vectors.RootElement.GetProperty("compute_hash").EnumerateArray())
        {
            var raw = entry.GetProperty("raw").GetString()!;
            var normalized = entry.GetProperty("normalized").GetString()!;
            var expectedHash = entry.GetProperty("sha256_hex").GetString()!;

            Assert.Equal(normalized, TextClassifier.NormalizeNewlines(raw));
            Assert.Equal(expectedHash, TextClassifier.ComputeHash(normalized));
        }
    }

    [Fact]
    public void ComputeSha256Hex_MatchesTextComputeHashForUtf8Bytes()
    {
        var bytes = "hello\nworld"u8.ToArray();
        Assert.Equal(TextClassifier.ComputeHash("hello\nworld"), TextClassifier.ComputeSha256Hex(bytes));
    }

    [Fact]
    public void Classify_MatchesAllContentVectors()
    {
        foreach (var entry in Vectors.RootElement.GetProperty("classify_content").EnumerateArray())
        {
            var raw = entry.GetProperty("raw").GetString()!;
            var expectedKind = Enum.Parse<ClassifyResultKind>(entry.GetProperty("expected_kind").GetString()!);
            var expectedTypeJson = entry.GetProperty("expected_content_type");
            ContentType? expectedType = expectedTypeJson.ValueKind == JsonValueKind.Null
                ? null
                : Enum.Parse<ContentType>(expectedTypeJson.GetString()!, ignoreCase: true);
            var expectedPersist = entry.GetProperty("persist_in_history").GetBoolean();
            var expectedNormalized = entry.GetProperty("normalized_text").GetString()!;
            var expectedHash = entry.GetProperty("content_hash").GetString()!;

            var result = TextClassifier.Classify(raw);

            Assert.Equal(expectedKind, result.Kind);
            Assert.Equal(expectedType, result.ContentType);
            Assert.Equal(expectedPersist, result.PersistInHistory);
            Assert.Equal(expectedNormalized, result.NormalizedText);
            Assert.Equal(expectedHash, result.ContentHash);
        }
    }

    [Fact]
    public void Classify_MatchesAllSizeLimitVectors()
    {
        foreach (var entry in Vectors.RootElement.GetProperty("size_limit").EnumerateArray())
        {
            var name = entry.GetProperty("name").GetString()!;
            var unit = entry.GetProperty("repeat_unit").GetString()!;
            var count = entry.GetProperty("repeat_count").GetInt32();
            var expectedUtf8Bytes = entry.GetProperty("expected_utf8_bytes").GetInt32();
            var expectedKind = Enum.Parse<ClassifyResultKind>(entry.GetProperty("expected_kind").GetString()!);

            var sb = new StringBuilder(unit.Length * count);
            for (var i = 0; i < count; i++)
            {
                sb.Append(unit);
            }
            var input = sb.ToString();

            Assert.Equal(expectedUtf8Bytes, Encoding.UTF8.GetByteCount(input));

            var result = TextClassifier.Classify(input);
            Assert.True(expectedKind == result.Kind, $"Vector '{name}' expected {expectedKind} but got {result.Kind}");

            if (expectedKind == ClassifyResultKind.TooLarge)
            {
                Assert.Null(result.ContentType);
                Assert.False(result.PersistInHistory);
            }
            else
            {
                Assert.Equal(ContentType.Text, result.ContentType);
                Assert.True(result.PersistInHistory);
            }
        }
    }

    [Theory]
    [InlineData("١٢٣٤٥٦")] // Arabic-Indic digits must NOT match OTP
    [InlineData("१२३४५६")] // Devanagari digits must NOT match OTP
    [InlineData("1 2")]     // < 4 ASCII digits
    [InlineData("12-3")]    // < 4 ASCII digits
    [InlineData("1234-56789")] // > 8 ASCII digits
    [InlineData("12345-678")]  // first group > 4 digits
    public void Classify_NonAsciiOrOutOfRangeDigits_AreTextNotOtp(string raw)
    {
        var result = TextClassifier.Classify(raw);

        Assert.Equal(ClassifyResultKind.Accept, result.Kind);
        Assert.Equal(ContentType.Text, result.ContentType);
        Assert.True(result.PersistInHistory);
    }

    [Theory]
    [InlineData("12 34")]
    [InlineData("1234 5678")]
    [InlineData("1234-5678")]
    [InlineData("  482910\r\n")]
    public void Classify_ValidOtpVariants_AreOtpAndNotPersisted(string raw)
    {
        var result = TextClassifier.Classify(raw);

        Assert.Equal(ClassifyResultKind.Accept, result.Kind);
        Assert.Equal(ContentType.Otp, result.ContentType);
        Assert.False(result.PersistInHistory);
    }

    [Theory]
    [InlineData("HTTP://EXAMPLE.COM/path?x=1", ContentType.Url)]
    [InlineData("  https://example.com/a  ", ContentType.Url)]
    [InlineData("https://", ContentType.Text)]
    [InlineData("http:///nohost", ContentType.Text)]
    [InlineData("ftp://example.com/file", ContentType.Text)]
    [InlineData("https://a.com https://b.com", ContentType.Text)]
    public void Classify_UrlEdgeCases(string raw, ContentType expectedType)
    {
        var result = TextClassifier.Classify(raw);

        Assert.Equal(ClassifyResultKind.Accept, result.Kind);
        Assert.Equal(expectedType, result.ContentType);
        Assert.True(result.PersistInHistory);
    }

    [Fact]
    public void Models_EnumsAndClipItem_AreDefinedWithExpectedShape()
    {
        var item = new ClipItem(
            Id: "id-1",
            OriginDeviceId: "dev-1",
            Seq: 1,
            ContentType: ContentType.Text,
            Text: "hello",
            ContentHash: TextClassifier.ComputeHash("hello"),
            CreatedAtMs: 1000,
            IsPinned: false,
            IsDeleted: false,
            DeletedAtMs: null,
            UpdatedAtMs: 1000);

        Assert.Equal("id-1", item.Id);
        Assert.Equal(HistoryFilter.All, (HistoryFilter)0);
        Assert.True(Enum.IsDefined(HistoryFilter.Links));
        Assert.True(Enum.IsDefined(HistoryFilter.Pinned));
        Assert.True(Enum.IsDefined(ConnectionStatus.Connected));
        Assert.True(Enum.IsDefined(ConnectionStatus.Reconnecting));
        Assert.True(Enum.IsDefined(ConnectionStatus.TailscaleOff));
        Assert.True(Enum.IsDefined(ConnectionStatus.Paused));
    }
}
