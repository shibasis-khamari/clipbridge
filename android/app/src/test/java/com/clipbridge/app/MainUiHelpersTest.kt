package com.clipbridge.app

import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.PairingPayload
import com.clipbridge.app.service.ServiceUiState
import com.clipbridge.app.ui.MainUiHelpers
import com.clipbridge.app.ui.PairingValidationResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MainUiHelpersTest {

    private fun sampleJson(host: String): String = PairingAuth.serializePairingPayload(
        PairingPayload(
            v = 1,
            host = host,
            port = 47650,
            laptopDeviceId = "laptop-123",
            pairingSecret = PairingAuth.generateSecretBase64()
        )
    )

    @Test
    fun validatePairingJsonAcceptsTailscaleIpv4AndRejectsNonTailscaleHosts() {
        val valid = MainUiHelpers.validatePairingJson("  ${sampleJson("100.64.12.34")}\n")
        assertTrue(valid is PairingValidationResult.Valid)
        assertEquals("100.64.12.34", (valid as PairingValidationResult.Valid).payload.host)

        val upperBound = MainUiHelpers.validatePairingJson(sampleJson("100.127.255.254"))
        assertTrue(upperBound is PairingValidationResult.Valid)

        val invalidHosts = listOf(
            "100.63.255.255",
            "100.128.0.0",
            "192.168.1.5",
            "127.0.0.1",
            "laptop.local",
            "100.064.1.1"
        )
        for (host in invalidHosts) {
            val result = MainUiHelpers.validatePairingJson(sampleJson(host))
            assertTrue("Expected host '$host' to be rejected", result is PairingValidationResult.Invalid)
        }

        assertTrue(MainUiHelpers.validatePairingJson("   ") is PairingValidationResult.Invalid)
        assertTrue(MainUiHelpers.validatePairingJson("{not-json") is PairingValidationResult.Invalid)
    }

    @Test
    fun statusLabelsAndCopySnackbarsMatchLiveState() {
        assertEquals(
            "Connected",
            MainUiHelpers.formatConnectionStatusLabel(
                ServiceUiState(connectionStatus = ConnectionStatus.Connected, isPaused = false)
            )
        )
        assertEquals(
            "Laptop unreachable",
            MainUiHelpers.formatConnectionStatusLabel(
                ServiceUiState(connectionStatus = ConnectionStatus.Reconnecting, isPaused = false)
            )
        )
        assertEquals(
            "Tailscale off",
            MainUiHelpers.formatConnectionStatusLabel(
                ServiceUiState(connectionStatus = ConnectionStatus.TailscaleOff, isPaused = false)
            )
        )
        assertEquals(
            "Paused",
            MainUiHelpers.formatConnectionStatusLabel(
                ServiceUiState(connectionStatus = ConnectionStatus.Connected, isPaused = true)
            )
        )

        assertEquals(
            "Copied & sent to laptop",
            MainUiHelpers.formatCopySnackbarMessage(
                ServiceUiState(connectionStatus = ConnectionStatus.Connected, isPaused = false)
            )
        )
        assertEquals(
            "Copied locally (sync paused)",
            MainUiHelpers.formatCopySnackbarMessage(
                ServiceUiState(connectionStatus = ConnectionStatus.Connected, isPaused = true)
            )
        )
        assertEquals(
            "Copied locally (offline)",
            MainUiHelpers.formatCopySnackbarMessage(
                ServiceUiState(connectionStatus = ConnectionStatus.Reconnecting, isPaused = false)
            )
        )
    }

    @Test
    fun safeHttpUrlAndRelativeTimeBehaveSafely() {
        assertTrue(MainUiHelpers.isSafeHttpUrl("https://example.com/path?a=1"))
        assertTrue(MainUiHelpers.isSafeHttpUrl("  http://example.org  "))
        assertFalse(MainUiHelpers.isSafeHttpUrl("javascript:alert(1)"))
        assertFalse(MainUiHelpers.isSafeHttpUrl("file:///etc/passwd"))
        assertFalse(MainUiHelpers.isSafeHttpUrl("not a url"))
        assertFalse(MainUiHelpers.isSafeHttpUrl("https://"))

        val now = 1_700_000_000_000L
        assertEquals("Just now", MainUiHelpers.formatRelativeTime(now - 5_000L, now))
        assertEquals("3m ago", MainUiHelpers.formatRelativeTime(now - 180_000L, now))
        assertEquals("2h ago", MainUiHelpers.formatRelativeTime(now - 7_200_000L, now))
        assertEquals("Yesterday", MainUiHelpers.formatRelativeTime(now - 90_000_000L, now))
        assertEquals("3d ago", MainUiHelpers.formatRelativeTime(now - 260_000_000L, now))
    }
}
