package com.clipbridge.app

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.service.AndroidSyncCoordinator
import com.clipbridge.app.service.BootReceiver
import com.clipbridge.app.service.ClipBridgeService
import com.clipbridge.app.service.CopyFallbackStore
import com.clipbridge.app.service.NotificationHelper
import com.clipbridge.app.service.ScreenshotWatcher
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

        // Strict literal + cleartext dial host allowlist checks (no DNS lookup).
        assertTrue(ClipBridgeService.isAllowedDialHost("100.64.0.1"))
        assertTrue(ClipBridgeService.isAllowedDialHost("100.127.255.254"))
        assertFalse(ClipBridgeService.isAllowedDialHost("100.63.255.255"))
        assertFalse(ClipBridgeService.isAllowedDialHost("100.128.0.0"))
        assertFalse(ClipBridgeService.isAllowedDialHost("192.168.1.10"))
        assertFalse(ClipBridgeService.isAllowedDialHost("8.8.8.8"))
        assertFalse(ClipBridgeService.isAllowedDialHost("0.0.0.0"))
        assertFalse(ClipBridgeService.isAllowedDialHost("example.com"))
        assertFalse(ClipBridgeService.isAllowedDialHost("100.064.0.1"))
        assertFalse(ClipBridgeService.isAllowedDialHost(" 100.64.0.1"))
        assertFalse(ClipBridgeService.isAllowedDialHost(""))

        val app = ApplicationProvider.getApplicationContext<Application>()
        assertTrue(
            "AndroidManifest must permit cleartext ws:// for Tailscale IPv4 dials",
            (app.applicationInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) != 0
        )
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

        // Fallback notification never echoes OTPs OR non-OTP passwords/text into notification content.
        var hookHash: String? = null
        CopyFallbackStore.setBeforeWriteHook { hookHash = it }
        try {
            helper.showCopyFallbackNotification("482910")
            val otpPosted = shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_COPY_FALLBACK)
            assertNotNull(otpPosted)
            val otpTitle = otpPosted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val otpText = otpPosted.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertFalse("OTP code must not appear in notification title", otpTitle.contains("482910"))
            assertFalse("OTP code must not appear in notification text", otpText.contains("482910"))

            helper.showCopyFallbackNotification("MySecretP@ssw0rd!")
            val pwdPosted = shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_COPY_FALLBACK)
            assertNotNull(pwdPosted)
            val pwdTitle = pwdPosted.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
            val pwdText = pwdPosted.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
            assertEquals("Copy from Laptop", pwdTitle)
            assertEquals("Tap Copy to place text on clipboard", pwdText)
            assertFalse("Password must not appear in notification title", pwdTitle.contains("MySecretP@ssw0rd!"))
            assertFalse("Password must not appear in notification text", pwdText.contains("MySecretP@ssw0rd!"))
            assertEquals(Notification.VISIBILITY_PRIVATE, pwdPosted.visibility)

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

    @Test
    fun showSkippedTooLargeNotificationUsesDistinctTitlesForImageAndText() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val helper = NotificationHelper(app)
        helper.createChannels()
        val nm = app.getSystemService(NotificationManager::class.java)

        helper.showSkippedTooLargeNotification(AndroidSyncCoordinator.NOTICE_TOO_LARGE_TEXT)
        val textNotif = shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_TOO_LARGE)
        assertEquals("Skipped >512 KB copy", textNotif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())

        helper.showSkippedTooLargeNotification(AndroidSyncCoordinator.NOTICE_TOO_LARGE_IMAGE)
        val imageNotif = shadowOf(nm).getNotification(NotificationHelper.NOTIFICATION_ID_TOO_LARGE)
        assertEquals("Skipped oversized image", imageNotif.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString())
    }

    @Test
    fun screenshotWatcherPermissionRejectsPartialVisualUserSelectedAccess() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val shadowApp = shadowOf(app)

        shadowApp.denyPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
        )
        assertFalse(ScreenshotWatcher.hasPermission(app))
        assertFalse(ScreenshotWatcher.hasPartialAccessOnly(app))

        shadowApp.grantPermissions(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        assertFalse(ScreenshotWatcher.hasPermission(app))
        assertTrue(ScreenshotWatcher.hasPartialAccessOnly(app))

        shadowApp.grantPermissions(Manifest.permission.READ_MEDIA_IMAGES)
        assertTrue(ScreenshotWatcher.hasPermission(app))
        assertFalse(ScreenshotWatcher.hasPartialAccessOnly(app))
    }
}
