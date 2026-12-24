package com.clipbridge.app.service

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import com.clipbridge.app.core.DiagnosticLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.LinkedHashSet

/**
 * Watches `MediaStore.Images.Media.EXTERNAL_CONTENT_URI` for newly created screenshots.
 *
 * Safety rules:
 * - Only runs when `autoSendScreenshots` is enabled AND `READ_MEDIA_IMAGES` (or visual user selected) is granted.
 * - Filters `IS_PENDING == 0`, `RELATIVE_PATH` containing `Screenshots` (or `DISPLAY_NAME` starting with `Screenshot`),
 *   and `DATE_ADDED >= watcherStartEpochSec` so enabling never floods old screenshots.
 * - Deduplicates by MediaStore row `_ID` and SHA-256 hash.
 * - Reads, optionally downscales (>15 MB), and emits asynchronously on `Dispatchers.IO`.
 */
class ScreenshotWatcher(
    context: Context,
    private val scope: CoroutineScope,
    private val log: DiagnosticLog = DiagnosticLog(),
    private val onScreenshotCaptured: suspend (PreparedImage) -> Unit
) {
    private val appContext = context.applicationContext ?: context
    private val gate = Any()

    private var handlerThread: HandlerThread? = null
    private var observer: ContentObserver? = null
    private var watcherStartEpochSec: Long = 0L
    private var running: Boolean = false

    private val seenRowIds = LinkedHashSet<Long>()
    private val seenHashes = LinkedHashSet<String>()

    fun isRunning(): Boolean = synchronized(gate) { running }

    fun hasPermission(): Boolean = hasPermission(appContext)

    fun hasPartialAccessOnly(): Boolean = hasPartialAccessOnly(appContext)

    fun start() {
        synchronized(gate) {
            if (running) return
            if (!hasPermission()) {
                log.info("ScreenshotWatcher not started: READ_MEDIA_IMAGES permission not granted.")
                return
            }

            watcherStartEpochSec = System.currentTimeMillis() / 1_000L
            val thread = HandlerThread("ClipBridge-ScreenshotWatcher").apply { start() }
            val handler = Handler(thread.looper)
            val contentObserver = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    scheduleScan(uri)
                }
            }

            try {
                appContext.contentResolver.registerContentObserver(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    true,
                    contentObserver
                )
                handlerThread = thread
                observer = contentObserver
                running = true
                log.info("ScreenshotWatcher started (startEpochSec=$watcherStartEpochSec).")
            } catch (ex: Exception) {
                thread.quitSafely()
                log.warn("Failed to start ScreenshotWatcher: ${ex.message ?: ex.javaClass.simpleName}")
            }
        }
    }

    fun stop() {
        val oldObserver: ContentObserver?
        val oldThread: HandlerThread?
        synchronized(gate) {
            if (!running) return
            running = false
            oldObserver = observer
            oldThread = handlerThread
            observer = null
            handlerThread = null
        }
        try {
            oldObserver?.let { appContext.contentResolver.unregisterContentObserver(it) }
        } catch (_: Exception) {
        }
        oldThread?.quitSafely()
        log.info("ScreenshotWatcher stopped.")
    }

    private fun scheduleScan(changedUri: Uri?) {
        val startEpoch = synchronized(gate) {
            if (!running) return
            watcherStartEpochSec
        }
        scope.launch(Dispatchers.IO) {
            scanForNewScreenshots(startEpoch, changedUri)
        }
    }

    private suspend fun scanForNewScreenshots(startEpochSec: Long, changedUri: Uri?) {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.IS_PENDING,
            MediaStore.Images.Media.MIME_TYPE
        )
        val selection = "${MediaStore.Images.Media.IS_PENDING} = 0 AND ${MediaStore.Images.Media.DATE_ADDED} >= ?"
        val selectionArgs = arrayOf(startEpochSec.toString())
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"

        val queryUri = if (changedUri != null && changedUri.toString().startsWith(MediaStore.Images.Media.EXTERNAL_CONTENT_URI.toString())) {
            changedUri
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }

        val candidates = ArrayList<Pair<Long, Uri>>()
        try {
            appContext.contentResolver.query(queryUri, projection, selection, selectionArgs, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                val pathCol = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.RELATIVE_PATH)
                while (cursor.moveToNext()) {
                    val rowId = cursor.getLong(idCol)
                    val displayName = cursor.getString(nameCol).orEmpty()
                    val relativePath = cursor.getString(pathCol).orEmpty()
                    if (!isScreenshotRow(displayName, relativePath)) continue
                    if (isRowAlreadySeen(rowId)) continue
                    val itemUri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, rowId)
                    candidates.add(rowId to itemUri)
                    if (candidates.size >= MAX_SCAN_BATCH) break
                }
            }
        } catch (ex: SecurityException) {
            log.warn("ScreenshotWatcher lost media permission: ${ex.message ?: "SecurityException"}")
            stop()
            return
        } catch (ex: Exception) {
            log.warn("ScreenshotWatcher query error: ${ex.message ?: ex.javaClass.simpleName}")
            return
        }

        for ((rowId, uri) in candidates) {
            val prepared = ImageUtils.prepareFromUri(appContext.contentResolver, uri) ?: continue
            if (!markSeenIfNew(rowId, prepared.sha256Hex)) {
                continue
            }
            try {
                onScreenshotCaptured(prepared)
            } catch (ex: Exception) {
                log.warn("Failed emitting screenshot: ${ex.message ?: ex.javaClass.simpleName}")
            }
        }
    }

    private fun isRowAlreadySeen(rowId: Long): Boolean = synchronized(gate) {
        rowId in seenRowIds
    }

    private fun markSeenIfNew(rowId: Long, sha256Hex: String): Boolean = synchronized(gate) {
        if (rowId in seenRowIds || sha256Hex in seenHashes) {
            return false
        }
        seenRowIds.add(rowId)
        seenHashes.add(sha256Hex)
        trimSet(seenRowIds, MAX_SEEN_ENTRIES)
        trimSet(seenHashes, MAX_SEEN_ENTRIES)
        true
    }

    private fun <T> trimSet(set: LinkedHashSet<T>, maxSize: Int) {
        val it = set.iterator()
        while (set.size > maxSize && it.hasNext()) {
            it.next()
            it.remove()
        }
    }

    companion object {
        private const val MAX_SEEN_ENTRIES = 256
        private const val MAX_SCAN_BATCH = 5

        fun hasPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_MEDIA_IMAGES
            ) == PackageManager.PERMISSION_GRANTED

        fun hasPartialAccessOnly(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 34 &&
                ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED
                ) == PackageManager.PERMISSION_GRANTED &&
                !hasPermission(context)

        fun isScreenshotRow(displayName: String, relativePath: String): Boolean =
            relativePath.contains("Screenshots", ignoreCase = true) ||
                displayName.startsWith("Screenshot", ignoreCase = true)
    }
}
