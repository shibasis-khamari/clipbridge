package com.clipbridge.app.service

import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import com.clipbridge.app.core.TextClassifier
import java.util.UUID

/**
 * Keeps the latest fallback clipboard payload in memory so even a full 512 KiB clip can be
 * copied from a notification action without exceeding Android's Binder Intent extra limit.
 */
object CopyFallbackStore {
    private val gate = Any()
    private var currentToken: String? = null
    private var currentText: String? = null
    private var currentHash: String? = null
    private var beforeWriteHook: ((hash: String) -> Unit)? = null

    fun stage(text: String): String {
        val normalized = TextClassifier.normalizeNewlines(text)
        val hash = TextClassifier.computeHash(normalized)
        val token = UUID.randomUUID().toString()
        synchronized(gate) {
            currentToken = token
            currentText = normalized
            currentHash = hash
        }
        return token
    }

    internal fun consume(token: String?): Pair<String, String>? = synchronized(gate) {
        if (currentText == null || currentHash == null) {
            return@synchronized null
        }
        if (token != null && currentToken != token) {
            return@synchronized null
        }
        val pair = currentText!! to currentHash!!
        currentToken = null
        currentText = null
        currentHash = null
        pair
    }

    internal fun setBeforeWriteHook(hook: ((hash: String) -> Unit)?) {
        synchronized(gate) {
            beforeWriteHook = hook
        }
    }

    internal fun notifyBeforeWrite(hash: String) {
        val hook = synchronized(gate) { beforeWriteHook }
        hook?.invoke(hash)
    }
}

/**
 * Translucent foreground trampoline launched directly from the "Copy from Laptop" alert
 * notification (`PendingIntent.getActivity`), satisfying Android 12–16 trampoline and
 * background clipboard-write restrictions.
 */
class CopyFallbackActivity : ComponentActivity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIfNeeded(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handled = false
        handleIfNeeded(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            handleIfNeeded(intent)
        }
    }

    private fun handleIfNeeded(source: Intent?) {
        if (handled) {
            return
        }
        handled = true
        try {
            val token = source?.getStringExtra(EXTRA_TOKEN)
            val staged = CopyFallbackStore.consume(token)
                ?: source?.getStringExtra(EXTRA_FALLBACK_TEXT)?.let {
                    val normalized = TextClassifier.normalizeNewlines(it)
                    normalized to TextClassifier.computeHash(normalized)
                }

            if (staged == null) {
                Toast.makeText(applicationContext, "Nothing left to copy", Toast.LENGTH_SHORT).show()
                return
            }

            val (text, hash) = staged
            CopyFallbackStore.notifyBeforeWrite(hash)
            val manager = getSystemService(ClipboardManager::class.java)
            if (manager == null) {
                Toast.makeText(applicationContext, "Clipboard unavailable", Toast.LENGTH_SHORT).show()
                return
            }
            manager.setPrimaryClip(ClipData.newPlainText("ClipBridge", text))
            getSystemService(NotificationManager::class.java)
                ?.cancel(NotificationHelper.NOTIFICATION_ID_COPY_FALLBACK)
            Toast.makeText(applicationContext, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            Toast.makeText(applicationContext, "Could not copy text", Toast.LENGTH_SHORT).show()
        } finally {
            finish()
        }
    }

    companion object {
        const val EXTRA_TOKEN = "com.clipbridge.app.extra.COPY_TOKEN"
        const val EXTRA_FALLBACK_TEXT = "com.clipbridge.app.extra.COPY_TEXT"
    }
}
