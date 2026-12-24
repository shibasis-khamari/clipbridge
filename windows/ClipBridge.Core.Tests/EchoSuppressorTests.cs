using ClipBridge.Core;

namespace ClipBridge.Core.Tests;

public sealed class EchoSuppressorTests
{
    [Fact]
    public void RemoteWrite_SuppressesMatchingHashWithinWindow_AndAllowsAfterExpiry()
    {
        long nowMs = 10_000;
        var suppressor = new EchoSuppressor(() => nowMs, suppressWindowMs: 2000);
        var hash = TextClassifier.ComputeHash("hello");

        suppressor.RecordRemoteWrite(hash);

        Assert.True(suppressor.ShouldIgnoreLocalChange(hash));

        nowMs += 1999;
        Assert.True(suppressor.ShouldIgnoreLocalChange(hash));

        nowMs += 2; // +2001 ms total
        Assert.False(suppressor.ShouldIgnoreLocalChange(hash));
    }

    [Fact]
    public void RemoteWrite_OtpDoesNotSuppressDifferentTextShortlyAfter()
    {
        long nowMs = 50_000;
        var suppressor = new EchoSuppressor(() => nowMs, suppressWindowMs: 2000);
        var otpHash = TextClassifier.ComputeHash("482910");
        var textHash = TextClassifier.ComputeHash("hello");

        suppressor.RecordRemoteWrite(otpHash);

        nowMs += 200;
        Assert.False(suppressor.ShouldIgnoreLocalChange(textHash));
        Assert.True(suppressor.ShouldIgnoreLocalChange(otpHash));
    }

    [Fact]
    public void RecordLocalCopy_SuppressesImmediateDuplicate_ButAllowsAfterRemoteWriteOverwritesClipboard()
    {
        long nowMs = 100_000;
        var suppressor = new EchoSuppressor(() => nowMs, suppressWindowMs: 2000);
        var hashA = TextClassifier.ComputeHash("alpha");
        var hashB = TextClassifier.ComputeHash("beta");

        Assert.False(suppressor.ShouldIgnoreLocalChange(hashA));
        suppressor.RecordLocalCopy(hashA);

        // Duplicate OS clipboard event for the same local copy is suppressed.
        Assert.True(suppressor.ShouldIgnoreLocalChange(hashA));

        // Different local copy is not suppressed.
        Assert.False(suppressor.ShouldIgnoreLocalChange(hashB));
        suppressor.RecordLocalCopy(hashB);

        // Remote write replaces clipboard content; re-copying previous local text later is not suppressed.
        suppressor.RecordRemoteWrite(hashA);
        nowMs += 3000;
        Assert.False(suppressor.ShouldIgnoreLocalChange(hashB));
        Assert.False(suppressor.ShouldIgnoreLocalChange(hashA));
    }

    [Fact]
    public void RemoteWrite_MultipleHashesWithinWindow_SuppressBothWithoutOverwriting_WhileThirdHashPasses()
    {
        long nowMs = 200_000;
        var suppressor = new EchoSuppressor(() => nowMs, suppressWindowMs: 2000);
        var jpegHash = TextClassifier.ComputeSha256Hex("jpeg-bytes"u8.ToArray());
        var pngHash = TextClassifier.ComputeSha256Hex("png-bytes"u8.ToArray());
        var otherHash = TextClassifier.ComputeSha256Hex("other-image-bytes"u8.ToArray());

        suppressor.RecordRemoteWrite(jpegHash);
        suppressor.RecordRemoteWrite(pngHash);

        Assert.True(suppressor.ShouldIgnoreLocalChange(pngHash));
        Assert.True(suppressor.ShouldIgnoreLocalChange(jpegHash));
        Assert.False(suppressor.ShouldIgnoreLocalChange(otherHash));

        nowMs += 1999;
        Assert.True(suppressor.ShouldIgnoreLocalChange(pngHash));
        Assert.True(suppressor.ShouldIgnoreLocalChange(jpegHash));
        Assert.False(suppressor.ShouldIgnoreLocalChange(otherHash));

        nowMs += 2; // +2001 ms total
        Assert.False(suppressor.ShouldIgnoreLocalChange(pngHash));
        Assert.False(suppressor.ShouldIgnoreLocalChange(jpegHash));
    }

    [Fact]
    public void RecordLocalCopy_MultipleHashesWithinWindow_SuppressBoth_AndRemoteWriteClearsLocalCopies()
    {
        long nowMs = 300_000;
        var suppressor = new EchoSuppressor(() => nowMs, suppressWindowMs: 2000);
        var jpegHash = TextClassifier.ComputeSha256Hex("history-jpeg"u8.ToArray());
        var pngHash = TextClassifier.ComputeSha256Hex("converted-png"u8.ToArray());
        var thirdHash = TextClassifier.ComputeSha256Hex("different-image"u8.ToArray());

        suppressor.RecordLocalCopy(jpegHash);
        suppressor.RecordLocalCopy(pngHash);

        Assert.True(suppressor.ShouldIgnoreLocalChange(jpegHash));
        Assert.True(suppressor.ShouldIgnoreLocalChange(pngHash));
        Assert.False(suppressor.ShouldIgnoreLocalChange(thirdHash));

        // Remote write overwrites OS clipboard, clearing prior local-copy suppression immediately.
        suppressor.RecordRemoteWrite(thirdHash);
        Assert.False(suppressor.ShouldIgnoreLocalChange(jpegHash));
        Assert.False(suppressor.ShouldIgnoreLocalChange(pngHash));
        Assert.True(suppressor.ShouldIgnoreLocalChange(thirdHash));
    }

    [Fact]
    public void RecordRemoteWrite_BoundedMapEvictsOldestEntriesBeyondCapacity()
    {
        long nowMs = 400_000;
        var suppressor = new EchoSuppressor(() => nowMs, suppressWindowMs: 2000);
        var hashes = Enumerable.Range(0, 80)
            .Select(i => TextClassifier.ComputeHash($"hash-{i}"))
            .ToArray();

        for (var i = 0; i < hashes.Length; i++)
        {
            suppressor.RecordRemoteWrite(hashes[i]);
            nowMs += 1;
        }

        // Oldest entries beyond capacity (64) were evicted; latest 64 remain suppressed.
        Assert.False(suppressor.ShouldIgnoreLocalChange(hashes[0]));
        Assert.True(suppressor.ShouldIgnoreLocalChange(hashes[^1]));
        Assert.True(suppressor.ShouldIgnoreLocalChange(hashes[^2]));
    }
}
