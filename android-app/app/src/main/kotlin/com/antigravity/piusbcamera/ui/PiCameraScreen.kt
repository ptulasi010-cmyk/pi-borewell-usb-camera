package com.antigravity.piusbcamera.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.RotateRight
import androidx.compose.material.icons.filled.AccessTime
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.ViewColumn
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.antigravity.piusbcamera.media.CapturedMediaItem
import com.antigravity.piusbcamera.network.BorewellColorConfig
import com.antigravity.piusbcamera.network.PiDevice
import com.antigravity.piusbcamera.network.StreamProtocol
import com.antigravity.piusbcamera.streaming.RtspPlayerView
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgDeep = Color(0xFF000000)
private val DrawerBg = Color(0xF5121216)
private val PanelDark = Color(0xCC0E1522)
private val AccentCyan = Color(0xFF00E5FF)
private val AccentTeal = Color(0xFF22E6C3)
private val DepthGold = Color(0xFFFFD54F)
private val RecRed = Color(0xFFE53935)
private val SnapBlue = Color(0xFF039BE5)
private val MutedText = Color(0xFF94A3B8)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PiCameraScreen(viewModel: CameraViewModel = viewModel()) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var showConnectSheet by remember { mutableStateOf(false) }
    var showGallerySheet by remember { mutableStateOf(false) }
    var pendingPowerAction by remember { mutableStateOf<String?>(null) }

    var zoomScale by remember { mutableFloatStateOf(1f) }
    var panOffset by remember { mutableStateOf(Offset.Zero) }

    val gpsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            viewModel.setGpsEnabled(true)
        } else {
            viewModel.postUserMessage("Location permission is needed to stamp Borewell GPS coordinates")
        }
    }

    val handleToggleGps: (Boolean) -> Unit = { wantEnable ->
        if (!wantEnable) {
            viewModel.setGpsEnabled(false)
        } else if (viewModel.hasGpsPermission()) {
            viewModel.setGpsEnabled(true)
        } else {
            gpsPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshGpsLocationServiceState()
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearMessage()
    }

    LaunchedEffect(state.piSdRecordingDownloadUrl) {
        val dlUrl = state.piSdRecordingDownloadUrl ?: return@LaunchedEffect
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(dlUrl)))
        }
        viewModel.clearPiSdDownloadUrl()
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = zoomScale <= 1.02f,
        drawerContent = {
            ModalDrawerSheet(
                drawerContainerColor = DrawerBg,
                modifier = Modifier.width(322.dp)
            ) {
                BorewellControlsDrawer(
                    state = state,
                    onClose = { scope.launch { drawerState.close() } },
                    onOpenConnect = {
                        scope.launch { drawerState.close() }
                        showConnectSheet = true
                    },
                    onToggleGps = handleToggleGps,
                    onCopyGpsSurvey = {
                        val coord = state.gpsCoordinate
                        if (coord != null) {
                            val summary = coord.formatSurveySummary(
                                depthFt = state.telemetry?.depthFt ?: 0.0,
                                depthM = state.telemetry?.depthM ?: 0.0
                            )
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("Borewell GPS", summary))
                            viewModel.postUserMessage("Copied Borewell GPS & Depth to clipboard")
                        }
                    },
                    onOpenGpsInMaps = {
                        val coord = state.gpsCoordinate
                        if (coord != null) {
                            val depthStr = String.format(Locale.US, "%.1fft", state.telemetry?.depthFt ?: 0.0)
                            val uri = Uri.parse(
                                "geo:${coord.latitude},${coord.longitude}?q=${coord.latitude},${coord.longitude}(Borewell+$depthStr)"
                            )
                            runCatching {
                                context.startActivity(Intent(Intent.ACTION_VIEW, uri))
                            }.onFailure {
                                viewModel.postUserMessage("No Maps app installed on device")
                            }
                        }
                    },
                    onOpenSystemLocationSettings = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }
                    },
                    onAdjustDepth = viewModel::adjustBorewellDepth,
                    onToggleColorBw = viewModel::toggleBorewellColorBw,
                    onSelectFilterMode = viewModel::setColorMode,
                    onUpdateColorCfg = { cfg -> viewModel.updateBorewellColorConfig(cfg, syncToPi = true) },
                    onResetPreservedDefaults = viewModel::resetPreservedBorewellColor,
                    onRotate = viewModel::rotate90,
                    onMirror = viewModel::toggleMirror,
                    onSbs = viewModel::toggleSbsMode,
                    onGrid = viewModel::toggleGrid,
                    onTimestamp = viewModel::toggleTimestampHud,
                    onTogglePiSdRec = viewModel::toggleAlsoRecordOnPiSd,
                    onRequestPowerAction = { action -> pendingPowerAction = action }
                )
            }
        }
    ) {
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
                // 1. Live Fullscreen Video Viewport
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
                    onOpenConnect = { showConnectSheet = true },
                    onOpenLocationSettings = {
                        runCatching {
                            context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                        }
                    }
                )

                // 2. Snapshot Shutter Flash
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

                // 3. Top Borewell Bar: [☰ Drawer Button] + [Status Pill] + [Gold 0.0 ft Depth Badge]
                TopBorewellHud(
                    state = state,
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onOpenConnect = { showConnectSheet = true },
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .statusBarsPadding()
                )

                // 4. Clean Single-Row Bottom Action Dock (NO cluttering Filter/AWB chip row!)
                BottomBorewellDock(
                    state = state,
                    onOpenConnect = { showConnectSheet = true },
                    onOpenDrawer = { scope.launch { drawerState.open() } },
                    onSnapshot = viewModel::captureSnapshot,
                    onToggleRecord = viewModel::toggleRecording,
                    onOpenGallery = {
                        viewModel.refreshGallery()
                        showGallerySheet = true
                    },
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .navigationBarsPadding()
                )
            }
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
                onPortPreset = viewModel::selectPortPreset,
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

    if (showGallerySheet) {
        ModalBottomSheet(
            onDismissRequest = { showGallerySheet = false },
            containerColor = Color(0xFF111826)
        ) {
            CapturedGallerySheet(items = state.capturedMedia)
        }
    }

    pendingPowerAction?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingPowerAction = null },
            title = { Text("Confirm Raspberry Pi ${action.replaceFirstChar { it.uppercase() }}") },
            text = {
                Text("Are you sure you want to $action the Raspberry Pi 3B+ Borewell camera unit?")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.sendPiPowerAction(action)
                        pendingPowerAction = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (action == "shutdown") Color(0xFFC62828) else Color(0xFFEF6C00)
                    )
                ) {
                    Text(action.uppercase(), color = Color.White)
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingPowerAction = null }) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun TopBorewellHud(
    state: CameraUiState,
    onOpenDrawer: () -> Unit,
    onOpenConnect: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showMetricInBadge by remember { mutableStateOf(false) }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(
                color = Color(0xBF141414),
                shape = CircleShape,
                modifier = Modifier
                    .size(42.dp)
                    .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                    .clip(CircleShape)
                    .clickable { onOpenDrawer() }
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Menu, contentDescription = "Borewell Controls", tint = Color.White)
                }
            }

            Surface(
                color = PanelDark,
                shape = RoundedCornerShape(50),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable { onOpenConnect() }
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp)
                ) {
                    val dotColor = when (state.status) {
                        ConnectionStatus.LIVE -> AccentTeal
                        ConnectionStatus.WAITING_FOR_CAMERA -> DepthGold
                        ConnectionStatus.CONNECTING -> DepthGold
                        ConnectionStatus.ERROR -> RecRed
                        ConnectionStatus.DISCONNECTED -> MutedText
                    }
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(dotColor)
                    )
                    Spacer(Modifier.width(7.dp))
                    val label = when (state.status) {
                        ConnectionStatus.LIVE -> {
                            val fpsStr = String.format(Locale.US, "%.1f FPS", state.liveFps)
                            "LIVE • $fpsStr"
                        }
                        ConnectionStatus.WAITING_FOR_CAMERA -> "NO USB CAMERA"
                        ConnectionStatus.CONNECTING -> "CONNECTING..."
                        ConnectionStatus.ERROR -> "RECONNECTING..."
                        ConnectionStatus.DISCONNECTED -> "CONNECT PI"
                    }
                    Text(label, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.isRecording) {
                Surface(color = RecRed, shape = RoundedCornerShape(50)) {
                    val mins = state.recordingElapsedSec / 60
                    val secs = state.recordingElapsedSec % 60
                    Text(
                        text = String.format(Locale.US, "● %02d:%02d", mins, secs),
                        color = Color.White,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }

            val depthFt = state.telemetry?.depthFt ?: 0.0
            val depthM = state.telemetry?.depthM ?: 0.0
            val badgeText = if (showMetricInBadge) {
                String.format(Locale.US, "%.1f ft (%.2f m)", depthFt, depthM)
            } else {
                String.format(Locale.US, "%.1f ft", depthFt)
            }

            Surface(
                color = Color(0xB8000000),
                shape = RoundedCornerShape(18.dp),
                modifier = Modifier
                    .border(1.5.dp, DepthGold, RoundedCornerShape(18.dp))
                    .clip(RoundedCornerShape(18.dp))
                    .clickable { showMetricInBadge = !showMetricInBadge }
            ) {
                Text(
                    text = badgeText,
                    color = DepthGold,
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                )
            }
        }
    }
}

@Composable
private fun BorewellControlsDrawer(
    state: CameraUiState,
    onClose: () -> Unit,
    onOpenConnect: () -> Unit,
    onToggleGps: (Boolean) -> Unit,
    onCopyGpsSurvey: () -> Unit,
    onOpenGpsInMaps: () -> Unit,
    onOpenSystemLocationSettings: () -> Unit,
    onAdjustDepth: (String, Float) -> Unit,
    onToggleColorBw: () -> Unit,
    onSelectFilterMode: (ColorCorrectionMode) -> Unit,
    onUpdateColorCfg: (BorewellColorConfig) -> Unit,
    onResetPreservedDefaults: () -> Unit,
    onRotate: () -> Unit,
    onMirror: () -> Unit,
    onSbs: () -> Unit,
    onGrid: () -> Unit,
    onTimestamp: () -> Unit,
    onTogglePiSdRec: (Boolean) -> Unit,
    onRequestPowerAction: (String) -> Unit
) {
    var showSliders by remember { mutableStateOf(false) }
    val cfg = state.borewellColor
    val t = state.telemetry

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Borewell Controls", color = AccentCyan, fontWeight = FontWeight.Bold, fontSize = 17.sp)
            IconButton(onClick = onClose) {
                Icon(Icons.Default.Close, contentDescription = "Close", tint = Color.White)
            }
        }
        HorizontalDivider(color = Color(0xFF333333))

        // 1. Live Optical-Flow Telemetry 2x2 Grid
        DrawerSectionTitle("LIVE TELEMETRY")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            TelemetryMiniCard(
                label = "Depth (m)",
                value = String.format(Locale.US, "%.2f m", t?.depthM ?: 0.0),
                sub = t?.let { String.format(Locale.US, "±10%%: %.1f–%.1fm", it.minDepthM, it.maxDepthM) },
                modifier = Modifier.weight(1f)
            )
            TelemetryMiniCard(
                label = "Speed",
                value = String.format(Locale.US, "%.3f m/s", t?.velocityMps ?: 0.0),
                sub = String.format(Locale.US, "%.1f ft", t?.depthFt ?: 0.0),
                modifier = Modifier.weight(1f)
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            TelemetryMiniCard(
                label = "CPU Temp",
                value = t?.cpuTempC?.let { String.format(Locale.US, "%.1f °C", it) } ?: "-- °C",
                sub = "Pi 3B+ SoC",
                modifier = Modifier.weight(1f)
            )
            TelemetryMiniCard(
                label = "FPS / Pts",
                value = if (t != null) {
                    String.format(Locale.US, "%.1f | %d", t.fpsActual, t.trackedPoints)
                } else {
                    String.format(Locale.US, "%.1f | --", state.liveFps)
                },
                sub = "Optical Flow",
                modifier = Modifier.weight(1f)
            )
        }
        Text(
            text = t?.statusText ?: "Tap Pi Connection to scan ports 5000 / 8080 / 80",
            color = Color(0xFF80E27E),
            fontSize = 11.5.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp)
                .clickable { onOpenConnect() }
        )

        // 2. Manual Depth Adjustment
        DrawerSectionTitle("MANUAL DEPTH")
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
            DrawerActionBtn("-10 ft", Modifier.weight(1f)) { onAdjustDepth("delta", -10f) }
            DrawerActionBtn("-1 ft", Modifier.weight(1f)) { onAdjustDepth("delta", -1f) }
            DrawerActionBtn("+1 ft", Modifier.weight(1f)) { onAdjustDepth("delta", 1f) }
            DrawerActionBtn("+10 ft", Modifier.weight(1f)) { onAdjustDepth("delta", 10f) }
        }
        Spacer(Modifier.height(6.dp))
        DrawerActionBtn("Reset Depth to 0.0 ft", Modifier.fillMaxWidth()) {
            onAdjustDepth("reset", 0f)
        }

        // 3. Borewell Site GPS (Offline Hardware GNSS + Geotagging)
        DrawerSectionTitle("BOREWELL SITE GPS")
        Surface(
            color = Color(0xFF1A212D),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .border(1.dp, Color(0xFF2D3B50), RoundedCornerShape(10.dp))
        ) {
            Column(modifier = Modifier.padding(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.LocationOn,
                            contentDescription = null,
                            tint = if (state.gpsEnabled) AccentTeal else MutedText,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "GPS Overlay & EXIF Tag",
                            color = Color.White,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Switch(checked = state.gpsEnabled, onCheckedChange = onToggleGps)
                }

                if (state.gpsEnabled) {
                    Spacer(Modifier.height(6.dp))
                    val coord = state.gpsCoordinate
                    if (!state.gpsLocationServicesOn) {
                        Text(
                            "Device Location Services are turned OFF.",
                            color = DepthGold,
                            fontSize = 11.5.sp
                        )
                        Spacer(Modifier.height(6.dp))
                        DrawerActionBtn("Turn On Device Location", Modifier.fillMaxWidth()) {
                            onOpenSystemLocationSettings()
                        }
                    } else if (coord == null) {
                        Text(
                            "Acquiring GNSS/GPS satellite lock (works offline)...",
                            color = DepthGold,
                            fontSize = 11.5.sp
                        )
                    } else {
                        Text(
                            text = coord.formatLatLonHemisphere(),
                            color = AccentTeal,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.5.sp
                        )
                        val altStr = coord.altitudeM?.let { String.format(Locale.US, "Alt %.1f m • ", it) } ?: ""
                        val accStr = coord.accuracyM?.let { String.format(Locale.US, "±%.1f m", it) } ?: "Fix active"
                        Text(
                            text = "${altStr}Accuracy $accStr (${coord.provider.uppercase()})",
                            color = MutedText,
                            fontSize = 11.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                            OutlinedButton(
                                onClick = onCopyGpsSurvey,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Copy GPS", fontSize = 11.sp)
                            }
                            OutlinedButton(
                                onClick = onOpenGpsInMaps,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.Map, contentDescription = null, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Maps Pin", fontSize = 11.sp)
                            }
                        }
                    }
                }
            }
        }

        // 4. Color & 9 Borewell Filter Presets (Moved cleanly inside Drawer!)
        DrawerSectionTitle("BOREWELL FILTER PRESETS")
        Button(
            onClick = onToggleColorBw,
            colors = ButtonDefaults.buttonColors(
                containerColor = if (cfg.colorMode) Color(0xFF2E7D32) else Color(0xFF546E7A)
            ),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                if (cfg.colorMode) "● Backend Color Mode" else "○ Backend B&W Mode",
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
        }

        Spacer(Modifier.height(6.dp))

        // 2-Column Grid of all 9 Borewell & Inspection GPU Filters
        val modes = ColorCorrectionMode.entries
        for (i in modes.indices step 2) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 3.dp)
            ) {
                FilterPresetCard(
                    mode = modes[i],
                    selected = state.colorMode == modes[i],
                    onClick = { onSelectFilterMode(modes[i]) },
                    modifier = Modifier.weight(1f)
                )
                if (i + 1 < modes.size) {
                    FilterPresetCard(
                        mode = modes[i + 1],
                        selected = state.colorMode == modes[i + 1],
                        onClick = { onSelectFilterMode(modes[i + 1]) },
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        Button(
            onClick = { showSliders = !showSliders },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF37474F)),
            shape = RoundedCornerShape(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(if (showSliders) "Hide Custom Sliders" else "Fine-Tune Color Sliders", color = Color.White)
        }

        if (showSliders) {
            Spacer(Modifier.height(6.dp))
            Surface(
                color = Color(0xFF16161A),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Color(0xFF2C2C34), RoundedCornerShape(8.dp))
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Text("COLOR MATRIX (PI BACKEND)", color = MutedText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    ColorSliderRow("Red Ratio", cfg.rRatio, 0.2f..2.0f, "%.2f") {
                        onUpdateColorCfg(cfg.copy(rRatio = it))
                    }
                    ColorSliderRow("Green Ratio", cfg.gRatio, 0.2f..2.0f, "%.2f") {
                        onUpdateColorCfg(cfg.copy(gRatio = it))
                    }
                    ColorSliderRow("Blue Ratio", cfg.bRatio, 0.2f..2.0f, "%.2f") {
                        onUpdateColorCfg(cfg.copy(bRatio = it))
                    }
                    ColorSliderRow("HSV Saturation", cfg.sat, 0.0f..3.0f, "%.2f") {
                        onUpdateColorCfg(cfg.copy(sat = it))
                    }
                    ColorSliderRow("HSV Hue", cfg.hue, -90f..90f, "%.0f") {
                        onUpdateColorCfg(cfg.copy(hue = it))
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("DISPLAY FILTERS (ANDROID GPU)", color = MutedText, fontSize = 10.sp, fontWeight = FontWeight.Bold)
                    ColorSliderRow("Brightness (%)", cfg.cssBright, 50f..200f, "%.0f%%") {
                        onUpdateColorCfg(cfg.copy(cssBright = it))
                    }
                    ColorSliderRow("Contrast (%)", cfg.cssContrast, 50f..200f, "%.0f%%") {
                        onUpdateColorCfg(cfg.copy(cssContrast = it))
                    }
                    ColorSliderRow("Display Sat (%)", cfg.cssSat, 0f..200f, "%.0f%%") {
                        onUpdateColorCfg(cfg.copy(cssSat = it))
                    }
                    ColorSliderRow("Display Hue (°)", cfg.cssHue, -180f..180f, "%.0f°") {
                        onUpdateColorCfg(cfg.copy(cssHue = it))
                    }
                    ColorSliderRow("Sepia (%)", cfg.cssSepia, 0f..100f, "%.0f%%") {
                        onUpdateColorCfg(cfg.copy(cssSepia = it))
                    }
                    ColorSliderRow("Yellow Balance", cfg.yellowBal, -100f..100f, "%.0f") {
                        onUpdateColorCfg(cfg.copy(yellowBal = it))
                    }

                    Spacer(Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = onResetPreservedDefaults,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Reset Preserved Defaults", fontSize = 12.sp)
                    }
                }
            }
        }

        // 5. Viewport & Overlay Options (Moved from bottom screen row into Drawer!)
        DrawerSectionTitle("VIEWPORT & OVERLAY")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            MiniToggleChip(
                label = "Rotate ${state.rotationDeg}°",
                icon = Icons.AutoMirrored.Filled.RotateRight,
                selected = state.rotationDeg != 0,
                onClick = onRotate
            )
            MiniToggleChip("Mirror", Icons.Default.Flip, state.mirrorHorizontal, onMirror)
            MiniToggleChip("SBS / FPV", Icons.Default.ViewColumn, state.sbsFpvMode, onSbs)
            MiniToggleChip("Grid", Icons.Default.GridOn, state.showGrid, onGrid)
            MiniToggleChip("HUD", Icons.Default.AccessTime, state.showTimestampHud, onTimestamp)
        }

        // 6. Recording Options & Pi Connection
        DrawerSectionTitle("RECORDING & PI LINK")
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Also Record on Pi SD (/home/pi/captures)", color = Color.LightGray, fontSize = 12.sp)
            Switch(checked = state.alsoRecordOnPiSd, onCheckedChange = onTogglePiSdRec)
        }
        Spacer(Modifier.height(6.dp))
        DrawerActionBtn("Pi Wi-Fi / Multi-Port Setup (5000 / 8080 / 80)", Modifier.fillMaxWidth()) {
            onOpenConnect()
        }

        // 7. Raspberry Pi System Power (/system)
        DrawerSectionTitle("RASPBERRY PI SYSTEM")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = { onRequestPowerAction("reboot") },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF6C00)),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text("Reboot", color = Color.White, fontWeight = FontWeight.Bold)
            }
            Button(
                onClick = { onRequestPowerAction("shutdown") },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.weight(1f)
            ) {
                Text("Shutdown", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun FilterPresetCard(
    mode: ColorCorrectionMode,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val bg = if (selected) AccentTeal.copy(alpha = 0.16f) else Color(0xFF1B2029)
    val borderCol = if (selected) AccentTeal else Color(0xFF2F3847)
    Surface(
        color = bg,
        shape = RoundedCornerShape(9.dp),
        modifier = modifier
            .border(1.2.dp, borderCol, RoundedCornerShape(9.dp))
            .clip(RoundedCornerShape(9.dp))
            .clickable { onClick() }
    ) {
        Column(modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp)) {
            Text(
                text = mode.displayName,
                color = if (selected) AccentTeal else Color.White,
                fontWeight = FontWeight.Bold,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = mode.subtitle,
                color = MutedText,
                fontSize = 9.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun DrawerSectionTitle(text: String) {
    Text(
        text = text,
        color = Color(0xFF999999),
        fontSize = 11.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(top = 14.dp, bottom = 6.dp)
    )
}

@Composable
private fun TelemetryMiniCard(
    label: String,
    value: String,
    sub: String?,
    modifier: Modifier = Modifier
) {
    Surface(
        color = Color(0xFF222226),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.border(1.dp, Color(0xFF333338), RoundedCornerShape(8.dp))
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(vertical = 7.dp, horizontal = 6.dp)
        ) {
            Text(label, color = Color(0xFFAAAAAA), fontSize = 10.5.sp)
            Text(value, color = AccentCyan, fontWeight = FontWeight.Bold, fontSize = 14.5.sp)
            if (sub != null) {
                Text(sub, color = Color(0xFF777777), fontSize = 9.5.sp, maxLines = 1)
            }
        }
    }
}

@Composable
private fun DrawerActionBtn(label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2E3440)),
        shape = RoundedCornerShape(8.dp),
        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
        modifier = modifier
    ) {
        Text(label, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp, maxLines = 1)
    }
}

@Composable
private fun ColorSliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    fmt: String,
    onValueChange: (Float) -> Unit
) {
    Column(modifier = Modifier.padding(top = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = Color(0xFFCCCCCC), fontSize = 11.5.sp)
            Text(String.format(Locale.US, fmt, value), color = AccentCyan, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
        }
        Slider(
            value = value.coerceIn(range.start, range.endInclusive),
            onValueChange = onValueChange,
            valueRange = range,
            modifier = Modifier.height(28.dp)
        )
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
    onOpenConnect: () -> Unit,
    onOpenLocationSettings: () -> Unit
) {
    val activeComposeColorFilter = remember(state.colorMode, state.colorBalance, state.borewellColor) {
        buildComposeColorFilter(state.colorMode, state.colorBalance, state.borewellColor)
    }
    val activeAndroidColorFilter = remember(state.colorMode, state.colorBalance, state.borewellColor) {
        buildAndroidColorMatrixFilter(state.colorMode, state.colorBalance, state.borewellColor)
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
                    CircularProgressIndicator(color = DepthGold)
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "Pi 3B+ Connected — Waiting for MacroSilicon / USB Camera",
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Check MacroSilicon USB capture card & camera power. Live streaming will start automatically as soon as video signal arrives.",
                        color = MutedText,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }

            state.status == ConnectionStatus.CONNECTING && state.protocol == StreamProtocol.MJPEG && state.currentBitmap == null -> {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(color = AccentTeal)
                    Spacer(Modifier.height(14.dp))
                    Text("Connecting to Borewell Pi 3B+...", color = Color.White, fontSize = 14.sp)
                    Text(state.streamUrl, color = MutedText, fontSize = 12.sp)
                }
            }

            state.status == ConnectionStatus.ERROR && state.currentBitmap == null -> {
                ErrorConnectionCard(
                    url = state.streamUrl,
                    error = state.errorMessage ?: "Connection interrupted — auto-retrying...",
                    onRetry = { viewModel.connect() },
                    onConfigure = onOpenConnect
                )
            }

            else -> {
                if (state.sbsFpvMode && state.protocol == StreamProtocol.MJPEG && state.currentBitmap != null) {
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
                            contentDescription = "Live Borewell Stream",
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

        // Live Timestamp + Borewell Depth + Site GPS HUD Overlay
        if ((state.showTimestampHud && state.status == ConnectionStatus.LIVE) || state.gpsEnabled) {
            val t = state.telemetry
            val depthSummary = if (t != null) {
                String.format(Locale.US, "Depth %.1f ft (%.2f m) • %.3f m/s", t.depthFt, t.depthM, t.velocityMps)
            } else {
                "Borewell Cam"
            }
            val gpsStatusLine = when {
                !state.gpsEnabled -> null
                !state.gpsLocationServicesOn -> "GPS OFF on phone — Tap to enable Location"
                state.gpsCoordinate == null -> "GPS Acquiring satellite lock..."
                else -> state.gpsCoordinate.formatHudLine()
            }
            LiveClockOverlay(
                showClock = state.showTimestampHud && state.status == ConnectionStatus.LIVE,
                infoLabel = depthSummary,
                gpsLine = gpsStatusLine,
                onClickGps = if (state.gpsEnabled && !state.gpsLocationServicesOn) onOpenLocationSettings else null,
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 14.dp, bottom = 104.dp)
            )
        }
    }
}

@Composable
private fun LiveClockOverlay(
    showClock: Boolean,
    infoLabel: String,
    gpsLine: String?,
    onClickGps: (() -> Unit)?,
    modifier: Modifier = Modifier
) {
    var clockText by remember { mutableStateOf("") }
    LaunchedEffect(showClock) {
        if (!showClock) return@LaunchedEffect
        val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        while (true) {
            clockText = fmt.format(Date())
            delay(1000L)
        }
    }
    Surface(
        modifier = modifier.then(if (onClickGps != null) Modifier.clickable { onClickGps() } else Modifier),
        color = Color.Black.copy(alpha = 0.65f),
        shape = RoundedCornerShape(8.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)) {
            if (showClock) {
                Text(
                    text = "$clockText  •  $infoLabel",
                    color = Color.White.copy(alpha = 0.94f),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (gpsLine != null) {
                Text(
                    text = gpsLine,
                    color = AccentTeal,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
private fun BottomBorewellDock(
    state: CameraUiState,
    onOpenConnect: () -> Unit,
    onOpenDrawer: () -> Unit,
    onSnapshot: () -> Unit,
    onToggleRecord: () -> Unit,
    onOpenGallery: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        color = PanelDark,
        shape = RoundedCornerShape(24.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            DockIconAction(
                icon = Icons.Default.Wifi,
                label = "Pi Link",
                active = state.status == ConnectionStatus.LIVE,
                onClick = onOpenConnect
            )

            DockIconAction(
                icon = Icons.Default.Menu,
                label = "Filters",
                active = state.colorMode != ColorCorrectionMode.OFF,
                onClick = onOpenDrawer
            )

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(58.dp)
                        .clip(CircleShape)
                        .background(if (state.isRecording) Color(0xFFB71C1C) else RecRed)
                        .border(3.dp, if (state.isRecording) Color(0xFFFF8A80) else Color.White.copy(alpha = 0.88f), CircleShape)
                        .clickable { onToggleRecord() }
                ) {
                    Icon(
                        imageVector = if (state.isRecording) Icons.Default.Stop else Icons.Default.Videocam,
                        contentDescription = "Record Video",
                        tint = Color.White,
                        modifier = Modifier.size(25.dp)
                    )
                }
                Text(
                    if (state.isRecording) "STOP" else "RECORD",
                    color = Color.White,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            }

            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(54.dp)
                        .clip(CircleShape)
                        .background(SnapBlue)
                        .border(2.5.dp, Color.White.copy(alpha = 0.88f), CircleShape)
                        .clickable { onSnapshot() }
                ) {
                    Icon(
                        imageVector = Icons.Default.CameraAlt,
                        contentDescription = "Capture Snapshot",
                        tint = Color.White,
                        modifier = Modifier.size(23.dp)
                    )
                }
                Text("SNAP", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold)
            }

            DockIconAction(
                icon = Icons.Default.PhotoLibrary,
                label = "Gallery (${state.capturedMedia.size})",
                active = false,
                onClick = onOpenGallery
            )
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
                tint = DepthGold,
                modifier = Modifier.size(44.dp)
            )
            Spacer(Modifier.height(12.dp))
            Text(
                text = "Pi 3B+ Borewell Wireless Camera",
                color = Color.White,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold
            )
            Spacer(Modifier.height(6.dp))
            Text(
                text = "Connect to your Raspberry Pi 3B+ Wi-Fi Hotspot (10.42.0.1) or local router. Mobile data can remain ON—traffic binds directly to Wi-Fi.",
                color = MutedText,
                fontSize = 13.sp,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = onOpenConnect,
                colors = ButtonDefaults.buttonColors(containerColor = AccentTeal, contentColor = Color(0xFF04221C))
            ) {
                Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (isScanning) "Scanning Ports 5000/8080/80..." else "Discover & Connect Pi 3B+", fontWeight = FontWeight.Bold)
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
            Text("Reconnecting to Pi 3B+ Borewell Server...", color = DepthGold, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            Spacer(Modifier.height(6.dp))
            Text(url, color = Color.White, fontFamily = FontFamily.Monospace, fontSize = 12.sp)
            Spacer(Modifier.height(6.dp))
            Text(error, color = MutedText, fontSize = 13.sp)
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onRetry) {
                    Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Reconnect Now")
                }
                OutlinedButton(onClick = onConfigure) {
                    Text("Change Pi IP / Port")
                }
            }
        }
    }
}

@Composable
private fun ConnectToPiSheet(
    state: CameraUiState,
    onUrlChange: (String) -> Unit,
    onPortPreset: (Int) -> Unit,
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
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Connect to Pi 3B+ (All Ports)", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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

        if (state.discoveredDevices.isNotEmpty()) {
            Text("Discovered Borewell Servers", color = AccentTeal, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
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
                            "${dev.hostname} (${dev.ip}:${dev.httpPort}) • ${dev.cameraName}",
                            color = Color.White,
                            fontWeight = FontWeight.SemiBold,
                            fontSize = 13.5.sp
                        )
                        val depthInfo = dev.depthFt?.let { String.format(Locale.US, " • Depth %.1f ft", it) } ?: ""
                        val tempInfo = dev.cpuTempC?.let { String.format(Locale.US, " • CPU %.1f°C", it) } ?: ""
                        Text(
                            "Stream ${dev.streamPath}$depthInfo$tempInfo",
                            color = MutedText,
                            fontSize = 12.sp
                        )
                        Spacer(Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onSelectDevice(dev, false) }) {
                                Text("Connect (:${dev.httpPort})")
                            }
                            if (dev.rtspActive) {
                                OutlinedButton(onClick = { onSelectDevice(dev, true) }) {
                                    Text("RTSP (:8554)")
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        Text("Quick Port & Protocol Presets", color = MutedText, fontSize = 12.sp)
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = state.protocol == StreamProtocol.MJPEG && state.activeHttpPort == 5000,
                onClick = { onPortPreset(5000) },
                label = { Text("Flask :5000") }
            )
            FilterChip(
                selected = state.protocol == StreamProtocol.MJPEG && state.activeHttpPort == 8080,
                onClick = { onPortPreset(8080) },
                label = { Text("HTTP :8080") }
            )
            FilterChip(
                selected = state.protocol == StreamProtocol.MJPEG && state.activeHttpPort == 80,
                onClick = { onPortPreset(80) },
                label = { Text("Port :80") }
            )
            FilterChip(
                selected = state.protocol == StreamProtocol.RTSP,
                onClick = { onProtocolPreset(StreamProtocol.RTSP) },
                label = { Text("RTSP :8554") }
            )
        }

        Spacer(Modifier.height(8.dp))

        OutlinedTextField(
            value = state.streamUrl,
            onValueChange = onUrlChange,
            label = { Text("Pi 3B+ Stream URL (auto-probes 5000 / 8080 / 80)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth()
        )

        Spacer(Modifier.height(6.dp))
        Row(
            modifier = Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = { onUrlChange("http://10.42.0.1:5000/video_feed") }) {
                Text("Hotspot 10.42.0.1:5000", fontSize = 11.sp)
            }
            OutlinedButton(onClick = { onUrlChange("http://192.168.4.1:5000/video_feed") }) {
                Text("AP 192.168.4.1:5000", fontSize = 11.sp)
            }
            OutlinedButton(onClick = { onUrlChange("http://raspberrypi.local:5000/video_feed") }) {
                Text("raspberrypi.local", fontSize = 11.sp)
            }
        }

        if (state.protocol == StreamProtocol.RTSP) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Force RTP-over-TCP", color = MutedText, fontSize = 13.sp)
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
                Text("Connect Live Stream", fontWeight = FontWeight.Bold)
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
private fun CapturedGallerySheet(items: List<CapturedMediaItem>) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 8.dp)
            .navigationBarsPadding()
    ) {
        Text("Captured Borewell Snapshots & Videos", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
        Text("Saved to Pictures/PiUsbCamera & Movies/PiUsbCamera", color = MutedText, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))

        if (items.isEmpty()) {
            Text(
                "No snapshots or MP4 videos recorded yet. Tap SNAP or RECORD while viewing the live stream!",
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
                                    tint = if (item.isVideo) RecRed else SnapBlue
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
                                            context.startActivity(Intent.createChooser(shareIntent, "Share Borewell Capture"))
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
