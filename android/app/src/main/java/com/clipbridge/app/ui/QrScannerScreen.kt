package com.clipbridge.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material3.Button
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * CameraX + ZXing QR pairing scanner with a single-scan guard and a manual paste-JSON fallback.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QrScannerScreen(
    pairingError: String?,
    onQrDecoded: (String) -> Boolean,
    onClearError: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionRequested by remember { mutableStateOf(false) }
    var showManualPaste by remember { mutableStateOf(false) }
    var manualJson by remember { mutableStateOf("") }
    var scanLocked by remember { mutableStateOf(false) }
    val scanHandled = remember { AtomicBoolean(false) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        if (!granted) {
            showManualPaste = true
        }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission && !permissionRequested) {
            permissionRequested = true
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Scan Pairing QR") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "Back"
                        )
                    }
                }
            )
        }
    ) { innerPadding ->
        if (hasCameraPermission && !showManualPaste) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                CameraQrPreview(
                    modifier = Modifier.fillMaxSize(),
                    scanHandled = scanHandled,
                    onCodeFound = { raw ->
                        val accepted = onQrDecoded(raw)
                        if (!accepted) {
                            scanLocked = true
                        }
                    }
                )

                // Viewfinder reticle
                Box(
                    modifier = Modifier
                        .size(240.dp)
                        .align(Alignment.Center)
                        .border(
                            border = BorderStroke(3.dp, Color.White.copy(alpha = 0.9f)),
                            shape = RoundedCornerShape(16.dp)
                        )
                )

                // Bottom guidance and fallback controls
                Surface(
                    color = Color.Black.copy(alpha = 0.68f),
                    contentColor = Color.White,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .navigationBarsPadding()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (pairingError != null) {
                            Text(
                                text = pairingError,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFFB4AB),
                                textAlign = TextAlign.Center
                            )
                            if (scanLocked) {
                                OutlinedButton(
                                    onClick = {
                                        onClearError()
                                        scanLocked = false
                                        scanHandled.set(false)
                                    }
                                ) {
                                    Text("Scan Again", color = Color.White)
                                }
                            }
                        } else {
                            Text(
                                text = "Point at the QR code shown in ClipBridge on your Windows laptop.",
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.Center
                            )
                        }
                        TextButton(
                            onClick = {
                                onClearError()
                                showManualPaste = true
                            }
                        ) {
                            Text(
                                text = "Paste setup JSON instead",
                                color = Color.White
                            )
                        }
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (!hasCameraPermission) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CameraAlt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSecondaryContainer
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Camera permission unavailable",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                Text(
                                    text = "You can still pair right now by pasting the setup JSON from your Windows laptop.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }
                }

                Text(
                    text = "Paste setup JSON",
                    style = MaterialTheme.typography.titleMedium
                )
                OutlinedTextField(
                    value = manualJson,
                    onValueChange = {
                        manualJson = it
                        if (pairingError != null) {
                            onClearError()
                        }
                    },
                    label = { Text("Setup JSON") },
                    placeholder = { Text("""{"v":1,"host":"100.x.x.x",...}""") },
                    minLines = 4,
                    maxLines = 8,
                    isError = pairingError != null,
                    textStyle = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = FontFamily.Monospace
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
                if (pairingError != null) {
                    Text(
                        text = pairingError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (hasCameraPermission) {
                        OutlinedButton(
                            onClick = {
                                onClearError()
                                scanLocked = false
                                scanHandled.set(false)
                                showManualPaste = false
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Use Camera")
                        }
                    } else {
                        OutlinedButton(
                            onClick = { cameraPermissionLauncher.launch(Manifest.permission.CAMERA) },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Allow Camera")
                        }
                    }
                    Button(
                        onClick = { onQrDecoded(manualJson) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Save Pairing")
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }
        }
    }
}

@Composable
private fun CameraQrPreview(
    modifier: Modifier = Modifier,
    scanHandled: AtomicBoolean,
    onCodeFound: (String) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    val reader = remember {
        MultiFormatReader().apply {
            setHints(
                mapOf(
                    DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                    DecodeHintType.TRY_HARDER to true
                )
            )
        }
    }

    DisposableEffect(lifecycleOwner, previewView) {
        val analysisExecutor = Executors.newSingleThreadExecutor()
        val providerFuture = ProcessCameraProvider.getInstance(context)
        val mainExecutor = ContextCompat.getMainExecutor(context)
        var boundProvider: ProcessCameraProvider? = null
        var disposed = false

        providerFuture.addListener({
            if (disposed) {
                return@addListener
            }
            try {
                val cameraProvider = providerFuture.get()
                if (disposed) {
                    return@addListener
                }
                boundProvider = cameraProvider

                val preview = Preview.Builder().build().also {
                    it.surfaceProvider = previewView.surfaceProvider
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                analysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    try {
                        if (disposed || scanHandled.get()) {
                            return@setAnalyzer
                        }
                        val decoded = decodeQrFromImageProxy(imageProxy, reader)
                        if (!decoded.isNullOrBlank() && scanHandled.compareAndSet(false, true)) {
                            mainExecutor.execute {
                                onCodeFound(decoded)
                            }
                        }
                    } finally {
                        imageProxy.close()
                    }
                }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis
                )
            } catch (_: Exception) {
                // Camera bind can fail on emulators/devices without rear camera; manual paste remains available.
            }
        }, mainExecutor)

        onDispose {
            disposed = true
            try {
                boundProvider?.unbindAll()
            } catch (_: Exception) {
            }
            analysisExecutor.shutdown()
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier.background(Color.Black)
    )
}

private fun decodeQrFromImageProxy(
    imageProxy: ImageProxy,
    reader: MultiFormatReader
): String? {
    val plane = imageProxy.planes.firstOrNull() ?: return null
    val width = imageProxy.width
    val height = imageProxy.height
    if (width <= 0 || height <= 0) {
        return null
    }

    val yBytes = extractTightYPlane(plane, width, height)
    val source = PlanarYUVLuminanceSource(
        yBytes,
        width,
        height,
        0,
        0,
        width,
        height,
        false
    )
    val bitmap = BinaryBitmap(HybridBinarizer(source))
    return try {
        reader.decodeWithState(bitmap).text
    } catch (_: NotFoundException) {
        null
    } catch (_: Exception) {
        null
    } finally {
        reader.reset()
    }
}

private fun extractTightYPlane(
    plane: ImageProxy.PlaneProxy,
    width: Int,
    height: Int
): ByteArray {
    val buffer = plane.buffer
    val rowStride = plane.rowStride
    val pixelStride = plane.pixelStride
    val output = ByteArray(width * height)

    val rowData = ByteArray(rowStride)
    val originalPos = buffer.position()
    try {
        if (rowStride == width && pixelStride == 1 && buffer.remaining() >= output.size) {
            buffer.get(output)
            return output
        }
        var outIndex = 0
        for (row in 0 until height) {
            val rowStart = originalPos + row * rowStride
            if (rowStart >= buffer.limit()) {
                break
            }
            buffer.position(rowStart)
            val bytesToRead = minOf(rowStride, buffer.remaining())
            buffer.get(rowData, 0, bytesToRead)
            for (col in 0 until width) {
                val srcIndex = col * pixelStride
                output[outIndex++] = if (srcIndex < bytesToRead) rowData[srcIndex] else 0
            }
        }
    } finally {
        buffer.position(originalPos)
    }
    return output
}
