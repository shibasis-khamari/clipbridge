using System.Text.Json;
using ClipBridge.Core;

namespace ClipBridge.Core.Tests;

public sealed class PairingAuthTests
{
    private static JsonElement LoadHmacVector()
    {
        var path = Path.Combine(AppContext.BaseDirectory, "test-vectors.json");
        using var doc = JsonDocument.Parse(File.ReadAllText(path));
        return doc.RootElement.GetProperty("hmac_proof").Clone();
    }

    [Fact]
    public void ComputeAndVerifyHmac_MatchesProtocolTestVector()
    {
        var vec = LoadHmacVector();
        var secret = vec.GetProperty("secret_base64").GetString()!;
        var deviceId = vec.GetProperty("device_id").GetString()!;
        var timestampMs = vec.GetProperty("timestamp_ms").GetInt64();
        var nonce = vec.GetProperty("nonce_base64").GetString()!;
        var expectedProof = vec.GetProperty("proof_hex").GetString()!;

        var computed = PairingAuth.ComputeHmacHex(secret, deviceId, timestampMs, nonce);
        Assert.Equal(expectedProof, computed);

        Assert.True(PairingAuth.VerifyHmacConstantTime(
            secret,
            deviceId,
            timestampMs,
            nonce,
            computed,
            nowMs: timestampMs));
    }

    [Fact]
    public void GenerateSecretAndNonce_ProduceDistinct32ByteBase64Values()
    {
        var s1 = PairingAuth.GenerateSecretBase64();
        var s2 = PairingAuth.GenerateSecretBase64();
        var n1 = PairingAuth.GenerateNonceBase64();
        var n2 = PairingAuth.GenerateNonceBase64();

        Assert.NotEqual(s1, s2);
        Assert.NotEqual(n1, n2);
        Assert.Equal(32, Convert.FromBase64String(s1).Length);
        Assert.Equal(32, Convert.FromBase64String(s2).Length);
        Assert.Equal(32, Convert.FromBase64String(n1).Length);
        Assert.Equal(32, Convert.FromBase64String(n2).Length);
    }

    [Fact]
    public void VerifyHmacConstantTime_EnforcesSkewAndRejectsTampering()
    {
        var secret = PairingAuth.GenerateSecretBase64();
        var otherSecret = PairingAuth.GenerateSecretBase64();
        var deviceId = "11111111-2222-3333-4444-555555555555";
        var timestampMs = 1_735_000_000_100L;
        var nonce = PairingAuth.GenerateNonceBase64();
        var otherNonce = PairingAuth.GenerateNonceBase64();
        var proof = PairingAuth.ComputeHmacHex(secret, deviceId, timestampMs, nonce);

        // Exact skew boundaries (300_000 ms)
        Assert.True(PairingAuth.VerifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs: timestampMs + 300_000));
        Assert.True(PairingAuth.VerifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs: timestampMs - 300_000));
        Assert.False(PairingAuth.VerifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs: timestampMs + 300_001));
        Assert.False(PairingAuth.VerifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof, nowMs: timestampMs - 300_001));

        // Tampered inputs
        Assert.False(PairingAuth.VerifyHmacConstantTime(secret, deviceId, timestampMs, otherNonce, proof, nowMs: timestampMs));
        Assert.False(PairingAuth.VerifyHmacConstantTime(otherSecret, deviceId, timestampMs, nonce, proof, nowMs: timestampMs));
        Assert.False(PairingAuth.VerifyHmacConstantTime(secret, "other-device", timestampMs, nonce, proof, nowMs: timestampMs));
        Assert.False(PairingAuth.VerifyHmacConstantTime(secret, deviceId, timestampMs, nonce, proof.ToUpperInvariant(), nowMs: timestampMs));
        Assert.False(PairingAuth.VerifyHmacConstantTime(secret, deviceId, timestampMs, nonce, "deadbeef", nowMs: timestampMs));
        Assert.False(PairingAuth.VerifyHmacConstantTime("not-base64!!!", deviceId, timestampMs, nonce, proof, nowMs: timestampMs));
    }

    [Fact]
    public void PairingPayload_RoundTripsWithProtocolJsonSchema()
    {
        var secret = PairingAuth.GenerateSecretBase64();
        var payload = new PairingPayload(
            V: 1,
            Host: "100.64.0.10",
            Port: 47651,
            LaptopDeviceId: "550e8400-e29b-41d4-a716-446655440000",
            PairingSecret: secret);

        var json = PairingAuth.SerializePairingPayload(payload);

        using var doc = JsonDocument.Parse(json);
        Assert.Equal(1, doc.RootElement.GetProperty("v").GetInt32());
        Assert.Equal("100.64.0.10", doc.RootElement.GetProperty("host").GetString());
        Assert.Equal(47651, doc.RootElement.GetProperty("port").GetInt32());
        Assert.Equal("550e8400-e29b-41d4-a716-446655440000", doc.RootElement.GetProperty("laptop_device_id").GetString());
        Assert.Equal(secret, doc.RootElement.GetProperty("pairing_secret").GetString());

        Assert.True(PairingAuth.TryParsePairingPayload(json, out var parsed));
        Assert.Equal(payload, parsed);
    }

    [Theory]
    [InlineData("")]
    [InlineData("{bad json")]
    [InlineData("""{"v":2,"host":"100.64.0.10","port":47651,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""")]
    [InlineData("""{"v":1,"host":"","port":47651,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""")]
    [InlineData("""{"v":1,"host":"100.64.0.10","port":0,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""")]
    [InlineData("""{"v":1,"host":"100.64.0.10","port":70000,"laptop_device_id":"abc","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""")]
    [InlineData("""{"v":1,"host":"100.64.0.10","port":47651,"laptop_device_id":"","pairing_secret":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="}""")]
    [InlineData("""{"v":1,"host":"100.64.0.10","port":47651,"laptop_device_id":"abc","pairing_secret":"not_base64!"}""")]
    public void TryParsePairingPayload_RejectsInvalidPayloads(string json)
    {
        Assert.False(PairingAuth.TryParsePairingPayload(json, out var parsed));
        Assert.Null(parsed);
    }
}
