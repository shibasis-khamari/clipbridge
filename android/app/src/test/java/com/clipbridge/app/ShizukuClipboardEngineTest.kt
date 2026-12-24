package com.clipbridge.app

import android.content.AttributionSource
import android.content.ClipData
import android.content.ClipDescription
import android.content.ComponentName
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.Binder
import android.os.CancellationSignal
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.TransactionTooLargeException
import androidx.test.core.app.ApplicationProvider
import com.clipbridge.app.clipboard.ClipboardBinderBridge
import com.clipbridge.app.clipboard.ClipboardUserService
import com.clipbridge.app.clipboard.IClipboardChangedCallback
import com.clipbridge.app.clipboard.IClipboardUserService
import com.clipbridge.app.clipboard.ReflectiveClipboardBridge
import com.clipbridge.app.clipboard.ShellContentProviderAccess
import com.clipbridge.app.clipboard.ShizukuClipboardEngine
import com.clipbridge.app.clipboard.ShizukuGateway
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.service.PreparedImage
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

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
            serviceWrapper = { fakeService },
            callbackDispatcher = { it.run() }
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

        // Captures normal UTF-8 text (normalized), OTP/passwords, skips blank, drops >512 KiB.
        fakeService.callback!!.onTextChanged("hello\r\nworld".toByteArray(Charsets.UTF_8))
        fakeService.callback!!.onTextChanged("482910".toByteArray(Charsets.UTF_8))
        fakeService.callback!!.onTextChanged("   \n  ".toByteArray(Charsets.UTF_8))
        fakeService.callback!!.onTextChanged("x".repeat(TextClassifier.MAX_BYTES + 10).toByteArray(Charsets.UTF_8))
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
            serviceWrapper = { fakeService },
            callbackDispatcher = { it.run() }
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
    fun startListeningFailurePathsAlwaysUnbindUserService() {
        val scenarios = listOf(
            "returnsFalse" to FakeClipboardUserService(startResult = false),
            "throwsSecurity" to FakeClipboardUserService(startError = SecurityException("denied")),
            "throwsRemote" to FakeClipboardUserService(startError = RemoteException("dead")),
            "throwsRuntime" to FakeClipboardUserService(startError = IllegalStateException("boom"))
        )

        for ((label, fakeService) in scenarios) {
            val gateway = FakeShizukuGateway(alive = true, permission = PackageManager.PERMISSION_GRANTED)
            val engine = ShizukuClipboardEngine(
                log = DiagnosticLog(),
                gateway = gateway,
                userIdProvider = { 0 },
                serviceWrapper = { fakeService },
                callbackDispatcher = { it.run() }
            )

            engine.start(onTextCaptured = {}, onStatusChanged = { _, _ -> })
            gateway.connectService(Binder())

            assertFalse("[$label] engine must be inactive", engine.isActive)
            assertEquals("[$label] stopListening must be called", 1, fakeService.stopListeningCalls)
            assertEquals("[$label] failed UserService must be unbound", 1, gateway.unbindCount)
        }
    }

    @Test
    fun oversizedTextAndTransactionTooLargeAreNonFatalAndKeepListenerActive() {
        val gateway = FakeShizukuGateway(alive = true, permission = PackageManager.PERMISSION_GRANTED)
        val fakeService = FakeClipboardUserService()
        val log = DiagnosticLog()
        val captured = mutableListOf<String>()

        val engine = ShizukuClipboardEngine(
            log = log,
            gateway = gateway,
            userIdProvider = { 0 },
            serviceWrapper = { fakeService },
            callbackDispatcher = { it.run() }
        )

        engine.start(onTextCaptured = { captured.add(it) }, onStatusChanged = { _, _ -> })
        gateway.connectService(Binder())
        assertTrue(engine.isActive)

        // 1. Oversized text (> 524,288 UTF-8 bytes) emits non-fatal notice, never hits onTextChanged or unbind.
        var textCalls = 0
        var errorCalls = 0
        val notices = mutableListOf<Pair<String, String>>()
        val spyCallback = object : IClipboardChangedCallback.Stub() {
            override fun onTextChanged(utf8Bytes: ByteArray?) {
                textCalls++
                fakeService.callback!!.onTextChanged(utf8Bytes)
            }

            override fun onImageChanged(
                pfd: ParcelFileDescriptor?,
                mimeType: String?,
                width: Int,
                height: Int
            ) {
                fakeService.callback!!.onImageChanged(pfd, mimeType, width, height)
            }

            override fun onNotice(code: String?, message: String?) {
                notices.add(code.orEmpty() to message.orEmpty())
                fakeService.callback!!.onNotice(code, message)
            }

            override fun onError(message: String?) {
                errorCalls++
                fakeService.callback!!.onError(message)
            }
        }

        val oversized = "a".repeat(TextClassifier.MAX_BYTES + 1)
        ClipboardUserService.dispatchClipText(oversized, spyCallback)
        assertEquals(0, textCalls)
        assertEquals(0, errorCalls)
        assertEquals(1, notices.size)
        assertEquals(ClipboardUserService.NOTICE_TOO_LARGE, notices[0].first)
        assertTrue(engine.isActive)
        assertEquals(0, gateway.unbindCount)

        // 2. Simulated TransactionTooLargeException during callback.onTextChanged is non-fatal.
        val txThrowingCallback = object : IClipboardChangedCallback.Stub() {
            override fun onTextChanged(utf8Bytes: ByteArray?) {
                throw TransactionTooLargeException("simulated ipc overflow")
            }

            override fun onImageChanged(
                pfd: ParcelFileDescriptor?,
                mimeType: String?,
                width: Int,
                height: Int
            ) = Unit

            override fun onNotice(code: String?, message: String?) {
                notices.add(code.orEmpty() to message.orEmpty())
                fakeService.callback!!.onNotice(code, message)
            }

            override fun onError(message: String?) {
                errorCalls++
                fakeService.callback!!.onError(message)
            }
        }

        ClipboardUserService.dispatchClipText("valid clip", txThrowingCallback)
        assertEquals(0, errorCalls)
        assertEquals(2, notices.size)
        assertEquals(ClipboardUserService.NOTICE_TOO_LARGE, notices[1].first)
        assertTrue(engine.isActive)
        assertEquals(0, gateway.unbindCount)

        // 3. Simulated TransactionTooLargeException while reading getPrimaryClip is non-fatal.
        val throwingBridge = object : ClipboardBinderBridge {
            override fun addPrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int) = Unit
            override fun removePrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int) = Unit
            override fun getPrimaryClip(userId: Int, deviceId: Int): ClipData? {
                throw TransactionTooLargeException("read overflow")
            }
        }
        ClipboardUserService.processClipChange(throwingBridge, spyCallback, userId = 0, deviceId = 0, context = null)
        assertEquals(0, errorCalls)
        assertEquals(3, notices.size)
        assertEquals(ClipboardUserService.NOTICE_TOO_LARGE, notices[2].first)
        assertTrue(engine.isActive)
        assertEquals(0, gateway.unbindCount)

        // 4. Subsequent normal clip (including full 512 KiB UTF-8) still flows cleanly.
        val maxValid = "z".repeat(TextClassifier.MAX_BYTES)
        ClipboardUserService.dispatchClipText(maxValid, spyCallback)
        assertEquals(1, textCalls)
        assertEquals(listOf(maxValid), captured)
        assertTrue(engine.isActive)
        assertEquals(0, gateway.unbindCount)
        assertTrue(log.getRecentLines().any { it.contains(ClipboardUserService.NOTICE_TOO_LARGE) })
    }

    @Test
    fun reflectiveClipboardBridgeInvokesPublicInterfaceOverPrivateProxyWithoutIllegalAccess() {
        val privateProxy = PrivateClipboardProxyFactory.create(rejectedPackage = "android")
        val bridge = ReflectiveClipboardBridge(
            clipboardProxy = privateProxy,
            interfaceClass = FakeAndroid16Clipboard::class.java,
            preferredPackages = listOf("android", "com.android.shell"),
            listenerClass = DummyListener::class.java
        )
        val listener = DummyListener()

        bridge.addPrimaryClipChangedListener(listener, userId = 0, deviceId = 0)
        assertEquals("com.android.shell", privateProxy.lastAddedPackage)
        assertEquals(0, privateProxy.lastDeviceId)

        val clip = bridge.getPrimaryClip(userId = 0, deviceId = 0)
        assertEquals("secret-clip", clip?.getItemAt(0)?.text?.toString())
        assertEquals("com.android.shell", privateProxy.lastGetPackage)

        bridge.removePrimaryClipChangedListener(listener, userId = 0, deviceId = 0)
        assertEquals(1, privateProxy.removeCalls)
    }

    @Test
    fun extractPlainTextHandlesTextAndIgnoresEmptyOrUriOnlyClip() {
        assertNull(ClipboardUserService.extractPlainText(null, null))
        val textClip = ClipData.newPlainText("label", "otp 123456")
        assertEquals("otp 123456", ClipboardUserService.extractPlainText(textClip, null))

        val uriClip = ClipData.newRawUri("img", android.net.Uri.parse("content://example/img.png"))
        assertNull(ClipboardUserService.extractPlainText(uriClip, null))
    }

    @Test
    fun processClipChangeCapturesCopiedImageUriAndStreamsThroughPipe() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gateway = FakeShizukuGateway(alive = true, permission = PackageManager.PERMISSION_GRANTED)
        val fakeService = FakeClipboardUserService()
        val capturedImages = mutableListOf<PreparedImage>()

        val engine = ShizukuClipboardEngine(
            log = DiagnosticLog(),
            gateway = gateway,
            userIdProvider = { 0 },
            serviceWrapper = { fakeService },
            callbackDispatcher = { it.run() }
        )
        engine.start(
            onTextCaptured = {},
            onStatusChanged = { _, _ -> },
            onImageCaptured = { capturedImages.add(it) }
        )
        gateway.connectService(Binder())

        val bitmap = Bitmap.createBitmap(6, 4, Bitmap.Config.ARGB_8888)
        val pngBytes = ByteArrayOutputStream().apply {
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, this)
        }.toByteArray()
        bitmap.recycle()

        val imageUri = Uri.parse("content://com.android.chrome.FileProvider/images/photo.png")
        shadowOf(context.contentResolver).registerInputStream(imageUri, ByteArrayInputStream(pngBytes))

        val clip = ClipData(
            ClipDescription("Copied image", arrayOf("image/png")),
            ClipData.Item(imageUri)
        )
        val bridge = FixedClipBridge(clip)

        ClipboardUserService.processClipChange(
            bridge = bridge,
            callback = fakeService.callback!!,
            userId = 0,
            deviceId = 0,
            context = context
        )

        assertEquals(1, capturedImages.size)
        assertEquals("image/png", capturedImages[0].mimeType)
        assertEquals(6, capturedImages[0].width)
        assertEquals(4, capturedImages[0].height)
        assertArrayEquals(pngBytes, capturedImages[0].bytes)
    }

    @Test
    fun processClipChangeIgnoresOwnFileProviderImageEchoAndHandlesSecurityErrorNonFatally() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val gateway = FakeShizukuGateway(alive = true, permission = PackageManager.PERMISSION_GRANTED)
        val fakeService = FakeClipboardUserService()
        val notices = mutableListOf<Pair<String, String>>()
        val capturedImages = mutableListOf<PreparedImage>()

        val engine = ShizukuClipboardEngine(
            log = DiagnosticLog(),
            gateway = gateway,
            userIdProvider = { 0 },
            serviceWrapper = { fakeService },
            callbackDispatcher = { it.run() },
            onNoticeCallback = { code, message -> notices.add(code to message) }
        )
        engine.start(
            onTextCaptured = {},
            onStatusChanged = { _, _ -> },
            onImageCaptured = { capturedImages.add(it) }
        )
        gateway.connectService(Binder())

        // 1. Own FileProvider URI must be ignored silently so Windows->Android image writes never echo back.
        val echoUri = Uri.parse("content://${context.packageName}.fileprovider/media/123.png")
        val echoClip = ClipData(
            ClipDescription("ClipBridge", arrayOf("image/png")),
            ClipData.Item(echoUri)
        )
        ClipboardUserService.processClipChange(
            bridge = FixedClipBridge(echoClip),
            callback = fakeService.callback!!,
            userId = 0,
            deviceId = 0,
            context = context
        )
        assertEquals(0, capturedImages.size)
        assertEquals(0, notices.size)
        assertTrue(engine.isActive)

        // 2. SecurityException from a third-party ContentProvider must emit non-fatal notice & keep listener active.
        val blockedAuthority = "com.blocked.clipboard.provider"
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
            blockedAuthority,
            ThrowingSecurityProvider()
        )
        val blockedUri = Uri.parse("content://$blockedAuthority/secret.png")
        val blockedClip = ClipData(
            ClipDescription("Blocked image", arrayOf("image/png")),
            ClipData.Item(blockedUri)
        )
        ClipboardUserService.processClipChange(
            bridge = FixedClipBridge(blockedClip),
            callback = fakeService.callback!!,
            userId = 0,
            deviceId = 0,
            context = context
        )
        assertEquals(0, capturedImages.size)
        assertEquals(1, notices.size)
        assertEquals(ClipboardUserService.NOTICE_IMAGE_READ_FAILED, notices[0].first)
        assertTrue(engine.isActive)
        assertEquals(0, gateway.unbindCount)
    }

    private class FixedClipBridge(
        private val clip: ClipData?
    ) : ClipboardBinderBridge {
        override fun addPrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int) = Unit
        override fun removePrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int) = Unit
        override fun getPrimaryClip(userId: Int, deviceId: Int): ClipData? = clip
    }

    private class ThrowingSecurityProvider : ContentProvider() {
        override fun onCreate(): Boolean = true
        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?
        ): Cursor? = null
        override fun getType(uri: Uri): String = "image/png"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri,
            values: ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?
        ): Int = 0
        override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
            throw SecurityException("Permission Denial reading $uri")
        }
    }

    @Test
    fun shellContentProviderAccessUnwrapsUserAuthorityAndUsesShellAttributionSourceOverPrivateProxy() {
        val rawPhotoBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val fakeProvider = PrivateContentProviderProxyFactory.createProvider(rawPhotoBytes)
        val fakeAm = PrivateContentProviderProxyFactory.createActivityManager(fakeProvider)
        val access = ShellContentProviderAccess(
            activityManager = fakeAm,
            activityManagerInterface = FakeActivityManager::class.java,
            contentProviderInterface = FakeContentProvider::class.java,
            callingUid = 2000,
            callingPackage = "com.android.shell"
        )

        val multiUserUri = Uri.parse("content://0@com.google.android.apps.photos.contentprovider/image/42")
        val resolvedType = access.getType(multiUserUri, defaultUserId = 10)
        assertEquals("image/jpeg", resolvedType)
        assertEquals("com.google.android.apps.photos.contentprovider", fakeAm.lastAcquiredAuthority)
        assertEquals(0, fakeAm.lastAcquiredUserId)
        assertEquals(1, fakeAm.removeCalls)

        val stream = access.openInputStream(multiUserUri, defaultUserId = 10)
        val read = stream!!.use { it.readBytes() }
        assertArrayEquals(rawPhotoBytes, read)
        assertEquals("com.android.shell", fakeProvider.lastAttributionPackage)
        assertEquals(2000, fakeProvider.lastAttributionUid)
        assertEquals(
            "content://com.google.android.apps.photos.contentprovider/image/42",
            fakeProvider.lastOpenedUri.toString()
        )
        assertEquals(2, fakeAm.removeCalls)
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

    private class FakeClipboardUserService(
        private val startResult: Boolean = true,
        private val startError: Throwable? = null
    ) : IClipboardUserService.Stub() {
        var callback: IClipboardChangedCallback? = null
        var stopListeningCalls = 0

        override fun startListening(
            callback: IClipboardChangedCallback?,
            userId: Int,
            deviceId: Int
        ): Boolean {
            startError?.let { throw it }
            this.callback = callback
            return startResult
        }

        override fun stopListening() {
            stopListeningCalls++
            callback = null
        }

        override fun readCurrentText(userId: Int, deviceId: Int): String? = null

        override fun destroy() = Unit
    }

    class DummyListener

    interface FakeAndroid16Clipboard {
        val lastAddedPackage: String?
        val lastGetPackage: String?
        val lastDeviceId: Int
        val removeCalls: Int

        fun addPrimaryClipChangedListener(
            listener: DummyListener,
            callingPackage: String,
            attributionTag: String?,
            userId: Int,
            deviceId: Int
        )

        fun removePrimaryClipChangedListener(
            listener: DummyListener,
            callingPackage: String,
            attributionTag: String?,
            userId: Int,
            deviceId: Int
        )

        fun getPrimaryClip(
            callingPackage: String,
            attributionTag: String?,
            userId: Int,
            deviceId: Int
        ): ClipData
    }

    object PrivateClipboardProxyFactory {
        fun create(rejectedPackage: String): FakeAndroid16Clipboard = PrivateProxy(rejectedPackage)

        // Mirrors android.content.IClipboard$Stub$Proxy: private nested class implementing a public
        // interface in a different package from ReflectiveClipboardBridge.
        private class PrivateProxy(private val rejectedPackage: String) : FakeAndroid16Clipboard {
            override var lastAddedPackage: String? = null
            override var lastGetPackage: String? = null
            override var lastDeviceId: Int = -1
            override var removeCalls: Int = 0

            override fun addPrimaryClipChangedListener(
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

            override fun removePrimaryClipChangedListener(
                listener: DummyListener,
                callingPackage: String,
                attributionTag: String?,
                userId: Int,
                deviceId: Int
            ) {
                removeCalls++
            }

            override fun getPrimaryClip(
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

    data class FakeHolder(
        @JvmField val provider: FakeContentProvider
    )

    interface FakeActivityManager {
        val lastAcquiredAuthority: String?
        val lastAcquiredUserId: Int
        val removeCalls: Int

        fun getContentProviderExternal(
            name: String,
            userId: Int,
            token: IBinder,
            tag: String
        ): FakeHolder

        fun removeContentProviderExternalAsUser(
            name: String,
            token: IBinder,
            userId: Int
        )
    }

    interface FakeContentProvider {
        val lastAttributionPackage: String?
        val lastAttributionUid: Int
        val lastOpenedUri: Uri?

        fun getType(uri: Uri): String?

        fun openFile(
            attributionSource: AttributionSource,
            url: Uri,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor?
    }

    object PrivateContentProviderProxyFactory {
        fun createProvider(bytes: ByteArray): FakeContentProvider = PrivateProvider(bytes)
        fun createActivityManager(provider: FakeContentProvider): FakeActivityManager = PrivateAm(provider)

        private class PrivateProvider(private val bytes: ByteArray) : FakeContentProvider {
            override var lastAttributionPackage: String? = null
            override var lastAttributionUid: Int = -1
            override var lastOpenedUri: Uri? = null

            override fun getType(uri: Uri): String = "image/jpeg"

            override fun openFile(
                attributionSource: AttributionSource,
                url: Uri,
                mode: String,
                signal: CancellationSignal?
            ): ParcelFileDescriptor {
                lastAttributionPackage = attributionSource.packageName
                lastAttributionUid = attributionSource.uid
                lastOpenedUri = url
                if (attributionSource.packageName != "com.android.shell") {
                    throw SecurityException("Package ${attributionSource.packageName} does not match uid")
                }
                val pipe = ParcelFileDescriptor.createPipe()
                ParcelFileDescriptor.AutoCloseOutputStream(pipe[1]).use { it.write(bytes) }
                return pipe[0]
            }
        }

        private class PrivateAm(private val provider: FakeContentProvider) : FakeActivityManager {
            override var lastAcquiredAuthority: String? = null
            override var lastAcquiredUserId: Int = -1
            override var removeCalls: Int = 0

            override fun getContentProviderExternal(
                name: String,
                userId: Int,
                token: IBinder,
                tag: String
            ): FakeHolder {
                lastAcquiredAuthority = name
                lastAcquiredUserId = userId
                return FakeHolder(provider)
            }

            override fun removeContentProviderExternalAsUser(
                name: String,
                token: IBinder,
                userId: Int
            ) {
                removeCalls++
            }
        }
    }
}
