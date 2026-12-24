package com.clipbridge.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Laptop
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clipbridge.app.core.ClipItem
import com.clipbridge.app.core.ConnectionStatus
import com.clipbridge.app.core.ContentType
import com.clipbridge.app.core.HistoryFilter
import com.clipbridge.app.service.ImageUtils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private object ThumbnailCache {
    private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun get(key: String): Bitmap? = cache.get(key)

    fun put(key: String, bitmap: Bitmap) {
        cache.put(key, bitmap)
    }
}

private fun decodeSampledBitmap(file: File, maxDimensionPx: Int = 360): Bitmap? {
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDimensionPx * 2 ||
            bounds.outHeight / sampleSize > maxDimensionPx * 2
        ) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        BitmapFactory.decodeFile(file.absolutePath, opts)
    } catch (_: Exception) {
        null
    }
}

/**
 * Primary ClipBridge history screen with compact connection/Shizuku status bar,
 * Pause Sync toggle, live local search, All/Links/Pinned filters, swipe-to-delete,
 * clear-unpinned confirmation, and diagnostics dialog.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HistoryScreen(
    uiState: MainUiState,
    onTogglePause: () -> Unit,
    onShizukuPillClick: () -> Unit,
    onSearchQueryChanged: (String) -> Unit,
    onFilterSelected: (HistoryFilter) -> Unit,
    onItemClick: (ClipItem) -> String,
    onOpenUrl: (String) -> Unit,
    onTogglePin: (ClipItem) -> Unit,
    onDeleteItem: (ClipItem) -> Unit,
    onClearUnpinned: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onOpenQrScanner: () -> Unit,
    onReconnectNow: () -> Unit,
    onLoadDiagnostics: () -> Unit,
    onToggleAutoSendScreenshots: (Boolean) -> Unit = {},
    onRequestMediaImages: () -> Unit = {},
    onOpenTailscale: () -> Unit = {},
    resolveMediaFile: (String?) -> File? = { null }
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var showOverflowMenu by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var showDiagnosticsDialog by remember { mutableStateOf(false) }
    val darkTheme = isSystemInDarkTheme()

    val serviceState = uiState.serviceState
    val statusLabel = MainUiHelpers.formatConnectionStatusLabel(serviceState)
    val statusColor = when {
        serviceState.isPaused || serviceState.connectionStatus == ConnectionStatus.Paused ->
            Color(0xFF64748B)
        serviceState.connectionStatus == ConnectionStatus.Connected ->
            if (darkTheme) Color(0xFF34D399) else Color(0xFF16A34A)
        serviceState.connectionStatus == ConnectionStatus.TailscaleOff ->
            if (darkTheme) Color(0xFFF87171) else Color(0xFFDC2626)
        else -> if (darkTheme) Color(0xFFFBBF24) else Color(0xFFD97706)
    }

    val shizukuActive = serviceState.shizukuActive

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = { Text("ClipBridge") },
                actions = {
                    TextButton(onClick = onTogglePause) {
                        Icon(
                            imageVector = if (serviceState.isPaused) {
                                Icons.Default.PlayArrow
                            } else {
                                Icons.Default.Pause
                            },
                            contentDescription = if (serviceState.isPaused) "Resume sync" else "Pause sync",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(if (serviceState.isPaused) "Resume" else "Pause")
                    }

                    Box {
                        IconButton(onClick = { showOverflowMenu = true }) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = "More options"
                            )
                        }
                        DropdownMenu(
                            expanded = showOverflowMenu,
                            onDismissRequest = { showOverflowMenu = false }
                        ) {
                            DropdownMenuItem(
                                text = {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                                    ) {
                                        Text("Auto-send screenshots")
                                        Switch(
                                            checked = uiState.autoSendScreenshots,
                                            onCheckedChange = null
                                        )
                                    }
                                },
                                onClick = {
                                    showOverflowMenu = false
                                    onToggleAutoSendScreenshots(!uiState.autoSendScreenshots)
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Setup / Onboarding") },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenOnboarding()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Re-pair (QR)") },
                                onClick = {
                                    showOverflowMenu = false
                                    onOpenQrScanner()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Reconnect Now") },
                                onClick = {
                                    showOverflowMenu = false
                                    onReconnectNow()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("Diagnostics Log") },
                                onClick = {
                                    showOverflowMenu = false
                                    onLoadDiagnostics()
                                    showDiagnosticsDialog = true
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Compact status header
            Surface(
                color = statusColor.copy(alpha = if (darkTheme) 0.16f else 0.10f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(statusColor)
                        )
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // Tappable Shizuku Active / Paused pill
                    val pillContainer = if (shizukuActive) {
                        Color(0xFF16A34A).copy(alpha = if (darkTheme) 0.24f else 0.16f)
                    } else {
                        Color(0xFFEA580C).copy(alpha = if (darkTheme) 0.26f else 0.16f)
                    }
                    val pillContent = if (shizukuActive) {
                        if (darkTheme) Color(0xFF6EE7B7) else Color(0xFF15803D)
                    } else {
                        if (darkTheme) Color(0xFFFDBA74) else Color(0xFFC2410C)
                    }
                    Surface(
                        color = pillContainer,
                        contentColor = pillContent,
                        shape = RoundedCornerShape(50),
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .clickable(onClick = onShizukuPillClick)
                    ) {
                        Text(
                            text = if (shizukuActive) "Shizuku Active" else "Shizuku Paused",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }

            if (serviceState.connectionStatus == ConnectionStatus.TailscaleOff && !serviceState.isPaused) {
                Surface(
                    color = Color(0xFFDC2626).copy(alpha = if (darkTheme) 0.22f else 0.12f),
                    contentColor = if (darkTheme) Color(0xFFFCA5A5) else Color(0xFFB91C1C),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onOpenTailscale)
                ) {
                    Text(
                        text = "Tailscale disconnected — tap to open Tailscale & keep Battery Unrestricted",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            if (uiState.mediaImagesPartialAccess) {
                Surface(
                    color = Color(0xFFED6C02).copy(alpha = 0.14f),
                    contentColor = Color(0xFFC65102),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(onClick = onRequestMediaImages)
                ) {
                    Text(
                        text = "Limited photo access — choose 'Allow all' for auto-screenshots",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                    )
                }
            }

            // Search bar
            OutlinedTextField(
                value = uiState.searchQuery,
                onValueChange = onSearchQueryChanged,
                placeholder = { Text("Search clipboard history") },
                leadingIcon = {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null
                    )
                },
                trailingIcon = {
                    if (uiState.searchQuery.isNotEmpty()) {
                        IconButton(onClick = { onSearchQueryChanged("") }) {
                            Icon(
                                imageVector = Icons.Default.Clear,
                                contentDescription = "Clear search"
                            )
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            )

            // Filter chips + Clear unpinned action
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState())
                ) {
                    val chipColorsAll = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF4F46E5).copy(alpha = if (darkTheme) 0.34f else 0.16f),
                        selectedLabelColor = if (darkTheme) Color(0xFFC7D2FE) else Color(0xFF3730A3)
                    )
                    val chipColorsLinks = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF0284C7).copy(alpha = if (darkTheme) 0.34f else 0.16f),
                        selectedLabelColor = if (darkTheme) Color(0xFFBAE6FD) else Color(0xFF0369A1)
                    )
                    val chipColorsImages = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFF7C3AED).copy(alpha = if (darkTheme) 0.34f else 0.16f),
                        selectedLabelColor = if (darkTheme) Color(0xFFDDD6FE) else Color(0xFF6D28D9)
                    )
                    val chipColorsPinned = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = Color(0xFFD97706).copy(alpha = if (darkTheme) 0.34f else 0.16f),
                        selectedLabelColor = if (darkTheme) Color(0xFFFDE68A) else Color(0xFFB45309)
                    )
                    FilterChip(
                        selected = uiState.filter == HistoryFilter.ALL,
                        onClick = { onFilterSelected(HistoryFilter.ALL) },
                        colors = chipColorsAll,
                        label = { Text("All") }
                    )
                    FilterChip(
                        selected = uiState.filter == HistoryFilter.LINKS,
                        onClick = { onFilterSelected(HistoryFilter.LINKS) },
                        colors = chipColorsLinks,
                        label = { Text("Links") }
                    )
                    FilterChip(
                        selected = uiState.filter == HistoryFilter.IMAGES,
                        onClick = { onFilterSelected(HistoryFilter.IMAGES) },
                        colors = chipColorsImages,
                        label = { Text("Images") }
                    )
                    FilterChip(
                        selected = uiState.filter == HistoryFilter.PINNED,
                        onClick = { onFilterSelected(HistoryFilter.PINNED) },
                        colors = chipColorsPinned,
                        label = { Text("Pinned") }
                    )
                }

                TextButton(
                    onClick = { showClearDialog = true },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.DeleteSweep,
                        contentDescription = "Clear unpinned",
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("Clear", style = MaterialTheme.typography.labelLarge)
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            // History list
            if (uiState.history.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    val emptyText = when {
                        uiState.searchQuery.isNotBlank() -> "No matches for \"${uiState.searchQuery}\"."
                        uiState.filter == HistoryFilter.LINKS -> "No saved links yet."
                        uiState.filter == HistoryFilter.IMAGES -> "No synced images or screenshots yet."
                        uiState.filter == HistoryFilter.PINNED -> "No pinned items yet."
                        else -> "Copied text or screenshots from your phone or laptop will appear here."
                    }
                    Text(
                        text = emptyText,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(
                        items = uiState.history,
                        key = { it.id }
                    ) { item ->
                        val currentItem by rememberUpdatedState(item)
                        val currentOnDelete by rememberUpdatedState(onDeleteItem)
                        val dismissState = rememberSwipeToDismissBoxState(
                            confirmValueChange = { value ->
                                if (value == SwipeToDismissBoxValue.EndToStart) {
                                    currentOnDelete(currentItem)
                                    true
                                } else {
                                    false
                                }
                            },
                            positionalThreshold = { totalDistance -> totalDistance * 0.40f }
                        )

                        val pastThreshold = dismissState.targetValue == SwipeToDismissBoxValue.EndToStart
                        val bgColor by animateColorAsState(
                            targetValue = if (pastThreshold) {
                                Color(0xFFDC2626)
                            } else {
                                Color(0xFFEF4444).copy(alpha = if (darkTheme) 0.24f else 0.16f)
                            },
                            label = "swipeDeleteBg"
                        )
                        val contentTint by animateColorAsState(
                            targetValue = if (pastThreshold) Color.White else Color(0xFFDC2626),
                            label = "swipeDeleteContent"
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (pastThreshold) 1.15f else 0.88f,
                            label = "swipeDeleteScale"
                        )

                        SwipeToDismissBox(
                            state = dismissState,
                            enableDismissFromStartToEnd = false,
                            enableDismissFromEndToStart = true,
                            backgroundContent = {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(bgColor)
                                        .padding(horizontal = 20.dp),
                                    contentAlignment = Alignment.CenterEnd
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                        modifier = Modifier.scale(iconScale)
                                    ) {
                                        if (pastThreshold) {
                                            Text(
                                                text = "Delete",
                                                style = MaterialTheme.typography.labelLarge,
                                                fontWeight = FontWeight.Bold,
                                                color = contentTint
                                            )
                                        }
                                        Icon(
                                            imageVector = Icons.Default.Delete,
                                            contentDescription = "Delete",
                                            tint = contentTint
                                        )
                                    }
                                }
                            }
                        ) {
                            HistoryItemCard(
                                item = item,
                                isFromPhone = item.originDeviceId == uiState.phoneDeviceId,
                                darkTheme = darkTheme,
                                mediaFile = if (item.contentType == ContentType.IMAGE) resolveMediaFile(item.mediaId) else null,
                                mediaRevision = uiState.mediaRevision,
                                onClick = {
                                    val message = onItemClick(item)
                                    scope.launch {
                                        snackbarHostState.currentSnackbarData?.dismiss()
                                        snackbarHostState.showSnackbar(message)
                                    }
                                },
                                onOpenUrl = { onOpenUrl(item.text) },
                                onTogglePin = { onTogglePin(item) },
                                onDelete = { onDeleteItem(item) }
                            )
                        }
                    }
                }
            }
        }
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("Clear unpinned items?") },
            text = {
                Text("This removes all unpinned clipboard history on both your phone and Windows laptop. Pinned items will be kept.")
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearDialog = false
                        onClearUnpinned()
                    }
                ) {
                    Text("Clear", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showDiagnosticsDialog) {
        AlertDialog(
            onDismissRequest = { showDiagnosticsDialog = false },
            title = { Text("Diagnostics Log") },
            text = {
                val content = if (uiState.diagnosticLines.isEmpty()) {
                    "No diagnostic log entries yet."
                } else {
                    uiState.diagnosticLines.joinToString(separator = "\n")
                }
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(300.dp)
                ) {
                    Text(
                        text = content,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace
                        ),
                        modifier = Modifier
                            .verticalScroll(rememberScrollState())
                            .padding(10.dp)
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showDiagnosticsDialog = false }) {
                    Text("Close")
                }
            },
            dismissButton = {
                TextButton(onClick = onLoadDiagnostics) {
                    Text("Refresh")
                }
            }
        )
    }
}

@Composable
private fun HistoryItemCard(
    item: ClipItem,
    isFromPhone: Boolean,
    darkTheme: Boolean,
    mediaFile: File?,
    mediaRevision: Long,
    onClick: () -> Unit,
    onOpenUrl: () -> Unit,
    onTogglePin: () -> Unit,
    onDelete: () -> Unit
) {
    val canOpenUrl = item.contentType == ContentType.URL && MainUiHelpers.isSafeHttpUrl(item.text)
    val sourceLabel = if (isFromPhone) "Phone" else "Laptop"
    val sourceIcon = if (isFromPhone) Icons.Default.Smartphone else Icons.Default.Laptop
    val relativeTime = remember(item.createdAtMs) {
        MainUiHelpers.formatRelativeTime(item.createdAtMs)
    }

    // Distinct vibrant color themes for Phone (Teal) vs Laptop (Indigo)
    val accentColor = if (isFromPhone) {
        if (darkTheme) Color(0xFF2DD4BF) else Color(0xFF0D9488)
    } else {
        if (darkTheme) Color(0xFF818CF8) else Color(0xFF4F46E5)
    }
    val cardBaseColor = if (darkTheme) Color(0xFF1E293B) else Color(0xFFFFFFFF)
    val cardTintAlpha = if (darkTheme) 0.14f else 0.08f
    val sourceBadgeBg = accentColor.copy(alpha = if (darkTheme) 0.22f else 0.15f)
    val sourceBadgeText = if (isFromPhone) {
        if (darkTheme) Color(0xFF5EEAD4) else Color(0xFF0F766E)
    } else {
        if (darkTheme) Color(0xFFA5B4FC) else Color(0xFF4338CA)
    }
    val linkColor = if (darkTheme) Color(0xFF38BDF8) else Color(0xFF0284C7)
    val imageBadgeColor = if (darkTheme) Color(0xFFC084FC) else Color(0xFF7C3AED)
    val pinBadgeColor = if (darkTheme) Color(0xFFFBBF24) else Color(0xFFD97706)
    val borderStroke = if (item.isPinned) {
        BorderStroke(1.2.dp, pinBadgeColor.copy(alpha = 0.65f))
    } else {
        BorderStroke(1.dp, accentColor.copy(alpha = if (darkTheme) 0.28f else 0.22f))
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = cardBaseColor,
        tonalElevation = 1.dp,
        shadowElevation = 1.dp,
        border = borderStroke
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(accentColor.copy(alpha = cardTintAlpha))
                .height(IntrinsicSize.Min)
        ) {
            // Left color stripe marking Phone (Teal) vs Laptop (Indigo)
            Box(
                modifier = Modifier
                    .width(5.dp)
                    .fillMaxHeight()
                    .background(accentColor)
            )

            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 6.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Surface(
                            color = sourceBadgeBg,
                            shape = RoundedCornerShape(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Icon(
                                    imageVector = sourceIcon,
                                    contentDescription = null,
                                    modifier = Modifier.size(13.dp),
                                    tint = sourceBadgeText
                                )
                                Text(
                                    text = sourceLabel,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = sourceBadgeText
                                )
                            }
                        }

                        if (canOpenUrl) {
                            Surface(
                                color = linkColor.copy(alpha = if (darkTheme) 0.20f else 0.12f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Link,
                                        contentDescription = null,
                                        modifier = Modifier.size(12.dp),
                                        tint = linkColor
                                    )
                                    Text(
                                        text = "Link",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = linkColor
                                    )
                                }
                            }
                        } else if (item.contentType == ContentType.IMAGE) {
                            Surface(
                                color = imageBadgeColor.copy(alpha = if (darkTheme) 0.20f else 0.12f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = "Image",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = imageBadgeColor,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                )
                            }
                        }

                        if (item.isPinned) {
                            Surface(
                                color = pinBadgeColor.copy(alpha = if (darkTheme) 0.22f else 0.15f),
                                shape = RoundedCornerShape(6.dp)
                            ) {
                                Text(
                                    text = "Pinned",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = pinBadgeColor,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }

                    Text(
                        text = relativeTime,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Spacer(modifier = Modifier.height(7.dp))

                if (item.contentType == ContentType.IMAGE) {
                    ImageHistoryPreview(
                        item = item,
                        mediaFile = mediaFile,
                        mediaRevision = mediaRevision
                    )
                } else if (canOpenUrl) {
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            textDecoration = TextDecoration.Underline
                        ),
                        fontWeight = FontWeight.Medium,
                        color = linkColor,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(onClick = onOpenUrl)
                            .padding(vertical = 2.dp, horizontal = 2.dp)
                    )
                } else {
                    Text(
                        text = item.text,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(end = 6.dp)
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (canOpenUrl) {
                        TextButton(
                            onClick = onOpenUrl,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.OpenInBrowser,
                                contentDescription = "Open link",
                                tint = linkColor,
                                modifier = Modifier.size(17.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "Open",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = linkColor
                            )
                        }
                    }
                    TextButton(
                        onClick = onClick,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "Copy & send to laptop",
                            tint = accentColor,
                            modifier = Modifier.size(17.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "Copy",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = accentColor
                        )
                    }
                    IconButton(onClick = onTogglePin) {
                        Icon(
                            imageVector = if (item.isPinned) {
                                Icons.Default.PushPin
                            } else {
                                Icons.Outlined.PushPin
                            },
                            contentDescription = if (item.isPinned) "Unpin" else "Pin",
                            tint = if (item.isPinned) {
                                pinBadgeColor
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.size(19.dp)
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "Delete",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(19.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageHistoryPreview(
    item: ClipItem,
    mediaFile: File?,
    mediaRevision: Long
) {
    val cacheKey = item.mediaId ?: item.id
    var bitmap by remember(item.mediaId, mediaRevision) {
        mutableStateOf(ThumbnailCache.get(cacheKey))
    }

    LaunchedEffect(item.mediaId, mediaRevision, mediaFile?.absolutePath, mediaFile?.lastModified()) {
        val cached = ThumbnailCache.get(cacheKey)
        if (cached != null) {
            bitmap = cached
        } else if (mediaFile != null && mediaFile.exists()) {
            val decoded = withContext(Dispatchers.IO) {
                decodeSampledBitmap(mediaFile)
            }
            if (decoded != null) {
                ThumbnailCache.put(cacheKey, decoded)
                bitmap = decoded
            }
        }
    }

    val dims = if (item.width > 0 && item.height > 0) "${item.width}×${item.height}" else null
    val size = ImageUtils.formatByteSize(item.byteSize).ifBlank { null }
    val badgeText = listOfNotNull(dims, size).joinToString(" · ").ifBlank {
        item.mimeType?.substringAfter('/')?.uppercase() ?: "IMAGE"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(72.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center
        ) {
            val loaded = bitmap
            if (loaded != null) {
                Image(
                    bitmap = loaded.asImageBitmap(),
                    contentDescription = "Synced image thumbnail",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Image,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                text = "Image",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHighest,
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = badgeText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                )
            }
        }
    }
}
