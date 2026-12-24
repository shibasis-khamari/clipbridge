package com.clipbridge.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.VpnLock
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * 5-step live setup checklist guiding pairing, Tailscale, Shizuku, battery optimization, and notifications.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    uiState: MainUiState,
    onOpenTailscale: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onSubmitPairingJson: (String) -> Boolean,
    onClearPairingError: () -> Unit,
    onShizukuAction: () -> Unit,
    onRequestBatteryOptimization: () -> Unit,
    onRequestNotifications: () -> Unit,
    onRequestMediaImages: () -> Unit = {},
    onContinueToHistory: () -> Unit,
    canNavigateBack: Boolean,
    onBack: () -> Unit
) {
    val checklist = uiState.checklist
    var showPasteBox by remember { mutableStateOf(false) }
    var pasteText by remember { mutableStateOf("") }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("ClipBridge Setup") },
                navigationIcon = {
                    if (canNavigateBack) {
                        IconButton(onClick = onBack) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Back to History"
                            )
                        }
                    }
                }
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                shadowElevation = 6.dp
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Button(
                        onClick = onContinueToHistory,
                        enabled = checklist.isPaired,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Continue to History")
                    }
                    if (!checklist.isPaired) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Pair with your Windows laptop to continue. Other steps can be finished anytime.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Personal clipboard sync over Tailscale",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = "Complete these checks so clips sync reliably in the background with no cloud server.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Step 1: Tailscale
            val tailscaleStatusText = when {
                checklist.tailscaleUp -> "Active on 100.64.0.0/10"
                checklist.tailscaleInstalled -> "Installed — turn on Tailscale"
                else -> "Not installed"
            }
            val tailscaleButtonText = when {
                checklist.tailscaleUp -> "Open Tailscale"
                checklist.tailscaleInstalled -> "Open Tailscale"
                else -> "Install Tailscale"
            }
            ChecklistStepCard(
                stepNumber = 1,
                title = "Tailscale installed & active",
                statusText = tailscaleStatusText,
                hint = "Keep Tailscale connected on both devices, and set Tailscale's App battery usage to Unrestricted so Android doesn't pause it.",
                leadingIcon = Icons.Default.VpnLock,
                statusKind = when {
                    checklist.tailscaleUp -> StepStatusKind.DONE
                    checklist.tailscaleInstalled -> StepStatusKind.ATTENTION
                    else -> StepStatusKind.PENDING
                },
                primaryActionLabel = tailscaleButtonText,
                onPrimaryAction = onOpenTailscale
            )

            // Step 2: Pair with Windows laptop
            val pairingStatusText = if (checklist.isPaired) {
                if (!uiState.pairingHost.isNullOrBlank()) {
                    "Paired with ${uiState.pairingHost}"
                } else {
                    "Paired"
                }
            } else {
                "Not paired yet"
            }
            ChecklistStepCard(
                stepNumber = 2,
                title = "Pair with Windows laptop",
                statusText = pairingStatusText,
                hint = "Open ClipBridge on Windows and scan the QR code or paste its setup JSON.",
                leadingIcon = Icons.Default.QrCodeScanner,
                statusKind = if (checklist.isPaired) StepStatusKind.DONE else StepStatusKind.PENDING,
                primaryActionLabel = if (checklist.isPaired) "Re-pair (QR)" else "Scan QR Code",
                onPrimaryAction = onOpenQrScanner,
                secondaryActionLabel = if (showPasteBox) "Hide paste box" else "Paste setup JSON",
                onSecondaryAction = {
                    showPasteBox = !showPasteBox
                    onClearPairingError()
                }
            ) {
                AnimatedVisibility(visible = showPasteBox) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = pasteText,
                            onValueChange = {
                                pasteText = it
                                if (uiState.pairingError != null) {
                                    onClearPairingError()
                                }
                            },
                            label = { Text("Setup JSON") },
                            placeholder = { Text("""{"v":1,"host":"100.x.x.x",...}""") },
                            minLines = 3,
                            maxLines = 6,
                            isError = uiState.pairingError != null,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace
                            ),
                            modifier = Modifier.fillMaxWidth()
                        )
                        if (uiState.pairingError != null) {
                            Text(
                                text = uiState.pairingError,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            Button(
                                onClick = {
                                    if (onSubmitPairingJson(pasteText)) {
                                        pasteText = ""
                                        showPasteBox = false
                                    }
                                }
                            ) {
                                Text("Save Pairing")
                            }
                        }
                    }
                }
            }

            // Step 3: Shizuku
            val shizukuStatusText = when {
                checklist.shizukuGranted -> "Running & permission granted"
                checklist.shizukuRunning -> "Running — tap Grant Permission"
                checklist.shizukuInstalled -> "Installed — start Shizuku"
                else -> "Not installed"
            }
            val shizukuButtonText = when {
                checklist.shizukuGranted -> "Open Shizuku"
                checklist.shizukuRunning -> "Grant Permission"
                checklist.shizukuInstalled -> "Open Shizuku"
                else -> "Install Shizuku"
            }
            ChecklistStepCard(
                stepNumber = 3,
                title = "Shizuku running & permission granted",
                statusText = shizukuStatusText,
                hint = "Android 16: enable Wireless Debugging, start Shizuku, then tap Grant Permission.",
                leadingIcon = Icons.Default.Security,
                statusKind = when {
                    checklist.shizukuGranted -> StepStatusKind.DONE
                    checklist.shizukuRunning -> StepStatusKind.ATTENTION
                    else -> StepStatusKind.PENDING
                },
                primaryActionLabel = shizukuButtonText,
                onPrimaryAction = onShizukuAction
            )

            // Step 4: Battery optimization
            ChecklistStepCard(
                stepNumber = 4,
                title = "Exclude from battery optimization",
                statusText = if (checklist.batteryOptIgnored) "Unrestricted" else "Battery optimized",
                hint = "Set Unrestricted for ClipBridge, and do the same for Shizuku and Tailscale.",
                leadingIcon = Icons.Default.BatteryChargingFull,
                statusKind = if (checklist.batteryOptIgnored) StepStatusKind.DONE else StepStatusKind.PENDING,
                primaryActionLabel = if (checklist.batteryOptIgnored) "Battery Settings" else "Allow Unrestricted",
                onPrimaryAction = onRequestBatteryOptimization
            )

            // Step 5: Notifications
            ChecklistStepCard(
                stepNumber = 5,
                title = "Allow notifications",
                statusText = if (checklist.notificationsGranted) "Allowed" else "Permission needed",
                hint = "Used for the silent status bar indicator and one-tap Copy fallback.",
                leadingIcon = Icons.Default.Notifications,
                statusKind = if (checklist.notificationsGranted) StepStatusKind.DONE else StepStatusKind.PENDING,
                primaryActionLabel = if (checklist.notificationsGranted) "Notification Settings" else "Allow Notifications",
                onPrimaryAction = onRequestNotifications
            )

            // Step 6: Photos / Screenshots (optional)
            val mediaStatusText = when {
                checklist.mediaImagesPermissionGranted -> "Allowed — auto-send active"
                checklist.mediaImagesPartialAccess -> "Limited photo access — choose 'Allow all' for auto-screenshots"
                else -> "Optional — not granted"
            }
            val mediaStatusKind = when {
                checklist.mediaImagesPermissionGranted -> StepStatusKind.DONE
                checklist.mediaImagesPartialAccess -> StepStatusKind.ATTENTION
                else -> StepStatusKind.PENDING
            }
            val mediaButtonLabel = when {
                checklist.mediaImagesPermissionGranted -> "Photo Settings"
                checklist.mediaImagesPartialAccess -> "Allow all"
                else -> "Allow Photos"
            }
            ChecklistStepCard(
                stepNumber = 6,
                title = "Photos / Screenshots (optional)",
                statusText = mediaStatusText,
                hint = "Allows ClipBridge to automatically send new screenshots to your Windows laptop.",
                leadingIcon = Icons.Default.PhotoLibrary,
                statusKind = mediaStatusKind,
                primaryActionLabel = mediaButtonLabel,
                onPrimaryAction = onRequestMediaImages
            )

            Spacer(modifier = Modifier.height(8.dp))
        }
    }
}

private enum class StepStatusKind {
    DONE,
    ATTENTION,
    PENDING
}

@Composable
private fun ChecklistStepCard(
    stepNumber: Int,
    title: String,
    statusText: String,
    hint: String,
    leadingIcon: ImageVector,
    statusKind: StepStatusKind,
    primaryActionLabel: String,
    onPrimaryAction: () -> Unit,
    secondaryActionLabel: String? = null,
    onSecondaryAction: (() -> Unit)? = null,
    extraContent: @Composable () -> Unit = {}
) {
    val statusColor = when (statusKind) {
        StepStatusKind.DONE -> Color(0xFF2E7D32)
        StepStatusKind.ATTENTION -> Color(0xFFED6C02)
        StepStatusKind.PENDING -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    val statusIcon = when (statusKind) {
        StepStatusKind.DONE -> Icons.Default.CheckCircle
        StepStatusKind.ATTENTION -> Icons.Default.WarningAmber
        StepStatusKind.PENDING -> Icons.Default.RadioButtonUnchecked
    }

    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(
                    imageVector = leadingIcon,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "$stepNumber. $title",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.bodySmall,
                        color = statusColor,
                        fontWeight = FontWeight.Medium
                    )
                }
                Icon(
                    imageVector = statusIcon,
                    contentDescription = statusText,
                    tint = statusColor,
                    modifier = Modifier.size(22.dp)
                )
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(12.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (statusKind == StepStatusKind.DONE) {
                    OutlinedButton(onClick = onPrimaryAction) {
                        Text(primaryActionLabel)
                    }
                } else {
                    Button(onClick = onPrimaryAction) {
                        Text(primaryActionLabel)
                    }
                }
                if (secondaryActionLabel != null && onSecondaryAction != null) {
                    TextButton(onClick = onSecondaryAction) {
                        Text(secondaryActionLabel)
                    }
                }
            }

            extraContent()
        }
    }
}
