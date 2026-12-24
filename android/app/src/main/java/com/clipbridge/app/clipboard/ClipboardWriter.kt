package com.clipbridge.app.clipboard

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.FileProvider
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.EchoSuppressor
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Applies remote clipboard writes safely on Android 14–16:
 * - Always calls [EchoSuppressor.recordRemoteWrite] immediately before `setPrimaryClip`.
 * - Queues the latest pending write while the device is locked and flushes it on `ACTION_USER_PRESENT`.
 * - Invokes [onFallbackCopyNeeded] if a write still fails while unlocked so Task 8 can post a
 *   one-tap "Copy from Laptop" notification.
 */
class ClipboardWriter internal constructor(
    private val echoSuppressor: EchoSuppressor,
    private val log: DiagnosticLog,
    private val onFallbackCopyNeeded: (text: String) -> Unit,
    private val isLocked: () -> Boolean,
    private val setPrimaryClip: (text: String) -> Unit,
    private val setPrimaryImageClip: (file: File, mimeType: String) -> Unit = { _, _ -> },
    private val registerUnlockReceiver: (onUnlocked: () -> Unit) -> Unit,
    private val unregisterUnlockReceiver: () -> Unit
) {
    constructor(
        context: Context,
        echoSuppressor: EchoSuppressor,
        log: DiagnosticLog,
        onFallbackCopyNeeded: (text: String) -> Unit = {}
    ) : this(
        echoSuppressor = echoSuppressor,
        log = log,
        onFallbackCopyNeeded = onFallbackCopyNeeded,
        appContext = context.applicationContext ?: context
    )

    private constructor(
        echoSuppressor: EchoSuppressor,
        log: DiagnosticLog,
        onFallbackCopyNeeded: (text: String) -> Unit,
        appContext: Context,
        registrar: UnlockReceiverRegistrar = UnlockReceiverRegistrar(appContext)
    ) : this(
        echoSuppressor = echoSuppressor,
        log = log,
        onFallbackCopyNeeded = onFallbackCopyNeeded,
        isLocked = { isKeyguardLocked(appContext) },
        setPrimaryClip = { text -> writePrimaryClipOnMainThread(appContext, text) },
        setPrimaryImageClip = { file, mimeType -> writePrimaryImageClipOnMainThread(appContext, file, mimeType) },
        registerUnlockReceiver = registrar::register,
        unregisterUnlockReceiver = registrar::unregister
    )

    private val gate = Any()
    private var pendingClip: PendingClip? = null
    private var receiverRegistered: Boolean = false

    fun writeLiveText(text: String, hash: String) {
        if (isLocked()) {
            queuePendingForUnlock(PendingClip.Text(text, hash))
            log.info("Keyguard locked; queued remote clipboard write for unlock")
            return
        }

        val outcome = attemptWrite(text, hash)
        when (outcome) {
            WriteOutcome.SUCCEEDED -> unregisterIfIdle()

            WriteOutcome.FAILED_LOCKED -> {
                queuePendingForUnlock(PendingClip.Text(text, hash))
                log.warn("Clipboard write failed while locked; queued for unlock")
            }

            WriteOutcome.FAILED_UNLOCKED -> {
                onFallbackCopyNeeded(text)
            }
        }
    }

    /**
     * Writes an image file to the system clipboard via `FileProvider` URI.
     * Records [hash] in [EchoSuppressor] immediately BEFORE `setPrimaryClip`,
     * and queues for `ACTION_USER_PRESENT` retry if the device is locked.
     */
    fun writeLiveImage(file: File, mimeType: String, hash: String) {
        if (isLocked()) {
            queuePendingForUnlock(PendingClip.Image(file, mimeType, hash))
            log.info("Keyguard locked; queued remote image clipboard write for unlock")
            return
        }

        when (attemptWriteImage(file, mimeType, hash)) {
            WriteOutcome.SUCCEEDED -> unregisterIfIdle()

            WriteOutcome.FAILED_LOCKED -> {
                queuePendingForUnlock(PendingClip.Image(file, mimeType, hash))
                log.warn("Image clipboard write failed while locked; queued for unlock")
            }

            WriteOutcome.FAILED_UNLOCKED -> {
                log.warn("Image clipboard write failed while unlocked; image remains available in History")
            }
        }
    }

    fun flushPendingOnUnlock() {
        val next = synchronized(gate) {
            pendingClip.also { pendingClip = null }
        } ?: run {
            unregisterIfIdle()
            return
        }

        if (isLocked()) {
            restoreIfNoNewerPending(next)
            return
        }

        val outcome = when (next) {
            is PendingClip.Text -> attemptWrite(next.text, next.hash)
            is PendingClip.Image -> attemptWriteImage(next.file, next.mimeType, next.hash)
        }
        when (outcome) {
            WriteOutcome.SUCCEEDED -> {
                log.info("Flushed pending remote clipboard write after unlock")
                unregisterIfIdle()
            }

            WriteOutcome.FAILED_LOCKED -> {
                restoreIfNoNewerPending(next)
                log.warn("Deferred pending clipboard write again because device re-locked")
            }

            WriteOutcome.FAILED_UNLOCKED -> {
                unregisterIfIdle()
                if (next is PendingClip.Text) {
                    onFallbackCopyNeeded(next.text)
                }
            }
        }
    }

    fun unregister() {
        val shouldUnregister = synchronized(gate) {
            pendingClip = null
            if (receiverRegistered) {
                receiverRegistered = false
                true
            } else {
                false
            }
        }
        if (shouldUnregister) {
            safeUnregisterReceiver()
        }
    }

    private fun attemptWrite(text: String, hash: String): WriteOutcome {
        return try {
            // Record hash BEFORE touching the system clipboard so the resulting OS event is suppressed.
            echoSuppressor.recordRemoteWrite(hash)
            setPrimaryClip(text)
            WriteOutcome.SUCCEEDED
        } catch (t: Throwable) {
            val detail = t.message ?: t.javaClass.simpleName
            if (isLocked()) {
                WriteOutcome.FAILED_LOCKED
            } else {
                log.error("Clipboard write failed while unlocked: $detail")
                WriteOutcome.FAILED_UNLOCKED
            }
        }
    }

    private fun attemptWriteImage(file: File, mimeType: String, hash: String): WriteOutcome {
        return try {
            // Record hash BEFORE touching the system clipboard so resulting OS event is suppressed.
            echoSuppressor.recordRemoteWrite(hash)
            setPrimaryImageClip(file, mimeType)
            WriteOutcome.SUCCEEDED
        } catch (t: Throwable) {
            val detail = t.message ?: t.javaClass.simpleName
            if (isLocked()) {
                WriteOutcome.FAILED_LOCKED
            } else {
                log.error("Image clipboard write failed while unlocked: $detail")
                WriteOutcome.FAILED_UNLOCKED
            }
        }
    }

    private fun queuePendingForUnlock(clip: PendingClip) {
        val needRegister = synchronized(gate) {
            pendingClip = clip
            if (!receiverRegistered) {
                receiverRegistered = true
                true
            } else {
                false
            }
        }
        if (needRegister) {
            try {
                registerUnlockReceiver { flushPendingOnUnlock() }
            } catch (t: Throwable) {
                synchronized(gate) { receiverRegistered = false }
                log.error("Failed to register ACTION_USER_PRESENT receiver: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    private fun restoreIfNoNewerPending(clip: PendingClip) {
        val needRegister = synchronized(gate) {
            if (pendingClip == null) {
                pendingClip = clip
            }
            if (!receiverRegistered) {
                receiverRegistered = true
                true
            } else {
                false
            }
        }
        if (needRegister) {
            try {
                registerUnlockReceiver { flushPendingOnUnlock() }
            } catch (_: Throwable) {
                synchronized(gate) { receiverRegistered = false }
            }
        }
    }

    private fun unregisterIfIdle() {
        val shouldUnregister = synchronized(gate) {
            if (pendingClip == null && receiverRegistered) {
                receiverRegistered = false
                true
            } else {
                false
            }
        }
        if (shouldUnregister) {
            safeUnregisterReceiver()
        }
    }

    private fun safeUnregisterReceiver() {
        try {
            unregisterUnlockReceiver()
        } catch (_: IllegalArgumentException) {
            // Receiver was already unregistered.
        } catch (t: Throwable) {
            log.warn("Error unregistering ACTION_USER_PRESENT receiver: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private sealed class PendingClip {
        data class Text(val text: String, val hash: String) : PendingClip()
        data class Image(val file: File, val mimeType: String, val hash: String) : PendingClip()
    }

    private enum class WriteOutcome {
        SUCCEEDED,
        FAILED_LOCKED,
        FAILED_UNLOCKED
    }

    private companion object {
        const val MAIN_THREAD_TIMEOUT_SECONDS = 2L
        const val CLIP_LABEL = "ClipBridge"

        fun isKeyguardLocked(context: Context): Boolean {
            val keyguard = context.getSystemService(KeyguardManager::class.java) ?: return false
            return keyguard.isKeyguardLocked
        }

        fun writePrimaryClipOnMainThread(context: Context, text: String) {
            val mainLooper = Looper.getMainLooper()
            if (Looper.myLooper() == mainLooper) {
                applyPrimaryClip(context, text)
                return
            }

            val latch = CountDownLatch(1)
            var failure: Throwable? = null
            val posted = Handler(mainLooper).post {
                try {
                    applyPrimaryClip(context, text)
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    latch.countDown()
                }
            }
            if (!posted) {
                throw IllegalStateException("Failed to post clipboard write to main thread")
            }
            if (!latch.await(MAIN_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw IllegalStateException("Timed out waiting for main-thread clipboard write")
            }
            failure?.let { throw it }
        }

        private fun applyPrimaryClip(context: Context, text: String) {
            val manager = context.getSystemService(ClipboardManager::class.java)
                ?: throw IllegalStateException("ClipboardManager service unavailable")
            manager.setPrimaryClip(ClipData.newPlainText(CLIP_LABEL, text))
        }

        fun writePrimaryImageClipOnMainThread(context: Context, file: File, mimeType: String) {
            val mainLooper = Looper.getMainLooper()
            if (Looper.myLooper() == mainLooper) {
                applyPrimaryImageClip(context, file, mimeType)
                return
            }

            val latch = CountDownLatch(1)
            var failure: Throwable? = null
            val posted = Handler(mainLooper).post {
                try {
                    applyPrimaryImageClip(context, file, mimeType)
                } catch (t: Throwable) {
                    failure = t
                } finally {
                    latch.countDown()
                }
            }
            if (!posted) {
                throw IllegalStateException("Failed to post image clipboard write to main thread")
            }
            if (!latch.await(MAIN_THREAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw IllegalStateException("Timed out waiting for main-thread image clipboard write")
            }
            failure?.let { throw it }
        }

        private fun applyPrimaryImageClip(context: Context, file: File, mimeType: String) {
            val manager = context.getSystemService(ClipboardManager::class.java)
                ?: throw IllegalStateException("ClipboardManager service unavailable")
            val authority = "${context.packageName}.fileprovider"
            val uri: Uri = FileProvider.getUriForFile(context, authority, file)
            val clip = ClipData.newUri(context.contentResolver, "ClipBridge image", uri)
            // Keep mimeType parameter referenced for future ClipDescription metadata compatibility.
            if (mimeType.isBlank()) {
                throw IllegalArgumentException("mimeType must not be blank")
            }
            manager.setPrimaryClip(clip)
        }

        private class UnlockReceiverRegistrar(
            private val appContext: Context
        ) {
            private var receiver: BroadcastReceiver? = null

            fun register(onUnlocked: () -> Unit) {
                val created = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        if (intent?.action == Intent.ACTION_USER_PRESENT) {
                            onUnlocked()
                        }
                    }
                }
                receiver = created
                appContext.registerReceiver(
                    created,
                    IntentFilter(Intent.ACTION_USER_PRESENT),
                    // ACTION_USER_PRESENT is a protected system broadcast emitted by
                    // android.uid.systemui's KeyguardViewMediator (not SYSTEM_UID = 1000),
                    // so RECEIVER_NOT_EXPORTED can silently drop unlock events on Android 14-16.
                    Context.RECEIVER_EXPORTED
                )
            }

            fun unregister() {
                receiver?.let { appContext.unregisterReceiver(it) }
                receiver = null
            }
        }
    }
}
