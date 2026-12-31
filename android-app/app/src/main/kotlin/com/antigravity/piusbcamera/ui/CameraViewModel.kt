package com.antigravity.piusbcamera.ui

import android.app.Application
import android.graphics.Bitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.antigravity.piusbcamera.media.CapturedMediaItem
import com.antigravity.piusbcamera.media.FrameMp4Recorder
import com.antigravity.piusbcamera.media.MediaStoreHelper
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

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    WAITING_FOR_CAMERA,
    LIVE,
    ERROR
}

data class CameraUiState(
    val streamUrl: String = "http://10.42.0.1:8080/stream.mjpg",
    val protocol: StreamProtocol = StreamProtocol.MJPEG,
    val rtspForceTcp: Boolean = true,
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val errorMessage: String? = null,
    val currentBitmap: Bitmap? = null,
    val videoWidth: Int = 1280,
    val videoHeight: Int = 720,
    val liveFps: Float = 0f,
    val bitrateKbps: Int = 0,
    val telemetry: PiTelemetry? = null,
    val isScanningLan: Boolean = false,
    val discoveredDevices: List<PiDevice> = emptyList(),
    val isRecording: Boolean = false,
    val recordingElapsedSec: Int = 0,
    val shutterFlash: Boolean = false,
    val colorMode: ColorCorrectionMode = ColorCorrectionMode.AUTO,
    val colorBalance: ColorBalanceState = ColorBalanceState.BorewellPreset,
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
    val rtspGrabber = RtspSurfaceGrabber()

    private var streamJob: Job? = null
    private var telemetryJob: Job? = null
    private var rtspAwbJob: Job? = null
    private var recordingTimerJob: Job? = null
    private var rtspRecordGrabJob: Job? = null

    @Volatile
    private var activeRecorder: FrameMp4Recorder? = null

    @Volatile
    private var lastAwbSampleTimeMs: Long = 0L

    init {
        refreshGallery()
        scanForPiDevices(autoConnectFirst = false)
    }

    fun updateUrlInput(newUrl: String) {
        _uiState.update {
            it.copy(
                streamUrl = newUrl,
                protocol = PiDiscoveryAndApi.detectProtocol(newUrl)
            )
        }
    }

    fun selectProtocolPreset(protocol: StreamProtocol) {
        val current = _uiState.value.streamUrl
        val hostPair = PiDiscoveryAndApi.extractHostAndHttpPort(current)
        val host = hostPair?.first ?: "10.42.0.1"
        val httpPort = hostPair?.second ?: 8080
        val nextUrl = when (protocol) {
            StreamProtocol.MJPEG -> "http://$host:$httpPort/stream.mjpg"
            StreamProtocol.RTSP -> "rtsp://$host:8554/cam"
        }
        _uiState.update { it.copy(streamUrl = nextUrl, protocol = protocol) }
    }

    fun toggleRtspTcp(forceTcp: Boolean) {
        _uiState.update { it.copy(rtspForceTcp = forceTcp) }
    }

    fun cycleColorMode() {
        _uiState.update { state ->
            val next = state.colorMode.next()
            val nextBalance = if (next == ColorCorrectionMode.BOREWELL_PRESET) {
                ColorBalanceState.BorewellPreset
            } else {
                state.colorBalance
            }
            state.copy(colorMode = next, colorBalance = nextBalance)
        }
    }

    fun setColorMode(mode: ColorCorrectionMode) {
        _uiState.update { state ->
            state.copy(
                colorMode = mode,
                colorBalance = if (mode == ColorCorrectionMode.BOREWELL_PRESET) {
                    ColorBalanceState.BorewellPreset
                } else {
                    state.colorBalance
                }
            )
        }
    }

    fun scanForPiDevices(autoConnectFirst: Boolean = false) {
        if (_uiState.value.isScanningLan) return
        viewModelScope.launch {
            _uiState.update { it.copy(isScanningLan = true) }
            val devices = PiDiscoveryAndApi.discoverPiDevices()
            _uiState.update { state ->
                val updatedUrl = if (devices.isNotEmpty() && state.status == ConnectionStatus.DISCONNECTED) {
                    devices.first().mjpegUrl
                } else {
                    state.streamUrl
                }
                state.copy(
                    isScanningLan = false,
                    discoveredDevices = devices,
                    streamUrl = updatedUrl,
                    protocol = PiDiscoveryAndApi.detectProtocol(updatedUrl),
                    snackbarMessage = if (devices.isNotEmpty()) {
                        "Found ${devices.size} Pi 3B+ camera server(s) on Wi-Fi"
                    } else null
                )
            }
            if (autoConnectFirst && devices.isNotEmpty()) {
                connect(devices.first().mjpegUrl)
            }
        }
    }

    fun connectToDevice(device: PiDevice, preferRtsp: Boolean = false) {
        val targetUrl = if (preferRtsp) device.rtspUrl else device.mjpegUrl
        connect(targetUrl, httpControlPort = device.httpPort)
    }

    fun connect(urlOverride: String? = null, httpControlPort: Int = 8080) {
        val url = (urlOverride ?: _uiState.value.streamUrl).trim()
        if (url.isEmpty()) return
        disconnect()

        val protocol = PiDiscoveryAndApi.detectProtocol(url)
        _uiState.update {
            it.copy(
                streamUrl = url,
                protocol = protocol,
                status = ConnectionStatus.CONNECTING,
                errorMessage = null
            )
        }

        startTelemetryPolling(url, httpControlPort)

        if (protocol == StreamProtocol.MJPEG) {
            val hostPort = PiDiscoveryAndApi.extractHostAndHttpPort(url, httpControlPort)
            streamJob = viewModelScope.launch {
                while (isActive) {
                    try {
                        mjpegClient.stream(url).collect { frame ->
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
                        // Check if Pi 3B+ is online and simply waiting for a physical USB camera to be plugged in (HTTP 503)
                        val piStat = hostPort?.let { PiDiscoveryAndApi.fetchPiStatus(it.first, it.second) }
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
                        } else {
                            _uiState.update {
                                it.copy(
                                    status = ConnectionStatus.ERROR,
                                    errorMessage = e.localizedMessage ?: "Unable to reach Pi 3B+ stream"
                                )
                            }
                            break
                        }
                    }

                    if (!isActive) break
                    // Stream ended cleanly (e.g., USB camera unplugged mid-session); check if Pi is waiting for re-plug
                    val piStat = hostPort?.let { PiDiscoveryAndApi.fetchPiStatus(it.first, it.second) }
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
                        delay(1000L)
                    }
                }
            }
        } else {
            // In RTSP mode, sample a tiny 16x16 frame twice per second for live GPU RenderEffect Auto-AWB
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
                            liveFps = if (state.protocol == StreamProtocol.RTSP) status.fpsActual.toFloat() else state.liveFps
                        )
                    }
                }
                delay(2000L)
            }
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
                postMessage("No live video frame available to capture yet")
                return@launch
            }

            _uiState.update { it.copy(shutterFlash = true) }
            launch {
                delay(130L)
                _uiState.update { it.copy(shutterFlash = false) }
            }

            val filter = buildAndroidColorMatrixFilter(state.colorMode, state.colorBalance)
            val saved = MediaStoreHelper.saveSnapshot(
                context = getApplication(),
                bitmap = bitmap,
                includeTimestamp = state.showTimestampHud,
                colorFilter = filter
            )
            if (state.protocol == StreamProtocol.RTSP) {
                bitmap.recycle()
            }
            if (saved != null) {
                refreshGallery()
                postMessage("Saved snapshot ${saved.displayName} to Pictures/PiUsbCamera")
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
            postMessage("Connect to the Pi 3B+ live stream before recording")
            return
        }

        val targetFps = (state.telemetry?.fpsTarget ?: 30).coerceIn(10, 60)
        val tempFile = File(getApplication<Application>().cacheDir, "rec_${System.currentTimeMillis()}.mp4")
        val recorder = FrameMp4Recorder(
            outputFile = tempFile,
            rawWidth = state.videoWidth,
            rawHeight = state.videoHeight,
            fps = targetFps,
            includeTimestamp = state.showTimestampHud,
            colorFilterProvider = {
                val cur = _uiState.value
                buildAndroidColorMatrixFilter(cur.colorMode, cur.colorBalance)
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

        recordingTimerJob?.cancel()
        recordingTimerJob = viewModelScope.launch {
            while (isActive) {
                delay(1000L)
                _uiState.update { it.copy(recordingElapsedSec = it.recordingElapsedSec + 1) }
            }
        }

        // If streaming via RTSP TextureView, grab frames into the MP4 encoder
        if (state.protocol == StreamProtocol.RTSP) {
            val frameIntervalMs = (1000L / targetFps.coerceAtMost(30)).coerceAtLeast(33L)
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
                postMessage("Saved video ${saved.displayName} to Movies/PiUsbCamera")
            } else {
                postMessage("Recording was too short or could not be finalized")
            }
        }
    }

    fun applyRemotePiSettings(width: Int, height: Int, fps: Int, brightness: Int?, contrast: Int?) {
        val hostPort = PiDiscoveryAndApi.extractHostAndHttpPort(_uiState.value.streamUrl) ?: run {
            postMessage("Set a valid Pi 3B+ IP/URL first")
            return
        }
        viewModelScope.launch {
            val ok = PiDiscoveryAndApi.updatePiCameraConfig(
                host = hostPort.first,
                httpPort = hostPort.second,
                width = width,
                height = height,
                fps = fps,
                brightness = brightness,
                contrast = contrast
            )
            if (ok) {
                postMessage("Updated Pi 3B+ camera to ${width}x${height} @ ${fps}fps")
                if (_uiState.value.status == ConnectionStatus.LIVE && _uiState.value.protocol == StreamProtocol.MJPEG) {
                    delay(500L)
                    connect()
                }
            } else {
                postMessage("Could not reach Pi 3B+ control API on ${hostPort.first}:${hostPort.second}")
            }
        }
    }

    fun rotate90() {
        _uiState.update { it.copy(rotationDeg = (it.rotationDeg + 90) % 360) }
    }

    fun toggleMirror() {
        _uiState.update { it.copy(mirrorHorizontal = !it.mirrorHorizontal) }
    }

    fun toggleFlipVertical() {
        _uiState.update { it.copy(flipVertical = !it.flipVertical) }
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

    private fun postMessage(msg: String) {
        _uiState.update { it.copy(snackbarMessage = msg) }
    }

    override fun onCleared() {
        disconnect()
        rtspGrabber.release()
        super.onCleared()
    }
}
