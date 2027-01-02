package com.antigravity.piusbcamera.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.antigravity.piusbcamera.location.GpsCoordinate
import com.antigravity.piusbcamera.location.GpsLocationTracker
import com.antigravity.piusbcamera.media.CapturedMediaItem
import com.antigravity.piusbcamera.media.FrameMp4Recorder
import com.antigravity.piusbcamera.media.MediaStoreHelper
import com.antigravity.piusbcamera.network.BorewellColorConfig
import com.antigravity.piusbcamera.network.PiDevice
import com.antigravity.piusbcamera.network.PiDiscoveryAndApi
import com.antigravity.piusbcamera.network.PiTelemetry
import com.antigravity.piusbcamera.network.StreamProtocol
import com.antigravity.piusbcamera.streaming.MjpegStreamClient
import com.antigravity.piusbcamera.streaming.RtspSurfaceGrabber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    WAITING_FOR_CAMERA,
    LIVE,
    ERROR
}

data class CameraUiState(
    val streamUrl: String = "http://10.42.0.1:5000/video_feed",
    val activeHttpPort: Int = 5000,
    val protocol: StreamProtocol = StreamProtocol.MJPEG,
    val rtspForceTcp: Boolean = true,
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val errorMessage: String? = null,
    val currentBitmap: Bitmap? = null,
    val videoWidth: Int = 640,
    val videoHeight: Int = 480,
    val liveFps: Float = 0f,
    val bitrateKbps: Int = 0,
    val telemetry: PiTelemetry? = null,
    val borewellColor: BorewellColorConfig = BorewellColorConfig.PreservedDefaults,
    val colorMode: ColorCorrectionMode = ColorCorrectionMode.PRESERVED_BOREWELL,
    val colorBalance: ColorBalanceState = ColorBalanceState.BorewellPreset,
    val gpsEnabled: Boolean = false,
    val gpsLocationServicesOn: Boolean = true,
    val gpsCoordinate: GpsCoordinate? = null,
    val isScanningLan: Boolean = false,
    val discoveredDevices: List<PiDevice> = emptyList(),
    val isRecording: Boolean = false,
    val recordingElapsedSec: Int = 0,
    val alsoRecordOnPiSd: Boolean = false,
    val piSdRecordingDownloadUrl: String? = null,
    val shutterFlash: Boolean = false,
    val rotationDeg: Int = 0,
    val mirrorHorizontal: Boolean = false,
    val flipVertical: Boolean = false,
    val sbsFpvMode: Boolean = false,
    val showGrid: Boolean = false,
    val showTimestampHud: Boolean = true,
    val capturedMedia: List<CapturedMediaItem> = emptyList(),
    val snackbarMessage: String? = null
)

class CameraViewModel(application: Application) : AndroidViewModel(application) {
    private val _uiState = MutableStateFlow(CameraUiState())
    val uiState: StateFlow<CameraUiState> = _uiState.asStateFlow()

    private val mjpegClient = MjpegStreamClient()
    private val gpsTracker = GpsLocationTracker(application)
    val rtspGrabber = RtspSurfaceGrabber()

    private var streamJob: Job? = null
    private var telemetryJob: Job? = null
    private var rtspAwbJob: Job? = null
    private var gpsJob: Job? = null
    private var colorPushJob: Job? = null
    private var recordingTimerJob: Job? = null
    private var rtspRecordGrabJob: Job? = null

    @Volatile
    private var activeRecorder: FrameMp4Recorder? = null

    @Volatile
    private var lastAwbSampleTimeMs: Long = 0L

    @Volatile
    private var lastPiGpsPushMs: Long = 0L

    init {
        com.antigravity.piusbcamera.network.WifiNetworkBinder.init(application)
        refreshGallery()
        if (gpsTracker.hasLocationPermission()) {
            setGpsEnabled(true)
        }
        scanForPiDevices(autoConnectFirst = true)
    }

    fun hasGpsPermission(): Boolean = gpsTracker.hasLocationPermission()

    fun setGpsEnabled(enabled: Boolean) {
        if (!enabled) {
            gpsJob?.cancel()
            gpsJob = null
            _uiState.update { it.copy(gpsEnabled = false) }
            return
        }
        if (!gpsTracker.hasLocationPermission()) {
            _uiState.update { it.copy(gpsEnabled = false) }
            return
        }

        val servicesOn = gpsTracker.isLocationServicesEnabled()
        _uiState.update {
            it.copy(
                gpsEnabled = true,
                gpsLocationServicesOn = servicesOn
            )
        }
        if (!servicesOn) {
            postMessage("Turn on Android Location Services to acquire Borewell GPS fix")
        }

        gpsJob?.cancel()
        gpsJob = viewModelScope.launch {
            gpsTracker.locationUpdates(intervalMs = 1000L).collect { coord ->
                _uiState.update {
                    it.copy(
                        gpsCoordinate = coord,
                        gpsLocationServicesOn = true
                    )
                }
                val now = System.currentTimeMillis()
                if (now - lastPiGpsPushMs >= 4000L && _uiState.value.status != ConnectionStatus.DISCONNECTED) {
                    lastPiGpsPushMs = now
                    resolveControlHostAndPort()?.let { hp ->
                        launch {
                            PiDiscoveryAndApi.sendGpsToPi(
                                host = hp.first,
                                httpPort = hp.second,
                                lat = coord.latitude,
                                lon = coord.longitude,
                                altM = coord.altitudeM,
                                accM = coord.accuracyM
                            )
                        }
                    }
                }
            }
        }
    }

    fun refreshGpsLocationServiceState() {
        if (_uiState.value.gpsEnabled && gpsTracker.hasLocationPermission()) {
            setGpsEnabled(true)
        }
    }

    fun updateUrlInput(newUrl: String) {
        val hp = PiDiscoveryAndApi.extractHostAndHttpPort(newUrl, _uiState.value.activeHttpPort)
        _uiState.update {
            it.copy(
                streamUrl = newUrl,
                activeHttpPort = hp?.second ?: it.activeHttpPort,
                protocol = PiDiscoveryAndApi.detectProtocol(newUrl)
            )
        }
    }

    fun selectPortPreset(port: Int) {
        val host = PiDiscoveryAndApi.extractHostAndHttpPort(_uiState.value.streamUrl)?.first ?: "10.42.0.1"
        val nextUrl = PiDiscoveryAndApi.buildMjpegUrl(host, port, "/video_feed")
        _uiState.update {
            it.copy(
                streamUrl = nextUrl,
                activeHttpPort = port,
                protocol = StreamProtocol.MJPEG
            )
        }
    }

    fun selectProtocolPreset(protocol: StreamProtocol) {
        val current = _uiState.value.streamUrl
        val hostPair = PiDiscoveryAndApi.extractHostAndHttpPort(current, _uiState.value.activeHttpPort)
        val host = hostPair?.first ?: "10.42.0.1"
        val httpPort = hostPair?.second ?: 5000
        val nextUrl = when (protocol) {
            StreamProtocol.MJPEG -> PiDiscoveryAndApi.buildMjpegUrl(host, httpPort, "/video_feed")
            StreamProtocol.RTSP -> "rtsp://$host:8554/cam"
        }
        _uiState.update { it.copy(streamUrl = nextUrl, activeHttpPort = httpPort, protocol = protocol) }
    }

    fun toggleRtspTcp(forceTcp: Boolean) {
        _uiState.update { it.copy(rtspForceTcp = forceTcp) }
    }

    fun toggleAlsoRecordOnPiSd(enabled: Boolean) {
        _uiState.update { it.copy(alsoRecordOnPiSd = enabled) }
    }

    fun clearPiSdDownloadUrl() {
        _uiState.update { it.copy(piSdRecordingDownloadUrl = null) }
    }

    fun setColorMode(mode: ColorCorrectionMode) {
        _uiState.update { it.copy(colorMode = mode) }
    }

    fun updateBorewellColorConfig(newCfg: BorewellColorConfig, syncToPi: Boolean = true) {
        _uiState.update { it.copy(borewellColor = newCfg) }
        if (!syncToPi) return

        val hostPort = resolveControlHostAndPort() ?: return
        colorPushJob?.cancel()
        colorPushJob = viewModelScope.launch {
            delay(110L)
            PiDiscoveryAndApi.updateBorewellColor(hostPort.first, hostPort.second, newCfg)
        }
    }

    fun toggleBorewellColorBw() {
        val cur = _uiState.value.borewellColor
        updateBorewellColorConfig(cur.copy(colorMode = !cur.colorMode), syncToPi = true)
    }

    fun resetPreservedBorewellColor() {
        val defaults = BorewellColorConfig.PreservedDefaults
        _uiState.update {
            it.copy(
                borewellColor = defaults,
                colorMode = ColorCorrectionMode.PRESERVED_BOREWELL
            )
        }
        val hostPort = resolveControlHostAndPort() ?: return
        viewModelScope.launch {
            val ok = PiDiscoveryAndApi.updateBorewellColor(hostPort.first, hostPort.second, defaults)
            postMessage(
                if (ok) "Restored preserved Borewell color settings on Pi & GPU"
                else "Restored preserved Borewell display settings locally"
            )
        }
    }

    fun adjustBorewellDepth(action: String, deltaFt: Float = 0f) {
        val hostPort = resolveControlHostAndPort() ?: run {
            postMessage("Connect to the Raspberry Pi 3B+ first")
            return
        }
        viewModelScope.launch {
            val ok = PiDiscoveryAndApi.adjustBorewellDepth(hostPort.first, hostPort.second, action, deltaFt)
            if (ok) {
                val latest = PiDiscoveryAndApi.fetchPiStatus(hostPort.first, hostPort.second)
                if (latest != null) {
                    _uiState.update { it.copy(telemetry = latest) }
                }
            } else {
                postMessage("Could not send depth adjustment to ${hostPort.first}:${hostPort.second}")
            }
        }
    }

    fun sendPiPowerAction(action: String) {
        val hostPort = resolveControlHostAndPort() ?: run {
            postMessage("Connect to the Raspberry Pi 3B+ first")
            return
        }
        viewModelScope.launch {
            val msg = PiDiscoveryAndApi.sendPiSystemPower(hostPort.first, hostPort.second, action)
            if (msg != null) {
                postMessage(msg)
                if (action == "shutdown" || action == "reboot") {
                    disconnect()
                }
            } else {
                postMessage("Failed to send '$action' command to Raspberry Pi")
            }
        }
    }

    fun scanForPiDevices(autoConnectFirst: Boolean = false) {
        if (_uiState.value.isScanningLan) return
        viewModelScope.launch {
            _uiState.update { it.copy(isScanningLan = true) }
            val currentHost = PiDiscoveryAndApi.extractHostAndHttpPort(_uiState.value.streamUrl)?.first
            val devices = PiDiscoveryAndApi.discoverPiDevices(extraCandidateHost = currentHost)
            _uiState.update { state ->
                val first = devices.firstOrNull()
                val updatedUrl = if (first != null && state.status == ConnectionStatus.DISCONNECTED) {
                    first.mjpegUrl
                } else {
                    state.streamUrl
                }
                state.copy(
                    isScanningLan = false,
                    discoveredDevices = devices,
                    streamUrl = updatedUrl,
                    activeHttpPort = first?.httpPort ?: state.activeHttpPort,
                    protocol = PiDiscoveryAndApi.detectProtocol(updatedUrl),
                    snackbarMessage = if (devices.isNotEmpty()) {
                        "Found ${devices.size} Pi 3B+ Borewell endpoint(s) across ports 5000/8080/80"
                    } else null
                )
            }
            if (autoConnectFirst && devices.isNotEmpty()) {
                connectToDevice(devices.first())
            }
        }
    }

    fun connectToDevice(device: PiDevice, preferRtsp: Boolean = false) {
        val targetUrl = if (preferRtsp) device.rtspUrl else device.mjpegUrl
        connect(targetUrl, httpControlPort = device.httpPort)
    }

    fun connect(urlOverride: String? = null, httpControlPort: Int? = null) {
        val rawUrl = (urlOverride ?: _uiState.value.streamUrl).trim()
        if (rawUrl.isEmpty()) return
        disconnect()

        val initialProtocol = PiDiscoveryAndApi.detectProtocol(rawUrl)
        val parsed = PiDiscoveryAndApi.extractHostAndHttpPort(rawUrl, httpControlPort ?: _uiState.value.activeHttpPort)
        val initialPort = httpControlPort ?: parsed?.second ?: 5000

        _uiState.update {
            it.copy(
                streamUrl = rawUrl,
                activeHttpPort = initialPort,
                protocol = initialProtocol,
                status = ConnectionStatus.CONNECTING,
                errorMessage = null
            )
        }

        if (initialProtocol == StreamProtocol.MJPEG) {
            streamJob = viewModelScope.launch {
                var activeUrl = rawUrl
                var activePort = initialPort
                val host = parsed?.first
                if (host != null) {
                    val directProbe = PiDiscoveryAndApi.fetchPiStatus(host, initialPort)
                    if (directProbe == null) {
                        val autoResolved = PiDiscoveryAndApi.autoResolveWorkingStreamUrl(host)
                        if (autoResolved != null) {
                            activeUrl = autoResolved.mjpegUrl
                            activePort = autoResolved.httpPort
                            _uiState.update {
                                it.copy(streamUrl = activeUrl, activeHttpPort = activePort)
                            }
                        }
                    }
                    PiDiscoveryAndApi.fetchBorewellColor(host, activePort)?.let { remoteColor ->
                        _uiState.update { it.copy(borewellColor = remoteColor) }
                    }
                }

                startTelemetryPolling(activeUrl, activePort)

                var consecutiveFailures = 0
                while (isActive) {
                    com.antigravity.piusbcamera.network.WifiNetworkBinder.bindProcessForUrl(activeUrl)
                    try {
                        mjpegClient.stream(activeUrl).collect { frame ->
                            consecutiveFailures = 0
                            val now = System.currentTimeMillis()
                            var nextBalance = _uiState.value.colorBalance
                            if (_uiState.value.colorMode == ColorCorrectionMode.AUTO && now - lastAwbSampleTimeMs >= 500L) {
                                lastAwbSampleTimeMs = now
                                nextBalance = withContext(Dispatchers.Default) {
                                    estimateAutoBalance(frame.bitmap, nextBalance)
                                }
                            }

                            activeRecorder?.let { rec ->
                                withContext(Dispatchers.Default) {
                                    rec.encodeFrame(frame.bitmap)
                                }
                            }
                            _uiState.update {
                                it.copy(
                                    status = ConnectionStatus.LIVE,
                                    errorMessage = null,
                                    currentBitmap = frame.bitmap,
                                    videoWidth = frame.width,
                                    videoHeight = frame.height,
                                    liveFps = frame.fps,
                                    bitrateKbps = frame.bitrateKbps,
                                    colorBalance = nextBalance
                                )
                            }
                        }
                    } catch (e: Exception) {
                        if (!isActive) break
                        consecutiveFailures++
                        val piStat = host?.let { PiDiscoveryAndApi.fetchPiStatus(it, activePort) }
                        if (piStat != null && !piStat.cameraConnected) {
                            _uiState.update {
                                it.copy(
                                    status = ConnectionStatus.WAITING_FOR_CAMERA,
                                    telemetry = piStat,
                                    currentBitmap = null,
                                    liveFps = 0f,
                                    errorMessage = null
                                )
                            }
                            delay(1500L)
                            continue
                        }

                        // Keep last live frame smoothly displayed during fast Wi-Fi socket reconnects
                        if (_uiState.value.currentBitmap != null && consecutiveFailures < 8) {
                            delay(350L)
                            continue
                        }

                        // If Pi restarted on another port, re-probe 5000 / 8080 / 80 automatically
                        if (host != null && consecutiveFailures % 3 == 0) {
                            PiDiscoveryAndApi.autoResolveWorkingStreamUrl(host)?.let { resolved ->
                                activeUrl = resolved.mjpegUrl
                                activePort = resolved.httpPort
                                _uiState.update {
                                    it.copy(streamUrl = activeUrl, activeHttpPort = activePort)
                                }
                            }
                        }

                        _uiState.update {
                            it.copy(
                                status = ConnectionStatus.ERROR,
                                errorMessage = e.localizedMessage ?: "Reconnecting to Pi 3B+ stream..."
                            )
                        }
                        delay(1800L)
                        continue
                    }

                    if (!isActive) break
                    val piStat = host?.let { PiDiscoveryAndApi.fetchPiStatus(it, activePort) }
                    if (piStat != null && !piStat.cameraConnected) {
                        _uiState.update {
                            it.copy(
                                status = ConnectionStatus.WAITING_FOR_CAMERA,
                                telemetry = piStat,
                                currentBitmap = null,
                                liveFps = 0f
                            )
                        }
                        delay(1500L)
                    } else {
                        delay(400L)
                    }
                }
            }
        } else {
            startTelemetryPolling(rawUrl, initialPort)
            rtspAwbJob = viewModelScope.launch {
                while (isActive) {
                    delay(500L)
                    val s = _uiState.value
                    if (s.status == ConnectionStatus.LIVE && s.colorMode == ColorCorrectionMode.AUTO) {
                        val tiny = rtspGrabber.sampleTinyBitmap16x16()
                        if (tiny != null) {
                            val updated = withContext(Dispatchers.Default) {
                                estimateAutoBalance(tiny, s.colorBalance)
                            }
                            tiny.recycle()
                            _uiState.update { it.copy(colorBalance = updated) }
                        }
                    }
                }
            }
        }
    }

    fun disconnect() {
        if (_uiState.value.isRecording) {
            stopRecording()
        }
        streamJob?.cancel()
        streamJob = null
        rtspAwbJob?.cancel()
        rtspAwbJob = null
        telemetryJob?.cancel()
        telemetryJob = null
        _uiState.update {
            it.copy(
                status = ConnectionStatus.DISCONNECTED,
                currentBitmap = null,
                liveFps = 0f,
                bitrateKbps = 0,
                errorMessage = null
            )
        }
    }

    fun onRtspVideoSize(width: Int, height: Int) {
        _uiState.update { it.copy(videoWidth = width, videoHeight = height) }
    }

    fun onRtspStateChanged(isPlaying: Boolean, error: String?) {
        if (_uiState.value.protocol != StreamProtocol.RTSP) return
        _uiState.update { state ->
            when {
                error != null && state.telemetry?.cameraConnected == false -> {
                    state.copy(status = ConnectionStatus.WAITING_FOR_CAMERA, errorMessage = null)
                }
                error != null -> state.copy(status = ConnectionStatus.ERROR, errorMessage = error)
                isPlaying -> state.copy(status = ConnectionStatus.LIVE, errorMessage = null)
                else -> state
            }
        }
    }

    private fun resolveControlHostAndPort(): Pair<String, Int>? {
        val s = _uiState.value
        return PiDiscoveryAndApi.extractHostAndHttpPort(s.streamUrl, s.activeHttpPort)
    }

    private fun startTelemetryPolling(url: String, defaultHttpPort: Int) {
        val hostPort = PiDiscoveryAndApi.extractHostAndHttpPort(url, defaultHttpPort) ?: return
        telemetryJob?.cancel()
        telemetryJob = viewModelScope.launch {
            while (isActive) {
                val status = PiDiscoveryAndApi.fetchPiStatus(hostPort.first, hostPort.second)
                if (status != null) {
                    _uiState.update { state ->
                        val nextStatus = when {
                            !status.cameraConnected && state.status != ConnectionStatus.DISCONNECTED ->
                                ConnectionStatus.WAITING_FOR_CAMERA
                            status.cameraConnected && state.status == ConnectionStatus.WAITING_FOR_CAMERA &&
                                state.protocol == StreamProtocol.RTSP ->
                                ConnectionStatus.CONNECTING
                            else -> state.status
                        }
                        state.copy(
                            status = nextStatus,
                            telemetry = status,
                            liveFps = if (state.protocol == StreamProtocol.RTSP || state.liveFps <= 0.1f) {
                                status.fpsActual.toFloat()
                            } else {
                                state.liveFps
                            }
                        )
                    }
                }
                delay(1000L)
            }
        }
    }

    private fun currentHudWatermarkLabel(): String {
        val t = _uiState.value.telemetry
        return if (t != null) {
            String.format(
                Locale.US,
                "Depth %.1f ft (%.2f m) • %.3f m/s",
                t.depthFt,
                t.depthM,
                t.velocityMps
            )
        } else {
            "Borewell Cam"
        }
    }

    fun captureSnapshot() {
        viewModelScope.launch {
            val state = _uiState.value
            val bitmap: Bitmap? = when (state.protocol) {
                StreamProtocol.MJPEG -> state.currentBitmap
                StreamProtocol.RTSP -> rtspGrabber.captureBitmap()
            }

            if (bitmap == null) {
                postMessage("No live camera frame available yet")
                return@launch
            }

            _uiState.update { it.copy(shutterFlash = true) }
            launch {
                delay(130L)
                _uiState.update { it.copy(shutterFlash = false) }
            }

            val filter = buildAndroidColorMatrixFilter(state.colorMode, state.colorBalance, state.borewellColor)
            val activeGps = if (state.gpsEnabled) state.gpsCoordinate else null
            val saved = MediaStoreHelper.saveSnapshot(
                context = getApplication(),
                bitmap = bitmap,
                includeTimestamp = state.showTimestampHud,
                colorFilter = filter,
                hudLabel = currentHudWatermarkLabel(),
                gpsCoordinate = activeGps
            )
            if (state.protocol == StreamProtocol.RTSP) {
                bitmap.recycle()
            }
            if (saved != null) {
                refreshGallery()
                val gpsNote = if (activeGps != null) " (GPS geotagged)" else ""
                postMessage("Saved ${saved.displayName}$gpsNote")
            } else {
                postMessage("Failed to save snapshot")
            }
        }
    }

    fun toggleRecording() {
        if (_uiState.value.isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        val state = _uiState.value
        if (state.status != ConnectionStatus.LIVE) {
            postMessage("Connect to the live Borewell camera stream before recording")
            return
        }

        val targetFps = (state.telemetry?.fpsActual?.toInt()?.takeIf { it > 4 } ?: 20).coerceIn(10, 30)
        val tempFile = File(getApplication<Application>().cacheDir, "rec_${System.currentTimeMillis()}.mp4")
        val recorder = FrameMp4Recorder(
            outputFile = tempFile,
            rawWidth = state.videoWidth,
            rawHeight = state.videoHeight,
            fps = targetFps,
            includeTimestamp = state.showTimestampHud,
            colorFilterProvider = {
                val cur = _uiState.value
                buildAndroidColorMatrixFilter(cur.colorMode, cur.colorBalance, cur.borewellColor)
            },
            hudLabelProvider = { currentHudWatermarkLabel() },
            gpsLineProvider = {
                val cur = _uiState.value
                if (cur.gpsEnabled) cur.gpsCoordinate?.formatHudLine() else null
            }
        )

        try {
            recorder.start()
        } catch (e: Exception) {
            postMessage("Could not start H.264 recorder: ${e.localizedMessage}")
            return
        }

        activeRecorder = recorder
        _uiState.update { it.copy(isRecording = true, recordingElapsedSec = 0) }

        if (state.alsoRecordOnPiSd) {
            resolveControlHostAndPort()?.let { hp ->
                viewModelScope.launch {
                    PiDiscoveryAndApi.togglePiSideRecording(hp.first, hp.second)
                }
            }
        }

        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (isActive) {
                delay(1000L)
                _uiState.update { it.copy(recordingElapsedSec = it.recordingElapsedSec + 1) }
            }
        }

        if (state.protocol == StreamProtocol.RTSP) {
            val frameIntervalMs = (1000L / targetFps).coerceAtLeast(33L)
            rtspRecordGrabJob?.cancel()
            rtspRecordGrabJob = viewModelScope.launch(Dispatchers.Default) {
                while (isActive && activeRecorder != null) {
                    val t0 = System.currentTimeMillis()
                    val bmp = rtspGrabber.captureBitmap()
                    if (bmp != null) {
                        activeRecorder?.encodeFrame(bmp)
                        bmp.recycle()
                    }
                    val wait = frameIntervalMs - (System.currentTimeMillis() - t0)
                    if (wait > 0) delay(wait)
                }
            }
        }
    }

    private fun stopRecording() {
        val recorder = activeRecorder ?: return
        val wasPiSdEnabled = _uiState.value.alsoRecordOnPiSd
        activeRecorder = null
        recordingTimerJob?.cancel()
        recordingTimerJob = null
        rtspRecordGrabJob?.cancel()
        rtspRecordGrabJob = null
        _uiState.update { it.copy(isRecording = false) }

        viewModelScope.launch {
            val mp4File = withContext(Dispatchers.IO) { recorder.stop() }
            val saved = MediaStoreHelper.publishVideoFile(getApplication(), mp4File)
            if (saved != null) {
                refreshGallery()
                postMessage("Saved ${saved.displayName} to Movies/PiUsbCamera")
            } else {
                postMessage("Recording was too short or could not be finalized")
            }

            if (wasPiSdEnabled) {
                resolveControlHostAndPort()?.let { hp ->
                    val res = PiDiscoveryAndApi.togglePiSideRecording(hp.first, hp.second)
                    if (res.ok && !res.recording && res.filename != null) {
                        val dlUrl = PiDiscoveryAndApi.buildPiFileDownloadUrl(hp.first, hp.second, res.filename)
                        _uiState.update { it.copy(piSdRecordingDownloadUrl = dlUrl) }
                    }
                }
            }
        }
    }

    fun rotate90() {
        _uiState.update { it.copy(rotationDeg = (it.rotationDeg + 90) % 360) }
    }

    fun toggleMirror() {
        _uiState.update { it.copy(mirrorHorizontal = !it.mirrorHorizontal) }
    }

    fun toggleSbsMode() {
        _uiState.update { it.copy(sbsFpvMode = !it.sbsFpvMode) }
    }

    fun toggleGrid() {
        _uiState.update { it.copy(showGrid = !it.showGrid) }
    }

    fun toggleTimestampHud() {
        _uiState.update { it.copy(showTimestampHud = !it.showTimestampHud) }
    }

    fun refreshGallery() {
        viewModelScope.launch {
            val list = MediaStoreHelper.listCapturedMedia(getApplication())
            _uiState.update { it.copy(capturedMedia = list) }
        }
    }

    fun clearMessage() {
        _uiState.update { it.copy(snackbarMessage = null) }
    }

    fun postUserMessage(msg: String) {
        postMessage(msg)
    }

    private fun postMessage(msg: String) {
        _uiState.update { it.copy(snackbarMessage = msg) }
    }

    override fun onCleared() {
        gpsJob?.cancel()
        disconnect()
        rtspGrabber.release()
        super.onCleared()
    }
}
