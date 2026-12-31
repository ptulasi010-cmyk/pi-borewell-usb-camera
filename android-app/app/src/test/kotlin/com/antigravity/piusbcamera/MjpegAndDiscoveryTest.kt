package com.antigravity.piusbcamera

import com.antigravity.piusbcamera.network.PiDiscoveryAndApi
import com.antigravity.piusbcamera.network.StreamProtocol
import com.antigravity.piusbcamera.streaming.MjpegParser
import com.antigravity.piusbcamera.ui.ColorBalanceState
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
        assertEquals(StreamProtocol.MJPEG, PiDiscoveryAndApi.detectProtocol("http://192.168.1.45:8080/stream.mjpg"))
        assertEquals(StreamProtocol.RTSP, PiDiscoveryAndApi.detectProtocol("rtsp://10.42.0.1:8554/cam"))
        assertEquals(StreamProtocol.RTSP, PiDiscoveryAndApi.detectProtocol("rtsps://10.42.0.1:8554/cam"))
    }

    @Test
    fun `extracts host and HTTP control port from MJPEG and RTSP URLs`() {
        val mjpegPair = PiDiscoveryAndApi.extractHostAndHttpPort("http://10.42.0.1:8088/stream.mjpg")
        assertEquals("10.42.0.1" to 8088, mjpegPair)

        // RTSP stream on 8554 should default to HTTP control API port 8080 on the same Pi host
        val rtspPair = PiDiscoveryAndApi.extractHostAndHttpPort("rtsp://192.168.1.99:8554/cam", defaultHttpPort = 8080)
        assertEquals("192.168.1.99" to 8080, rtspPair)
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
        val parsed1 = MjpegParser.readNextJpegFrame(input)
        val parsed2 = MjpegParser.readNextJpegFrame(input)

        assertNotNull(parsed1)
        assertNotNull(parsed2)
        assertArrayEquals(fakeJpeg1, parsed1)
        assertArrayEquals(fakeJpeg2, parsed2)
    }

    @Test
    fun `parses raw MJPEG frames without Content-Length via SOI and EOI markers`() {
        val rawJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x42, 0x7F, 0xFF.toByte(), 0xD9.toByte())
        val stream = ByteArrayOutputStream()
        stream.write("--boundary\r\nContent-Type: image/jpeg\r\n\r\n".toByteArray())
        stream.write(rawJpeg)
        stream.write("\r\n".toByteArray())

        val parsed = MjpegParser.readNextJpegFrame(ByteArrayInputStream(stream.toByteArray()))
        assertNotNull(parsed)
        assertArrayEquals(rawJpeg, parsed)
    }

    @Test
    fun `buildGpuColorMatrix scales RGB gains and applies contrast and brightness offset`() {
        val preset = ColorBalanceState.BorewellPreset
        val cm = buildGpuColorMatrix(preset).values
        assertEquals(20, cm.size)
        assertEquals(preset.rGain * preset.contrast, cm[0], 0.0001f)
        assertEquals(preset.gGain * preset.contrast, cm[6], 0.0001f)
        assertEquals(preset.bGain * preset.contrast, cm[12], 0.0001f)
        val expectedOffset = (-0.5f * preset.contrast + 0.5f) * 255f + preset.brightnessOffset
        assertEquals(expectedOffset, cm[4], 0.0001f)
    }

    @Test
    fun `estimateAutoBalance neutralizes warm red cast and pulls down white LED glare`() {
        // Simulate 256 warm orange/red borewell pixels with a 40-pixel blown-out white LED hotspot
        val pixels = IntArray(256) { idx ->
            if (idx < 40) {
                (0xFF shl 24) or (250 shl 16) or (245 shl 8) or 240 // LED hotspot > 225 luma
            } else {
                (0xFF shl 24) or (195 shl 16) or (115 shl 8) or 70  // Warm IR-less red/orange wall
            }
        }

        var state = ColorBalanceState(rGain = 1.0f, gGain = 1.0f, bGain = 1.0f, brightnessOffset = 0f, contrast = 1.0f)
        repeat(8) {
            state = estimateAutoBalanceFromPixels(pixels, state, alpha = 0.25f)
        }

        // Red gain should drop < 1.0, Blue gain should boost > 1.0, and LED glare should push offset negative
        assertTrue("Expected rGain < 0.90, got ${state.rGain}", state.rGain < 0.90f)
        assertTrue("Expected bGain > 1.15, got ${state.bGain}", state.bGain > 1.15f)
        assertTrue("Expected negative brightnessOffset for LED glare, got ${state.brightnessOffset}", state.brightnessOffset < -10f)
    }
}
