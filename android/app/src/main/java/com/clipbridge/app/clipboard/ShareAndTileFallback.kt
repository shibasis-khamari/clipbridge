package com.clipbridge.app.clipboard

import android.app.PendingIntent
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.clipbridge.app.core.ClassifyResultKind
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.data.LocalMediaStore
import com.clipbridge.app.service.ImageUtils
import com.clipbridge.app.service.NotificationHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Shared explicit-intent contract decoupling fallback UI components from `ClipBridgeService`.
 */
object ClipBridgeIntentActions {
    const val ACTION_SEND_MANUAL = "com.clipbridge.app.action.SEND_MANUAL"
    const val ACTION_SEND_IMAGE = "com.clipbridge.app.action.SEND_IMAGE"
    const val EXTRA_TEXT = "com.clipbridge.app.extra.TEXT"
    const val EXTRA_MEDIA_ID = "com.clipbridge.app.extra.MEDIA_ID"
    const val EXTRA_MIME_TYPE = "com.clipbridge.app.extra.MIME_TYPE"
    const val EXTRA_MEDIA_HASH = "com.clipbridge.app.extra.MEDIA_HASH"
    const val EXTRA_IMAGE_WIDTH = "com.clipbridge.app.extra.IMAGE_WIDTH"
    const val EXTRA_IMAGE_HEIGHT = "com.clipbridge.app.extra.IMAGE_HEIGHT"
    const val EXTRA_FORCE_PUSH = "com.clipbridge.app.extra.FORCE_PUSH"
    const val EXTRA_CAPTURE_CLIPBOARD = "com.clipbridge.app.extra.CAPTURE_CLIPBOARD"
    const val TARGET_SERVICE_CLASS = "com.clipbridge.app.service.ClipBridgeService"

    fun buildSendManualIntent(context: Context, text: String): Intent =
        Intent()
            .setClassName(context, TARGET_SERVICE_CLASS)
            .setAction(ACTION_SEND_MANUAL)
            .putExtra(EXTRA_TEXT, text)

    fun buildSendImageIntent(
        context: Context,
        mediaId: String,
        mimeType: String,
        sha256Hex: String,
        width: Int,
        height: Int,
        forcePushFromHistory: Boolean = true
    ): Intent =
        Intent()
            .setClassName(context, TARGET_SERVICE_CLASS)
            .setAction(ACTION_SEND_IMAGE)
            .putExtra(EXTRA_MEDIA_ID, mediaId)
            .putExtra(EXTRA_MIME_TYPE, mimeType)
            .putExtra(EXTRA_MEDIA_HASH, sha256Hex)
            .putExtra(EXTRA_IMAGE_WIDTH, width)
            .putExtra(EXTRA_IMAGE_HEIGHT, height)
            .putExtra(EXTRA_FORCE_PUSH, forcePushFromHistory)
}

/**
 * Tracks when background clipboard image capture hit an OS restriction (such as Motorola's
 * ContentProviderHelper NPE on unexported FileProviders) so either the notification tap or
 * bringing MainActivity into focus immediately reads & syncs the copied image.
 */
object PendingClipboardImageBridge {
    @Volatile
    var hasPendingBlockedCopy: Boolean = false
}

/**
 * Shared helper for staging a foreground-readable image URI and forwarding it to `ClipBridgeService`.
 */
object ClipboardImageForwarder {
    fun readForegroundClipboardImageUri(context: Context): Uri? {
        val manager = context.getSystemService(ClipboardManager::class.java) ?: return null
        val clip = try {
            manager.primaryClip
        } catch (_: SecurityException) {
            return null
        } ?: return null
        val candidate = ClipboardUserService.extractImageUri(clip, context) ?: return null
        val uri = candidate.first
        if (ClipboardUserService.isOwnFileProviderUri(uri, context)) {
            return null
        }
        return uri
    }

    suspend fun stageAndBuildIntent(
        context: Context,
        uri: Uri,
        forcePushFromHistory: Boolean
    ): Intent? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val prepared = ImageUtils.prepareFromUri(appContext.contentResolver, uri)
            ?: return@withContext null
        val mediaId = UUID.randomUUID().toString()
        val mediaStore = LocalMediaStore.getInstance(appContext)
        mediaStore.save(mediaId, prepared.mimeType, prepared.bytes, prepared.sha256Hex)
        ClipBridgeIntentActions.buildSendImageIntent(
            context = appContext,
            mediaId = mediaId,
            mimeType = prepared.mimeType,
            sha256Hex = prepared.sha256Hex,
            width = prepared.width,
            height = prepared.height,
            forcePushFromHistory = forcePushFromHistory
        )
    }

    fun startServiceSafely(context: Context, serviceIntent: Intent): Boolean =
        try {
            context.startForegroundService(serviceIntent)
            true
        } catch (_: Exception) {
            try {
                context.startService(serviceIntent)
                true
            } catch (_: Exception) {
                false
            }
        }
}

/**
 * Translucent foreground fallback activity handling:
 * - Android Share Sheet (`Intent.ACTION_SEND` for plain text or image payloads)
 * - Quick Settings tile launch & "Send copied image" notification (`EXTRA_CAPTURE_CLIPBOARD = true`)
 *
 * Waits for `onWindowFocusChanged(true)` so foreground clipboard reads & `FileProvider` URI grants
 * succeed on Android 14–16, forwards captured content to `ClipBridgeService`, and finishes.
 */
class ShareCaptureActivity : ComponentActivity() {
    private var handled = false

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) {
            return
        }
        handled = true
        captureAndForward()
    }

    private fun captureAndForward() {
        val incomingIntent = intent
        if (incomingIntent?.action == Intent.ACTION_SEND) {
            val sharedImageUri = extractSharedImageUri(incomingIntent)
            if (sharedImageUri != null) {
                forwardImageUri(sharedImageUri, forcePushFromHistory = true)
                return
            }
        } else {
            val clipboardImageUri = ClipboardImageForwarder.readForegroundClipboardImageUri(this)
            if (clipboardImageUri != null) {
                PendingClipboardImageBridge.hasPendingBlockedCopy = false
                NotificationHelper(applicationContext).cancelSendCopiedImageNotification()
                forwardImageUri(clipboardImageUri, forcePushFromHistory = false)
                return
            }
        }

        try {
            val rawText = if (incomingIntent?.action == Intent.ACTION_SEND) {
                extractSharedText(incomingIntent)
            } else {
                readForegroundClipboardText()
            }

            if (rawText.isNullOrEmpty()) {
                showToast("Nothing to send")
                return
            }

            val classified = TextClassifier.classify(rawText)
            when (classified.kind) {
                ClassifyResultKind.IGNORE -> showToast("Nothing to send")
                ClassifyResultKind.TOO_LARGE -> showToast("Text is too large to send")
                ClassifyResultKind.ACCEPT -> {
                    if (dispatchToService(classified.normalizedText)) {
                        showToast("Sent to laptop")
                    } else {
                        showToast("Could not send to laptop")
                    }
                }
            }
        } finally {
            finish()
        }
    }

    private fun extractSharedImageUri(source: Intent): Uri? {
        val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            source.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            source.getParcelableExtra(Intent.EXTRA_STREAM)
        } ?: source.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri ?: return null

        val declaredType = source.type?.trim()?.lowercase()
        if (declaredType != null && declaredType.startsWith("image/")) {
            return uri
        }
        val resolvedType = try {
            contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        return if (resolvedType?.startsWith("image/", ignoreCase = true) == true) uri else null
    }

    private fun forwardImageUri(uri: Uri, forcePushFromHistory: Boolean) {
        lifecycleScope.launch {
            try {
                val serviceIntent = ClipboardImageForwarder.stageAndBuildIntent(
                    context = applicationContext,
                    uri = uri,
                    forcePushFromHistory = forcePushFromHistory
                )
                if (serviceIntent == null) {
                    showToast("Image is unsupported or too large")
                } else if (ClipboardImageForwarder.startServiceSafely(applicationContext, serviceIntent)) {
                    showToast("Sending image to laptop")
                } else {
                    showToast("Could not send image")
                }
            } catch (_: Exception) {
                showToast("Could not save image")
            } finally {
                finish()
            }
        }
    }

    private fun extractSharedText(source: Intent): String? {
        source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.let { return it.toString() }
        val clip = source.clipData ?: return null
        return ClipboardUserService.extractPlainText(clip, this)
    }

    private fun readForegroundClipboardText(): String? {
        val manager = getSystemService(ClipboardManager::class.java) ?: return null
        return try {
            ClipboardUserService.extractPlainText(manager.primaryClip, this)
        } catch (_: SecurityException) {
            null
        }
    }

    private fun dispatchToService(text: String): Boolean {
        val serviceIntent = ClipBridgeIntentActions.buildSendManualIntent(this, text)
        return ClipboardImageForwarder.startServiceSafely(applicationContext, serviceIntent)
    }

    private fun showToast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }
}

/**
 * Quick Settings Tile launching [ShareCaptureActivity] so users can send the current phone
 * clipboard (text or image) to the laptop in one tap even when background capture is blocked.
 */
class SendClipboardTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        qsTile?.let { tile ->
            tile.state = Tile.STATE_INACTIVE
            tile.label = TILE_LABEL
            tile.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        unlockAndRun {
            launchCaptureActivity()
        }
    }

    private fun launchCaptureActivity() {
        val intent = Intent(this, ShareCaptureActivity::class.java)
            .putExtra(ClipBridgeIntentActions.EXTRA_CAPTURE_CLIPBOARD, true)
            .addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        val pendingIntent = PendingIntent.getActivity(
            this,
            REQUEST_CODE_TILE_CAPTURE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            // minSdk is 34, where startActivityAndCollapse(PendingIntent) is required.
            startActivityAndCollapse(pendingIntent)
        } catch (_: IllegalStateException) {
            // Tile host rejected launch while transitioning state.
        } catch (_: SecurityException) {
            // Tile launch denied by system policy.
        }
    }

    private companion object {
        const val TILE_LABEL = "Send Clipboard"
        const val REQUEST_CODE_TILE_CAPTURE = 47_652
    }
}
