package com.antigravity.piusbcamera.streaming

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

data class MjpegFrame(
    val bitmap: Bitmap,
    val jpegBytes: ByteArray,
    val width: Int,
    val height: Int,
    val fps: Float,
    val bitrateKbps: Int,
    val timestampMs: Long
)

object MjpegParser {
    private const val SOI_0 = 0xFF
    private const val SOI_1 = 0xD8
    private const val EOI_1 = 0xD9

    /**
     * Reads the next JPEG frame from a multipart/x-mixed-replace stream.
     * Supports both fast exact-length reading via Content-Length headers (sent by Pi 3B+ server.py)
     * and raw SOI/EOI JPEG marker scanning for third-party MJPEG cameras.
     */
    fun readNextJpegFrame(input: InputStream): ByteArray? {
        // Scan until we either read a Content-Length header or encounter JPEG SOI (0xFF 0xD8)
        val lineBuf = ByteArrayOutputStream(128)
        var contentLength = -1
        var prev = -1

        while (true) {
            val b = input.read()
            if (b == -1) return null

            if (prev == SOI_0 && b == SOI_1) {
                // Directly hit SOI marker without Content-Length header; scan until EOI (0xFF 0xD9)
                return readUntilEoi(input)
            }

            if (b == '\n'.code) {
                val line = lineBuf.toString(Charsets.ISO_8859_1).trim()
                lineBuf.reset()
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    val numStr = line.substringAfter(':').trim()
                    contentLength = numStr.toIntOrNull() ?: -1
                } else if (line.isEmpty() && contentLength > 0) {
                    // End of multipart headers; read exact JPEG payload
                    val payload = readExact(input, contentLength)
                    // Consume trailing \r\n cleanly if present without blocking next boundary
                    return payload
                }
                prev = -1
            } else {
                lineBuf.write(b)
                prev = b
                // Prevent unbounded header buffer if stream is pure binary without newlines
                if (lineBuf.size() > 4096) {
                    lineBuf.reset()
                }
            }
        }
    }

    private fun readExact(input: InputStream, size: Int): ByteArray {
        val data = ByteArray(size)
        var offset = 0
        while (offset < size) {
            val read = input.read(data, offset, size - offset)
            if (read == -1) throw EOFException("Unexpected EOF while reading MJPEG payload")
            offset += read
        }
        return data
    }

    private fun readUntilEoi(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream(65536)
        out.write(SOI_0)
        out.write(SOI_1)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) return null
            out.write(b)
            if (prev == SOI_0 && b == EOI_1) {
                return out.toByteArray()
            }
            prev = b
            if (out.size() > 8 * 1024 * 1024) {
                // Guard against malformed stream > 8MB per frame
                return null
            }
        }
    }
}

class MjpegStreamClient {
    fun stream(url: String): Flow<MjpegFrame> = flow {
        var conn: HttpURLConnection? = null
        try {
            val normalized = if (url.contains("://")) url.trim() else "http://${url.trim()}"
            com.antigravity.piusbcamera.network.WifiNetworkBinder.bindProcessForUrl(normalized)
            conn = com.antigravity.piusbcamera.network.WifiNetworkBinder.openHttpConnection(URL(normalized)).apply {
                requestMethod = "GET"
                connectTimeout = 5000
                readTimeout = 12000
                useCaches = false
                setRequestProperty("Cache-Control", "no-cache")
                // Never pool infinite multipart MJPEG streams; prevents stale socket ECONNABORTED
                setRequestProperty("Connection", "close")
            }
            conn.connect()
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code from Pi stream ($normalized)")
            }

            val bis = BufferedInputStream(conn.inputStream, 65536)
            var windowStartMs = System.currentTimeMillis()
            var framesInWindow = 0
            var bytesInWindow = 0L
            var currentFps = 0f
            var currentKbps = 0

            val opts = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            while (currentCoroutineContext().isActive) {
                val jpegBytes = MjpegParser.readNextJpegFrame(bis) ?: break
                val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: continue

                val now = System.currentTimeMillis()
                framesInWindow++
                bytesInWindow += jpegBytes.size
                val elapsed = now - windowStartMs
                if (elapsed >= 750L) {
                    currentFps = (framesInWindow * 1000f) / elapsed
                    currentKbps = ((bytesInWindow * 8L) / elapsed).toInt()
                    framesInWindow = 0
                    bytesInWindow = 0L
                    windowStartMs = now
                }

                emit(
                    MjpegFrame(
                        bitmap = bmp,
                        jpegBytes = jpegBytes,
                        width = bmp.width,
                        height = bmp.height,
                        fps = currentFps,
                        bitrateKbps = currentKbps,
                        timestampMs = now
                    )
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            conn?.disconnect()
        }
    }.flowOn(Dispatchers.IO)
}
