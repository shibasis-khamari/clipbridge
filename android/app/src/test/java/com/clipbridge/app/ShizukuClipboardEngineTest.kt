package com.clipbridge.app

import android.content.ClipData
import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.IBinder
import com.clipbridge.app.clipboard.ClipboardUserService
import com.clipbridge.app.clipboard.IClipboardChangedCallback
import com.clipbridge.app.clipboard.IClipboardUserService
import com.clipbridge.app.clipboard.ReflectiveClipboardBridge
import com.clipbridge.app.clipboard.ShizukuClipboardEngine
import com.clipbridge.app.clipboard.ShizukuGateway
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.TextClassifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuClipboardEngineTest {

    @Test
    fun reportsStoppedWhenUnavailableThenAutoRebindsAcrossRestartAndCleansUpOnStop() {
        val gateway = FakeShizukuGateway(alive = false, permission = PackageManager.PERMISSION_DENIED)
        val fakeService = FakeClipboardUserService()
        val log = DiagnosticLog()
        val captured = mutableListOf<String>()
        val statuses = mutableListOf<Pair<Boolean, String>>()

        val engine = ShizukuClipboardEngine(
            log = log,
            gateway = gateway,
            userIdProvider = { 0 },
            serviceWrapper = { fakeService }
        )

        engine.start(
            onTextCaptured = { captured.add(it) },
            onStatusChanged = { active, message -> statuses.add(active to message) }
        )

        assertFalse(engine.isActive)
        assertEquals(listOf(false to ShizukuClipboardEngine.STATUS_SHIZUKU_STOPPED), statuses)

        // Shizuku starts up without permission granted yet.
        gateway.alive = true
        gateway.fireBinderReceived()
        assertFalse(engine.isActive)
        assertEquals(false to ShizukuClipboardEngine.STATUS_PERMISSION_NEEDED, statuses.last())
        assertEquals(0, gateway.bindCount)

        // User grants Shizuku permission -> auto-binds with zero start() re-call.
        gateway.permission = PackageManager.PERMISSION_GRANTED
        gateway.firePermissionResult(
            ShizukuClipboardEngine.REQUEST_CODE_SHIZUKU,
            PackageManager.PERMISSION_GRANTED
        )
        assertEquals(1, gateway.bindCount)
        gateway.connectService(Binder())

        assertTrue(engine.isActive)
        assertEquals(true to ShizukuClipboardEngine.STATUS_ACTIVE, statuses.last())

        // Captures normal text (normalized), OTP/passwords, skips blank, drops >512 KiB.
        fakeService.callback!!.onTextChanged("hello\r\nworld")
        fakeService.callback!!.onTextChanged("482910")
        fakeService.callback!!.onTextChanged("   \n  ")
        fakeService.callback!!.onTextChanged("x".repeat(TextClassifier.MAX_BYTES + 10))
        assertEquals(listOf("hello\nworld", "482910"), captured)
        assertTrue(log.getRecentLines().any { it.contains("exceeding") })

        // Binder dies (e.g., reboot) -> transitions cleanly to stopped.
        gateway.alive = false
        gateway.fireBinderDead()
        assertFalse(engine.isActive)
        assertEquals(false to ShizukuClipboardEngine.STATUS_SHIZUKU_STOPPED, statuses.last())

        // Shizuku restarts after reboot -> auto-reattaches without reopening app.
        gateway.alive = true
        gateway.fireBinderReceived()
        assertEquals(2, gateway.bindCount)
        gateway.connectService(Binder())
        assertTrue(engine.isActive)
        assertEquals(true to ShizukuClipboardEngine.STATUS_ACTIVE, statuses.last())

        // Stop removes all listeners and unbinds cleanly.
        engine.stop()
        assertFalse(engine.isActive)
        assertEquals(1, fakeService.stopListeningCalls)
        assertEquals(1, gateway.unbindCount)
        assertTrue(gateway.receivedListeners.isEmpty())
        assertTrue(gateway.deadListeners.isEmpty())
        assertTrue(gateway.permListeners.isEmpty())
    }

    @Test
    fun securityErrorClearsServiceSoPermissionGrantRebinds() {
        val gateway = FakeShizukuGateway(alive = true, permission = PackageManager.PERMISSION_GRANTED)
        val fakeService = FakeClipboardUserService()
        val statuses = mutableListOf<Pair<Boolean, String>>()

        val engine = ShizukuClipboardEngine(
            log = DiagnosticLog(),
            gateway = gateway,
            userIdProvider = { 0 },
            serviceWrapper = { fakeService }
        )

        engine.start(
            onTextCaptured = {},
            onStatusChanged = { active, message -> statuses.add(active to message) }
        )
        gateway.connectService(Binder())
        assertTrue(engine.isActive)

        fakeService.callback!!.onError("${ClipboardUserService.ERROR_PREFIX_SECURITY}denied")
        assertFalse(engine.isActive)
        assertEquals(false to ShizukuClipboardEngine.STATUS_PERMISSION_NEEDED, statuses.last())
        assertEquals(1, gateway.unbindCount)

        gateway.firePermissionResult(
            ShizukuClipboardEngine.REQUEST_CODE_SHIZUKU,
            PackageManager.PERMISSION_GRANTED
        )
        assertEquals(2, gateway.bindCount)
    }

    @Test
    fun reflectiveClipboardBridgeMatchesAndroid16OverloadAndFallsBackPackageForRoot() {
        val fakeStub = FakeAndroid16ClipboardStub(rejectedPackage = "android")
        val bridge = ReflectiveClipboardBridge(
            clipboardProxy = fakeStub,
            preferredPackages = listOf("android", "com.android.shell"),
            listenerClass = DummyListener::class.java
        )
        val listener = DummyListener()

        bridge.addPrimaryClipChangedListener(listener, userId = 0, deviceId = 0)
        assertEquals("com.android.shell", fakeStub.lastAddedPackage)
        assertEquals(0, fakeStub.lastDeviceId)

        val clip = bridge.getPrimaryClip(userId = 0, deviceId = 0)
        assertEquals("secret-clip", clip?.getItemAt(0)?.text?.toString())
        assertEquals("com.android.shell", fakeStub.lastGetPackage)

        bridge.removePrimaryClipChangedListener(listener, userId = 0, deviceId = 0)
        assertEquals(1, fakeStub.removeCalls)
    }

    @Test
    fun extractPlainTextHandlesTextAndIgnoresEmptyOrUriOnlyClip() {
        assertNull(ClipboardUserService.extractPlainText(null, null))
        val textClip = ClipData.newPlainText("label", "otp 123456")
        assertEquals("otp 123456", ClipboardUserService.extractPlainText(textClip, null))

        val uriClip = ClipData.newRawUri("img", android.net.Uri.parse("content://example/img.png"))
        assertNull(ClipboardUserService.extractPlainText(uriClip, null))
    }

    private class FakeShizukuGateway(
        var alive: Boolean,
        var permission: Int
    ) : ShizukuGateway {
        val receivedListeners = mutableListOf<() -> Unit>()
        val deadListeners = mutableListOf<() -> Unit>()
        val permListeners = mutableListOf<(Int, Int) -> Unit>()
        var bindCount = 0
        var unbindCount = 0
        private var lastConnection: ServiceConnection? = null

        override fun pingBinder(): Boolean = alive
        override fun isPreV11(): Boolean = false
        override fun checkSelfPermission(): Int = permission
        override fun requestPermission(requestCode: Int) = Unit

        override fun addBinderReceivedListenerSticky(listener: () -> Unit) {
            receivedListeners.add(listener)
            if (alive) {
                listener()
            }
        }

        override fun removeBinderReceivedListener(listener: () -> Unit) {
            receivedListeners.remove(listener)
        }

        override fun addBinderDeadListener(listener: () -> Unit) {
            deadListeners.add(listener)
        }

        override fun removeBinderDeadListener(listener: () -> Unit) {
            deadListeners.remove(listener)
        }

        override fun addRequestPermissionResultListener(listener: (Int, Int) -> Unit) {
            permListeners.add(listener)
        }

        override fun removeRequestPermissionResultListener(listener: (Int, Int) -> Unit) {
            permListeners.remove(listener)
        }

        override fun bindUserService(connection: ServiceConnection) {
            bindCount++
            lastConnection = connection
        }

        override fun unbindUserService(connection: ServiceConnection) {
            unbindCount++
        }

        fun connectService(binder: IBinder) {
            lastConnection?.onServiceConnected(ComponentName("com.clipbridge.app", "Fake"), binder)
        }

        fun fireBinderReceived() {
            receivedListeners.toList().forEach { it() }
        }

        fun fireBinderDead() {
            deadListeners.toList().forEach { it() }
        }

        fun firePermissionResult(code: Int, result: Int) {
            permListeners.toList().forEach { it(code, result) }
        }
    }

    private class FakeClipboardUserService : IClipboardUserService.Stub() {
        var callback: IClipboardChangedCallback? = null
        var stopListeningCalls = 0

        override fun startListening(
            callback: IClipboardChangedCallback?,
            userId: Int,
            deviceId: Int
        ): Boolean {
            this.callback = callback
            return true
        }

        override fun stopListening() {
            stopListeningCalls++
            callback = null
        }

        override fun readCurrentText(userId: Int, deviceId: Int): String? = null

        override fun destroy() = Unit
    }

    class DummyListener

    @Suppress("unused")
    class FakeAndroid16ClipboardStub(private val rejectedPackage: String) {
        var lastAddedPackage: String? = null
        var lastGetPackage: String? = null
        var lastDeviceId: Int = -1
        var removeCalls: Int = 0

        fun addPrimaryClipChangedListener(
            listener: DummyListener,
            callingPackage: String,
            attributionTag: String?,
            userId: Int,
            deviceId: Int
        ) {
            if (callingPackage == rejectedPackage) {
                throw SecurityException("Package $callingPackage does not match uid")
            }
            lastAddedPackage = callingPackage
            lastDeviceId = deviceId
        }

        fun removePrimaryClipChangedListener(
            listener: DummyListener,
            callingPackage: String,
            attributionTag: String?,
            userId: Int,
            deviceId: Int
        ) {
            removeCalls++
        }

        fun getPrimaryClip(
            callingPackage: String,
            attributionTag: String?,
            userId: Int,
            deviceId: Int
        ): ClipData {
            lastGetPackage = callingPackage
            return ClipData.newPlainText("ClipBridge", "secret-clip")
        }
    }
}
