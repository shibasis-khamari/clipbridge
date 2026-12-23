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
}
