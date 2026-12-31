package com.antigravity.piusbcamera.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URI
import java.net.URL

enum class StreamProtocol {
    MJPEG,
    RTSP
}

data class PiDevice(
    val ip: String,
    val hostname: String,
    val cameraName: String,
    val cameraConnected: Boolean = true,
    val httpPort: Int = 8080,
    val rtspPort: Int = 8554,
    val rtspActive: Boolean = false,
    val width: Int = 1280,
    val height: Int = 720,
    val fps: Int = 30,
    val cpuTempC: Double? = null
) {
    val mjpegUrl: String get() = "http://$ip:$httpPort/stream.mjpg"
    val rtspUrl: String get() = "rtsp://$ip:$rtspPort/cam"
    val snapshotUrl: String get() = "http://$ip:$httpPort/snapshot.jpg"
}

data class PiTelemetry(
    val hostname: String,
    val cameraConnected: Boolean,
    val cameraName: String,
    val devicePath: String,
    val backend: String,
    val width: Int,
    val height: Int,
    val fpsTarget: Int,
    val fpsActual: Double,
    val clients: Int,
    val cpuTempC: Double?,
    val rtspActive: Boolean,
    val mjpegUrl: String,
    val rtspUrl: String
)

object PiDiscoveryAndApi {
    private const val DISCOVERY_PORT = 5055
    private const val DISCOVERY_PAYLOAD = "PI_USBCAM_DISCOVER"

    fun detectProtocol(url: String): StreamProtocol {
        val trimmed = url.trim().lowercase()
        return if (trimmed.startsWith("rtsp://") || trimmed.startsWith("rtsps://")) {
            StreamProtocol.RTSP
        } else {
            StreamProtocol.MJPEG
        }
    }

    fun extractHostAndHttpPort(streamUrl: String, defaultHttpPort: Int = 8080): Pair<String, Int>? {
        return try {
            val normalized = if (streamUrl.contains("://")) streamUrl.trim() else "http://${streamUrl.trim()}"
            val uri = URI(normalized)
            val host = uri.host ?: return null
            val scheme = uri.scheme?.lowercase() ?: "http"
            val port = if (scheme.startsWith("http") && uri.port > 0) uri.port else defaultHttpPort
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
            PiDevice(
                ip = senderIp,
                hostname = obj.optString("hostname", "raspberrypi"),
                cameraName = obj.optString("camera_name", "USB Camera"),
                cameraConnected = obj.optBoolean("camera_connected", true),
                httpPort = obj.optInt("http_port", 8080),
                rtspPort = obj.optInt("rtsp_port", 8554),
                rtspActive = obj.optBoolean("rtsp_active", false),
                width = obj.optInt("width", 1280),
                height = obj.optInt("height", 720),
                fps = obj.optInt("fps", 30),
                cpuTempC = temp?.takeIf { !it.isNaN() }
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Broadcasts UDP discovery across active Wi-Fi interfaces + common Pi 3B+ hotspot IPs
     * (10.42.0.1 for NetworkManager hotspot, 192.168.4.1 for hostapd) to find any Pi 3B+ streamer.
     */
    suspend fun discoverPiDevices(timeoutMs: Int = 1400): List<PiDevice> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, PiDevice>()
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket().apply {
                broadcast = true
                soTimeout = 250
            }
            val payload = DISCOVERY_PAYLOAD.toByteArray(Charsets.UTF_8)
            val targets = LinkedHashSet<InetAddress>()
            runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
            runCatching { targets.add(InetAddress.getByName("10.42.0.1")) }
            runCatching { targets.add(InetAddress.getByName("10.42.0.255")) }
            runCatching { targets.add(InetAddress.getByName("192.168.4.1")) }

            // Add interface broadcast addresses
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        ia.broadcast?.let { targets.add(it) }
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
                        found[dev.ip] = dev
                    }
                } catch (_: Exception) {
                    // Timeout slice; continue until deadline
                }
            }
        } catch (_: Exception) {
            // Return whatever was discovered
        } finally {
            socket?.close()
        }
        found.values.toList()
    }

    suspend fun fetchPiStatus(host: String, httpPort: Int = 8080): PiTelemetry? = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL("http://$host:$httpPort/api/status").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 2000
                readTimeout = 2000
            }
            if (conn.responseCode != 200) return@withContext null
            val body = BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            val obj = JSONObject(body)
            val temp = if (obj.isNull("cpu_temp_c")) null else obj.optDouble("cpu_temp_c")
            PiTelemetry(
                hostname = obj.optString("hostname", host),
                cameraConnected = obj.optBoolean("camera_connected", true),
                cameraName = obj.optString("camera_name", "USB Camera"),
                devicePath = obj.optString("device", "/dev/video0"),
                backend = obj.optString("backend", "unknown"),
                width = obj.optInt("width", 1280),
                height = obj.optInt("height", 720),
                fpsTarget = obj.optInt("fps_target", 30),
                fpsActual = obj.optDouble("fps_actual", 0.0),
                clients = obj.optInt("clients", 1),
                cpuTempC = temp?.takeIf { !it.isNaN() },
                rtspActive = obj.optBoolean("rtsp_active", false),
                mjpegUrl = obj.optString("mjpeg_url", "http://$host:$httpPort/stream.mjpg"),
                rtspUrl = obj.optString("rtsp_url", "rtsp://$host:8554/cam")
            )
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    suspend fun updatePiCameraConfig(
        host: String,
        httpPort: Int = 8080,
        width: Int,
        height: Int,
        fps: Int,
        brightness: Int? = null,
        contrast: Int? = null
    ): Boolean = withContext(Dispatchers.IO) {
        var conn: HttpURLConnection? = null
        try {
            val payload = JSONObject().apply {
                put("width", width)
                put("height", height)
                put("fps", fps)
                if (brightness != null || contrast != null) {
                    val ctrls = JSONObject()
                    brightness?.let { ctrls.put("brightness", it) }
                    contrast?.let { ctrls.put("contrast", it) }
                    put("controls", ctrls)
                }
            }
            conn = (URL("http://$host:$httpPort/api/config").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                connectTimeout = 3000
                readTimeout = 4000
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                it.write(payload.toString())
                it.flush()
            }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }
}
