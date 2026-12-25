package com.clipbridge.app.service

import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.clipbridge.app.clipboard.ClipboardUserService
import com.clipbridge.app.clipboard.ClipboardWriter
import com.clipbridge.app.clipboard.ClipBridgeIntentActions
import com.clipbridge.app.clipboard.ShizukuClipboardEngine
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.DiagnosticLog
import com.clipbridge.app.core.EchoSuppressor
import com.clipbridge.app.core.PairingPayload
import com.clipbridge.app.core.ProtocolConstants
import com.clipbridge.app.core.ProtocolViolationException
import com.clipbridge.app.data.HistoryDatabase
import com.clipbridge.app.data.HistoryRepository
import com.clipbridge.app.data.LocalMediaStore
import com.clipbridge.app.data.SecurePrefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * UI-observable snapshot of [ClipBridgeService] status for Task 9 Compose screens.
 */
data class ServiceUiState(
    val connectionStatus: ConnectionStatus = ConnectionStatus.TailscaleOff,
    val statusDetail: String = AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF,
    val shizukuActive: Boolean = false,
    val shizukuStatus: String = ShizukuClipboardEngine.STATUS_SHIZUKU_STOPPED,
    val isPaused: Boolean = false,
    val isPaired: Boolean = false,
    val tailscaleUp: Boolean = false,
    val autoSendScreenshots: Boolean = true
)

/**
 * Process-local state holder publishing live [ServiceUiState] updates to Compose UI.
 */
object ClipBridgeStateHolder {
    private val _state = MutableStateFlow(ServiceUiState())
    val state: StateFlow<ServiceUiState> = _state.asStateFlow()

    internal fun update(transform: (ServiceUiState) -> ServiceUiState) {
        _state.update(transform)
    }

    internal fun resetForTest() {
        _state.value = ServiceUiState()
    }
}

/**
 * Persistent Android `specialUse` foreground service coordinating:
 * - OkHttp WebSocket client over Tailscale (`pingInterval = 25s`) with challenge/HMAC auth
 * - Automatic reconnect with `1, 2, 5, 10, 30` s backoff and immediate `NetworkCallback` wakeup
 * - Tailscale `100.64.0.0/10` detection (`TailscaleOff` vs `Laptop unreachable`)
 * - Shizuku background clipboard capture and `ClipboardWriter` live writes + fallback notification
 * - Pause/resume, Share/Tile manual send, History pin/delete/clear/re-push, and pairing reload
 */
class ClipBridgeService : Service() {
    private val serviceJob = SupervisorJob()
    private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (::log.isInitialized) {
            log.error("Unhandled service coroutine error: ${throwable.message ?: throwable.javaClass.simpleName}")
        }
    }
    private val serviceScope = CoroutineScope(serviceJob + Dispatchers.IO + coroutineExceptionHandler)
    private val isDestroying = AtomicBoolean(false)
    private val reconnectSignal = Channel<Unit>(Channel.CONFLATED)

    private lateinit var log: DiagnosticLog
    private lateinit var securePrefs: SecurePrefs
    private lateinit var historyDatabase: HistoryDatabase
    private lateinit var mediaStore: LocalMediaStore
    private lateinit var historyRepository: HistoryRepository
    private lateinit var echoSuppressor: EchoSuppressor
    private lateinit var notificationHelper: NotificationHelper
    private lateinit var clipboardWriter: ClipboardWriter
    private lateinit var shizukuEngine: ShizukuClipboardEngine
    private lateinit var okHttpClient: OkHttpClient
    private lateinit var mediaHttpClient: MediaHttpClient
    private lateinit var screenshotWatcher: ScreenshotWatcher

    private var connectivityManager: ConnectivityManager? = null
    private var networkCallbackRegistered = false
    private var lastKnownNetwork: Network? = null
    @Volatile
    private var lastKnownWifiNetwork: Network? = null
    @Volatile
    private var lastVpnTransportMask: Int = 0
    @Volatile
    private var lastNonVpnTransportMask: Int = 0
    @Volatile
    private var lastTunLinkSignature: String? = null
    @Volatile
    private var lastTailscaleIp: String? = null

    private val coordinatorGate = Any()

    @Volatile
    private var pairingPayload: PairingPayload? = null

    @Volatile
    private var coordinator: AndroidSyncCoordinator? = null

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var activeSessionClosed: CompletableDeferred<Unit>? = null

    @Volatile
    private var activeInboundChannel: Channel<String>? = null

    private var connectionLoopJob: Job? = null
    private var pruneLoopJob: Job? = null
    private var pendingUploadFlushJob: Job? = null
    private val mediaUploadMutex = Mutex()

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val currentTsIp = TailscaleDetector.getLocalTailscaleIpv4()
            val tailscaleNow = currentTsIp != null
            val previousTsIp = lastTailscaleIp
            lastTailscaleIp = currentTsIp
            val networkChanged = lastKnownNetwork != null && lastKnownNetwork != network
            val tsIpChanged = previousTsIp != null && currentTsIp != null && previousTsIp != currentTsIp
            lastKnownNetwork = network
            updateTailscaleState(tailscaleNow)

            val caps = try {
                connectivityManager?.getNetworkCapabilities(network)
            } catch (_: Exception) {
                null
            }
            val transportMask = transportMaskFor(caps)
            val isVpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            val transportChanged = if (isVpn) {
                val prev = lastVpnTransportMask
                if (transportMask != 0) lastVpnTransportMask = transportMask
                prev != 0 && transportMask != 0 && prev != transportMask
            } else {
                if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true) {
                    lastKnownWifiNetwork = network
                }
                val prev = lastNonVpnTransportMask
                if (transportMask != 0) lastNonVpnTransportMask = transportMask
                prev != 0 && transportMask != 0 && prev != transportMask
            }

            if (networkChanged || tsIpChanged || transportChanged) {
                refreshSocketsForRouteChange("Network route changed", tailscaleNow)
            } else if (tailscaleNow || coordinator?.isAuthenticated != true) {
                log.info("Network available (tailscaleUp=$tailscaleNow); waking reconnect loop")
                triggerReconnect()
            }
        }

        override fun onLost(network: Network) {
            if (lastKnownNetwork == network) {
                lastKnownNetwork = null
            }
            val wifiDropped = lastKnownWifiNetwork == network
            if (wifiDropped) {
                lastKnownWifiNetwork = null
            }
            val currentTsIp = TailscaleDetector.getLocalTailscaleIpv4()
            val tailscaleNow = currentTsIp != null
            lastTailscaleIp = currentTsIp
            updateTailscaleState(tailscaleNow)
            if (!tailscaleNow) {
                lastVpnTransportMask = 0
                lastTunLinkSignature = null
                refreshSocketsForRouteChange("Tailscale interface lost", tailscaleNow = false)
            } else if (wifiDropped) {
                refreshSocketsForRouteChange("Wi-Fi dropped while roaming", tailscaleNow = true)
            } else if (coordinator?.isAuthenticated != true) {
                log.info("Network lost (tailscaleUp=true); waking reconnect loop")
                triggerReconnect()
            }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val wasTailscaleUp = ClipBridgeStateHolder.state.value.tailscaleUp
            val currentTsIp = TailscaleDetector.getLocalTailscaleIpv4()
            val tailscaleNow = currentTsIp != null
            val previousTsIp = lastTailscaleIp
            lastTailscaleIp = currentTsIp
            updateTailscaleState(tailscaleNow)

            val isVpn = networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val currentMask = transportMaskFor(networkCapabilities)
            var vpnTransportChanged = false
            if (isVpn) {
                val prev = lastVpnTransportMask
                if (currentMask != 0) {
                    lastVpnTransportMask = currentMask
                }
                vpnTransportChanged = prev != 0 && currentMask != 0 && prev != currentMask
            } else if (networkCapabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                lastKnownWifiNetwork = network
            }

            if (!tailscaleNow && wasTailscaleUp) {
                lastVpnTransportMask = 0
                lastTunLinkSignature = null
                refreshSocketsForRouteChange("Tailscale interface dropped", tailscaleNow = false)
            } else if (previousTsIp != null && currentTsIp != null && previousTsIp != currentTsIp) {
                refreshSocketsForRouteChange("Tailscale IP changed", tailscaleNow)
            } else if (vpnTransportChanged) {
                refreshSocketsForRouteChange("Tailscale underlying transport changed", tailscaleNow)
            } else if (tailscaleNow != wasTailscaleUp || coordinator?.isAuthenticated != true) {
                log.info("Network capabilities changed (tailscaleUp=$tailscaleNow); waking reconnect loop")
                triggerReconnect()
            }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            val iface = linkProperties.interfaceName ?: return
            if (!iface.startsWith("tun")) {
                return
            }
            val currentTsIp = TailscaleDetector.getLocalTailscaleIpv4()
            val tailscaleNow = currentTsIp != null
            val signature = linkProperties.linkAddresses
                .map { it.toString() }
                .sorted()
                .joinToString(",") + "|" + linkProperties.routes
                .map { it.destination.toString() }
                .sorted()
                .joinToString(",")
            val previousSig = lastTunLinkSignature
            lastTunLinkSignature = signature
            if (previousSig != null && previousSig != signature) {
                refreshSocketsForRouteChange("Tailscale link routes changed", tailscaleNow)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        log = DiagnosticLog(File(filesDir, "clipbridge.log"))
        securePrefs = SecurePrefs(this)
        historyDatabase = HistoryDatabase.getInstance(this)
        mediaStore = LocalMediaStore.getInstance(this)
        historyRepository = HistoryRepository(historyDatabase, mediaStore)
        echoSuppressor = EchoSuppressor(clockMs = System::currentTimeMillis)
        notificationHelper = NotificationHelper(this)
        notificationHelper.createChannels()

        CopyFallbackStore.setBeforeWriteHook { hash -> echoSuppressor.recordRemoteWrite(hash) }

        clipboardWriter = ClipboardWriter(
            context = this,
            echoSuppressor = echoSuppressor,
            log = log,
            onFallbackCopyNeeded = { text -> notificationHelper.showCopyFallbackNotification(text) }
        )

        shizukuEngine = ShizukuClipboardEngine(
            context = this,
            log = log,
            onNotice = { code, message ->
                when (code) {
                    ClipboardUserService.NOTICE_TOO_LARGE -> {
                        notificationHelper.showSkippedTooLargeNotification(
                            message.ifBlank { AndroidSyncCoordinator.NOTICE_TOO_LARGE_TEXT }
                        )
                    }

                    ClipboardUserService.NOTICE_IMAGE_READ_FAILED -> {
                        com.clipbridge.app.clipboard.PendingClipboardImageBridge.hasPendingBlockedCopy = true
                        notificationHelper.showSendCopiedImageNotification()
                    }
                }
            }
        )

        okHttpClient = OkHttpClient.Builder()
            .pingInterval(15_000L, TimeUnit.MILLISECONDS)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(0L, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()

        mediaHttpClient = MediaHttpClient(
            baseClient = okHttpClient,
            clockMs = System::currentTimeMillis,
            log = log
        )

        screenshotWatcher = ScreenshotWatcher(
            context = this,
            scope = serviceScope,
            log = log,
            onScreenshotCaptured = { prepared ->
                handleCapturedImage(
                    prepared = prepared,
                    requireAutoScreenshots = true,
                    sourceLabel = "screenshot"
                )
            }
        )

        val initialTailscale = TailscaleDetector.hasTailscaleInterface()
        val initialPaused = securePrefs.isPaused
        val initialAutoScreenshots = securePrefs.autoSendScreenshots
        val initialPayload = securePrefs.getPairingPayload()
        pairingPayload = initialPayload
        val initialStatus = when {
            initialPaused -> ConnectionStatus.Paused
            !initialTailscale -> ConnectionStatus.TailscaleOff
            else -> ConnectionStatus.Reconnecting
        }
        val initialDetail = when (initialStatus) {
            ConnectionStatus.Paused -> AndroidSyncCoordinator.DETAIL_PAUSED
            ConnectionStatus.TailscaleOff -> AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF
            else -> AndroidSyncCoordinator.DETAIL_LAPTOP_UNREACHABLE
        }

        updateUiStateAndNotify {
            it.copy(
                connectionStatus = initialStatus,
                statusDetail = initialDetail,
                isPaused = initialPaused,
                isPaired = initialPayload != null,
                tailscaleUp = initialTailscale,
                autoSendScreenshots = initialAutoScreenshots
            )
        }

        // Must enter foreground immediately (within 5 s) on service creation.
        ensureForeground()

        rebuildCoordinator(initialPayload, initialPaused)
        registerNetworkCallback()
        updateScreenshotWatcherState()

        shizukuEngine.start(
            onTextCaptured = { text ->
                serviceScope.launch {
                    coordinator?.handleLocalClipboardText(text, forcePushFromHistory = false)
                }
            },
            onStatusChanged = { active, message ->
                updateUiStateAndNotify {
                    it.copy(shizukuActive = active, shizukuStatus = message)
                }
            },
            onImageCaptured = { prepared ->
                serviceScope.launch(Dispatchers.IO) {
                    handleCapturedImage(
                        prepared = prepared,
                        requireAutoScreenshots = false,
                        sourceLabel = "copied image"
                    )
                }
            }
        )

        pruneLoopJob = serviceScope.launch {
            while (isActive && !isDestroying.get()) {
                try {
                    val pruned = historyRepository.pruneRetention(System.currentTimeMillis())
                    if (pruned > 0) {
                        log.info("Pruned $pruned expired/excess history item(s)")
                    }
                } catch (ex: Exception) {
                    log.warn("Retention pruning failed: ${ex.message ?: ex.javaClass.simpleName}")
                }
                delay(PRUNE_INTERVAL_MS)
            }
        }

        connectionLoopJob = serviceScope.launch {
            runConnectionLoop()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always satisfy foreground contract even for quick actions (ACTION_SEND_MANUAL, ACTION_PAUSE_TOGGLE).
        ensureForeground()

        when (intent?.action) {
            null, ACTION_START -> {
                if (::shizukuEngine.isInitialized) shizukuEngine.recheckAndBind()
                if (::screenshotWatcher.isInitialized) updateScreenshotWatcherState()
                triggerReconnect()
            }

            ACTION_PAUSE_TOGGLE -> {
                serviceScope.launch {
                    val nextPaused = !securePrefs.isPaused
                    securePrefs.isPaused = nextPaused
                    val activeCoordinator = synchronized(coordinatorGate) { coordinator }
                    if (activeCoordinator != null) {
                        activeCoordinator.setPaused(nextPaused)
                        updateUiStateAndNotify { it.copy(isPaused = nextPaused) }
                    } else {
                        val tailscaleUp = TailscaleDetector.hasTailscaleInterface()
                        val status = when {
                            nextPaused -> ConnectionStatus.Paused
                            !tailscaleUp -> ConnectionStatus.TailscaleOff
                            else -> ConnectionStatus.Reconnecting
                        }
                        val detail = when (status) {
                            ConnectionStatus.Paused -> AndroidSyncCoordinator.DETAIL_PAUSED
                            ConnectionStatus.TailscaleOff -> AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF
                            else -> AndroidSyncCoordinator.DETAIL_LAPTOP_UNREACHABLE
                        }
                        updateUiStateAndNotify {
                            it.copy(
                                isPaused = nextPaused,
                                connectionStatus = status,
                                statusDetail = detail,
                                tailscaleUp = tailscaleUp
                            )
                        }
                    }
                }
            }

            ACTION_SEND_MANUAL -> {
                val text = intent.getStringExtra(EXTRA_TEXT)
                if (!text.isNullOrEmpty()) {
                    serviceScope.launch {
                        coordinator?.handleLocalClipboardText(text, forcePushFromHistory = false)
                    }
                }
            }

            ACTION_SEND_IMAGE -> {
                val mediaId = intent.getStringExtra(ClipBridgeIntentActions.EXTRA_MEDIA_ID)
                val mimeType = intent.getStringExtra(ClipBridgeIntentActions.EXTRA_MIME_TYPE) ?: "image/png"
                val hash = intent.getStringExtra(ClipBridgeIntentActions.EXTRA_MEDIA_HASH).orEmpty()
                val width = intent.getIntExtra(ClipBridgeIntentActions.EXTRA_IMAGE_WIDTH, 0)
                val height = intent.getIntExtra(ClipBridgeIntentActions.EXTRA_IMAGE_HEIGHT, 0)
                val forcePush = intent.getBooleanExtra(ClipBridgeIntentActions.EXTRA_FORCE_PUSH, true)
                if (!mediaId.isNullOrBlank()) {
                    com.clipbridge.app.clipboard.PendingClipboardImageBridge.hasPendingBlockedCopy = false
                    notificationHelper.cancelSendCopiedImageNotification()
                    serviceScope.launch {
                        val file = mediaStore.getFile(mediaId) ?: return@launch
                        val resolvedHash = hash.ifBlank {
                            mediaStore.readBytes(mediaId)?.let { LocalMediaStore.sha256Hex(it) }.orEmpty()
                        }
                        if (resolvedHash.isBlank()) return@launch
                        coordinator?.handleLocalImage(
                            mediaId = mediaId,
                            mimeType = mimeType,
                            byteSize = file.length(),
                            width = width,
                            height = height,
                            sha256Hex = resolvedHash,
                            forcePushFromHistory = forcePush
                        )
                    }
                }
            }

            ACTION_SET_AUTO_SCREENSHOTS -> {
                val enabled = intent.getBooleanExtra(EXTRA_AUTO_SCREENSHOTS_ENABLED, true)
                securePrefs.autoSendScreenshots = enabled
                updateUiStateAndNotify { it.copy(autoSendScreenshots = enabled) }
                if (::screenshotWatcher.isInitialized) {
                    updateScreenshotWatcherState()
                }
            }

            ACTION_PUSH_HISTORY_ITEM -> {
                val itemId = intent.getStringExtra(EXTRA_ITEM_ID)
                val fallbackText = intent.getStringExtra(EXTRA_TEXT)
                if (!itemId.isNullOrBlank() || !fallbackText.isNullOrEmpty()) {
                    serviceScope.launch {
                        val entity = if (!itemId.isNullOrBlank()) {
                            historyDatabase.historyDao().getById(itemId)?.takeIf { !it.isDeleted }
                        } else {
                            null
                        }
                        if (entity != null && entity.contentType == ContentType.IMAGE.wireName) {
                            val mediaId = entity.mediaId ?: return@launch
                            var file = mediaStore.getFile(mediaId)
                            if (file == null) {
                                val payload = pairingPayload
                                if (payload != null) {
                                    val downloaded = mediaHttpClient.downloadMedia(
                                        payload = payload,
                                        phoneDeviceId = securePrefs.getOrCreatePhoneDeviceId(),
                                        mediaId = mediaId
                                    )
                                    if (downloaded != null) {
                                        file = try {
                                            mediaStore.save(
                                                mediaId = mediaId,
                                                mimeType = downloaded.mimeType,
                                                bytes = downloaded.bytes,
                                                expectedHash = entity.contentHash.ifBlank { null }
                                            ).first
                                        } catch (ex: Exception) {
                                            log.warn("Failed saving downloaded history image '$mediaId': ${ex.message}")
                                            null
                                        }
                                    }
                                }
                            }
                            if (file != null) {
                                clipboardWriter.writeLiveImage(
                                    file = file,
                                    mimeType = entity.mimeType ?: "image/png",
                                    hash = entity.contentHash
                                )
                                coordinator?.handleLocalImage(
                                    mediaId = mediaId,
                                    mimeType = entity.mimeType ?: "image/png",
                                    byteSize = file.length(),
                                    width = entity.width,
                                    height = entity.height,
                                    sha256Hex = entity.contentHash,
                                    forcePushFromHistory = true
                                )
                            }
                            return@launch
                        }

                        val text = entity?.text ?: fallbackText
                        if (!text.isNullOrEmpty()) {
                            val classified = com.clipbridge.app.core.TextClassifier.classify(text)
                            if (classified.kind == com.clipbridge.app.core.ClassifyResultKind.ACCEPT) {
                                clipboardWriter.writeLiveText(classified.normalizedText, classified.contentHash)
                            }
                            coordinator?.handleLocalClipboardText(text, forcePushFromHistory = true)
                        }
                    }
                }
            }

            ACTION_PIN -> {
                val id = intent.getStringExtra(EXTRA_ITEM_ID)
                val pinned = intent.getBooleanExtra(EXTRA_IS_PINNED, false)
                if (!id.isNullOrBlank()) {
                    serviceScope.launch {
                        val activeCoordinator = synchronized(coordinatorGate) { coordinator }
                        if (activeCoordinator != null) {
                            activeCoordinator.pinItem(id, pinned)
                        } else {
                            historyRepository.setPinned(id, pinned, System.currentTimeMillis())
                        }
                    }
                }
            }

            ACTION_DELETE -> {
                val id = intent.getStringExtra(EXTRA_ITEM_ID)
                if (!id.isNullOrBlank()) {
                    serviceScope.launch {
                        val activeCoordinator = synchronized(coordinatorGate) { coordinator }
                        if (activeCoordinator != null) {
                            activeCoordinator.deleteItem(id)
                        } else {
                            historyRepository.deleteItem(id, System.currentTimeMillis())
                        }
                    }
                }
            }

            ACTION_CLEAR_UNPINNED -> {
                serviceScope.launch {
                    val activeCoordinator = synchronized(coordinatorGate) { coordinator }
                    if (activeCoordinator != null) {
                        activeCoordinator.clearUnpinned()
                    } else {
                        historyRepository.applyClearUnpinned(
                            System.currentTimeMillis(),
                            securePrefs.getOrCreatePhoneDeviceId()
                        )
                    }
                }
            }

            ACTION_RECONNECT_NOW -> {
                if (::shizukuEngine.isInitialized) shizukuEngine.recheckAndBind()
                serviceScope.launch {
                    closeActiveWebSocket(NORMAL_CLOSE_CODE, "Manual reconnect")
                    triggerReconnect()
                }
            }

            ACTION_RELOAD_PAIRING -> {
                serviceScope.launch {
                    closeActiveWebSocket(NORMAL_CLOSE_CODE, "Pairing reloaded")
                    val reloaded = securePrefs.getPairingPayload()
                    pairingPayload = reloaded
                    val paused = securePrefs.isPaused
                    rebuildCoordinator(reloaded, paused)
                    val tailscaleUp = TailscaleDetector.hasTailscaleInterface()
                    updateUiStateAndNotify {
                        it.copy(
                            isPaired = reloaded != null,
                            isPaused = paused,
                            tailscaleUp = tailscaleUp
                        )
                    }
                    triggerReconnect()
                }
            }
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isDestroying.set(true)
        synchronized(coordinatorGate) {
            coordinator?.detach()
        }
        connectionLoopJob?.cancel()
        pruneLoopJob?.cancel()
        pendingUploadFlushJob?.cancel()
        closeActiveWebSocket(NORMAL_CLOSE_CODE, "Service destroyed")
        unregisterNetworkCallback()
        try {
            shizukuEngine.stop()
        } catch (_: Exception) {
        }
        try {
            if (::screenshotWatcher.isInitialized) screenshotWatcher.stop()
        } catch (_: Exception) {
        }
        try {
            clipboardWriter.unregister()
        } catch (_: Exception) {
        }
        CopyFallbackStore.setBeforeWriteHook(null)
        // Shared process-wide Room singleton remains open for the UI; just cancel service coroutines.
        serviceScope.cancel()
        try {
            okHttpClient.dispatcher.cancelAll()
            okHttpClient.dispatcher.executorService.shutdown()
            okHttpClient.connectionPool.evictAll()
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun ensureForeground() {
        val notification = notificationHelper.buildStatusNotification(ClipBridgeStateHolder.state.value)
        ServiceCompat.startForeground(
            this,
            NotificationHelper.NOTIFICATION_ID_STATUS,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
    }

    private fun rebuildCoordinator(payload: PairingPayload?, paused: Boolean) {
        val previous: AndroidSyncCoordinator?
        var created: AndroidSyncCoordinator? = null
        if (payload != null) {
            val phoneDeviceId = securePrefs.getOrCreatePhoneDeviceId()
            val deviceName = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android" }
            created = AndroidSyncCoordinator(
                localDeviceId = phoneDeviceId,
                deviceName = deviceName,
                expectedPeerDeviceId = payload.laptopDeviceId,
                pairingSecretBase64 = payload.pairingSecret,
                historyRepository = historyRepository,
                echoSuppressor = echoSuppressor,
                clockMs = System::currentTimeMillis,
                log = log,
                onRemoteClipboardApply = { normalizedText, hash ->
                    if (isCurrentCoordinator(created)) {
                        clipboardWriter.writeLiveText(normalizedText, hash)
                    }
                },
                onRemoteImageReceived = { item, shouldWriteClipboard, onReadyToAck ->
                    serviceScope.launch {
                        val mediaId = item.mediaId ?: return@launch
                        val activePayload = pairingPayload ?: return@launch
                        var file = mediaStore.getFile(mediaId)
                        if (file == null) {
                            val downloaded = mediaHttpClient.downloadMedia(
                                payload = activePayload,
                                phoneDeviceId = phoneDeviceId,
                                mediaId = mediaId
                            ) ?: return@launch
                            file = try {
                                mediaStore.save(
                                    mediaId = mediaId,
                                    mimeType = downloaded.mimeType,
                                    bytes = downloaded.bytes,
                                    expectedHash = item.contentHash.ifBlank { null }
                                ).first
                            } catch (ex: Exception) {
                                log.warn("Rejected downloaded image '$mediaId': ${ex.message ?: ex.javaClass.simpleName}")
                                return@launch
                            }
                        }
                        if (isCurrentCoordinator(created) && shouldWriteClipboard) {
                            clipboardWriter.writeLiveImage(
                                file = file,
                                mimeType = item.mimeType ?: "image/png",
                                hash = item.contentHash
                            )
                        }
                        if (isCurrentCoordinator(created)) {
                            onReadyToAck()
                        }
                    }
                },
                onHistoryBatchImageReceived = { item ->
                    val mediaId = item.mediaId ?: return@AndroidSyncCoordinator
                    if (mediaStore.getFile(mediaId) != null) return@AndroidSyncCoordinator
                    serviceScope.launch {
                        val activePayload = pairingPayload ?: return@launch
                        if (mediaStore.getFile(mediaId) != null) return@launch
                        val downloaded = mediaHttpClient.downloadMedia(
                            payload = activePayload,
                            phoneDeviceId = phoneDeviceId,
                            mediaId = mediaId
                        ) ?: return@launch
                        try {
                            mediaStore.save(
                                mediaId = mediaId,
                                mimeType = downloaded.mimeType,
                                bytes = downloaded.bytes,
                                expectedHash = item.contentHash.ifBlank { null }
                            )
                        } catch (ex: Exception) {
                            log.warn("Rejected lazy history image '$mediaId': ${ex.message ?: ex.javaClass.simpleName}")
                        }
                    }
                },
                onMediaUploadRequested = { item, onUploaded ->
                    serviceScope.launch {
                        val mediaId = item.mediaId ?: run {
                            onUploaded(false)
                            return@launch
                        }
                        val activePayload = pairingPayload ?: run {
                            onUploaded(false)
                            return@launch
                        }
                        val bytes = mediaStore.readBytes(mediaId) ?: run {
                            onUploaded(false)
                            return@launch
                        }
                        val uploaded = mediaUploadMutex.withLock {
                            if (isDestroying.get() || !isCurrentCoordinator(created)) {
                                false
                            } else {
                                mediaHttpClient.uploadMedia(
                                    payload = activePayload,
                                    phoneDeviceId = phoneDeviceId,
                                    mediaId = mediaId,
                                    mimeType = item.mimeType ?: "image/png",
                                    bytes = bytes,
                                    sha256Hex = item.contentHash
                                )
                            }
                        }
                        if (uploaded) {
                            created?.onMediaUploadCompleted(mediaId)
                        }
                        onUploaded(uploaded)
                    }
                },
                mediaFileExists = { id -> mediaStore.getFile(id) != null },
                deleteLocalMedia = { id -> mediaStore.delete(id) },
                onPendingMediaUploadsAvailable = {
                    created?.let { launchPendingUploadFlush(it) }
                },
                onTooLargeSkipped = { message ->
                    if (isCurrentCoordinator(created)) {
                        notificationHelper.showSkippedTooLargeNotification(message)
                    }
                },
                onStatusChanged = { status, detail ->
                    if (isCurrentCoordinator(created)) {
                        updateUiStateAndNotify {
                            it.copy(
                                connectionStatus = status,
                                statusDetail = detail,
                                isPaused = status == ConnectionStatus.Paused || securePrefs.isPaused
                            )
                        }
                    }
                },
                initialPaused = paused
            )
        }
        synchronized(coordinatorGate) {
            previous = coordinator
            coordinator = created
        }
        previous?.detach()
    }

    private fun launchPendingUploadFlush(targetCoordinator: AndroidSyncCoordinator) {
        pendingUploadFlushJob?.cancel()
        pendingUploadFlushJob = serviceScope.launch {
            val activePayload = pairingPayload ?: return@launch
            val phoneDeviceId = securePrefs.getOrCreatePhoneDeviceId()
            val pendingIds = historyRepository.getPendingUploadMediaIds()
            if (pendingIds.isEmpty()) {
                return@launch
            }

            val itemsByOrder = pendingIds.mapNotNull { mediaId ->
                val item = historyRepository.getActiveByMediaId(mediaId)
                if (item == null) {
                    targetCoordinator.onMediaUploadCompleted(mediaId)
                    null
                } else {
                    mediaId to item
                }
            }.sortedBy { it.second.seq }

            for ((mediaId, item) in itemsByOrder) {
                if (isDestroying.get() ||
                    !isCurrentCoordinator(targetCoordinator) ||
                    !targetCoordinator.isAuthenticated
                ) {
                    return@launch
                }

                val uploadedOrSkipped = mediaUploadMutex.withLock {
                    if (isDestroying.get() ||
                        !isCurrentCoordinator(targetCoordinator) ||
                        !targetCoordinator.isAuthenticated
                    ) {
                        return@withLock false
                    }
                    if (!historyRepository.isMediaPendingUpload(mediaId)) {
                        targetCoordinator.resumeCatchUpAfterPendingUpload()
                        return@withLock true
                    }
                    val bytes = mediaStore.readBytes(mediaId)
                    if (bytes == null) {
                        log.warn("Missing local media file for pending upload '$mediaId'; clearing pending flag.")
                        targetCoordinator.onMediaUploadCompleted(mediaId)
                        targetCoordinator.resumeCatchUpAfterPendingUpload()
                        return@withLock true
                    }
                    val uploaded = mediaHttpClient.uploadMedia(
                        payload = activePayload,
                        phoneDeviceId = phoneDeviceId,
                        mediaId = mediaId,
                        mimeType = item.mimeType ?: "image/png",
                        bytes = bytes,
                        sha256Hex = item.contentHash
                    )
                    if (!uploaded) {
                        return@withLock false
                    }
                    targetCoordinator.onMediaUploadCompleted(mediaId)
                    targetCoordinator.resumeCatchUpAfterPendingUpload()
                    true
                }

                if (!uploadedOrSkipped) {
                    log.warn("Pending media upload halted at '$mediaId'; will retry on next reconnect.")
                    return@launch
                }
            }
        }
    }

    private fun isCurrentCoordinator(candidate: AndroidSyncCoordinator?): Boolean {
        if (candidate == null || isDestroying.get()) {
            return false
        }
        return synchronized(coordinatorGate) { coordinator === candidate }
    }

    private suspend fun runConnectionLoop() {
        var backoffIndex = 0
        while (!isDestroying.get()) {
            // Drain any stale wakeup signal before inspecting state.
            reconnectSignal.tryReceive()

            val payload = pairingPayload
            val activeCoordinator = synchronized(coordinatorGate) { coordinator }
            if (payload == null || activeCoordinator == null) {
                val tailscaleUp = TailscaleDetector.hasTailscaleInterface()
                updateTailscaleState(tailscaleUp)
                activeCoordinator?.setConnectionStatus(
                    if (tailscaleUp) ConnectionStatus.Reconnecting else ConnectionStatus.TailscaleOff,
                    if (tailscaleUp) AndroidSyncCoordinator.DETAIL_LAPTOP_UNREACHABLE else AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF
                )
                waitForWakeupOrDelay(ProtocolConstants.RECONNECT_BACKOFF_MS.last())
                backoffIndex = 0
                continue
            }

            val tailscaleUp = TailscaleDetector.hasTailscaleInterface()
            updateTailscaleState(tailscaleUp)
            if (!tailscaleUp) {
                activeCoordinator.setConnectionStatus(
                    ConnectionStatus.TailscaleOff,
                    AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF
                )
                backoffIndex = 0
                // 30 s safety net; NetworkCallback wakes reconnectSignal immediately when Tailscale comes up.
                waitForWakeupOrDelay(ProtocolConstants.RECONNECT_BACKOFF_MS.last())
                continue
            }

            if (!isAllowedDialHost(payload.host)) {
                log.warn("Refusing cleartext ws:// dial to non-Tailscale host '${payload.host}'.")
                activeCoordinator.setConnectionStatus(
                    ConnectionStatus.TailscaleOff,
                    AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF
                )
                backoffIndex = 0
                waitForWakeupOrDelay(ProtocolConstants.RECONNECT_BACKOFF_MS.last())
                continue
            }

            activeCoordinator.setConnectionStatus(
                ConnectionStatus.Reconnecting,
                AndroidSyncCoordinator.DETAIL_LAPTOP_UNREACHABLE
            )

            val sessionCompletedQuickly = connectOnceAndAwaitClose(payload, activeCoordinator)
            if (isDestroying.get()) {
                break
            }

            val wasAuthenticated = sessionCompletedQuickly
            val delayMs = if (wasAuthenticated) {
                backoffIndex = 0
                ProtocolConstants.RECONNECT_BACKOFF_MS.first()
            } else {
                val idx = minOf(backoffIndex, ProtocolConstants.RECONNECT_BACKOFF_MS.lastIndex)
                backoffIndex = minOf(backoffIndex + 1, ProtocolConstants.RECONNECT_BACKOFF_MS.lastIndex)
                ProtocolConstants.RECONNECT_BACKOFF_MS[idx]
            }

            val interrupted = waitForWakeupOrDelay(delayMs)
            if (interrupted) {
                backoffIndex = 0
            }
        }
    }

    /**
     * Opens a single WebSocket session, processes inbound frames sequentially on `serviceScope`,
     * and suspends until the socket closes or fails. Returns `true` if the session authenticated.
     */
    private suspend fun connectOnceAndAwaitClose(
        payload: PairingPayload,
        activeCoordinator: AndroidSyncCoordinator
    ): Boolean {
        if (!isAllowedDialHost(payload.host)) {
            log.warn("Blocked cleartext ws:// connection to non-Tailscale host '${payload.host}'.")
            activeCoordinator.setConnectionStatus(
                ConnectionStatus.TailscaleOff,
                AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF
            )
            return false
        }
        val url = "ws://${payload.host}:${payload.port}/ws"
        val request = try {
            Request.Builder().url(url).build()
        } catch (ex: Exception) {
            log.warn("Invalid WebSocket URL '$url': ${ex.message ?: ex.javaClass.simpleName}")
            return false
        }

        val closed = CompletableDeferred<Unit>()
        val inboundQueue = Channel<String>(capacity = Channel.UNLIMITED)
        val authenticatedThisSession = AtomicBoolean(false)
        // Hold the socket in an AtomicReference initialized before newWebSocket() so onOpen()
        // never observes an uninitialized sender even on instantaneous connects.
        val socketRef = AtomicReference<WebSocket?>(null)
        val sender: (String) -> Boolean = { json -> socketRef.get()?.send(json) ?: false }

        val processorJob = serviceScope.launch {
            for (rawFrame in inboundQueue) {
                if (isDestroying.get() || !isCurrentCoordinator(activeCoordinator)) {
                    break
                }
                try {
                    activeCoordinator.handleIncomingMessage(rawFrame, sender)
                    if (isCurrentCoordinator(activeCoordinator) && activeCoordinator.isAuthenticated) {
                        authenticatedThisSession.set(true)
                    }
                } catch (ex: ProtocolViolationException) {
                    log.warn("Protocol violation (${ex.closeCode}): ${ex.message}")
                    try {
                        socketRef.get()?.close(ex.closeCode, ex.message?.take(120) ?: "Protocol violation")
                    } catch (_: Exception) {
                    }
                    break
                } catch (ex: Exception) {
                    log.error("Error processing inbound sync frame: ${ex.message ?: ex.javaClass.simpleName}")
                    try {
                        socketRef.get()?.close(NORMAL_CLOSE_CODE, "Processing error")
                    } catch (_: Exception) {
                    }
                    break
                }
            }
        }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                socketRef.compareAndSet(null, webSocket)
                log.info("WebSocket connected to $url")
                activeCoordinator.onSessionOpened(sender)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (inboundQueue.trySend(text).isFailure) {
                    log.warn("Dropped inbound frame because queue is closed")
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                log.info("WebSocket closed ($code): $reason")
                finishSession()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                log.warn("WebSocket failure: ${t.message ?: t.javaClass.simpleName}")
                finishSession()
            }

            private fun finishSession() {
                inboundQueue.close()
                val tailscaleUp = TailscaleDetector.hasTailscaleInterface()
                updateTailscaleState(tailscaleUp)
                activeCoordinator.onSessionClosed(
                    sender = sender,
                    fallbackStatus = if (tailscaleUp) ConnectionStatus.Reconnecting else ConnectionStatus.TailscaleOff,
                    detail = if (tailscaleUp) {
                        AndroidSyncCoordinator.DETAIL_LAPTOP_UNREACHABLE
                    } else {
                        AndroidSyncCoordinator.DETAIL_TAILSCALE_OFF
                    }
                )
                closed.complete(Unit)
            }
        }

        val socket = okHttpClient.newWebSocket(request, listener)
        socketRef.set(socket)
        activeWebSocket = socket
        activeSessionClosed = closed
        activeInboundChannel = inboundQueue

        try {
            closed.await()
        } finally {
            pendingUploadFlushJob?.cancel()
            inboundQueue.close()
            processorJob.cancel()
            if (activeWebSocket === socket) {
                activeWebSocket = null
                activeSessionClosed = null
                activeInboundChannel = null
            }
        }

        return authenticatedThisSession.get()
    }

    private suspend fun waitForWakeupOrDelay(delayMs: Long): Boolean =
        withTimeoutOrNull(delayMs) {
            reconnectSignal.receive()
            true
        } ?: false

    private fun triggerReconnect() {
        reconnectSignal.trySend(Unit)
    }

    private fun refreshSocketsForRouteChange(reason: String, tailscaleNow: Boolean) {
        log.info("$reason (tailscaleUp=$tailscaleNow); refreshing sockets immediately")
        try {
            okHttpClient.connectionPool.evictAll()
        } catch (_: Exception) {
        }
        closeActiveWebSocket(NORMAL_CLOSE_CODE, reason, cancelTransport = true)
        triggerReconnect()
    }

    private fun closeActiveWebSocket(code: Int, reason: String, cancelTransport: Boolean = false) {
        val socket = activeWebSocket
        activeInboundChannel?.close()
        if (socket != null) {
            try {
                if (cancelTransport) {
                    socket.cancel()
                } else {
                    socket.close(code, reason)
                }
            } catch (_: Exception) {
            }
        }
        activeSessionClosed?.complete(Unit)
    }

    private fun registerNetworkCallback() {
        val manager = getSystemService(ConnectivityManager::class.java) ?: return
        connectivityManager = manager
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            // Remove default NOT_VPN capability so Tailscale and Proton VPN transitions fire callbacks.
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .build()
        try {
            manager.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        } catch (ex: Exception) {
            log.warn("Failed to register NetworkCallback: ${ex.message ?: ex.javaClass.simpleName}")
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) {
            return
        }
        networkCallbackRegistered = false
        try {
            connectivityManager?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
    }

    private fun handleCapturedImage(
        prepared: PreparedImage,
        requireAutoScreenshots: Boolean,
        sourceLabel: String
    ) {
        val activeCoordinator = synchronized(coordinatorGate) { coordinator }
        if (activeCoordinator == null || activeCoordinator.isPaused) {
            return
        }
        if (requireAutoScreenshots && !securePrefs.autoSendScreenshots) {
            return
        }
        if (echoSuppressor.shouldIgnoreLocalChange(prepared.sha256Hex)) {
            return
        }
        val mediaId = java.util.UUID.randomUUID().toString()
        try {
            mediaStore.save(mediaId, prepared.mimeType, prepared.bytes, prepared.sha256Hex)
            if (sourceLabel == "copied image") {
                com.clipbridge.app.clipboard.PendingClipboardImageBridge.hasPendingBlockedCopy = false
                notificationHelper.cancelSendCopiedImageNotification()
            }
            activeCoordinator.handleLocalImage(
                mediaId = mediaId,
                mimeType = prepared.mimeType,
                byteSize = prepared.bytes.size.toLong(),
                width = prepared.width,
                height = prepared.height,
                sha256Hex = prepared.sha256Hex,
                forcePushFromHistory = false
            )
        } catch (ex: Exception) {
            log.warn("Failed saving captured $sourceLabel: ${ex.message ?: ex.javaClass.simpleName}")
        }
    }

    private fun updateScreenshotWatcherState() {
        val shouldRun = securePrefs.autoSendScreenshots && screenshotWatcher.hasPermission()
        if (shouldRun) {
            screenshotWatcher.start()
        } else {
            screenshotWatcher.stop()
        }
    }

    private fun updateTailscaleState(tailscaleUp: Boolean) {
        val changed = ClipBridgeStateHolder.state.value.tailscaleUp != tailscaleUp
        if (changed) {
            updateUiStateAndNotify { it.copy(tailscaleUp = tailscaleUp) }
        }
    }

    private fun updateUiStateAndNotify(transform: (ServiceUiState) -> ServiceUiState) {
        ClipBridgeStateHolder.update(transform)
        if (!isDestroying.get()) {
            notificationHelper.updateStatusNotification(ClipBridgeStateHolder.state.value)
        }
    }

    companion object {
        const val ACTION_START = "com.clipbridge.app.action.START"
        const val ACTION_PAUSE_TOGGLE = "com.clipbridge.app.action.PAUSE_TOGGLE"
        const val ACTION_SEND_MANUAL = ClipBridgeIntentActions.ACTION_SEND_MANUAL
        const val ACTION_SEND_IMAGE = ClipBridgeIntentActions.ACTION_SEND_IMAGE
        const val ACTION_SET_AUTO_SCREENSHOTS = "com.clipbridge.app.action.SET_AUTO_SCREENSHOTS"
        const val ACTION_PUSH_HISTORY_ITEM = "com.clipbridge.app.action.PUSH_HISTORY_ITEM"
        const val ACTION_PIN = "com.clipbridge.app.action.PIN"
        const val ACTION_DELETE = "com.clipbridge.app.action.DELETE"
        const val ACTION_CLEAR_UNPINNED = "com.clipbridge.app.action.CLEAR_UNPINNED"
        const val ACTION_RECONNECT_NOW = "com.clipbridge.app.action.RECONNECT_NOW"
        const val ACTION_RELOAD_PAIRING = "com.clipbridge.app.action.RELOAD_PAIRING"

        const val EXTRA_TEXT = ClipBridgeIntentActions.EXTRA_TEXT
        const val EXTRA_ITEM_ID = "com.clipbridge.app.extra.ITEM_ID"
        const val EXTRA_IS_PINNED = "com.clipbridge.app.extra.IS_PINNED"
        const val EXTRA_AUTO_SCREENSHOTS_ENABLED = "com.clipbridge.app.extra.AUTO_SCREENSHOTS_ENABLED"

        /**
         * Permits cleartext `ws://` dialing exclusively to strict Tailscale IPv4 literals
         * (`100.64.0.0/10`), preventing arbitrary cleartext internet connections.
         */
        fun isAllowedDialHost(host: String): Boolean =
            TailscaleDetector.isTailscaleIpv4Literal(host)

        internal const val TRANSPORT_MASK_WIFI = 1 shl 0
        internal const val TRANSPORT_MASK_CELLULAR = 1 shl 1
        internal const val TRANSPORT_MASK_ETHERNET = 1 shl 2

        internal fun transportMaskFor(capabilities: NetworkCapabilities?): Int {
            if (capabilities == null) {
                return 0
            }
            var mask = 0
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                mask = mask or TRANSPORT_MASK_WIFI
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
                mask = mask or TRANSPORT_MASK_CELLULAR
            }
            if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
                mask = mask or TRANSPORT_MASK_ETHERNET
            }
            return mask
        }

        private const val NORMAL_CLOSE_CODE = 1000
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val PRUNE_INTERVAL_MS = 24L * 60L * 60L * 1_000L
    }
}
