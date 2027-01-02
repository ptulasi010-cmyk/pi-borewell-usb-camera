package com.antigravity.piusbcamera

import com.antigravity.piusbcamera.network.BorewellColorConfig
import com.antigravity.piusbcamera.network.PiDiscoveryAndApi
import com.antigravity.piusbcamera.network.StreamProtocol
import com.antigravity.piusbcamera.streaming.MjpegParser
import com.antigravity.piusbcamera.ui.ColorBalanceState
import com.antigravity.piusbcamera.ui.buildBorewellDisplayMatrixValues
import com.antigravity.piusbcamera.ui.buildGpuColorMatrix
import com.antigravity.piusbcamera.ui.estimateAutoBalanceFromPixels
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class MjpegAndDiscoveryTest {

    @Test
    fun `detects MJPEG and RTSP stream protocols accurately`() {
        assertEquals(StreamProtocol.MJPEG, PiDiscoveryAndApi.detectProtocol("http://192.168.1.45:5000/video_feed"))
        assertEquals(StreamProtocol.MJPEG, PiDiscoveryAndApi.detectProtocol("http://192.168.1.45/video_feed"))
        assertEquals(StreamProtocol.RTSP, PiDiscoveryAndApi.detectProtocol("rtsp://10.42.0.1:8554/cam"))
    }

    @Test
    fun `extracts host and HTTP control port across 5000, 8080, and port 80 URLs`() {
        assertEquals("10.42.0.1" to 5000, PiDiscoveryAndApi.extractHostAndHttpPort("http://10.42.0.1:5000/video_feed"))
        assertEquals("10.42.0.1" to 8080, PiDiscoveryAndApi.extractHostAndHttpPort("http://10.42.0.1:8080/video_feed"))
        assertEquals("10.42.0.1" to 80, PiDiscoveryAndApi.extractHostAndHttpPort("http://10.42.0.1/video_feed"))
        assertEquals("192.168.1.99" to 5000, PiDiscoveryAndApi.extractHostAndHttpPort("rtsp://192.168.1.99:8554/cam", defaultHttpPort = 5000))
    }

    @Test
    fun `preserves exact Borewell default color configuration`() {
        val d = BorewellColorConfig.PreservedDefaults
        assertTrue(d.colorMode)
        assertEquals(0.79f, d.rRatio, 0.0001f)
        assertEquals(0.95f, d.gRatio, 0.0001f)
        assertEquals(0.41f, d.bRatio, 0.0001f)
        assertEquals(1.61f, d.sat, 0.0001f)
        assertEquals(0f, d.hue, 0.0001f)
        assertEquals(108f, d.cssBright, 0.0001f)
        assertEquals(88f, d.cssContrast, 0.0001f)
        assertEquals(110f, d.cssSat, 0.0001f)
        assertEquals(0f, d.cssHue, 0.0001f)
        assertEquals(8f, d.cssSepia, 0.0001f)
        assertEquals(-19f, d.yellowBal, 0.0001f)

        val m = buildBorewellDisplayMatrixValues(d)
        assertEquals(20, m.size)
        // Alpha row remains intact
        assertEquals(1f, m[18], 0.0001f)
    }

    @Test
    fun `parses multipart MJPEG frames using Content-Length fast path`() {
        val fakeJpeg1 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03, 0xFF.toByte(), 0xD9.toByte())
        val fakeJpeg2 = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x0A, 0x0B, 0xFF.toByte(), 0xD9.toByte())

        val stream = ByteArrayOutputStream()
        stream.write("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${fakeJpeg1.size}\r\n\r\n".toByteArray())
        stream.write(fakeJpeg1)
        stream.write("\r\n--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${fakeJpeg2.size}\r\n\r\n".toByteArray())
        stream.write(fakeJpeg2)
        stream.write("\r\n".toByteArray())

        val input = ByteArrayInputStream(stream.toByteArray())
        assertArrayEquals(fakeJpeg1, MjpegParser.readNextJpegFrame(input))
        assertArrayEquals(fakeJpeg2, MjpegParser.readNextJpegFrame(input))
    }

    @Test
    fun `parses raw MJPEG frames without Content-Length via SOI and EOI markers`() {
        val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x42, 0x7F, 0xFF.toByte(), 0xD9.toByte())
        val stream = ByteArrayOutputStream()
        stream.write("--frame\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray())
        stream.write(rawJpeg)
        stream.write("\r\n".toByteArray())

        val parsed = MjpegParser.readNextJpegFrame(ByteArrayInputStream(stream.toByteArray()))
        assertNotNull(parsed)
        assertArrayEquals(rawJpeg, parsed)
    }

    @Test
    fun `buildGpuColorMatrix and estimateAutoBalance neutralize warm red cast and LED glare`() {
        val preset = ColorBalanceState.BorewellPreset
        val cm = buildGpuColorMatrix(preset).values
        assertEquals(20, cm.size)

        val pixels = IntArray(256) { idx ->
            if (idx < 40) {
                (0xFF shl 24) or (250 shl 16) or (245 shl 8) or 240
            } else {
                (0xFF shl 24) or (195 shl 16) or (115 shl 8) or 70
            }
        }
        var state = ColorBalanceState(1f, 1f, 1f, 0f, 1f)
        repeat(8) {
            state = estimateAutoBalanceFromPixels(pixels, state, alpha = 0.25f)
        }
        assertTrue(state.rGain < 0.90f)
        assertTrue(state.bGain > 1.15f)
        assertTrue(state.brightnessOffset < -10f)
    }

    @Test
    fun `formats Borewell GPS coordinates for HUD watermark and survey clipboard`() {
        val coord = com.antigravity.piusbcamera.location.GpsCoordinate(
            latitude = 17.385044,
            longitude = 78.486671,
            altitudeM = 542.3,
            accuracyM = 3.8f
        )
        assertEquals("17.385044°N, 78.486671°E", coord.formatLatLonHemisphere())
        assertTrue(coord.formatHudLine().contains("17.385044°N, 78.486671°E"))
        assertTrue(coord.formatHudLine().contains("Alt 542m"))
        val survey = coord.formatSurveySummary(depthFt = 120.5, depthM = 36.73)
        assertTrue(survey.contains("120.5 ft"))
        assertTrue(survey.contains("17.385044, 78.486671"))
    }

    @Test
    fun `detects Pi Hotspot and local LAN hosts for explicit Wi-Fi socket binding`() {
        assertTrue(com.antigravity.piusbcamera.network.WifiNetworkBinder.isLocalOrPrivateHost("10.42.0.1"))
        assertTrue(com.antigravity.piusbcamera.network.WifiNetworkBinder.isLocalOrPrivateHost("192.168.4.1"))
        assertTrue(com.antigravity.piusbcamera.network.WifiNetworkBinder.isLocalOrPrivateHost("172.20.10.2"))
        assertTrue(com.antigravity.piusbcamera.network.WifiNetworkBinder.isLocalOrPrivateHost("raspberrypi.local"))
        org.junit.Assert.assertFalse(com.antigravity.piusbcamera.network.WifiNetworkBinder.isLocalOrPrivateHost("8.8.8.8"))
    }

    @Test
    fun `resolves valid 4x5 GPU ColorMatrix across all 9 Borewell filter presets`() {
        for (mode in com.antigravity.piusbcamera.ui.ColorCorrectionMode.entries) {
            val mat = com.antigravity.piusbcamera.ui.resolveFilterMatrixValues(mode, ColorBalanceState.BorewellPreset)
            if (mode == com.antigravity.piusbcamera.ui.ColorCorrectionMode.OFF) {
                org.junit.Assert.assertNull(mat)
            } else {
                assertNotNull("Expected non-null matrix for $mode", mat)
                assertEquals(20, mat!!.size)
            }
        }
    }
}
