package com.clipbridge.app

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.clipbridge.app.clipboard.ClipboardWriter
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.EchoSuppressor
import com.clipbridge.app.core.TextClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ClipboardWriterTest {

    @Test
    fun unlockedWriteRecordsEchoSuppressionBeforeSetPrimaryClip() {
        val events = mutableListOf<String>()
        val hash = TextClassifier.computeHash("hello laptop")
        val suppressor = EchoSuppressor(clockMs = { 1_000L })
        val log = DiagnosticLog()
        val fallbacks = mutableListOf<String>()

        val writer = ClipboardWriter(
            echoSuppressor = suppressor,
            log = log,
            onFallbackCopyNeeded = { fallbacks.add(it) },
            isLocked = { false },
            setPrimaryClip = { text ->
                assertTrue(
                    "recordRemoteWrite must happen BEFORE setPrimaryClip",
                    suppressor.shouldIgnoreLocalChange(hash)
                )
                events.add("set:$text")
            },
            registerUnlockReceiver = { events.add("register") },
            unregisterUnlockReceiver = { events.add("unregister") }
        )

        writer.writeLiveText("hello laptop", hash)

        assertEquals(listOf("set:hello laptop"), events)
        assertTrue(fallbacks.isEmpty())
    }

    @Test
    fun lockedWritesKeepOnlyLatestAndFlushOnUserPresentBroadcast() {
        val baseContext = ApplicationProvider.getApplicationContext<Context>()
        val recordedRegistrations = mutableListOf<Pair<String?, Int>>()
        val context = object : ContextWrapper(baseContext) {
            override fun getApplicationContext(): Context = this

            override fun registerReceiver(
                receiver: BroadcastReceiver?,
                filter: IntentFilter?,
                flags: Int
            ): Intent? {
                recordedRegistrations.add(filter?.getAction(0) to flags)
                return super.registerReceiver(receiver, filter, flags)
            }
        }

        val keyguard = baseContext.getSystemService(android.app.KeyguardManager::class.java)
        val shadowKeyguard = shadowOf(keyguard)
        val clipboard = baseContext.getSystemService(ClipboardManager::class.java)

        var nowMs = 10_000L
        val suppressor = EchoSuppressor(clockMs = { nowMs }, suppressWindowMs = 2_000L)
        val fallbacks = mutableListOf<String>()
        val writer = ClipboardWriter(
            context = context,
            echoSuppressor = suppressor,
            log = DiagnosticLog(),
            onFallbackCopyNeeded = { fallbacks.add(it) }
        )

        try {
            shadowKeyguard.setKeyguardLocked(true)
            val hashOld = TextClassifier.computeHash("old text")
            val hashNew = TextClassifier.computeHash("latest text")

            writer.writeLiveText("old text", hashOld)
            writer.writeLiveText("latest text", hashNew)

            // ACTION_USER_PRESENT is emitted by android.uid.systemui, so receiver must be EXPORTED.
            assertEquals(
                listOf(Intent.ACTION_USER_PRESENT to Context.RECEIVER_EXPORTED),
                recordedRegistrations
            )

            // Suppression window must NOT start while locked; otherwise it could expire before unlock.
            assertFalse(suppressor.shouldIgnoreLocalChange(hashNew))
            assertTrue(fallbacks.isEmpty())

            // Simulate 30 seconds passing while locked before user unlocks phone.
            nowMs += 30_000L
            shadowKeyguard.setKeyguardLocked(false)
            baseContext.sendBroadcast(Intent(Intent.ACTION_USER_PRESENT).setPackage(baseContext.packageName))
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("latest text", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            assertTrue(suppressor.shouldIgnoreLocalChange(hashNew))
            assertFalse(suppressor.shouldIgnoreLocalChange(hashOld))
            assertTrue(fallbacks.isEmpty())
        } finally {
            writer.unregister()
        }
    }

    @Test
    fun failedWriteWhileUnlockedTriggersFallbackCallbackWithoutQueueing() {
        val fallbacks = mutableListOf<String>()
        var registeredCount = 0
        val writer = ClipboardWriter(
            echoSuppressor = EchoSuppressor(clockMs = { 5_000L }),
            log = DiagnosticLog(),
            onFallbackCopyNeeded = { fallbacks.add(it) },
            isLocked = { false },
            setPrimaryClip = { throw SecurityException("denied") },
            registerUnlockReceiver = { registeredCount++ },
            unregisterUnlockReceiver = {}
        )

        writer.writeLiveText("copy me", TextClassifier.computeHash("copy me"))

        assertEquals(listOf("copy me"), fallbacks)
        assertEquals(0, registeredCount)
    }

    @Test
    fun raceLockDuringSetPrimaryClipQueuesPendingAndUnregisterReleasesReceiver() {
        var locked = false
        var failWrite = true
        var unlockCallback: (() -> Unit)? = null
        var unregisteredCount = 0
        val written = mutableListOf<String>()
        val fallbacks = mutableListOf<String>()

        val writer = ClipboardWriter(
            echoSuppressor = EchoSuppressor(clockMs = { 1_000L }),
            log = DiagnosticLog(),
            onFallbackCopyNeeded = { fallbacks.add(it) },
            isLocked = { locked },
            setPrimaryClip = { text ->
                if (failWrite) {
                    locked = true
                    throw SecurityException("just locked")
                }
                written.add(text)
            },
            registerUnlockReceiver = { unlockCallback = it },
            unregisterUnlockReceiver = {
                unregisteredCount++
                unlockCallback = null
            }
        )

        writer.writeLiveText("race text", TextClassifier.computeHash("race text"))
        assertTrue(fallbacks.isEmpty())
        assertTrue(unlockCallback != null)

        // Unlock and succeed on flush.
        locked = false
        failWrite = false
        unlockCallback!!.invoke()

        assertEquals(listOf("race text"), written)
        assertEquals(1, unregisteredCount)

        // Queue again and unregister before unlock — receiver must be released cleanly.
        locked = true
        writer.writeLiveText("dropped on shutdown", TextClassifier.computeHash("dropped on shutdown"))
        writer.unregister()
        assertEquals(2, unregisteredCount)
    }
}
