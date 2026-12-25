package com.clipbridge.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.clipbridge.app.clipboard.ClipboardImageForwarder
import com.clipbridge.app.clipboard.PendingClipboardImageBridge
import com.clipbridge.app.clipboard.ShizukuClipboardEngine
import com.clipbridge.app.service.NotificationHelper
import com.clipbridge.app.service.ScreenshotWatcher
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku

/**
 * Single-activity Compose host for ClipBridge Onboarding, QR Scanner, and History screens.
 */
class MainActivity : ComponentActivity() {

    private lateinit var viewModel: MainViewModel
    private var shizukuListenerRegistered = false

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, _ ->
            if (requestCode == ShizukuClipboardEngine.REQUEST_CODE_SHIZUKU) {
                viewModel.refreshChecklist()
                viewModel.ensureServiceStarted()
            }
        }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            viewModel.refreshChecklist()
        }

    private val mediaImagesPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            viewModel.refreshChecklist()
            if (ScreenshotWatcher.hasPermission(this)) {
                viewModel.setAutoSendScreenshots(true)
            }
            viewModel.ensureServiceStarted()
        }

    private val settingsActivityLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            viewModel.refreshChecklist()
        }

    private val resumeObserver = LifecycleEventObserver { _, event ->
        if (event == Lifecycle.Event.ON_RESUME) {
            viewModel.refreshChecklist()
            viewModel.ensureServiceStarted()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        viewModel = ViewModelProvider(
            this,
            MainViewModel.Factory(application)
        )[MainViewModel::class.java]

        lifecycle.addObserver(resumeObserver)

        try {
            Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
            shizukuListenerRegistered = true
        } catch (_: Throwable) {
            shizukuListenerRegistered = false
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (!viewModel.handleBackPress()) {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        )

        setContent {
            ClipBridgeTheme {
                val uiState by viewModel.uiState.collectAsState()

                when (uiState.currentScreen) {
                    AppScreen.ONBOARDING -> OnboardingScreen(
                        uiState = uiState,
                        onOpenTailscale = { openAppOrPlayStore(NotificationHelper.TAILSCALE_PACKAGE) },
                        onOpenQrScanner = { viewModel.openQrScanner(AppScreen.ONBOARDING) },
                        onSubmitPairingJson = { json -> viewModel.submitPairingJson(json) },
                        onClearPairingError = { viewModel.clearPairingError() },
                        onShizukuAction = { handleShizukuAction() },
                        onRequestBatteryOptimization = { requestBatteryOptimizationExemption() },
                        onRequestNotifications = { requestNotificationPermission() },
                        onRequestMediaImages = { requestMediaImagesPermission() },
                        onContinueToHistory = { viewModel.continueToHistory() },
                        canNavigateBack = uiState.checklist.isPaired && uiState.checklist.onboardingDone,
                        onBack = { viewModel.handleBackPress() }
                    )

                    AppScreen.QR_SCANNER -> QrScannerScreen(
                        pairingError = uiState.pairingError,
                        onQrDecoded = { raw -> viewModel.submitPairingJson(raw) },
                        onClearError = { viewModel.clearPairingError() },
                        onBack = { viewModel.closeQrScanner() }
                    )

                    AppScreen.HISTORY -> HistoryScreen(
                        uiState = uiState,
                        onTogglePause = { viewModel.togglePause() },
                        onShizukuPillClick = { handleShizukuAction() },
                        onSearchQueryChanged = { viewModel.onSearchQueryChanged(it) },
                        onFilterSelected = { viewModel.onFilterSelected(it) },
                        onItemClick = { item -> viewModel.pushHistoryItem(item) },
                        onOpenUrl = { rawUrl -> openSafeHttpUrl(rawUrl) },
                        onTogglePin = { item -> viewModel.togglePin(item) },
                        onDeleteItem = { item -> viewModel.deleteItem(item) },
                        onClearUnpinned = { viewModel.clearUnpinned() },
                        onOpenOnboarding = { viewModel.openOnboarding() },
                        onOpenQrScanner = { viewModel.openQrScanner(AppScreen.HISTORY) },
                        onReconnectNow = { viewModel.reconnectNow() },
                        onLoadDiagnostics = { viewModel.loadDiagnostics() },
                        onToggleAutoSendScreenshots = { enabled ->
                            if (enabled && !uiState.mediaImagesPermissionGranted) {
                                requestMediaImagesPermission()
                            } else {
                                viewModel.setAutoSendScreenshots(enabled)
                            }
                        },
                        onRequestMediaImages = { requestMediaImagesPermission() },
                        onOpenTailscale = { openAppOrPlayStore(NotificationHelper.TAILSCALE_PACKAGE) },
                        resolveMediaFile = { mediaId -> viewModel.resolveMediaFile(mediaId) }
                    )
                }
            }
        }
    }

    override fun onDestroy() {
        lifecycle.removeObserver(resumeObserver)
        if (shizukuListenerRegistered) {
            try {
                Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
            } catch (_: Throwable) {
            }
            shizukuListenerRegistered = false
        }
        super.onDestroy()
    }

    private fun handleShizukuAction() {
        val shizukuRunning = try {
            Shizuku.pingBinder() && !Shizuku.isPreV11()
        } catch (_: Throwable) {
            false
        }
        if (shizukuRunning) {
            val granted = try {
                Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
            } catch (_: Throwable) {
                false
            }
            if (!granted) {
                try {
                    Shizuku.requestPermission(ShizukuClipboardEngine.REQUEST_CODE_SHIZUKU)
                    return
                } catch (_: Throwable) {
                    // Fall through to opening Shizuku app.
                }
            }
        }
        openAppOrPlayStore(NotificationHelper.SHIZUKU_PACKAGE)
    }

    private fun requestBatteryOptimizationExemption() {
        val directIntent = Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:$packageName")
        )
        try {
            settingsActivityLauncher.launch(directIntent)
        } catch (_: Exception) {
            try {
                settingsActivityLauncher.launch(
                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                )
            } catch (_: Exception) {
            }
        }
    }

    private fun requestNotificationPermission() {
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

        if (granted) {
            val settingsIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            try {
                settingsActivityLauncher.launch(settingsIntent)
            } catch (_: Exception) {
            }
            return
        }

        try {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } catch (_: Exception) {
            val settingsIntent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            try {
                settingsActivityLauncher.launch(settingsIntent)
            } catch (_: Exception) {
            }
        }
    }

    private fun requestMediaImagesPermission() {
        val granted = ScreenshotWatcher.hasPermission(this)

        if (granted) {
            val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:$packageName"))
            try {
                settingsActivityLauncher.launch(settingsIntent)
            } catch (_: Exception) {
            }
            return
        }

        try {
            mediaImagesPermissionLauncher.launch(Manifest.permission.READ_MEDIA_IMAGES)
        } catch (_: Exception) {
            val settingsIntent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(Uri.parse("package:$packageName"))
            try {
                settingsActivityLauncher.launch(settingsIntent)
            } catch (_: Exception) {
            }
        }
    }

    private fun openAppOrPlayStore(targetPackage: String) {
        val launchIntent = packageManager.getLaunchIntentForPackage(targetPackage)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                startActivity(launchIntent)
                return
            } catch (_: Exception) {
            }
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$targetPackage"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://play.google.com/store/apps/details?id=$targetPackage")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (_: Exception) {
            }
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !PendingClipboardImageBridge.hasPendingBlockedCopy) {
            return
        }
        val imageUri = ClipboardImageForwarder.readForegroundClipboardImageUri(this) ?: return
        PendingClipboardImageBridge.hasPendingBlockedCopy = false
        NotificationHelper(applicationContext).cancelSendCopiedImageNotification()
        lifecycleScope.launch {
            try {
                val serviceIntent = ClipboardImageForwarder.stageAndBuildIntent(
                    context = applicationContext,
                    uri = imageUri,
                    forcePushFromHistory = false
                ) ?: return@launch
                ClipboardImageForwarder.startServiceSafely(applicationContext, serviceIntent)
            } catch (_: Exception) {
                // Leave history intact; user can retry via Share -> ClipBridge.
            }
        }
    }

    private fun openSafeHttpUrl(rawUrl: String) {
        if (!MainUiHelpers.isSafeHttpUrl(rawUrl)) {
            return
        }
        try {
            startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(rawUrl.trim()))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            // No browser installed or malformed URI rejected by OS.
        }
    }
}

@Composable
private fun ClipBridgeTheme(content: @Composable () -> Unit) {
    val darkTheme = isSystemInDarkTheme()
    val context = LocalContext.current
    val colorScheme = if (darkTheme) {
        try {
            dynamicDarkColorScheme(context)
        } catch (_: Throwable) {
            darkColorScheme()
        }
    } else {
        try {
            dynamicLightColorScheme(context)
        } catch (_: Throwable) {
            lightColorScheme()
        }
    }
    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
