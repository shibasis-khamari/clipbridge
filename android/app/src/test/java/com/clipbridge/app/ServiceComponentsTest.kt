package com.clipbridge.app

import android.app.Application
import android.app.NotificationManager
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.service.BootReceiver
import com.clipbridge.app.service.ClipBridgeService
import com.clipbridge.app.service.CopyFallbackStore
import com.clipbridge.app.service.NotificationHelper
import com.clipbridge.app.service.ServiceUiState
import com.clipbridge.app.service.TailscaleDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ServiceComponentsTest {

    @Test
    fun tailscaleIpv4BoundaryChecksMatchCgnatRange() {
        assertFalse(TailscaleDetector.isTailscaleIpv4(byteArrayOf(100, 63, 255.toByte(), 255.toByte())))
        assertTrue(TailscaleDetector.isTailscaleIpv4(byteArrayOf(100, 64, 0, 0)))
        assertTrue(TailscaleDetector.isTailscaleIpv4(byteArrayOf(100, 100, 100, 100)))
        assertTrue(TailscaleDetector.isTailscaleIpv4(byteArrayOf(100, 127, 255.toByte(), 255.toByte())))
        assertFalse(TailscaleDetector.isTailscaleIpv4(byteArrayOf(100, 128.toByte(), 0, 0)))
        assertFalse(TailscaleDetector.isTailscaleIpv4(byteArrayOf(192.toByte(), 168.toByte(), 1, 1)))
        assertFalse(TailscaleDetector.isTailscaleIpv4(ByteArray(16)))
    }

    @Test
    fun notificationHelperCreatesChannelsFormatsStatusAndStagesFallbackSafely() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val helper = NotificationHelper(app)
        helper.createChannels()

        val nm = app.getSystemService(NotificationManager::class.java)
        val statusChannel = nm.getNotificationChannel(NotificationHelper.CHANNEL_STATUS)
        val alertsChannel = nm.getNotificationChannel(NotificationHelper.CHANNEL_ALERTS)
        assertNotNull(statusChannel)
        assertEquals(NotificationManager.IMPORTANCE_LOW, statusChannel.importance)
        assertNull(statusChannel.sound)
        assertNotNull(alertsChannel)
        assertEquals(NotificationManager.IMPORTANCE_DEFAULT, alertsChannel.importance)

        assertEquals(
            "ClipBridge · Connected" to "Syncing with your laptop",
            NotificationHelper.formatStatusText(
                ServiceUiState(
                    connectionStatus = ConnectionStatus.Connected,
                    shizukuActive = true,
                    isPaired = true
                )
            )
        )
        assertEquals(
            "ClipBridge · Connected" to "Auto-capture paused — start Shizuku",
            NotificationHelper.formatStatusText(
                ServiceUiState(
                    connectionStatus = ConnectionStatus.Connected,
                    shizukuActive = false,
                    isPaired = true
                )
            )
        )
        assertEquals(
            "ClipBridge · Tailscale off" to "Turn on Tailscale to reconnect",
            NotificationHelper.formatStatusText(
                ServiceUiState(
                    connectionStatus = ConnectionStatus.TailscaleOff,
                    shizukuActive = true,
                    isPaired = true
                )
            )
        )
        assertEquals(
            "ClipBridge · Laptop unreachable" to "Retrying over Tailscale",
            NotificationHelper.formatStatusText(
                ServiceUiState(
                    connectionStatus = ConnectionStatus.Reconnecting,
                    statusDetail = "Laptop unreachable",
                    shizukuActive = true,
                    isPaired = true
                )
            )
        )
        assertEquals(
            "ClipBridge · Paused" to "Sync paused — tap Resume to continue",
            NotificationHelper.formatStatusText(
                ServiceUiState(isPaused = true, isPaired = true)
            )
        )

        val statusNotification = helper.buildStatusNotification(
            ServiceUiState(
                connectionStatus = ConnectionStatus.Connected,
                shizukuActive = true,
                isPaired = true,
                isPaused = false
            )
        )
        assertEquals(1, statusNotification.actions.size)
        assertEquals("Pause", statusNotification.actions[0].title.toString())
        assertTrue(statusNotification.actions[0].actionIntent.isImmutable)

        // Fallback notification stages OTP safely (masked body) and stores full 512 KiB out of Intent.
        var hookHash: String? = null
        CopyFallbackStore.setBeforeWriteHook { hookHash = it }
        try {
            helper.showCopyFallbackNotification("482910")
            val posted = shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_COPY_FALLBACK)
            assertNotNull(posted)
            val textExtra = posted.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString()
            assertFalse("OTP code must not appear on lockscreen/notification preview", textExtra!!.contains("482910"))

            val largeText = "z".repeat(TextClassifier.MAX_BYTES)
            val token = CopyFallbackStore.stage(largeText)
            assertNull(CopyFallbackStore.consume("wrong-token"))
            val consumed = CopyFallbackStore.consume(token)
            assertNotNull(consumed)
            assertEquals(largeText, consumed!!.first)
            CopyFallbackStore.notifyBeforeWrite(consumed.second)
            assertEquals(TextClassifier.computeHash(largeText), hookHash)
            assertNull(CopyFallbackStore.consume(token))
        } finally {
            CopyFallbackStore.setBeforeWriteHook(null)
        }
    }

    @Test
    fun bootReceiverStartsServiceOnlyWhenPaired() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = shadowOf(app)

        val unpairedReceiver = BootReceiver(isPairedProvider = { false })
        unpairedReceiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        assertNull(shadowApp.nextStartedService)

        val pairedReceiver = BootReceiver(isPairedProvider = { true })
        pairedReceiver.onReceive(app, Intent(Intent.ACTION_MY_PACKAGE_REPLACED))
        assertNull(shadowApp.nextStartedService)

        pairedReceiver.onReceive(app, Intent(Intent.ACTION_BOOT_COMPLETED))
        val started = shadowApp.nextStartedService
        assertNotNull(started)
        assertEquals(ClipBridgeService::class.java.name, started.component?.className)
        assertEquals(ClipBridgeService.ACTION_START, started.action)
    }
}
