package com.antigravity.piusbcamera.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.net.URL

enum class StreamProtocol {
    MJPEG,
    RTSP
}

/**
 * Preserved exact default color settings from the Raspberry Pi 3B+ Borewell Cam script.
 */
data class BorewellColorConfig(
    val colorMode: Boolean = true,      // True = Color, False = B&W
    val rRatio: Float = 0.79f,
    val gRatio: Float = 0.95f,
    val bRatio: Float = 0.41f,
    val sat: Float = 1.61f,
    val hue: Float = 0f,
    val cssBright: Float = 108f,
    val cssContrast: Float = 88f,
    val cssSat: Float = 110f,
    val cssHue: Float = 0f,
    val cssSepia: Float = 8f,
    val yellowBal: Float = -19f
) {
    companion object {
        val PreservedDefaults = BorewellColorConfig()
    }
}

data class PiRecordToggleResult(
    val ok: Boolean,
    val recording: Boolean,
    val filename: String?,
    val error: String? = null
)

data class PiDevice(
    val ip: String,
    val hostname: String,
    val cameraName: String,
    val cameraConnected: Boolean = true,
    val httpPort: Int = 5000,
    val streamPath: String = "/video_feed",
    val rtspPort: Int = 8554,
    val rtspActive: Boolean = false,
    val width: Int = 640,
    val height: Int = 480,
    val fps: Int = 30,
    val cpuTempC: Double? = null,
    val depthFt: Double? = null
) {
    val mjpegUrl: String
        get() = if (httpPort == 80) "http://$ip$streamPath" else "http://$ip:$httpPort$streamPath"
    val rtspUrl: String get() = "rtsp://$ip:$rtspPort/cam"
    val snapshotUrl: String
        get() = if (httpPort == 80) "http://$ip/snapshot" else "http://$ip:$httpPort/snapshot"
}

data class PiTelemetry(
    val hostname: String,
    val cameraConnected: Boolean,
    val cameraName: String,
    val statusText: String,
    val devicePath: String,
    val backend: String,
    val width: Int,
    val height: Int,
    val fpsTarget: Int,
    val fpsActual: Double,
    val clients: Int,
    val cpuTempC: Double?,
    val depthM: Double = 0.0,
    val depthFt: Double = 0.0,
    val minDepthM: Double = 0.0,
    val maxDepthM: Double = 0.0,
    val velocityMps: Double = 0.0,
    val trackedPoints: Int = 0,
    val piRecording: Boolean = false,
    val rtspActive: Boolean = false,
    val mjpegUrl: String = "",
    val rtspUrl: String = ""
)

object PiDiscoveryAndApi {
    private const val DISCOVERY_PORT = 5055
    private const val DISCOVERY_PAYLOAD = "PI_USBCAM_DISCOVER"
    val SUPPORTED_HTTP_PORTS = listOf(5000, 8080, 80)

    fun detectProtocol(url: String): StreamProtocol {
        val trimmed = url.trim().lowercase()
        return if (trimmed.startsWith("rtsp://") || trimmed.startsWith("rtsps://")) {
            StreamProtocol.RTSP
        } else {
            StreamProtocol.MJPEG
        }
    }

    fun buildMjpegUrl(host: String, port: Int, path: String = "/video_feed"): String {
        val cleanPath = if (path.startsWith("/")) path else "/$path"
        return if (port == 80) "http://$host$cleanPath" else "http://$host:$port$cleanPath"
    }

    fun extractHostAndHttpPort(streamUrl: String, defaultHttpPort: Int = 5000): Pair<String, Int>? {
        return try {
            val normalized = if (streamUrl.contains("://")) streamUrl.trim() else "http://${streamUrl.trim()}"
            val uri = URI(normalized)
            val host = uri.host ?: return null
            val scheme = uri.scheme?.lowercase() ?: "http"
            val port = when {
                scheme.startsWith("http") && uri.port > 0 -> uri.port
                scheme == "http" && uri.port == -1 && !streamUrl.contains(":5000") && !streamUrl.contains(":8080") -> 80
                else -> defaultHttpPort
            }
            host to port
        } catch (_: Exception) {
            null
        }
    }

    fun parseDiscoveryResponse(jsonStr: String, senderIp: String): PiDevice? {
        return try {
            val obj = JSONObject(jsonStr)
            if (obj.optString("service") != "pi-usbcam") return null
            val temp = if (obj.isNull("cpu_temp_c")) null else obj.optDouble("cpu_temp_c")
            val depth = if (obj.isNull("depth_ft")) null else obj.optDouble("depth_ft")
            PiDevice(
                ip = senderIp,
                hostname = obj.optString("hostname", "raspberrypi"),
                cameraName = obj.optString("camera_name", "Borewell USB Cam"),
                cameraConnected = obj.optBoolean("camera_connected", true),
                httpPort = obj.optInt("http_port", 5000),
                streamPath = obj.optString("stream_path", "/video_feed"),
                rtspPort = obj.optInt("rtsp_port", 8554),
                rtspActive = obj.optBoolean("rtsp_active", false),
                width = obj.optInt("width", 640),
                height = obj.optInt("height", 480),
                fps = obj.optInt("fps", 30),
                cpuTempC = temp?.takeIf { !it.isNaN() },
                depthFt = depth?.takeIf { !it.isNaN() }
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Discovers Pi 3B+ Borewell servers via BOTH:
     * 1. UDP LAN Broadcast (:5055)
     * 2. Active HTTP multi-port probing across ports 5000, 8080, and 80 (/telemetry & /api/status)
     *    on common Pi Hotspot / mDNS addresses (10.42.0.1, 192.168.4.1, raspberrypi.local, Wi-Fi gateway)
     *    so even an unmodified Flask Borewell script on any port is discovered automatically!
     */
    suspend fun discoverPiDevices(
        extraCandidateHost: String? = null,
        timeoutMs: Int = 1300
    ): List<PiDevice> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, PiDevice>()

        // 1. UDP Broadcast Discovery
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 220
                WifiNetworkBinder.bindDatagramSocketToWifi(this)
            }
            val payload = DISCOVERY_PAYLOAD.toByteArray(Charsets.UTF_8)
            val targets = LinkedHashSet<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching { targets.add(InetAddress.getByName("10.42.0.1")) }
            runCatching { targets.add(InetAddress.getByName("10.42.0.255")) }
            runCatching { targets.add(InetAddress.getByName("192.168.4.1")) }

            val localSubnets = mutableListOf<String>()
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        ia.broadcast?.let { targets.add(it) }
                        val addr = ia.address
                        if (addr is Inet4Address) {
                            val parts = addr.hostAddress?.split(".")
                            if (parts != null && parts.size == 4) {
                                localSubnets.add("${parts[0]}.${parts[1]}.${parts[2]}.1")
                            }
                        }
                    }
                }
            }

            for (addr in targets) {
                runCatching {
                    socket.send(DatagramPacket(payload, payload.size, addr, DISCOVERY_PORT))
                }
            }

            val deadline = System.currentTimeMillis() + timeoutMs
            val buf = ByteArray(2048)
            while (System.currentTimeMillis() < deadline) {
                try {
                    val pkt = DatagramPacket(buf, buf.size)
                    socket.receive(pkt)
                    val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    val senderIp = pkt.address?.hostAddress ?: continue
                    parseDiscoveryResponse(text, senderIp)?.let { dev ->
                        found["${dev.ip}:${dev.httpPort}"] = dev
                    }
                } catch (_: Exception) {
                }
            }

            // 2. Parallel HTTP Multi-Port Probe (5000, 8080, 80) for original Flask Borewell scripts
            val candidateHosts = LinkedHashSet<String>().apply {
                extraCandidateHost?.takeIf { it.isNotBlank() }?.let { add(it) }
                add("10.42.0.1")
                add("192.168.4.1")
                add("raspberrypi.local")
                addAll(localSubnets)
            }

            coroutineScope {
                val jobs = candidateHosts.flatMap { host ->
                    SUPPORTED_HTTP_PORTS.map { port ->
                        async {
                            if (found.containsKey("$host:$port")) return@async null
                            probeHttpBorewellEndpoint(host, port)
                        }
                    }
                }
                for (dev in jobs.awaitAll()) {
                    if (dev != null) {
                        found.putIfAbsent("${dev.ip}:${dev.httpPort}", dev)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            socket?.close()
        }
        found.values.toList()
    }

    /**
     * Probes a single host across ports 5000, 8080, and 80 to auto-detect which port and path
     * (/video_feed or /stream.mjpg) the Pi 3B+ Borewell server is listening on.
     */
    suspend fun autoResolveWorkingStreamUrl(host: String): PiDevice? = withContext(Dispatchers.IO) {
        coroutineScope {
            val results = SUPPORTED_HTTP_PORTS.map { port ->
                async { probeHttpBorewellEndpoint(host, port) }
            }.awaitAll()
            results.firstOrNull { it != null }
        }
    }

    private fun probeHttpBorewellEndpoint(host: String, port: Int): PiDevice? {
        // First probe Borewell Flask /telemetry
        var conn: HttpURLConnection? = null
        try {
            val portPart = if (port == 80) "" else ":$port"
            conn = WifiNetworkBinder.openHttpConnection(URL("http://$host$portPart/telemetry")).apply {
                requestMethod = "GET"
                connectTimeout = 700
                readTimeout = 700
            }
            if (conn.responseCode == 200) {
                val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                val obj = JSONObject(body)
                val statusStr = obj.optString("status", "Borewell Cam")
                val connected = if (obj.has("camera_connected")) {
                    obj.optBoolean("camera_connected", true)
                } else {
                    !statusStr.contains("No USB", ignoreCase = true) &&
                        !statusStr.contains("Searching", ignoreCase = true)
                }
                return PiDevice(
                    ip = host,
                    hostname = host,
                    cameraName = statusStr,
                    cameraConnected = connected,
                    httpPort = port,
                    streamPath = "/video_feed",
                    width = 640,
                    height = 480,
                    fps = obj.optDouble("fps", 15.0).toInt().coerceAtLeast(15),
                    cpuTempC = obj.optDouble("cpu_temp_c").takeIf { !it.isNaN() },
                    depthFt = obj.optDouble("depth_ft").takeIf { !it.isNaN() }
                )
            }
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }

        // Fallback probe /api/status
        var conn2: HttpURLConnection? = null
        try {
            val portPart = if (port == 80) "" else ":$port"
            conn2 = WifiNetworkBinder.openHttpConnection(URL("http://$host$portPart/api/status")).apply {
                requestMethod = "GET"
                connectTimeout = 700
                readTimeout = 700
            }
            if (conn2.responseCode == 200) {
                val body = BufferedReader(InputStreamReader(conn2.inputStream)).use { it.readText() }
                val obj = JSONObject(body)
                val mjpegUrl = obj.optString("mjpeg_url", "")
                val path = if (mjpegUrl.contains("/video_feed")) "/video_feed" else "/stream.mjpg"
                return PiDevice(
                    ip = host,
                    hostname = obj.optString("hostname", host),
                    cameraName = obj.optString("camera_name", "USB Camera"),
                    cameraConnected = obj.optBoolean("camera_connected", true),
                    httpPort = port,
                    streamPath = path,
                    width = obj.optInt("width", 640),
                    height = obj.optInt("height", 480),
                    fps = obj.optInt("fps_target", 30),
                    cpuTempC = obj.optDouble("cpu_temp_c").takeIf { !it.isNaN() }
                )
            }
        } catch (_: Exception) {
        } finally {
            conn2?.disconnect()
        }
        return null
    }

    /**
     * Fetches live Borewell optical-flow depth & system telemetry from /telemetry (or /api/status fallback).
     */
    suspend fun fetchPiStatus(host: String, httpPort: Int = 5000): PiTelemetry? = withContext(Dispatchers.IO) {
        val portPart = if (httpPort == 80) "" else ":$httpPort"

        // 1. Try Borewell Flask /telemetry first
        var conn: HttpURLConnection? = null
        try {
            conn = WifiNetworkBinder.openHttpConnection(URL("http://$host$portPart/telemetry")).apply {
                requestMethod = "GET"
                connectTimeout = 1800
                readTimeout = 1800
            }
            if (conn.responseCode == 200) {
                val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                val obj = JSONObject(body)
                val statusStr = obj.optString("status", "Live")
                val camConn = if (obj.has("camera_connected")) {
                    obj.optBoolean("camera_connected", true)
                } else {
                    !statusStr.contains("No USB", ignoreCase = true) &&
                        !statusStr.contains("Searching", ignoreCase = true) &&
                        !statusStr.contains("Signal Lost", ignoreCase = true)
                }
                val temp = obj.optDouble("cpu_temp_c")
                return@withContext PiTelemetry(
                    hostname = host,
                    cameraConnected = camConn,
                    cameraName = statusStr,
                    statusText = statusStr,
                    devicePath = "/dev/video0",
                    backend = "borewell-flask",
                    width = 640,
                    height = 480,
                    fpsTarget = 30,
                    fpsActual = obj.optDouble("fps", 0.0),
                    clients = 1,
                    cpuTempC = temp.takeIf { !it.isNaN() && it > 0.0 },
                    depthM = obj.optDouble("depth_m", 0.0),
                    depthFt = obj.optDouble("depth_ft", 0.0),
                    minDepthM = obj.optDouble("min_depth_m", 0.0),
                    maxDepthM = obj.optDouble("max_depth_m", 0.0),
                    velocityMps = obj.optDouble("velocity_mps", 0.0),
                    trackedPoints = obj.optInt("tracked_points", 0),
                    piRecording = obj.optBoolean("recording", false),
                    mjpegUrl = "http://$host$portPart/video_feed"
                )
            }
        } catch (_: Exception) {
        } finally {
            conn?.disconnect()
        }

        // 2. Fallback to /api/status
        var conn2: HttpURLConnection? = null
        try {
            conn2 = WifiNetworkBinder.openHttpConnection(URL("http://$host$portPart/api/status")).apply {
                requestMethod = "GET"
                connectTimeout = 1800
                readTimeout = 1800
            }
            if (conn2.responseCode != 200) return@withContext null
            val body = BufferedReader(InputStreamReader(conn2.inputStream)).use { it.readText() }
            val obj = JSONObject(body)
            val temp = if (obj.isNull("cpu_temp_c")) null else obj.optDouble("cpu_temp_c")
            val camName = obj.optString("camera_name", "USB Camera")
            PiTelemetry(
                hostname = obj.optString("hostname", host),
                cameraConnected = obj.optBoolean("camera_connected", true),
                cameraName = camName,
                statusText = obj.optString("status", camName),
                devicePath = obj.optString("device", "/dev/video0"),
                backend = obj.optString("backend", "unknown"),
                width = obj.optInt("width", 640),
                height = obj.optInt("height", 480),
                fpsTarget = obj.optInt("fps_target", 30),
                fpsActual = obj.optDouble("fps_actual", obj.optDouble("fps", 0.0)),
                clients = obj.optInt("clients", 1),
                cpuTempC = temp?.takeIf { !it.isNaN() },
                depthM = obj.optDouble("depth_m", 0.0),
                depthFt = obj.optDouble("depth_ft", 0.0),
                minDepthM = obj.optDouble("min_depth_m", 0.0),
                maxDepthM = obj.optDouble("max_depth_m", 0.0),
                velocityMps = obj.optDouble("velocity_mps", 0.0),
                trackedPoints = obj.optInt("tracked_points", 0),
                piRecording = obj.optBoolean("recording", false),
                rtspActive = obj.optBoolean("rtsp_active", false),
                mjpegUrl = obj.optString("mjpeg_url", "http://$host$portPart/video_feed"),
                rtspUrl = obj.optString("rtsp_url", "rtsp://$host:8554/cam")
            )
        } catch (_: Exception) {
            null
        } finally {
            conn2?.disconnect()
        }
    }

    suspend fun fetchBorewellColor(host: String, httpPort: Int): BorewellColorConfig? = withContext(Dispatchers.IO) {
        val portPart = if (httpPort == 80) "" else ":$httpPort"
        var conn: HttpURLConnection? = null
        try {
            conn = WifiNetworkBinder.openHttpConnection(URL("http://$host$portPart/get_color")).apply {
                requestMethod = "GET"
                connectTimeout = 1800
                readTimeout = 1800
            }
            if (conn.responseCode != 200) return@withContext null
            val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val o = JSONObject(body)
            val d = BorewellColorConfig.PreservedDefaults
            BorewellColorConfig(
                colorMode = o.optBoolean("color_mode", d.colorMode),
                rRatio = o.optDouble("r_ratio", d.rRatio.toDouble()).toFloat(),
                gRatio = o.optDouble("g_ratio", d.gRatio.toDouble()).toFloat(),
                bRatio = o.optDouble("b_ratio", d.bRatio.toDouble()).toFloat(),
                sat = o.optDouble("sat", d.sat.toDouble()).toFloat(),
                hue = o.optDouble("hue", d.hue.toDouble()).toFloat(),
                cssBright = o.optDouble("css_bright", d.cssBright.toDouble()).toFloat(),
                cssContrast = o.optDouble("css_contrast", d.cssContrast.toDouble()).toFloat(),
                cssSat = o.optDouble("css_sat", d.cssSat.toDouble()).toFloat(),
                cssHue = o.optDouble("css_hue", d.cssHue.toDouble()).toFloat(),
                cssSepia = o.optDouble("css_sepia", d.cssSepia.toDouble()).toFloat(),
                yellowBal = o.optDouble("yellow_bal", d.yellowBal.toDouble()).toFloat()
            )
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun updateBorewellColor(host: String, httpPort: Int, cfg: BorewellColorConfig): Boolean =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("color_mode", cfg.colorMode)
                put("r_ratio", cfg.rRatio.toDouble())
                put("g_ratio", cfg.gRatio.toDouble())
                put("b_ratio", cfg.bRatio.toDouble())
                put("sat", cfg.sat.toDouble())
                put("hue", cfg.hue.toDouble())
                put("css_bright", cfg.cssBright.toDouble())
                put("css_contrast", cfg.cssContrast.toDouble())
                put("css_sat", cfg.cssSat.toDouble())
                put("css_hue", cfg.cssHue.toDouble())
                put("css_sepia", cfg.cssSepia.toDouble())
                put("yellow_bal", cfg.yellowBal.toDouble())
            }
            postJson(host, httpPort, "/set_color", payload) != null
        }

    suspend fun adjustBorewellDepth(host: String, httpPort: Int, action: String, deltaFt: Float = 0f): Boolean =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply {
                put("action", action)
                if (action == "delta") {
                    put("ft", deltaFt.toDouble())
                }
            }
            postJson(host, httpPort, "/adjust_depth", payload) != null
        }

    suspend fun togglePiSideRecording(host: String, httpPort: Int): PiRecordToggleResult =
        withContext(Dispatchers.IO) {
            val resp = postJson(host, httpPort, "/toggle_record", JSONObject())
                ?: return@withContext PiRecordToggleResult(false, false, null, "Cannot reach Pi /toggle_record")
            PiRecordToggleResult(
                ok = resp.optBoolean("ok", false),
                recording = resp.optBoolean("recording", false),
                filename = resp.optString("file", "").takeIf { it.isNotBlank() },
                error = resp.optString("error", "").takeIf { it.isNotBlank() }
            )
        }

    fun buildPiFileDownloadUrl(host: String, httpPort: Int, filename: String): String {
        val portPart = if (httpPort == 80) "" else ":$httpPort"
        return "http://$host$portPart/download/$filename"
    }

    suspend fun sendPiSystemPower(host: String, httpPort: Int, action: String): String? =
        withContext(Dispatchers.IO) {
            val payload = JSONObject().apply { put("action", action) }
            val resp = postJson(host, httpPort, "/system", payload) ?: return@withContext null
            if (resp.optBoolean("ok", false)) resp.optString("msg", "Command sent") else null
        }

    suspend fun sendGpsToPi(
        host: String,
        httpPort: Int,
        lat: Double,
        lon: Double,
        altM: Double?,
        accM: Float?
    ): Boolean = withContext(Dispatchers.IO) {
        val payload = JSONObject().apply {
            put("lat", lat)
            put("lon", lon)
            if (altM != null) put("alt_m", altM)
            if (accM != null) put("acc_m", accM.toDouble())
        }
        postJson(host, httpPort, "/set_gps", payload) != null
    }

    private fun postJson(host: String, httpPort: Int, path: String, payload: JSONObject): JSONObject? {
        val portPart = if (httpPort == 80) "" else ":$httpPort"
        var conn: HttpURLConnection? = null
        return try {
            conn = WifiNetworkBinder.openHttpConnection(URL("http://$host$portPart$path")).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 2500
                readTimeout = 3500
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
                it.flush()
            }
            val stream = if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.let { BufferedReader(InputStreamReader(it)).use { r -> r.readText() } } ?: "{}"
            if (conn.responseCode in 200..299) JSONObject(text) else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }
}
