package com.antigravity.piusbcamera

import com.antigravity.piusbcamera.network.PiDiscoveryAndApi
import com.antigravity.piusbcamera.network.StreamProtocol
import com.antigravity.piusbcamera.streaming.MjpegParser
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
}
