package com.clipbridge.app.ui

import android.Manifest
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.clipbridge.app.clipboard.ShizukuClipboardEngine
import com.clipbridge.app.core.ClipItem
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.HistoryFilter
import com.clipbridge.app.core.PairingAuth
import com.clipbridge.app.core.PairingPayload
import com.clipbridge.app.data.HistoryDatabase
import com.clipbridge.app.data.HistoryRepository
import com.clipbridge.app.data.LocalMediaStore
import com.clipbridge.app.data.SecurePrefs
import com.clipbridge.app.service.ClipBridgeService
import com.clipbridge.app.service.ClipBridgeStateHolder
import com.clipbridge.app.service.NotificationHelper
import com.clipbridge.app.service.ScreenshotWatcher
import com.clipbridge.app.service.ServiceUiState
import com.clipbridge.app.service.TailscaleDetector
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import java.io.File
import java.net.URI
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Top-level screen route inside [MainActivity].
 */
enum class AppScreen {
    ONBOARDING,
    QR_SCANNER,
    HISTORY
}

/**
 * Result of validating a scanned or pasted setup JSON payload.
 */
sealed class PairingValidationResult {
    data class Valid(val payload: PairingPayload) : PairingValidationResult()
    data class Invalid(val errorMessage: String) : PairingValidationResult()
}

/**
 * Live setup checklist flags displayed in onboarding and consulted for action prompts.
 */
data class ChecklistState(
    val tailscaleInstalled: Boolean = false,
    val tailscaleUp: Boolean = false,
    val isPaired: Boolean = false,
    val shizukuInstalled: Boolean = false,
    val shizukuRunning: Boolean = false,
    val shizukuGranted: Boolean = false,
    val batteryOptIgnored: Boolean = false,
    val notificationsGranted: Boolean = false,
    val mediaImagesPermissionGranted: Boolean = false,
    val mediaImagesPartialAccess: Boolean = false,
    val onboardingDone: Boolean = false
)

/**
 * Complete UI state rendered by ClipBridge Compose screens.
 */
data class MainUiState(
    val serviceState: ServiceUiState = ServiceUiState(),
    val checklist: ChecklistState = ChecklistState(),
    val history: List<ClipItem> = emptyList(),
    val searchQuery: String = "",
    val filter: HistoryFilter = HistoryFilter.ALL,
    val phoneDeviceId: String = "",
    val pairingHost: String? = null,
    val pairingError: String? = null,
    val diagnosticLines: List<String> = emptyList(),
    val autoSendScreenshots: Boolean = true,
    val mediaImagesPermissionGranted: Boolean = false,
    val mediaImagesPartialAccess: Boolean = false,
    val mediaRevision: Long = 0L,
    val currentScreen: AppScreen = AppScreen.ONBOARDING,
    val scannerReturnScreen: AppScreen = AppScreen.ONBOARDING
)

/**
 * Pure, JVM-testable formatting and validation helpers for the ClipBridge Compose UI.
 */
object MainUiHelpers {
    private const val MILLIS_PER_MINUTE = 60_000L
    private const val MILLIS_PER_HOUR = 60L * MILLIS_PER_MINUTE
    private const val MILLIS_PER_DAY = 24L * MILLIS_PER_HOUR

    private val shortDateFormatter: DateTimeFormatter =
        DateTimeFormatter.ofPattern("MMM d", Locale.getDefault())

    /**
     * Validates a pairing JSON string against both v1 schema rules and Tailscale's
     * strict `100.64.0.0/10` IPv4 literal requirement. Never includes secret material in errors.
     */
    fun validatePairingJson(rawJson: String): PairingValidationResult {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) {
            return PairingValidationResult.Invalid("Paste the setup JSON from your Windows laptop.")
        }
        val payload = PairingAuth.tryParsePairingPayload(trimmed)
            ?: return PairingValidationResult.Invalid(
                "Invalid setup JSON. Check that you copied the full pairing payload from ClipBridge on Windows."
            )
        if (!TailscaleDetector.isTailscaleIpv4Literal(payload.host)) {
            return PairingValidationResult.Invalid(
                "Host '${payload.host}' is not a valid Tailscale IPv4 address (100.64.0.0/10)."
            )
        }
        return PairingValidationResult.Valid(payload)
    }

    /**
     * Returns the exact status label shown in the History screen header.
     */
    fun formatConnectionStatusLabel(state: ServiceUiState): String {
        if (state.isPaused || state.connectionStatus == ConnectionStatus.Paused) {
            return "Paused"
        }
        return when (state.connectionStatus) {
            ConnectionStatus.Connected -> "Connected"
            ConnectionStatus.TailscaleOff -> "Tailscale off"
            ConnectionStatus.Reconnecting -> "Laptop unreachable"
            ConnectionStatus.Paused -> "Paused"
        }
    }

    /**
     * Returns the snackbar message shown when tapping a history row to copy & push.
     */
    fun formatCopySnackbarMessage(state: ServiceUiState): String {
        if (state.isPaused || state.connectionStatus == ConnectionStatus.Paused) {
            return "Copied locally (sync paused)"
        }
        return if (state.connectionStatus == ConnectionStatus.Connected) {
            "Copied & sent to laptop"
        } else {
            "Copied locally (offline)"
        }
    }

    /**
     * Returns a compact relative timestamp suitable for history rows.
     */
    fun formatRelativeTime(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val delta = maxOf(0L, nowMs - timestampMs)
        return when {
            delta < MILLIS_PER_MINUTE -> "Just now"
            delta < MILLIS_PER_HOUR -> "${delta / MILLIS_PER_MINUTE}m ago"
            delta < MILLIS_PER_DAY -> "${delta / MILLIS_PER_HOUR}h ago"
            delta < 2L * MILLIS_PER_DAY -> "Yesterday"
            delta < 7L * MILLIS_PER_DAY -> "${delta / MILLIS_PER_DAY}d ago"
            else -> Instant.ofEpochMilli(timestampMs)
                .atZone(ZoneId.systemDefault())
                .toLocalDate()
                .format(shortDateFormatter)
        }
    }

    /**
     * Returns true only when [raw] parses cleanly as an `http://` or `https://` URL with a host.
     */
    fun isSafeHttpUrl(raw: String): Boolean {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            return false
        }
        return try {
            val uri = URI(trimmed)
            val scheme = uri.scheme?.lowercase(Locale.ROOT)
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrBlank()
        } catch (_: Exception) {
            false
        }
    }
}

/**
 * ViewModel backing [OnboardingScreen], [QrScannerScreen], and [HistoryScreen].
 * Observes [ClipBridgeStateHolder.state] and Room [HistoryRepository.observeHistory],
 * dispatches explicit intents to [ClipBridgeService], and maintains live setup checklist state.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(
    application: Application
) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    private val securePrefs = SecurePrefs(appContext)
    private val mediaStore = LocalMediaStore.getInstance(appContext)
    private val historyRepository = HistoryRepository(HistoryDatabase.getInstance(appContext), mediaStore)

    private val searchQueryFlow = MutableStateFlow("")
    private val filterFlow = MutableStateFlow(HistoryFilter.ALL)
    private val checklistFlow = MutableStateFlow(ChecklistState())
    private val pairingHostFlow = MutableStateFlow<String?>(null)
    private val pairingErrorFlow = MutableStateFlow<String?>(null)
    private val diagnosticLinesFlow = MutableStateFlow<List<String>>(emptyList())
    private val autoSendScreenshotsFlow = MutableStateFlow(true)
    private val screenFlow = MutableStateFlow(AppScreen.ONBOARDING)
    private val scannerReturnFlow = MutableStateFlow(AppScreen.ONBOARDING)

    private var phoneDeviceId: String = ""

    private val historyFlow = combine(searchQueryFlow, filterFlow) { query, filter ->
        query to filter
    }.flatMapLatest { (query, filter) ->
        historyRepository.observeHistory(query, filter, HISTORY_LIMIT)
    }.flowOn(Dispatchers.IO)

    private data class NavigationAndMeta(
        val checklist: ChecklistState,
        val pairingHost: String?,
        val pairingError: String?,
        val diagnosticLines: List<String>,
        val autoSendScreenshots: Boolean,
        val mediaRevision: Long,
        val currentScreen: AppScreen,
        val scannerReturnScreen: AppScreen
    )

    private val navMetaFlow = combine(
        checklistFlow,
        pairingHostFlow,
        pairingErrorFlow,
        diagnosticLinesFlow,
        autoSendScreenshotsFlow,
        mediaStore.mediaRevision,
        screenFlow,
        scannerReturnFlow
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        NavigationAndMeta(
            checklist = values[0] as ChecklistState,
            pairingHost = values[1] as String?,
            pairingError = values[2] as String?,
            diagnosticLines = values[3] as List<String>,
            autoSendScreenshots = values[4] as Boolean,
            mediaRevision = values[5] as Long,
            currentScreen = values[6] as AppScreen,
            scannerReturnScreen = values[7] as AppScreen
        )
    }

    val uiState: StateFlow<MainUiState> = combine(
        ClipBridgeStateHolder.state,
        historyFlow,
        searchQueryFlow,
        filterFlow,
        navMetaFlow
    ) { serviceState, history, query, filter, meta ->
        MainUiState(
            serviceState = serviceState,
            checklist = meta.checklist,
            history = history,
            searchQuery = query,
            filter = filter,
            phoneDeviceId = phoneDeviceId,
            pairingHost = meta.pairingHost,
            pairingError = meta.pairingError,
            diagnosticLines = meta.diagnosticLines,
            autoSendScreenshots = meta.autoSendScreenshots,
            mediaImagesPermissionGranted = meta.checklist.mediaImagesPermissionGranted,
            mediaImagesPartialAccess = meta.checklist.mediaImagesPartialAccess,
            mediaRevision = meta.mediaRevision,
            currentScreen = meta.currentScreen,
            scannerReturnScreen = meta.scannerReturnScreen
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000L),
        initialValue = MainUiState()
    )

    init {
        val initialPayload = securePrefs.getPairingPayload()
        phoneDeviceId = securePrefs.getOrCreatePhoneDeviceId()
        autoSendScreenshotsFlow.value = securePrefs.autoSendScreenshots
        pairingHostFlow.value = initialPayload?.host
        val startOnHistory = initialPayload != null && securePrefs.isOnboardingDone
        screenFlow.value = if (startOnHistory) AppScreen.HISTORY else AppScreen.ONBOARDING
        scannerReturnFlow.value = screenFlow.value
        refreshChecklist()
        if (initialPayload != null) {
            ensureServiceStarted()
        }
    }

    /**
     * Re-reads live device/app readiness flags (Tailscale, pairing, Shizuku, battery opt, notifications).
     */
    fun refreshChecklist() {
        val pm = appContext.packageManager
        val payload = securePrefs.getPairingPayload()
        pairingHostFlow.value = payload?.host

        val tailscaleInstalled = isPackageInstalled(pm, NotificationHelper.TAILSCALE_PACKAGE)
        val tailscaleUp = TailscaleDetector.hasTailscaleInterface()

        val shizukuInstalled = isPackageInstalled(pm, NotificationHelper.SHIZUKU_PACKAGE)
        val shizukuRunning = try {
            Shizuku.pingBinder() && !Shizuku.isPreV11()
        } catch (_: Throwable) {
            false
        }
        val shizukuGranted = if (shizukuRunning) {
            try {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
        } else {
            false
        }

        val batteryOptIgnored = try {
            val powerManager = appContext.getSystemService(PowerManager::class.java)
            powerManager?.isIgnoringBatteryOptimizations(appContext.packageName) == true
        } catch (_: Throwable) {
            false
        }

        val notificationsGranted = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        val mediaImagesGranted = ScreenshotWatcher.hasPermission(appContext)
        val mediaImagesPartial = ScreenshotWatcher.hasPartialAccessOnly(appContext)

        autoSendScreenshotsFlow.value = securePrefs.autoSendScreenshots

        checklistFlow.value = ChecklistState(
            tailscaleInstalled = tailscaleInstalled,
            tailscaleUp = tailscaleUp,
            isPaired = payload != null,
            shizukuInstalled = shizukuInstalled,
            shizukuRunning = shizukuRunning,
            shizukuGranted = shizukuGranted,
            batteryOptIgnored = batteryOptIgnored,
            notificationsGranted = notificationsGranted,
            mediaImagesPermissionGranted = mediaImagesGranted,
            mediaImagesPartialAccess = mediaImagesPartial,
            onboardingDone = securePrefs.isOnboardingDone
        )
    }

    fun setAutoSendScreenshots(enabled: Boolean) {
        securePrefs.autoSendScreenshots = enabled
        autoSendScreenshotsFlow.value = enabled
        dispatchServiceAction(ClipBridgeService.ACTION_SET_AUTO_SCREENSHOTS) {
            putExtra(ClipBridgeService.EXTRA_AUTO_SCREENSHOTS_ENABLED, enabled)
        }
    }

    fun resolveMediaFile(mediaId: String?): File? =
        if (mediaId.isNullOrBlank()) null else mediaStore.getFile(mediaId)

    fun onSearchQueryChanged(query: String) {
        searchQueryFlow.value = query
    }

    fun onFilterSelected(filter: HistoryFilter) {
        filterFlow.value = filter
    }

    fun clearPairingError() {
        pairingErrorFlow.value = null
    }

    fun openOnboarding() {
        pairingErrorFlow.value = null
        refreshChecklist()
        screenFlow.value = AppScreen.ONBOARDING
    }

    fun openQrScanner(returnTo: AppScreen = screenFlow.value) {
        pairingErrorFlow.value = null
        scannerReturnFlow.value = if (returnTo == AppScreen.QR_SCANNER) AppScreen.ONBOARDING else returnTo
        screenFlow.value = AppScreen.QR_SCANNER
    }

    fun closeQrScanner() {
        pairingErrorFlow.value = null
        screenFlow.value = scannerReturnFlow.value
    }

    fun continueToHistory() {
        if (!checklistFlow.value.isPaired) {
            return
        }
        securePrefs.isOnboardingDone = true
        refreshChecklist()
        ensureServiceStarted()
        screenFlow.value = AppScreen.HISTORY
    }

    fun handleBackPress(): Boolean {
        return when (screenFlow.value) {
            AppScreen.QR_SCANNER -> {
                closeQrScanner()
                true
            }
            AppScreen.ONBOARDING -> {
                if (checklistFlow.value.isPaired && checklistFlow.value.onboardingDone) {
                    screenFlow.value = AppScreen.HISTORY
                    true
                } else {
                    false
                }
            }
            AppScreen.HISTORY -> false
        }
    }

    /**
     * Validates and saves a pairing JSON payload, reloads [ClipBridgeService], and returns `true` on success.
     */
    fun submitPairingJson(rawJson: String): Boolean {
        return when (val result = MainUiHelpers.validatePairingJson(rawJson)) {
            is PairingValidationResult.Invalid -> {
                pairingErrorFlow.value = result.errorMessage
                false
            }
            is PairingValidationResult.Valid -> {
                pairingErrorFlow.value = null
                securePrefs.setPairingPayload(result.payload)
                refreshChecklist()
                dispatchServiceAction(ClipBridgeService.ACTION_RELOAD_PAIRING)
                if (screenFlow.value == AppScreen.QR_SCANNER) {
                    screenFlow.value = scannerReturnFlow.value
                }
                true
            }
        }
    }

    fun ensureServiceStarted() {
        if (securePrefs.getPairingPayload() != null) {
            dispatchServiceAction(ClipBridgeService.ACTION_START)
        }
    }

    fun togglePause() {
        dispatchServiceAction(ClipBridgeService.ACTION_PAUSE_TOGGLE)
    }

    /**
     * Copies [item] locally and requests [ClipBridgeService] to push it live to the laptop.
     * Returns the snackbar message matching the current connection/pause state.
     */
    fun pushHistoryItem(item: ClipItem): String {
        val currentState = ClipBridgeStateHolder.state.value
        if (securePrefs.getPairingPayload() != null) {
            // Pass only the item ID over Binder to avoid TransactionTooLargeException on clips up to 512 KiB.
            dispatchServiceAction(ClipBridgeService.ACTION_PUSH_HISTORY_ITEM) {
                putExtra(ClipBridgeService.EXTRA_ITEM_ID, item.id)
            }
        } else if (item.contentType != com.clipbridge.app.core.ContentType.IMAGE) {
            // Fallback local copy if somehow unpaired.
            val clipboard = appContext.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("ClipBridge", item.text))
        }
        return MainUiHelpers.formatCopySnackbarMessage(currentState)
    }

    fun togglePin(item: ClipItem) {
        dispatchServiceAction(ClipBridgeService.ACTION_PIN) {
            putExtra(ClipBridgeService.EXTRA_ITEM_ID, item.id)
            putExtra(ClipBridgeService.EXTRA_IS_PINNED, !item.isPinned)
        }
    }

    fun deleteItem(item: ClipItem) {
        dispatchServiceAction(ClipBridgeService.ACTION_DELETE) {
            putExtra(ClipBridgeService.EXTRA_ITEM_ID, item.id)
        }
    }

    fun clearUnpinned() {
        dispatchServiceAction(ClipBridgeService.ACTION_CLEAR_UNPINNED)
    }

    fun reconnectNow() {
        dispatchServiceAction(ClipBridgeService.ACTION_RECONNECT_NOW)
    }

    /**
     * Loads the tail of the bounded diagnostic log file without blocking the UI thread.
     */
    fun loadDiagnostics() {
        viewModelScope.launch(Dispatchers.IO) {
            val file = File(appContext.filesDir, LOG_FILE_NAME)
            val lines = try {
                if (!file.exists()) {
                    emptyList()
                } else {
                    val all = file.readLines(Charsets.UTF_8)
                    val start = maxOf(0, all.size - MAX_DIAGNOSTIC_LINES)
                    all.subList(start, all.size)
                }
            } catch (_: Exception) {
                listOf("Unable to read diagnostic log.")
            }
            diagnosticLinesFlow.update { lines }
        }
    }

    private fun dispatchServiceAction(action: String, configure: Intent.() -> Unit = {}) {
        val intent = Intent(appContext, ClipBridgeService::class.java)
            .setAction(action)
            .apply(configure)
        try {
            ContextCompat.startForegroundService(appContext, intent)
        } catch (_: Exception) {
            try {
                appContext.startService(intent)
            } catch (_: Exception) {
                // Service start blocked by OS policy; ignore cleanly so UI does not crash.
            }
        }
    }

    private fun isPackageInstalled(pm: PackageManager, packageName: String): Boolean = try {
        pm.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Exception) {
        false
    }

    class Factory(private val application: Application) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(MainViewModel::class.java)) {
                return MainViewModel(application) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
        }
    }

    companion object {
        private const val HISTORY_LIMIT = 200
        private const val MAX_DIAGNOSTIC_LINES = 200
        private const val LOG_FILE_NAME = "clipbridge.log"
    }
}
