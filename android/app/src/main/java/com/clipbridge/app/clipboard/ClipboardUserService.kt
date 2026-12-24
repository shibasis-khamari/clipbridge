package com.clipbridge.app.clipboard

import android.content.ClipData
import android.content.ContentResolver
import android.content.Context
import android.content.IOnPrimaryClipChangedListener
import android.net.Uri
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.RemoteException
import android.os.TransactionTooLargeException
import androidx.annotation.Keep
import com.clipbridge.app.core.TextClassifier
import com.clipbridge.app.service.ImageUtils
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import kotlin.system.exitProcess

/**
 * Runs inside a Shizuku UserService process (shell uid 2000 or root uid 0).
 *
 * Uses the device's own bootclasspath `android.content.IClipboard` public interface via reflection
 * instead of bundling a custom `IClipboard.aidl`, avoiding transaction-code mismatches across
 * Android 14/15/16 and OEM builds while matching `(callingPackage, attributionTag, userId, deviceId)`.
 */
@Keep
class ClipboardUserService : IClipboardUserService.Stub {
    private val context: Context?
    private val gate = Any()

    private var clipboardBridge: ClipboardBinderBridge? = null
    private var activeCallback: IClipboardChangedCallback? = null
    private var callbackDeathRecipient: IBinder.DeathRecipient? = null
    private var activeListener: IOnPrimaryClipChangedListener.Stub? = null
    private var activeUserId: Int = 0
    private var activeDeviceId: Int = DEFAULT_DEVICE_ID

    @Keep
    constructor() {
        this.context = null
    }

    @Keep
    constructor(context: Context) {
        this.context = context
    }

    override fun startListening(
        callback: IClipboardChangedCallback?,
        userId: Int,
        deviceId: Int
    ): Boolean {
        if (callback == null) {
            return false
        }
        stopListening()

        val bridge = try {
            ReflectiveClipboardBridge.createSystemBridge()
        } catch (t: Throwable) {
            notifyError(callback, unwrapMessage(t), isSecurity = t.isSecurityFailure())
            return false
        }

        val listener = object : IOnPrimaryClipChangedListener.Stub() {
            override fun dispatchPrimaryClipChanged() {
                handleClipChanged()
            }
        }

        val deathRecipient = IBinder.DeathRecipient {
            stopListening()
        }

        return try {
            bridge.addPrimaryClipChangedListener(listener, userId, deviceId)
            try {
                callback.asBinder().linkToDeath(deathRecipient, 0)
            } catch (_: RemoteException) {
                bridge.removePrimaryClipChangedListener(listener, userId, deviceId)
                return false
            }

            synchronized(gate) {
                clipboardBridge = bridge
                activeCallback = callback
                callbackDeathRecipient = deathRecipient
                activeListener = listener
                activeUserId = userId
                activeDeviceId = deviceId
            }
            true
        } catch (t: Throwable) {
            val cause = unwrapThrowable(t)
            notifyError(callback, cause.message ?: cause.javaClass.simpleName, isSecurity = cause is SecurityException)
            false
        }
    }

    override fun stopListening() {
        val bridge: ClipboardBinderBridge?
        val listener: IOnPrimaryClipChangedListener.Stub?
        val callback: IClipboardChangedCallback?
        val deathRecipient: IBinder.DeathRecipient?
        val userId: Int
        val deviceId: Int

        synchronized(gate) {
            bridge = clipboardBridge
            listener = activeListener
            callback = activeCallback
            deathRecipient = callbackDeathRecipient
            userId = activeUserId
            deviceId = activeDeviceId

            clipboardBridge = null
            activeListener = null
            activeCallback = null
            callbackDeathRecipient = null
        }

        if (callback != null && deathRecipient != null) {
            try {
                callback.asBinder().unlinkToDeath(deathRecipient, 0)
            } catch (_: Throwable) {
                // Process or binder may already be dead.
            }
        }

        if (bridge != null && listener != null) {
            try {
                bridge.removePrimaryClipChangedListener(listener, userId, deviceId)
            } catch (_: Throwable) {
                // Best-effort cleanup on shutdown.
            }
        }
    }

    override fun readCurrentText(userId: Int, deviceId: Int): String? {
        return try {
            val bridge = synchronized(gate) { clipboardBridge }
                ?: ReflectiveClipboardBridge.createSystemBridge()
            val clip = bridge.getPrimaryClip(userId, deviceId)
            extractPlainText(clip, context)
        } catch (_: Throwable) {
            null
        }
    }

    override fun destroy() {
        stopListening()
        exitProcess(0)
    }

    private fun handleClipChanged() {
        val bridge: ClipboardBinderBridge
        val callback: IClipboardChangedCallback
        val userId: Int
        val deviceId: Int

        synchronized(gate) {
            bridge = clipboardBridge ?: return
            callback = activeCallback ?: return
            userId = activeUserId
            deviceId = activeDeviceId
        }

        processClipChange(bridge, callback, userId, deviceId, context, onFatalCallbackDead = ::stopListening)
    }

    private fun notifyError(callback: IClipboardChangedCallback, message: String, isSecurity: Boolean) {
        val prefix = if (isSecurity) ERROR_PREFIX_SECURITY else ERROR_PREFIX_RUNTIME
        try {
            callback.onError("$prefix$message")
        } catch (_: RemoteException) {
            stopListening()
        }
    }

    companion object {
        const val DEFAULT_DEVICE_ID = 0
        const val ERROR_PREFIX_SECURITY = "SECURITY:"
        const val ERROR_PREFIX_RUNTIME = "ERROR:"
        const val NOTICE_TOO_LARGE = "TOO_LARGE"
        const val NOTICE_IMAGE_READ_FAILED = "IMAGE_READ_FAILED"

        private const val SHELL_PACKAGE = "com.android.shell"
        private const val FILE_PROVIDER_SUFFIX = ".fileprovider"
        private const val DEFAULT_FILE_PROVIDER_AUTHORITY = "com.clipbridge.app.fileprovider"

        private val defaultPipeExecutor: Executor = Executors.newCachedThreadPool { runnable ->
            Thread(runnable, "clipbridge-img-pipe").apply { isDaemon = true }
        }

        internal fun processClipChange(
            bridge: ClipboardBinderBridge,
            callback: IClipboardChangedCallback,
            userId: Int,
            deviceId: Int,
            context: Context?,
            onFatalCallbackDead: () -> Unit = {}
        ) {
            try {
                // Do NOT skip ClipDescription.EXTRA_IS_SENSITIVE (allowed per spec).
                val clip = bridge.getPrimaryClip(userId, deviceId)
                val imageCandidate = extractImageUri(clip, context)
                if (imageCandidate != null) {
                    if (isOwnFileProviderUri(imageCandidate.first, context)) {
                        return
                    }
                    dispatchClipImage(
                        uri = imageCandidate.first,
                        declaredMime = imageCandidate.second,
                        context = context,
                        callback = callback,
                        onFatalCallbackDead = onFatalCallbackDead
                    )
                    return
                }
                val rawText = extractPlainText(clip, context) ?: return
                dispatchClipText(rawText, callback, onFatalCallbackDead)
            } catch (_: TransactionTooLargeException) {
                notifyNotice(
                    callback,
                    NOTICE_TOO_LARGE,
                    "Clipboard clip exceeded Binder transaction limit while reading",
                    onFatalCallbackDead
                )
            } catch (t: Throwable) {
                val cause = unwrapThrowable(t)
                if (cause is TransactionTooLargeException) {
                    notifyNotice(
                        callback,
                        NOTICE_TOO_LARGE,
                        "Clipboard clip exceeded Binder transaction limit while reading",
                        onFatalCallbackDead
                    )
                    return
                }
                val prefix = if (cause is SecurityException) ERROR_PREFIX_SECURITY else ERROR_PREFIX_RUNTIME
                try {
                    callback.onError("$prefix${cause.message ?: cause.javaClass.simpleName}")
                } catch (_: RemoteException) {
                    onFatalCallbackDead()
                }
            }
        }

        internal fun dispatchClipText(
            rawText: String,
            callback: IClipboardChangedCallback,
            onFatalCallbackDead: () -> Unit = {}
        ) {
            val normalized = TextClassifier.normalizeNewlines(rawText)
            if (normalized.trim().isEmpty()) {
                return
            }

            // Check UTF-8 byte length BEFORE crossing Binder to avoid TransactionTooLargeException.
            val utf8Bytes = normalized.toByteArray(Charsets.UTF_8)
            if (utf8Bytes.size > TextClassifier.MAX_BYTES) {
                notifyNotice(
                    callback,
                    NOTICE_TOO_LARGE,
                    "Ignored clipboard text exceeding ${TextClassifier.MAX_BYTES} bytes (${utf8Bytes.size} bytes)",
                    onFatalCallbackDead
                )
                return
            }

            try {
                callback.onTextChanged(utf8Bytes)
            } catch (_: TransactionTooLargeException) {
                // Non-fatal: keep listener alive even if Binder rejects the payload size.
                notifyNotice(
                    callback,
                    NOTICE_TOO_LARGE,
                    "Clipboard text exceeded Binder transaction limit (${utf8Bytes.size} bytes)",
                    onFatalCallbackDead
                )
            } catch (_: RemoteException) {
                onFatalCallbackDead()
            }
        }

        private fun notifyNotice(
            callback: IClipboardChangedCallback,
            code: String,
            message: String,
            onFatalCallbackDead: () -> Unit
        ) {
            try {
                callback.onNotice(code, message)
            } catch (_: RemoteException) {
                onFatalCallbackDead()
            }
        }

        internal fun extractPlainText(clip: ClipData?, context: Context?): String? {
            if (clip == null || clip.itemCount <= 0) {
                return null
            }
            val item = clip.getItemAt(0) ?: return null
            item.text?.let { return it.toString() }
            if (context != null && item.uri == null && item.intent == null) {
                return try {
                    item.coerceToText(context)?.toString()
                } catch (_: Throwable) {
                    null
                }
            }
            return null
        }

        internal fun isOwnFileProviderUri(uri: Uri, context: Context?): Boolean {
            val authority = uri.authority?.lowercase() ?: return false
            if (authority == DEFAULT_FILE_PROVIDER_AUTHORITY) {
                return true
            }
            val pkgAuthority = context?.packageName?.takeIf { it.isNotBlank() }?.let {
                "${it.lowercase()}$FILE_PROVIDER_SUFFIX"
            }
            return pkgAuthority != null && authority == pkgAuthority
        }

        internal fun extractImageUri(clip: ClipData?, context: Context?): Pair<Uri, String?>? {
            if (clip == null || clip.itemCount <= 0) {
                return null
            }
            val description = clip.description
            var concreteDescriptionMime: String? = null
            var descriptionHasImage = false
            if (description != null) {
                for (i in 0 until description.mimeTypeCount) {
                    val mime = description.getMimeType(i)?.trim()?.lowercase() ?: continue
                    if (mime.startsWith("image/")) {
                        descriptionHasImage = true
                        if (mime != "image/*" && concreteDescriptionMime == null) {
                            concreteDescriptionMime = mime
                        }
                    }
                }
                if (!descriptionHasImage && description.hasMimeType("image/*")) {
                    descriptionHasImage = true
                }
            }

            for (i in 0 until clip.itemCount) {
                val uri = clip.getItemAt(i)?.uri ?: continue
                val scheme = uri.scheme?.lowercase()
                if (scheme != ContentResolver.SCHEME_CONTENT && scheme != ContentResolver.SCHEME_FILE) {
                    continue
                }
                if (isOwnFileProviderUri(uri, context)) {
                    return uri to (concreteDescriptionMime ?: "image/png")
                }
                val resolvedMime = resolveUriMime(context, uri)
                if (resolvedMime != null && resolvedMime.startsWith("image/", ignoreCase = true)) {
                    return uri to resolvedMime
                }
                if (descriptionHasImage) {
                    return uri to concreteDescriptionMime
                }
            }
            return null
        }

        internal fun dispatchClipImage(
            uri: Uri,
            declaredMime: String?,
            context: Context?,
            callback: IClipboardChangedCallback,
            onFatalCallbackDead: () -> Unit = {},
            pipeExecutor: Executor = defaultPipeExecutor
        ) {
            if (context == null) {
                return
            }
            val (rawBytes, exceededRawLimit, readError) = readImageBytes(context, uri)
            if (exceededRawLimit) {
                notifyNotice(
                    callback,
                    NOTICE_TOO_LARGE,
                    "Skipped copied image exceeding 15 MB limit",
                    onFatalCallbackDead
                )
                return
            }
            if (readError != null) {
                notifyNotice(
                    callback,
                    NOTICE_IMAGE_READ_FAILED,
                    "Unable to read copied image URI: $readError",
                    onFatalCallbackDead
                )
                return
            }
            if (rawBytes == null || rawBytes.isEmpty()) {
                return
            }

            val prepared = ImageUtils.prepareFromBytes(rawBytes, declaredMime)
            if (prepared == null) {
                if (ImageUtils.detectMimeType(rawBytes, declaredMime) != null) {
                    notifyNotice(
                        callback,
                        NOTICE_TOO_LARGE,
                        "Skipped copied image exceeding 15 MB limit",
                        onFatalCallbackDead
                    )
                }
                return
            }

            val pipe = try {
                ParcelFileDescriptor.createPipe()
            } catch (t: Throwable) {
                notifyNotice(
                    callback,
                    NOTICE_IMAGE_READ_FAILED,
                    "Failed creating pipe for copied image: ${t.message ?: t.javaClass.simpleName}",
                    onFatalCallbackDead
                )
                return
            }
            val readSide = pipe[0]
            val writeSide = pipe[1]

            pipeExecutor.execute {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeSide).use { output ->
                        output.write(prepared.bytes)
                        output.flush()
                    }
                } catch (_: Throwable) {
                    try {
                        writeSide.close()
                    } catch (_: Throwable) {
                    }
                }
            }

            try {
                callback.onImageChanged(readSide, prepared.mimeType, prepared.width, prepared.height)
            } catch (_: TransactionTooLargeException) {
                notifyNotice(
                    callback,
                    NOTICE_TOO_LARGE,
                    "Copied image exceeded Binder transaction limit",
                    onFatalCallbackDead
                )
            } catch (_: RemoteException) {
                onFatalCallbackDead()
            } finally {
                try {
                    readSide.close()
                } catch (_: Throwable) {
                }
            }
        }

        private data class ImageReadResult(
            val bytes: ByteArray?,
            val exceededRawLimit: Boolean,
            val errorMessage: String?
        )

        private fun readImageBytes(context: Context, uri: Uri): ImageReadResult {
            val contexts = buildList {
                val primary = resolveContentResolverContext(context)
                add(primary)
                if (primary !== context) {
                    add(context)
                }
            }
            var lastError: String? = null
            for (candidate in contexts) {
                try {
                    val stream = candidate.contentResolver.openInputStream(uri) ?: continue
                    stream.use { input ->
                        val bytes = ImageUtils.readBytesWithLimit(input)
                        return if (bytes == null) {
                            ImageReadResult(null, exceededRawLimit = true, errorMessage = null)
                        } else {
                            ImageReadResult(bytes, exceededRawLimit = false, errorMessage = null)
                        }
                    }
                } catch (sec: SecurityException) {
                    lastError = sec.message ?: "SecurityException"
                } catch (t: Throwable) {
                    lastError = t.message ?: t.javaClass.simpleName
                }
            }
            return ImageReadResult(null, exceededRawLimit = false, errorMessage = lastError)
        }

        private fun resolveUriMime(context: Context?, uri: Uri): String? {
            if (context == null) {
                return null
            }
            val resolverContext = resolveContentResolverContext(context)
            return try {
                resolverContext.contentResolver.getType(uri)
            } catch (_: Throwable) {
                if (resolverContext !== context) {
                    try {
                        context.contentResolver.getType(uri)
                    } catch (_: Throwable) {
                        null
                    }
                } else {
                    null
                }
            }
        }

        // ClipboardService grants URI read permission to "com.android.shell" (UID 2000); matching
        // that package in ContentResolver avoids AppOps UID-vs-package attribution mismatches.
        private fun resolveContentResolverContext(context: Context): Context {
            return if (Process.myUid() == Process.SHELL_UID && context.packageName != SHELL_PACKAGE) {
                try {
                    context.createPackageContext(SHELL_PACKAGE, 0)
                } catch (_: Throwable) {
                    context
                }
            } else {
                context
            }
        }

        internal fun unwrapThrowable(throwable: Throwable): Throwable =
            if (throwable is InvocationTargetException && throwable.cause != null) {
                throwable.cause!!
            } else {
                throwable
            }

        private fun unwrapMessage(throwable: Throwable): String {
            val cause = unwrapThrowable(throwable)
            return cause.message ?: cause.javaClass.simpleName
        }

        private fun Throwable.isSecurityFailure(): Boolean =
            unwrapThrowable(this) is SecurityException
    }
}

internal interface ClipboardBinderBridge {
    fun addPrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int)
    fun removePrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int)
    fun getPrimaryClip(userId: Int, deviceId: Int): ClipData?
}

/**
 * Matches runtime `android.content.IClipboard` overloads across Android 12–16 (5/4/3/2-arg).
 *
 * IMPORTANT: Reflects on the public `interfaceClass` (`android.content.IClipboard`) rather than
 * `clipboardProxy.javaClass` (`android.content.IClipboard$Stub$Proxy`), because `Proxy` is a
 * private nested class and invoking its `Method` handles from another package throws
 * `IllegalAccessException` on ART.
 */
internal class ReflectiveClipboardBridge(
    private val clipboardProxy: Any,
    private val interfaceClass: Class<*>,
    private val preferredPackages: List<String> = defaultPackagesForUid(Process.myUid()),
    private val listenerClass: Class<*> = IOnPrimaryClipChangedListener::class.java
) : ClipboardBinderBridge {
    private val addCandidates: List<Overload> = resolveListenerOverloads("addPrimaryClipChangedListener")
    private val removeCandidates: List<Overload> = resolveListenerOverloads("removePrimaryClipChangedListener")
    private val getCandidates: List<Overload> = resolveGetPrimaryClipOverloads()

    @Volatile
    private var resolvedPackage: String? = null

    override fun addPrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int) {
        if (addCandidates.isEmpty()) {
            throw NoSuchMethodException("No compatible IClipboard.addPrimaryClipChangedListener overload found")
        }
        invokeWithPackageFallback(addCandidates) { overload, pkg ->
            overload.invokeListener(clipboardProxy, listener, pkg, userId, deviceId)
        }
    }

    override fun removePrimaryClipChangedListener(listener: Any, userId: Int, deviceId: Int) {
        if (removeCandidates.isEmpty()) {
            return
        }
        val pkg = resolvedPackage ?: preferredPackages.first()
        removeCandidates.first().invokeListener(clipboardProxy, listener, pkg, userId, deviceId)
    }

    override fun getPrimaryClip(userId: Int, deviceId: Int): ClipData? {
        if (getCandidates.isEmpty()) {
            throw NoSuchMethodException("No compatible IClipboard.getPrimaryClip overload found")
        }
        val result = invokeWithPackageFallback(getCandidates) { overload, pkg ->
            overload.invokeGet(clipboardProxy, pkg, userId, deviceId)
        }
        return result as? ClipData
    }

    private fun <T> invokeWithPackageFallback(
        candidates: List<Overload>,
        block: (Overload, String) -> T
    ): T {
        val packages = resolvedPackage?.let { listOf(it) } ?: preferredPackages
        var lastError: Throwable? = null

        for (pkg in packages) {
            for (overload in candidates) {
                try {
                    val value = block(overload, pkg)
                    resolvedPackage = pkg
                    return value
                } catch (e: InvocationTargetException) {
                    val cause = e.cause ?: e
                    lastError = cause
                    if (cause is SecurityException) {
                        // Try next package identity (e.g., com.android.shell vs android for uid 0).
                        break
                    }
                    throw cause
                }
            }
        }

        throw lastError ?: IllegalStateException("IClipboard invocation failed")
    }

    private fun resolveListenerOverloads(methodName: String): List<Overload> {
        val methods = interfaceClass.methods
        val str = String::class.java
        val intType = Int::class.javaPrimitiveType!!
        val specs = listOf(
            listOf(listenerClass, str, str, intType, intType) to ArgShape.LISTENER_5,
            listOf(listenerClass, str, str, intType) to ArgShape.LISTENER_4,
            listOf(listenerClass, str, intType) to ArgShape.LISTENER_3,
            listOf(listenerClass, str) to ArgShape.LISTENER_2
        )
        return specs.mapNotNull { (paramTypes, shape) ->
            methods.firstOrNull { method ->
                method.name == methodName && method.parameterTypes.toList() == paramTypes
            }?.let { Overload(it, shape) }
        }
    }

    private fun resolveGetPrimaryClipOverloads(): List<Overload> {
        val methods = interfaceClass.methods
        val str = String::class.java
        val intType = Int::class.javaPrimitiveType!!
        val specs = listOf(
            listOf(str, str, intType, intType) to ArgShape.GET_4,
            listOf(str, str, intType) to ArgShape.GET_3,
            listOf(str, intType) to ArgShape.GET_2,
            listOf(str) to ArgShape.GET_1
        )
        return specs.mapNotNull { (paramTypes, shape) ->
            methods.firstOrNull { method ->
                method.name == "getPrimaryClip" && method.parameterTypes.toList() == paramTypes
            }?.let { Overload(it, shape) }
        }
    }

    private enum class ArgShape {
        LISTENER_5,
        LISTENER_4,
        LISTENER_3,
        LISTENER_2,
        GET_4,
        GET_3,
        GET_2,
        GET_1
    }

    private class Overload(
        private val method: Method,
        private val shape: ArgShape
    ) {
        fun invokeListener(proxy: Any, listener: Any, pkg: String, userId: Int, deviceId: Int) {
            when (shape) {
                ArgShape.LISTENER_5 -> method.invoke(proxy, listener, pkg, null, userId, deviceId)
                ArgShape.LISTENER_4 -> method.invoke(proxy, listener, pkg, null, userId)
                ArgShape.LISTENER_3 -> method.invoke(proxy, listener, pkg, userId)
                ArgShape.LISTENER_2 -> method.invoke(proxy, listener, pkg)
                else -> error("Unexpected listener shape $shape")
            }
        }

        fun invokeGet(proxy: Any, pkg: String, userId: Int, deviceId: Int): Any? =
            when (shape) {
                ArgShape.GET_4 -> method.invoke(proxy, pkg, null, userId, deviceId)
                ArgShape.GET_3 -> method.invoke(proxy, pkg, null, userId)
                ArgShape.GET_2 -> method.invoke(proxy, pkg, userId)
                ArgShape.GET_1 -> method.invoke(proxy, pkg)
                else -> error("Unexpected get shape $shape")
            }
    }

    companion object {
        fun defaultPackagesForUid(uid: Int): List<String> =
            if (uid == 0) {
                listOf("android", "com.android.shell")
            } else {
                listOf("com.android.shell")
            }

        fun createSystemBridge(): ReflectiveClipboardBridge {
            val serviceManager = Class.forName("android.os.ServiceManager")
            val getService = serviceManager.getMethod("getService", String::class.java)
            val rawBinder = getService.invoke(null, "clipboard") as? IBinder
                ?: throw IllegalStateException("System clipboard binder is unavailable")
            val interfaceClass = Class.forName("android.content.IClipboard")
            val stubClass = Class.forName("android.content.IClipboard\$Stub")
            val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
            val proxy = asInterface.invoke(null, rawBinder)
                ?: throw IllegalStateException("IClipboard.Stub.asInterface returned null")
            return ReflectiveClipboardBridge(
                clipboardProxy = proxy,
                interfaceClass = interfaceClass
            )
        }
    }
}
