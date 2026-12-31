package com.antigravity.piusbcamera.ui

import android.content.Intent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.ViewColumn
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.antigravity.piusbcamera.media.CapturedMediaItem
import com.antigravity.piusbcamera.network.PiDevice
import com.antigravity.piusbcamera.network.StreamProtocol
import com.antigravity.piusbcamera.streaming.RtspPlayerView
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgDeep = Color(0xFF070B12)
private val PanelDark = Color(0xDD101724)
private val AccentTeal = Color(0xFF22E6C3)
private val RecRed = Color(0xFFFF3B5C)
private val MutedText = Color(0xFF94A3B8)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PiCameraScreen(viewModel: CameraViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    var showConnectSheet by remember { mutableStateOf(false) }
    var showPiConfigSheet by remember { mutableStateOf(false) }
    var showGallerySheet by remember { mutableStateOf(false) }

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearMessage()
    }

    Scaffold(
        containerColor = BgDeep,
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(BgDeep)
                .padding(innerPadding)
        ) {
            // 1. Live Video Viewport (GPU ColorMatrix AWB + pinch-zoom, pan, rotation, mirror, SBS FPV)
            VideoViewport(
                state = state,
                viewModel = viewModel,
                zoomScale = zoomScale,
                panOffset = panOffset,
                onTransform = { zoomDelta, pan ->
                    val newZoom = (zoomScale * zoomDelta).coerceIn(1f, 5f)
                    zoomScale = newZoom
                    panOffset = if (newZoom <= 1.01f) Offset.Zero else (panOffset + pan)
                },
                onResetZoom = {
                    zoomScale = 1f
                    panOffset = Offset.Zero
                },
                onOpenConnect = { showConnectSheet = true }
            )

            // 2. Shutter Flash Feedback
            AnimatedVisibility(
                visible = state.shutterFlash,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.White.copy(alpha = 0.72f))
                )
            }

            // 3. Top Telemetry & Status HUD Bar
            TopTelemetryHud(
                state = state,
                zoomScale = zoomScale,
                onOpenConnect = { showConnectSheet = true },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
            )

            // 4. Bottom Pro Camera Controls & Action Dock
            BottomControlDock(
                state = state,
                onOpenConnect = { showConnectSheet = true },
                onSnapshot = { viewModel.captureSnapshot() },
                onToggleRecord = { viewModel.toggleRecording() },
                onOpenPiSettings = { showPiConfigSheet = true },
                onOpenGallery = {
                    viewModel.refreshGallery()
                    showGallerySheet = true
                },
                onCycleAwb = { viewModel.cycleColorMode() },
                onRotate = { viewModel.rotate90() },
                onMirror = { viewModel.toggleMirror() },
                onSbs = { viewModel.toggleSbsMode() },
                onGrid = { viewModel.toggleGrid() },
                onTimestamp = { viewModel.toggleTimestampHud() },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
            )
        }
    }

    if (showConnectSheet) {
        ModalBottomSheet(
            onDismissRequest = { showConnectSheet = false },
            containerColor = Color(0xFF111826)
        ) {
            ConnectToPiSheet(
                state = state,
                onUrlChange = viewModel::updateUrlInput,
                onProtocolPreset = viewModel::selectProtocolPreset,
                onToggleRtspTcp = viewModel::toggleRtspTcp,
                onScanLan = { viewModel.scanForPiDevices(autoConnectFirst = false) },
                onSelectDevice = { dev, rtsp ->
                    viewModel.connectToDevice(dev, preferRtsp = rtsp)
                    showConnectSheet = false
                },
                onConnect = {
                    viewModel.connect()
                    showConnectSheet = false
                },
                onDisconnect = {
                    viewModel.disconnect()
                    showConnectSheet = false
                }
            )
        }
    }

    if (showPiConfigSheet) {
        ModalBottomSheet(
            onDismissRequest = { showPiConfigSheet = false },
            containerColor = Color(0xFF111826)
        ) {
            PiRemoteConfigSheet(
                state = state,
                onSelectColorMode = viewModel::setColorMode,
                onApply = { w, h, fps, br, ct ->
                    viewModel.applyRemotePiSettings(w, h, fps, br, ct)
                    showPiConfigSheet = false
                }
            )
        }
    }

    if (showGallerySheet) {
        ModalBottomSheet(
            onDismissRequest = { showGallerySheet = false },
            containerColor = Color(0xFF111826)
        ) {
            CapturedGallerySheet(items = state.capturedMedia)
        }
    }
}

@Composable
private fun VideoViewport(
    state: CameraUiState,
    viewModel: CameraViewModel,
    zoomScale: Float,
    panOffset: Offset,
    onTransform: (Float, Offset) -> Unit,
    onResetZoom: () -> Unit,
    onOpenConnect: () -> Unit
) {
    // GPU-accelerated Compose ColorFilter & Android 12+ RenderEffect filter (0% Pi 3B+ CPU cost)
    val activeComposeColorFilter = remember(state.colorMode, state.colorBalance) {
        buildComposeColorFilter(state.colorMode, state.colorBalance)
    }
    val activeAndroidColorFilter = remember(state.colorMode, state.colorBalance) {
        buildAndroidColorMatrixFilter(state.colorMode, state.colorBalance)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { onResetZoom() })
            }
            .pointerInput(Unit) {
                detectTransformGestures { _, pan, zoom, _ ->
                    onTransform(zoom, pan)
                }
            },
        contentAlignment = Alignment.Center
    ) {
        val transformMod = Modifier.graphicsLayer {
            scaleX = zoomScale * (if (state.mirrorHorizontal) -1f else 1f)
            scaleY = zoomScale * (if (state.flipVertical) -1f else 1f)
            translationX = panOffset.x
            translationY = panOffset.y
            rotationZ = state.rotationDeg.toFloat()
        }

        when {
            state.status == ConnectionStatus.DISCONNECTED -> {
                EmptyConnectionPrompt(onOpenConnect = onOpenConnect, isScanning = state.isScanningLan)
            }

            state.status == ConnectionStatus.WAITING_FOR_CAMERA -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.padding(28.dp)
                ) {
                    CircularProgressIndicator(color = AccentTeal)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "Pi 3B+ Connected — Waiting for USB Camera",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Plug your USB/UVC camera into the Raspberry Pi 3B+. Live streaming will start automatically as soon as it is detected.",
                        color = MutedText,
                        fontSize = 13.sp
                    )
                }
            }

            state.status == ConnectionStatus.CONNECTING && state.protocol == StreamProtocol.MJPEG -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = AccentTeal)
                    Spacer(Modifier.height(14.dp))
                    Text("Connecting to Raspberry Pi 3B+...", color = Color.White, fontSize = 15.sp)
                    Text(state.streamUrl, color = MutedText, fontSize = 12.sp)
                }
            }

            state.status == ConnectionStatus.ERROR -> {
                ErrorConnectionCard(
                    url = state.streamUrl,
                    error = state.errorMessage ?: "Connection failed",
                    onRetry = { viewModel.connect() },
                    onConfigure = onOpenConnect
                )
            }

            else -> {
                if (state.sbsFpvMode && state.protocol == StreamProtocol.MJPEG && state.currentBitmap != null) {
                    // Side-by-Side (SBS) dual-eye mode for FPV / VR headsets with GPU AWB ColorFilter
                    Row(modifier = Modifier.fillMaxSize()) {
                        Image(
                            bitmap = state.currentBitmap.asImageBitmap(),
                            contentDescription = "Left Eye Stream",
                            colorFilter = activeComposeColorFilter,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .then(transformMod)
                        )
                        Image(
                            bitmap = state.currentBitmap.asImageBitmap(),
                            contentDescription = "Right Eye Stream",
                            colorFilter = activeComposeColorFilter,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .then(transformMod)
                        )
                    }
                } else if (state.protocol == StreamProtocol.MJPEG) {
                    val bmp = state.currentBitmap
                    if (bmp != null) {
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = "Live Borewell / Pi 3B+ Stream",
                            colorFilter = activeComposeColorFilter,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .then(transformMod)
                        )
                    }
                } else {
                    RtspPlayerView(
                        rtspUrl = state.streamUrl,
                        forceTcp = state.rtspForceTcp,
                        colorFilter = activeAndroidColorFilter,
                        grabber = viewModel.rtspGrabber,
                        onVideoSizeChanged = viewModel::onRtspVideoSize,
                        onStateChanged = viewModel::onRtspStateChanged,
                        modifier = Modifier
                            .fillMaxSize()
                            .then(transformMod)
                    )
                }
            }
        }

        // Rule-of-thirds composition grid overlay
        if (state.showGrid && state.status == ConnectionStatus.LIVE) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val stroke = 1.dp.toPx()
                val gridColor = Color.White.copy(alpha = 0.28f)
                val w3 = size.width / 3f
                val h3 = size.height / 3f
                drawLine(gridColor, Offset(w3, 0f), Offset(w3, size.height), stroke)
                drawLine(gridColor, Offset(w3 * 2f, 0f), Offset(w3 * 2f, size.height), stroke)
                drawLine(gridColor, Offset(0f, h3), Offset(size.width, h3), stroke)
                drawLine(gridColor, Offset(0f, h3 * 2f), Offset(size.width, h3 * 2f), stroke)
            }
        }

        // Live Timestamp + Active GPU AWB Gain HUD Overlay
        if (state.showTimestampHud && state.status == ConnectionStatus.LIVE) {
            val awbBadge = when (state.colorMode) {
                ColorCorrectionMode.AUTO -> {
                    val cb = state.colorBalance
                    String.format(Locale.US, "AWB[R%.2f G%.2f B%.2f E%+.0f]", cb.rGain, cb.gGain, cb.bGain, cb.brightnessOffset)
                }
                ColorCorrectionMode.BOREWELL_PRESET -> "BOREWELL PRESET"
                ColorCorrectionMode.OFF -> null
            }
            LiveClockOverlay(
                cameraLabel = state.telemetry?.cameraName ?: "Pi 3B+ USB Cam",
                awbBadge = awbBadge,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp, bottom = 148.dp)
            )
        }
    }
}

@Composable
private fun LiveClockOverlay(
    cameraLabel: String,
    awbBadge: String?,
    modifier: Modifier = Modifier
) {
    var clockText by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        while (true) {
            clockText = fmt.format(Date())
            delay(1000L)
        }
    }
    Surface(
        modifier = modifier,
        color = Color.Black.copy(alpha = 0.55f),
        shape = RoundedCornerShape(6.dp)
    ) {
        val suffix = if (awbBadge != null) "  •  $awbBadge" else ""
        Text(
            text = "$clockText  •  $cameraLabel$suffix",
            color = Color.White.copy(alpha = 0.9f),
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun TopTelemetryHud(
    state: CameraUiState,
    zoomScale: Float,
    onOpenConnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Connection Status Pill
        Surface(
            color = PanelDark,
            shape = RoundedCornerShape(50),
            modifier = Modifier
                .clip(RoundedCornerShape(50))
                .clickable { onOpenConnect() }
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                val dotColor = when (state.status) {
                    ConnectionStatus.LIVE -> AccentTeal
                    ConnectionStatus.WAITING_FOR_CAMERA -> Color(0xFFFFC107)
                    ConnectionStatus.CONNECTING -> Color(0xFFFFC107)
                    ConnectionStatus.ERROR -> RecRed
                    ConnectionStatus.DISCONNECTED -> MutedText
                }
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(dotColor)
                )
                Spacer(Modifier.width(8.dp))
                val label = when (state.status) {
                    ConnectionStatus.LIVE -> "LIVE • ${state.protocol.name}"
                    ConnectionStatus.WAITING_FOR_CAMERA -> "WAITING FOR USB CAMERA"
                    ConnectionStatus.CONNECTING -> "CONNECTING..."
                    ConnectionStatus.ERROR -> "STREAM ERROR"
                    ConnectionStatus.DISCONNECTED -> "TAP TO CONNECT PI 3B+"
                }
                Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        // Right-side Metrics & REC Timer
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.isRecording) {
                Surface(color = RecRed, shape = RoundedCornerShape(50)) {
                    val mins = state.recordingElapsedSec / 60
                    val secs = state.recordingElapsedSec % 60
                    Text(
                        text = String.format(Locale.US, "● REC %02d:%02d", mins, secs),
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            if (state.status == ConnectionStatus.LIVE) {
                Surface(color = PanelDark, shape = RoundedCornerShape(50)) {
                    val fpsStr = String.format(Locale.US, "%.1f FPS", state.liveFps)
                    val tempStr = state.telemetry?.cpuTempC?.let { String.format(Locale.US, " • %.1f°C", it) } ?: ""
                    val zoomStr = if (zoomScale > 1.05f) String.format(Locale.US, " • %.1fx", zoomScale) else ""
                    Text(
                        text = "${state.videoWidth}×${state.videoHeight} • $fpsStr$tempStr$zoomStr",
                        color = Color.White,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomControlDock(
    state: CameraUiState,
    onOpenConnect: () -> Unit,
    onSnapshot: () -> Unit,
    onToggleRecord: () -> Unit,
    onOpenPiSettings: () -> Unit,
    onOpenGallery: () -> Unit,
    onCycleAwb: () -> Unit,
    onRotate: () -> Unit,
    onMirror: () -> Unit,
    onSbs: () -> Unit,
    onGrid: () -> Unit,
    onTimestamp: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        color = PanelDark,
        shape = RoundedCornerShape(22.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            // Quick Viewport Tool Strip (GPU AWB, Rotate, Mirror, SBS FPV, Grid, Timestamp)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MiniToggleChip(
                    label = state.colorMode.chipLabel,
                    icon = Icons.Default.AutoFixHigh,
                    selected = state.colorMode != ColorCorrectionMode.OFF,
                    onClick = onCycleAwb
                )
                MiniToggleChip(
                    label = "Rotate ${state.rotationDeg}°",
                    icon = Icons.AutoMirrored.Filled.RotateRight,
                    selected = state.rotationDeg != 0,
                    onClick = onRotate
                )
                MiniToggleChip("Mirror", Icons.Default.Flip, state.mirrorHorizontal, onMirror)
                MiniToggleChip("SBS / FPV", Icons.Default.ViewColumn, state.sbsFpvMode, onSbs)
                MiniToggleChip("Grid", Icons.Default.GridOn, state.showGrid, onGrid)
                MiniToggleChip("Timestamp", Icons.Default.AccessTime, state.showTimestampHud, onTimestamp)
            }

            Spacer(Modifier.height(10.dp))

            // Primary Camera Action Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 1. Connect / Discover Pi 3B+
                DockIconAction(
                    icon = Icons.Default.Wifi,
                    label = "Pi Link",
                    active = state.status == ConnectionStatus.LIVE,
                    onClick = onOpenConnect
                )

                // 2. Remote Pi 3B+ V4L2 Camera & GPU AWB Controls
                DockIconAction(
                    icon = Icons.Default.Settings,
                    label = "Pi Cam",
                    active = false,
                    onClick = onOpenPiSettings
                )

                // 3. Record Video (H.264 MP4) Main Shutter
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(62.dp)
                        .clip(CircleShape)
                        .border(3.dp, if (state.isRecording) RecRed else Color.White, CircleShape)
                        .background(if (state.isRecording) RecRed.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f))
                        .clickable { onToggleRecord() }
                ) {
                    Icon(
                        imageVector = if (state.isRecording) Icons.Default.Stop else Icons.Default.Videocam,
                        contentDescription = if (state.isRecording) "Stop Recording" else "Record MP4 Video",
                        tint = if (state.isRecording) RecRed else Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }

                // 4. Capture Snapshot (JPEG)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(AccentTeal.copy(alpha = 0.18f))
                        .border(1.5.dp, AccentTeal, CircleShape)
                        .clickable { onSnapshot() }
                ) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = "Capture Snapshot",
                        tint = AccentTeal,
                        modifier = Modifier.size(24.dp)
                    )
                }

                // 5. Captured Gallery (Photos & MP4s)
                DockIconAction(
                    icon = Icons.Default.PhotoLibrary,
                    label = "Gallery (${state.capturedMedia.size})",
                    active = false,
                    onClick = onOpenGallery
                )
            }
        }
    }
}

@Composable
private fun MiniToggleChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit
) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label, fontSize = 11.sp) },
        leadingIcon = {
            Icon(icon, contentDescription = label, modifier = Modifier.size(15.dp))
        }
    )
}

@Composable
private fun DockIconAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) AccentTeal else Color.White
        )
        Text(
            text = label,
            color = if (active) AccentTeal else MutedText,
            fontSize = 10.sp
        )
    }
}

@Composable
private fun EmptyConnectionPrompt(onOpenConnect: () -> Unit, isScanning: Boolean) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF111927)),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier
            .padding(24.dp)
            .fillMaxWidth()
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(24.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Videocam,
                contentDescription = null,
                tint = AccentTeal,
                modifier = Modifier.size(44.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Pi 3B+ Wireless USB Camera",
                color = Color.White,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Plug your USB/UVC probe or webcam into the Raspberry Pi 3B+, connect over Wi-Fi or Pi Hotspot, and stream live low-latency MJPEG or H.264 RTSP with GPU Auto-AWB.",
                color = MutedText,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onOpenConnect,
                colors = ButtonDefaults.buttonColors(containerColor = AccentTeal, contentColor = Color(0xFF04221C))
            ) {
                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (isScanning) "Scanning Wi-Fi..." else "Discover & Connect Pi 3B+", fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun ErrorConnectionCard(
    url: String,
    error: String,
    onRetry: () -> Unit,
    onConfigure: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF1C131B)),
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier
            .padding(24.dp)
            .fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            Text("Cannot Reach Pi 3B+ Stream", color = RecRed, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            Spacer(Modifier.height(6.dp))
            Text(url, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            Text(error, color = MutedText, fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onRetry) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Retry")
                }
                OutlinedButton(onClick = onConfigure) {
                    Text("Change Pi IP / Protocol")
                }
            }
        }
    }
}

@Composable
private fun ConnectToPiSheet(
    state: CameraUiState,
    onUrlChange: (String) -> Unit,
    onProtocolPreset: (StreamProtocol) -> Unit,
    onToggleRtspTcp: (Boolean) -> Unit,
    onScanLan: () -> Unit,
    onSelectDevice: (PiDevice, Boolean) -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Connect to Raspberry Pi 3B+", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            FilledTonalButton(onClick = onScanLan, enabled = !state.isScanningLan) {
                if (state.isScanningLan) {
                    CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(16.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text(if (state.isScanningLan) "Scanning..." else "Scan Wi-Fi")
            }
        }

        Spacer(Modifier.height(12.dp))

        // Discovered Pi 3B+ Devices
        if (state.discoveredDevices.isNotEmpty()) {
            Text("Discovered on Network", color = AccentTeal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(6.dp))
            state.discoveredDevices.forEach { dev ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2336)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            "${dev.hostname} (${dev.ip}) • ${dev.cameraName}",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp
                        )
                        Text(
                            "${dev.width}×${dev.height} @ ${dev.fps}fps" +
                                (dev.cpuTempC?.let { " • CPU ${it}°C" } ?: ""),
                            color = MutedText,
                            fontSize = 12.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onSelectDevice(dev, false) }) {
                                Text("Connect MJPEG (:8080)")
                            }
                            if (dev.rtspActive) {
                                OutlinedButton(onClick = { onSelectDevice(dev, true) }) {
                                    Text("RTSP H.264 (:8554)")
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // Protocol Mode Selector
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = state.protocol == StreamProtocol.MJPEG,
                onClick = { onProtocolPreset(StreamProtocol.MJPEG) },
                label = { Text("MJPEG Low-Latency (:8080)") }
            )
            FilterChip(
                selected = state.protocol == StreamProtocol.RTSP,
                onClick = { onProtocolPreset(StreamProtocol.RTSP) },
                label = { Text("RTSP H.264 (:8554)") }
            )
        }

        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = state.streamUrl,
            onValueChange = onUrlChange,
            label = { Text("Pi 3B+ Stream URL") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { onUrlChange("http://10.42.0.1:8080/stream.mjpg") }) {
                Text("Pi Hotspot (10.42.0.1)", fontSize = 11.sp)
            }
            OutlinedButton(onClick = { onUrlChange("rtsp://10.42.0.1:8554/cam") }) {
                Text("Hotspot RTSP", fontSize = 11.sp)
            }
        }

        if (state.protocol == StreamProtocol.RTSP) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Force RTP-over-TCP (prevents Wi-Fi packet drop artifacts)", color = MutedText, fontSize = 13.sp)
                Switch(checked = state.rtspForceTcp, onCheckedChange = onToggleRtspTcp)
            }
        }

        Spacer(Modifier.height(14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = onConnect,
                colors = ButtonDefaults.buttonColors(containerColor = AccentTeal, contentColor = Color(0xFF04221C)),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(6.dp))
                Text("Start Live Stream", fontWeight = FontWeight.Bold)
            }
            if (state.status != ConnectionStatus.DISCONNECTED) {
                OutlinedButton(onClick = onDisconnect) {
                    Text("Disconnect")
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun PiRemoteConfigSheet(
    state: CameraUiState,
    onSelectColorMode: (ColorCorrectionMode) -> Unit,
    onApply: (width: Int, height: Int, fps: Int, brightness: Int?, contrast: Int?) -> Unit
) {
    val resolutions = listOf(640 to 480, 1280 to 720, 1920 to 1080)
    val fpsChoices = listOf(15, 24, 30, 60)

    var selectedRes by remember {
        mutableStateOf((state.telemetry?.width ?: state.videoWidth) to (state.telemetry?.height ?: state.videoHeight))
    }
    var selectedFps by remember { mutableIntStateOf(state.telemetry?.fpsTarget ?: 30) }
    var tuneV4l2 by remember { mutableStateOf(false) }
    var brightness by remember { mutableFloatStateOf(128f) }
    var contrast by remember { mutableFloatStateOf(128f) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .navigationBarsPadding()
    ) {
        Text("Pi 3B+ Camera & GPU AWB Controls", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        state.telemetry?.let { t ->
            Text(
                "${t.cameraName} (${t.devicePath}) • Backend: ${t.backend}",
                color = AccentTeal,
                fontSize = 12.sp
            )
        }

        Spacer(Modifier.height(12.dp))
        Text("Phone/Tablet GPU Color Correction (0% Pi CPU)", color = MutedText, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ColorCorrectionMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.colorMode == mode,
                    onClick = { onSelectColorMode(mode) },
                    label = { Text(mode.chipLabel, fontSize = 12.sp) }
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Text("Pi 3B+ Capture Resolution", color = MutedText, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            resolutions.forEach { res ->
                FilterChip(
                    selected = selectedRes == res,
                    onClick = { selectedRes = res },
                    label = { Text("${res.first}×${res.second}") }
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Text("Target Framerate (FPS)", color = MutedText, fontSize = 13.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            fpsChoices.forEach { fps ->
                FilterChip(
                    selected = selectedFps == fps,
                    onClick = { selectedFps = fps },
                    label = { Text("$fps FPS") }
                )
            }
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Send V4L2 Hardware Image Controls", color = MutedText, fontSize = 13.sp)
            Switch(checked = tuneV4l2, onCheckedChange = { tuneV4l2 = it })
        }

        if (tuneV4l2) {
            Text("Brightness: ${brightness.toInt()}", color = Color.White, fontSize = 12.sp)
            Slider(value = brightness, onValueChange = { brightness = it }, valueRange = 0f..255f)
            Text("Contrast: ${contrast.toInt()}", color = Color.White, fontSize = 12.sp)
            Slider(value = contrast, onValueChange = { contrast = it }, valueRange = 0f..255f)
        }

        Spacer(Modifier.height(14.dp))
        Button(
            onClick = {
                onApply(
                    selectedRes.first,
                    selectedRes.second,
                    selectedFps,
                    if (tuneV4l2) brightness.toInt() else null,
                    if (tuneV4l2) contrast.toInt() else null
                )
            },
            colors = ButtonDefaults.buttonColors(containerColor = AccentTeal, contentColor = Color(0xFF04221C)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Apply on Raspberry Pi 3B+", fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun CapturedGallerySheet(items: List<CapturedMediaItem>) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .navigationBarsPadding()
    ) {
        Text("Captured Snapshots & Recordings", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text("Saved to Pictures/PiUsbCamera & Movies/PiUsbCamera", color = MutedText, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))

        if (items.isEmpty()) {
            Text(
                "No snapshots or MP4 videos recorded yet. Tap the teal camera icon or red video button while streaming!",
                color = MutedText,
                fontSize = 13.sp,
                modifier = Modifier.padding(vertical = 24.dp)
            )
        } else {
            LazyColumn(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.height(340.dp)
            ) {
                items(items) { item ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1A2336)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = if (item.isVideo) Icons.Default.Videocam else Icons.Default.CameraAlt,
                                    contentDescription = null,
                                    tint = if (item.isVideo) RecRed else AccentTeal
                                )
                                Spacer(Modifier.width(10.dp))
                                Column {
                                    Text(
                                        item.displayName,
                                        color = Color.White,
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    val kb = (item.sizeBytes / 1024L).coerceAtLeast(1L)
                                    Text(
                                        if (kb >= 1024) "${kb / 1024} MB" else "$kb KB",
                                        color = MutedText,
                                        fontSize = 12.sp
                                    )
                                }
                            }
                            Row {
                                IconButton(
                                    onClick = {
                                        val mime = if (item.isVideo) "video/mp4" else "image/jpeg"
                                        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                                            setDataAndType(item.uri, mime)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        runCatching { context.startActivity(viewIntent) }
                                    }
                                ) {
                                    Icon(Icons.Default.PlayArrow, contentDescription = "Open", tint = Color.White)
                                }
                                IconButton(
                                    onClick = {
                                        val mime = if (item.isVideo) "video/mp4" else "image/jpeg"
                                        val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                            type = mime
                                            putExtra(Intent.EXTRA_STREAM, item.uri)
                                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                        }
                                        runCatching {
                                            context.startActivity(Intent.createChooser(shareIntent, "Share Capture"))
                                        }
                                    }
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = "Share", tint = AccentTeal)
                                }
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
    }
}
