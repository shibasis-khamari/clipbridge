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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * Shared explicit-intent contract decoupling fallback UI components from `ClipBridgeService`
 * (wired in Task 8's `AndroidManifest.xml` and service class).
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
        height: Int
    ): Intent =
        Intent()
            .setClassName(context, TARGET_SERVICE_CLASS)
            .setAction(ACTION_SEND_IMAGE)
            .putExtra(EXTRA_MEDIA_ID, mediaId)
            .putExtra(EXTRA_MIME_TYPE, mimeType)
            .putExtra(EXTRA_MEDIA_HASH, sha256Hex)
            .putExtra(EXTRA_IMAGE_WIDTH, width)
            .putExtra(EXTRA_IMAGE_HEIGHT, height)
}

/**
 * Translucent foreground fallback activity handling:
 * - Android Share Sheet (`Intent.ACTION_SEND`, `text/plain`)
 * - Quick Settings tile launch (`EXTRA_CAPTURE_CLIPBOARD = true`)
 *
 * Waits for `onWindowFocusChanged(true)` so foreground clipboard reads succeed on Android 14–16,
 * forwards the captured text to `ClipBridgeService`, shows a brief Toast, and finishes immediately.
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
        if (incomingIntent?.action == Intent.ACTION_SEND &&
            incomingIntent.type?.startsWith("image/", ignoreCase = true) == true
        ) {
            captureAndForwardImage(incomingIntent)
            return
        }

        try {
            val rawText = if (incomingIntent?.action == Intent.ACTION_SEND) {
                extractSharedText(incomingIntent)
            } else {
                readForegroundClipboardText()
            }

            if (rawText.isNullOrEmpty()) {
                showToast("No text to send")
                return
            }

            val classified = TextClassifier.classify(rawText)
            when (classified.kind) {
                ClassifyResultKind.IGNORE -> showToast("No text to send")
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

    private fun captureAndForwardImage(source: Intent) {
        val uri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            source.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            source.getParcelableExtra(Intent.EXTRA_STREAM)
        } ?: source.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.uri

        if (uri == null) {
            showToast("No image to send")
            finish()
            return
        }

        lifecycleScope.launch {
            try {
                val serviceIntent = withContext(Dispatchers.IO) {
                    val prepared = ImageUtils.prepareFromUri(contentResolver, uri)
                        ?: return@withContext null
                    val mediaId = UUID.randomUUID().toString()
                    val mediaStore = LocalMediaStore.getInstance(applicationContext)
                    mediaStore.save(mediaId, prepared.mimeType, prepared.bytes, prepared.sha256Hex)
                    ClipBridgeIntentActions.buildSendImageIntent(
                        context = applicationContext,
                        mediaId = mediaId,
                        mimeType = prepared.mimeType,
                        sha256Hex = prepared.sha256Hex,
                        width = prepared.width,
                        height = prepared.height
                    )
                }
                if (serviceIntent == null) {
                    showToast("Image is unsupported or too large")
                } else if (startServiceSafely(serviceIntent)) {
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
        return startServiceSafely(serviceIntent)
    }

    private fun startServiceSafely(serviceIntent: Intent): Boolean =
        try {
            startForegroundService(serviceIntent)
            true
        } catch (_: Exception) {
            try {
                startService(serviceIntent)
                true
            } catch (_: Exception) {
                false
            }
        }

    private fun showToast(message: String) {
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
    }
}

/**
 * Quick Settings Tile launching [ShareCaptureActivity] so users can send the current phone
 * clipboard to the laptop in one tap even when Shizuku is temporarily stopped.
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
