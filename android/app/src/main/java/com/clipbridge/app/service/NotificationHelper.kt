package com.clipbridge.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.TextClassifier

/**
 * Manages ClipBridge's silent persistent status notification channel and separate alert channel
 * for one-tap "Copy from Laptop" fallbacks and oversized-clip notices.
 */
class NotificationHelper(private val context: Context) {
    private val appContext = context.applicationContext ?: context
    private val notificationManager = appContext.getSystemService(NotificationManager::class.java)

    /**
     * Creates the persistent low-priority status channel and default alert channel idempotently.
     */
    fun createChannels() {
        val manager = notificationManager ?: return
        val statusChannel = NotificationChannel(
            CHANNEL_STATUS,
            "ClipBridge Sync Status",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Persistent status for clipboard sync over Tailscale"
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }

        val alertsChannel = NotificationChannel(
            CHANNEL_ALERTS,
            "ClipBridge Alerts",
            NotificationManager.IMPORTANCE_DEFAULT
        ).apply {
            description = "One-tap copy fallback and oversized clipboard notices"
            setShowBadge(false)
        }

        manager.createNotificationChannel(statusChannel)
        manager.createNotificationChannel(alertsChannel)
    }

    /**
     * Builds the silent ongoing foreground-service notification reflecting the exact dropped link.
     */
    fun buildStatusNotification(state: ServiceUiState): Notification {
        val (title, text) = formatStatusText(state)
        val pauseActionLabel = if (state.isPaused) "Resume" else "Pause"
        val pauseIntent = Intent(appContext, ClipBridgeService::class.java)
            .setAction(ClipBridgeService.ACTION_PAUSE_TOGGLE)
        val pausePendingIntent = PendingIntent.getService(
            appContext,
            REQUEST_CODE_PAUSE_TOGGLE,
            pauseIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(appContext, CHANNEL_STATUS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, pauseActionLabel, pausePendingIntent)

        resolveContentIntent(state)?.let { builder.setContentIntent(it) }
        return builder.build()
    }

    /**
     * Updates the ongoing status notification safely, ignoring missing notification permission.
     */
    fun updateStatusNotification(state: ServiceUiState) {
        notifySafely(NOTIFICATION_ID_STATUS, buildStatusNotification(state))
    }

    /**
     * Posts a one-tap "Copy from Laptop" notification using [CopyFallbackActivity] so tapping
     * *Copy* (or the notification body) places the staged text on the clipboard in foreground.
     */
    fun showCopyFallbackNotification(text: String) {
        val token = CopyFallbackStore.stage(text)
        val classified = TextClassifier.classify(text)
        val body = if (classified.contentType == ContentType.OTP) {
            "Tap Copy to place code on clipboard"
        } else {
            val singleLine = classified.normalizedText
                .replace('\n', ' ')
                .trim()
            when {
                singleLine.isEmpty() -> "Tap Copy to place text on clipboard"
                singleLine.length <= 120 -> singleLine
                else -> singleLine.take(119) + "…"
            }
        }

        val copyIntent = Intent(appContext, CopyFallbackActivity::class.java)
            .putExtra(CopyFallbackActivity.EXTRA_TOKEN, token)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        val copyPendingIntent = PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_COPY_FALLBACK,
            copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Copy from Laptop")
            .setContentText(body)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setAutoCancel(true)
            .setContentIntent(copyPendingIntent)
            .addAction(0, "Copy", copyPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        notifySafely(NOTIFICATION_ID_COPY_FALLBACK, notification)
    }

    /**
     * Posts a subtle alert when a copied item exceeds the 512 KiB UTF-8 sync limit.
     */
    fun showSkippedTooLargeNotification(message: String = AndroidSyncCoordinator.NOTICE_TOO_LARGE_TEXT) {
        val notification = NotificationCompat.Builder(appContext, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Skipped >512 KB copy")
            .setContentText(message)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()

        notifySafely(NOTIFICATION_ID_TOO_LARGE, notification)
    }

    private fun resolveContentIntent(state: ServiceUiState): PendingIntent? {
        val launchIntent = if (!state.shizukuActive) {
            appContext.packageManager.getLaunchIntentForPackage(SHIZUKU_PACKAGE)
                ?: appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
        } else {
            appContext.packageManager.getLaunchIntentForPackage(appContext.packageName)
        } ?: return null

        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            appContext,
            REQUEST_CODE_CONTENT_TAP,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun notifySafely(id: Int, notification: Notification) {
        val manager = notificationManager ?: return
        try {
            manager.notify(id, notification)
        } catch (_: SecurityException) {
            // User denied or revoked POST_NOTIFICATIONS; keep syncing silently.
        }
    }

    companion object {
        const val CHANNEL_STATUS = "clipbridge_status"
        const val CHANNEL_ALERTS = "clipbridge_alerts"
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        const val TAILSCALE_PACKAGE = "com.tailscale.ipn"

        const val NOTIFICATION_ID_STATUS = 1001
        const val NOTIFICATION_ID_COPY_FALLBACK = 1002
        const val NOTIFICATION_ID_TOO_LARGE = 1003

        private const val REQUEST_CODE_CONTENT_TAP = 47_701
        private const val REQUEST_CODE_PAUSE_TOGGLE = 47_702
        private const val REQUEST_CODE_COPY_FALLBACK = 47_703

        /**
         * Formats the exact persistent notification title and secondary text for a [ServiceUiState].
         */
        internal fun formatStatusText(state: ServiceUiState): Pair<String, String> {
            if (state.isPaused) {
                return "ClipBridge · Paused" to "Sync paused — tap Resume to continue"
            }
            if (!state.isPaired) {
                return "ClipBridge · Not paired" to "Scan the pairing QR code on your laptop"
            }
            return when (state.connectionStatus) {
                ConnectionStatus.Connected -> {
                    val subtitle = if (state.shizukuActive) {
                        "Syncing with your laptop"
                    } else {
                        "Auto-capture paused — start Shizuku"
                    }
                    "ClipBridge · Connected" to subtitle
                }

                ConnectionStatus.TailscaleOff -> {
                    val subtitle = if (state.shizukuActive) {
                        "Turn on Tailscale to reconnect"
                    } else {
                        "Auto-capture paused — start Shizuku"
                    }
                    "ClipBridge · Tailscale off" to subtitle
                }

                ConnectionStatus.Reconnecting -> {
                    val detail = state.statusDetail.ifBlank { AndroidSyncCoordinator.DETAIL_LAPTOP_UNREACHABLE }
                    val subtitle = if (state.shizukuActive) {
                        "Retrying over Tailscale"
                    } else {
                        "Auto-capture paused — start Shizuku"
                    }
                    "ClipBridge · $detail" to subtitle
                }

                ConnectionStatus.Paused -> {
                    "ClipBridge · Paused" to "Sync paused — tap Resume to continue"
                }
            }
        }
    }
}
