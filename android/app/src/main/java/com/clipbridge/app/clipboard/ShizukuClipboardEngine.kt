package com.clipbridge.app.clipboard

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import com.clipbridge.app.core.ClassifyResultKind
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.data.LocalMediaStore
import com.clipbridge.app.service.ImageUtils
import com.clipbridge.app.service.PreparedImage
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Monitors clipboard changes in the background via a Shizuku UserService running with shell/root
 * privileges. Automatically re-attaches whenever Shizuku starts or restarts after reboot.
 */
class ShizukuClipboardEngine internal constructor(
    private val log: DiagnosticLog,
    private val gateway: ShizukuGateway,
    private val userIdProvider: () -> Int,
    private val serviceWrapper: (IBinder) -> IClipboardUserService,
    private val callbackDispatcher: (Runnable) -> Unit,
    private val onNoticeCallback: (code: String, message: String) -> Unit = { _, _ -> }
) : ClipboardCaptureEngine {

    constructor(
        context: Context,
        log: DiagnosticLog,
        onNotice: (code: String, message: String) -> Unit = { _, _ -> }
    ) : this(
        log = log,
        gateway = RealShizukuGateway(context.applicationContext),
        userIdProvider = { Process.myUid() / PER_USER_RANGE },
        serviceWrapper = { binder -> IClipboardUserService.Stub.asInterface(binder) },
        callbackDispatcher = defaultCallbackExecutor::execute,
        onNoticeCallback = onNotice
    )

    private val gate = Any()

    @Volatile
    private var activeFlag: Boolean = false

    private var started: Boolean = false
    private var isBinding: Boolean = false
    private var listenersRegistered: Boolean = false
    private var userService: IClipboardUserService? = null
    private var onTextCaptured: ((String) -> Unit)? = null
    private var onImageCaptured: ((PreparedImage) -> Unit)? = null
    private var onStatusChanged: ((Boolean, String) -> Unit)? = null
    private var lastReportedActive: Boolean? = null
    private var lastReportedMessage: String? = null
    private var pendingRetryFuture: ScheduledFuture<*>? = null
    private var retryAttempt: Int = 0

    override val isActive: Boolean
        get() = activeFlag

    private val binderReceivedListener: () -> Unit = {
        log.info("Shizuku binder received")
        evaluateAndBind()
    }

    private val binderDeadListener: () -> Unit = {
        log.warn("Shizuku binder dead")
        val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
        notify?.invoke()
    }

    private val permissionResultListener: (Int, Int) -> Unit = { requestCode, grantResult ->
        if (requestCode == REQUEST_CODE_SHIZUKU) {
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                log.info("Shizuku permission granted")
                evaluateAndBind()
            } else {
                log.warn("Shizuku permission denied")
                val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_PERMISSION_NEEDED)
                notify?.invoke()
            }
        }
    }

    private val clipCallback = object : IClipboardChangedCallback.Stub() {
        override fun onTextChanged(utf8Bytes: ByteArray?) {
            if (utf8Bytes == null) {
                return
            }
            // Dispatch quickly off the Binder pool thread so Shizuku UserService never blocks.
            callbackDispatcher(Runnable {
                val callback = synchronized(gate) {
                    if (!started) null else onTextCaptured
                } ?: return@Runnable

                val text = String(utf8Bytes, Charsets.UTF_8)
                val classified = TextClassifier.classify(text)
                when (classified.kind) {
                    ClassifyResultKind.IGNORE -> Unit
                    ClassifyResultKind.TOO_LARGE -> {
                        val message = "Ignored clipboard text exceeding ${TextClassifier.MAX_BYTES} bytes"
                        log.warn(message)
                        onNoticeCallback(ClipboardUserService.NOTICE_TOO_LARGE, message)
                    }
                    ClassifyResultKind.ACCEPT -> callback(classified.normalizedText)
                }
            })
        }

        override fun onImageChanged(
            pfd: ParcelFileDescriptor?,
            mimeType: String?,
            width: Int,
            height: Int
        ) {
            if (pfd == null) {
                return
            }
            val shouldProcess = synchronized(gate) { started && onImageCaptured != null }
            if (!shouldProcess) {
                safeClose(pfd)
                return
            }
            callbackDispatcher(Runnable {
                val rawBytes = try {
                    ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                        ImageUtils.readBytesWithLimit(input)
                    }
                } catch (t: Throwable) {
                    log.warn("Failed reading copied image stream: ${t.message ?: t.javaClass.simpleName}")
                    null
                } finally {
                    safeClose(pfd)
                }
                if (rawBytes == null) {
                    val maxMb = LocalMediaStore.MAX_IMAGE_BYTES / (1024 * 1024)
                    val message = "Skipped copied image exceeding $maxMb MB limit"
                    log.warn(message)
                    onNoticeCallback(ClipboardUserService.NOTICE_TOO_LARGE, message)
                    return@Runnable
                }
                val callback = synchronized(gate) {
                    if (!started) null else onImageCaptured
                } ?: return@Runnable
                val prepared = ImageUtils.prepareFromBytes(rawBytes, mimeType)
                if (prepared == null) {
                    if (ImageUtils.detectMimeType(rawBytes, mimeType) != null) {
                        val maxMb = LocalMediaStore.MAX_IMAGE_BYTES / (1024 * 1024)
                        val message = "Skipped copied image exceeding $maxMb MB limit"
                        log.warn(message)
                        onNoticeCallback(ClipboardUserService.NOTICE_TOO_LARGE, message)
                    }
                    return@Runnable
                }
                val normalized = if (prepared.width > 0 && prepared.height > 0) {
                    prepared
                } else if (width > 0 && height > 0) {
                    prepared.copy(width = width, height = height)
                } else {
                    prepared
                }
                callback(normalized)
            })
        }

        override fun onNotice(code: String?, message: String?) {
            val noticeCode = code.orEmpty()
            val detail = message.orEmpty()
            callbackDispatcher(Runnable {
                log.warn("Shizuku clipboard notice [$noticeCode]: $detail")
                onNoticeCallback(noticeCode, detail)
            })
        }

        override fun onError(message: String?) {
            val detail = message.orEmpty()
            callbackDispatcher(Runnable {
                val isSecurity = detail.startsWith(ClipboardUserService.ERROR_PREFIX_SECURITY)
                val statusMessage = if (isSecurity) STATUS_PERMISSION_NEEDED else STATUS_SHIZUKU_STOPPED
                log.warn("Shizuku clipboard error: $detail")
                val serviceToUnbind: IClipboardUserService?
                val notify: (() -> Unit)?
                synchronized(gate) {
                    if (!started) return@Runnable
                    serviceToUnbind = userService
                    userService = null
                    isBinding = false
                    activeFlag = false
                    notify = prepareStatusLocked(false, statusMessage)
                }
                if (serviceToUnbind != null) {
                    safeStopAndUnbind(serviceToUnbind)
                }
                notify?.invoke()
            })
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null) {
                val notify = synchronized(gate) {
                    isBinding = false
                    activeFlag = false
                    if (started) prepareStatusLocked(false, STATUS_SHIZUKU_STOPPED) else null
                }
                notify?.invoke()
                return
            }

            val proxy = serviceWrapper(service)
            val shouldStart = synchronized(gate) {
                isBinding = false
                if (!started) {
                    false
                } else {
                    userService = proxy
                    true
                }
            }

            if (!shouldStart) {
                safeStopAndUnbind(proxy)
                return
            }

            val attached = try {
                proxy.startListening(clipCallback, userIdProvider(), Context.DEVICE_ID_DEFAULT)
            } catch (e: SecurityException) {
                log.warn("Shizuku startListening SecurityException: ${e.message}")
                val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_PERMISSION_NEEDED)
                safeStopAndUnbind(proxy)
                notify?.invoke()
                return
            } catch (e: RemoteException) {
                log.warn("Shizuku startListening RemoteException: ${e.message}")
                val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
                safeStopAndUnbind(proxy)
                notify?.invoke()
                return
            } catch (t: Throwable) {
                log.error("Shizuku startListening failed: ${t.message ?: t.javaClass.simpleName}")
                val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
                safeStopAndUnbind(proxy)
                notify?.invoke()
                return
            }

            val shouldUnbindFailedProxy: Boolean
            val notify = synchronized(gate) {
                if (!started) {
                    shouldUnbindFailedProxy = true
                    null
                } else if (attached) {
                    shouldUnbindFailedProxy = false
                    activeFlag = true
                    retryAttempt = 0
                    pendingRetryFuture?.cancel(false)
                    pendingRetryFuture = null
                    log.info("Shizuku clipboard listener attached")
                    prepareStatusLocked(true, STATUS_ACTIVE)
                } else {
                    shouldUnbindFailedProxy = true
                    activeFlag = false
                    userService = null
                    log.warn("Shizuku UserService failed to attach clipboard listener")
                    prepareStatusLocked(false, STATUS_SHIZUKU_STOPPED)
                }
            }
            if (shouldUnbindFailedProxy) {
                safeStopAndUnbind(proxy)
            }
            notify?.invoke()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            log.warn("Shizuku UserService disconnected")
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
            notify?.invoke()
            scheduleRetryIfAlive()
        }
    }

    override fun start(
        onTextCaptured: (String) -> Unit,
        onStatusChanged: (isActive: Boolean, statusMessage: String) -> Unit,
        onImageCaptured: (PreparedImage) -> Unit
    ) {
        val registerListeners: Boolean
        synchronized(gate) {
            this.onTextCaptured = onTextCaptured
            this.onImageCaptured = onImageCaptured
            this.onStatusChanged = onStatusChanged
            started = true
            lastReportedActive = null
            lastReportedMessage = null
            registerListeners = !listenersRegistered
            if (registerListeners) {
                listenersRegistered = true
            }
        }

        if (registerListeners) {
            gateway.addBinderReceivedListenerSticky(binderReceivedListener)
            gateway.addBinderDeadListener(binderDeadListener)
            gateway.addRequestPermissionResultListener(permissionResultListener)
        }

        // Handle case where Shizuku is stopped and sticky listener does not fire.
        if (!gateway.pingBinder()) {
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
            notify?.invoke()
        } else {
            evaluateAndBind()
        }
    }

    override fun stop() {
        val shouldRemoveListeners: Boolean
        val serviceToStop: IClipboardUserService?
        val wasBoundOrBinding: Boolean
        val retryToCancel: ScheduledFuture<*>?

        synchronized(gate) {
            started = false
            activeFlag = false
            serviceToStop = userService
            wasBoundOrBinding = userService != null || isBinding
            userService = null
            isBinding = false
            retryAttempt = 0
            retryToCancel = pendingRetryFuture
            pendingRetryFuture = null
            onTextCaptured = null
            onImageCaptured = null
            onStatusChanged = null
            lastReportedActive = null
            lastReportedMessage = null
            shouldRemoveListeners = listenersRegistered
            listenersRegistered = false
        }
        retryToCancel?.cancel(false)

        if (shouldRemoveListeners) {
            gateway.removeBinderReceivedListener(binderReceivedListener)
            gateway.removeBinderDeadListener(binderDeadListener)
            gateway.removeRequestPermissionResultListener(permissionResultListener)
        }

        if (serviceToStop != null) {
            try {
                serviceToStop.stopListening()
            } catch (_: Throwable) {
                // Best-effort cleanup.
            }
        }

        if (wasBoundOrBinding) {
            try {
                gateway.unbindUserService(serviceConnection)
            } catch (_: Throwable) {
                // Shizuku may already be stopped.
            }
        }
    }

    /**
     * Prompts the user for Shizuku permission when Shizuku is running and not yet authorized.
     * Intended to be called from explicit UI actions (onboarding/settings), not from background loops.
     */
    fun requestPermissionIfReady(): Boolean {
        if (!gateway.pingBinder() || gateway.isPreV11()) {
            return false
        }
        return try {
            if (gateway.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                evaluateAndBind()
                false
            } else {
                gateway.requestPermission(REQUEST_CODE_SHIZUKU)
                true
            }
        } catch (e: SecurityException) {
            log.warn("Shizuku permission request failed: ${e.message}")
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_PERMISSION_NEEDED)
            notify?.invoke()
            false
        } catch (t: Throwable) {
            log.warn("Shizuku permission request error: ${t.message ?: t.javaClass.simpleName}")
            false
        }
    }

    /**
     * Re-checks Shizuku availability & permission and binds if idle.
     * Useful on app resume (e.g., after toggling permission directly inside Shizuku).
     */
    fun recheckAndBind() {
        val shouldCheck = synchronized(gate) {
            started && !activeFlag && !isBinding && userService == null
        }
        if (shouldCheck) {
            evaluateAndBind()
        }
    }

    private fun scheduleRetryIfAlive() {
        if (!gateway.pingBinder()) {
            return
        }
        synchronized(gate) {
            if (!started || activeFlag || isBinding || userService != null) {
                return
            }
            if (retryAttempt >= RETRY_DELAYS_SECONDS.size) {
                return
            }
            val delaySeconds = RETRY_DELAYS_SECONDS[retryAttempt++]
            pendingRetryFuture?.cancel(false)
            pendingRetryFuture = retryExecutor.schedule({
                synchronized(gate) { pendingRetryFuture = null }
                recheckAndBind()
            }, delaySeconds, TimeUnit.SECONDS)
            log.info("Scheduled Shizuku rebind attempt $retryAttempt in ${delaySeconds}s")
        }
    }

    private fun evaluateAndBind() {
        val isStarted = synchronized(gate) { started }
        if (!isStarted) {
            return
        }

        if (!gateway.pingBinder()) {
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
            notify?.invoke()
            return
        }

        if (gateway.isPreV11()) {
            log.warn("Shizuku version is pre-v11 and unsupported")
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
            notify?.invoke()
            return
        }

        val permission = try {
            gateway.checkSelfPermission()
        } catch (e: SecurityException) {
            log.warn("Shizuku checkSelfPermission SecurityException: ${e.message}")
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_PERMISSION_NEEDED)
            notify?.invoke()
            return
        } catch (t: Throwable) {
            log.warn("Shizuku checkSelfPermission failed: ${t.message ?: t.javaClass.simpleName}")
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
            notify?.invoke()
            return
        }

        if (permission != PackageManager.PERMISSION_GRANTED) {
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_PERMISSION_NEEDED)
            notify?.invoke()
            return
        }

        val shouldBind = synchronized(gate) {
            if (!started || userService != null || isBinding) {
                false
            } else {
                isBinding = true
                true
            }
        }
        if (!shouldBind) {
            return
        }

        try {
            gateway.bindUserService(serviceConnection)
        } catch (e: SecurityException) {
            log.warn("Shizuku bindUserService SecurityException: ${e.message}")
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_PERMISSION_NEEDED)
            notify?.invoke()
        } catch (t: Throwable) {
            log.warn("Shizuku bindUserService failed: ${t.message ?: t.javaClass.simpleName}")
            val notify = clearServiceStateLockedAndPrepareStatus(false, STATUS_SHIZUKU_STOPPED)
            notify?.invoke()
            scheduleRetryIfAlive()
        }
    }

    private fun safeStopAndUnbind(proxy: IClipboardUserService) {
        try {
            proxy.stopListening()
        } catch (_: Throwable) {
        }
        try {
            gateway.unbindUserService(serviceConnection)
        } catch (_: Throwable) {
        }
    }

    private fun clearServiceStateLockedAndPrepareStatus(
        isActive: Boolean,
        message: String
    ): (() -> Unit)? = synchronized(gate) {
        activeFlag = isActive
        isBinding = false
        userService = null
        if (!started) {
            null
        } else {
            prepareStatusLocked(isActive, message)
        }
    }

    private fun prepareStatusLocked(isActive: Boolean, message: String): (() -> Unit)? {
        if (lastReportedActive == isActive && lastReportedMessage == message) {
            return null
        }
        val callback = onStatusChanged ?: return null
        lastReportedActive = isActive
        lastReportedMessage = message
        return { callback(isActive, message) }
    }

    companion object {
        const val REQUEST_CODE_SHIZUKU = 47_651
        const val USER_SERVICE_VERSION = 3
        const val PER_USER_RANGE = 100_000

        private fun safeClose(pfd: ParcelFileDescriptor) {
            try {
                pfd.close()
            } catch (_: Throwable) {
            }
        }

        const val STATUS_ACTIVE = "Shizuku active"
        const val STATUS_SHIZUKU_STOPPED = "Shizuku stopped"
        const val STATUS_PERMISSION_NEEDED = "Shizuku permission needed"

        private val RETRY_DELAYS_SECONDS = longArrayOf(2L, 4L, 8L)

        private val defaultCallbackExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "clipbridge-shizuku-cb").apply { isDaemon = true }
        }

        private val retryExecutor = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "clipbridge-shizuku-retry").apply { isDaemon = true }
        }
    }
}

internal interface ShizukuGateway {
    fun pingBinder(): Boolean
    fun isPreV11(): Boolean
    fun checkSelfPermission(): Int
    fun requestPermission(requestCode: Int)
    fun addBinderReceivedListenerSticky(listener: () -> Unit)
    fun removeBinderReceivedListener(listener: () -> Unit)
    fun addBinderDeadListener(listener: () -> Unit)
    fun removeBinderDeadListener(listener: () -> Unit)
    fun addRequestPermissionResultListener(listener: (Int, Int) -> Unit)
    fun removeRequestPermissionResultListener(listener: (Int, Int) -> Unit)
    fun bindUserService(connection: ServiceConnection)
    fun unbindUserService(connection: ServiceConnection)
}

private class RealShizukuGateway(
    private val appContext: Context
) : ShizukuGateway {

    private val receivedMap = mutableMapOf<() -> Unit, Shizuku.OnBinderReceivedListener>()
    private val deadMap = mutableMapOf<() -> Unit, Shizuku.OnBinderDeadListener>()
    private val permMap = mutableMapOf<(Int, Int) -> Unit, Shizuku.OnRequestPermissionResultListener>()

    private val userServiceArgs: Shizuku.UserServiceArgs by lazy {
        val isDebuggable = (appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        Shizuku.UserServiceArgs(
            ComponentName(appContext.packageName, ClipboardUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("clipboard")
            .debuggable(isDebuggable)
            .version(ShizukuClipboardEngine.USER_SERVICE_VERSION)
    }

    override fun pingBinder(): Boolean = Shizuku.pingBinder()

    override fun isPreV11(): Boolean = Shizuku.isPreV11()

    override fun checkSelfPermission(): Int = Shizuku.checkSelfPermission()

    override fun requestPermission(requestCode: Int) = Shizuku.requestPermission(requestCode)

    override fun addBinderReceivedListenerSticky(listener: () -> Unit) {
        val wrapped = synchronized(receivedMap) {
            receivedMap.getOrPut(listener) {
                Shizuku.OnBinderReceivedListener { listener() }
            }
        }
        Shizuku.addBinderReceivedListenerSticky(wrapped)
    }

    override fun removeBinderReceivedListener(listener: () -> Unit) {
        val wrapped = synchronized(receivedMap) { receivedMap.remove(listener) } ?: return
        Shizuku.removeBinderReceivedListener(wrapped)
    }

    override fun addBinderDeadListener(listener: () -> Unit) {
        val wrapped = synchronized(deadMap) {
            deadMap.getOrPut(listener) {
                Shizuku.OnBinderDeadListener { listener() }
            }
        }
        Shizuku.addBinderDeadListener(wrapped)
    }

    override fun removeBinderDeadListener(listener: () -> Unit) {
        val wrapped = synchronized(deadMap) { deadMap.remove(listener) } ?: return
        Shizuku.removeBinderDeadListener(wrapped)
    }

    override fun addRequestPermissionResultListener(listener: (Int, Int) -> Unit) {
        val wrapped = synchronized(permMap) {
            permMap.getOrPut(listener) {
                Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
                    listener(requestCode, grantResult)
                }
            }
        }
        Shizuku.addRequestPermissionResultListener(wrapped)
    }

    override fun removeRequestPermissionResultListener(listener: (Int, Int) -> Unit) {
        val wrapped = synchronized(permMap) { permMap.remove(listener) } ?: return
        Shizuku.removeRequestPermissionResultListener(wrapped)
    }

    override fun bindUserService(connection: ServiceConnection) {
        Shizuku.bindUserService(userServiceArgs, connection)
    }

    override fun unbindUserService(connection: ServiceConnection) {
        Shizuku.unbindUserService(userServiceArgs, connection, true)
    }
}
