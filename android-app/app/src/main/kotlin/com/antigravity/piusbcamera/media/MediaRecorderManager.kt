package com.antigravity.piusbcamera.media

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.view.Surface
import androidx.exifinterface.media.ExifInterface
import com.antigravity.piusbcamera.location.GpsCoordinate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

data class CapturedMediaItem(
    val uri: Uri,
    val displayName: String,
    val isVideo: Boolean,
    val sizeBytes: Long,
    val dateAddedSec: Long
)

object MediaStoreHelper {
    private const val PHOTO_RELATIVE_PATH = "Pictures/PiUsbCamera"
    private const val VIDEO_RELATIVE_PATH = "Movies/PiUsbCamera"

    fun processFrameForOutput(
        source: Bitmap,
        colorFilter: ColorMatrixColorFilter?,
        includeTimestamp: Boolean,
        label: String = "Borewell Cam",
        gpsLine: String? = null
    ): Bitmap {
        if (colorFilter == null && !includeTimestamp && gpsLine == null) return source
        val out = Bitmap.createBitmap(source.width, source.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
            this.colorFilter = colorFilter
        }
        canvas.drawBitmap(source, 0f, 0f, paint)
        if (includeTimestamp || gpsLine != null) {
            drawHudWatermark(canvas, out.width, out.height, includeTimestamp, label, gpsLine)
        }
        return out
    }

    fun drawHudWatermark(
        canvas: Canvas,
        width: Int,
        height: Int,
        includeTimestamp: Boolean,
        label: String,
        gpsLine: String?
    ) {
        val lines = mutableListOf<String>()
        if (includeTimestamp) {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            lines.add("$ts  •  $label")
        }
        if (!gpsLine.isNullOrBlank()) {
            lines.add(gpsLine)
        }
        if (lines.isEmpty()) return

        val textSizePx = (height * 0.030f).coerceIn(16f, 38f)
        val lineGap = textSizePx * 0.32f
        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = textSizePx
            isFakeBoldText = true
            setShadowLayer(4f, 1f, 1f, Color.BLACK)
        }
        val gpsPaint = Paint(textPaint).apply {
            color = Color.rgb(128, 242, 210)
        }
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(148, 8, 14, 24)
        }

        val pad = textSizePx * 0.45f
        val maxTextWidth = lines.maxOf { textPaint.measureText(it) }
        val totalTextHeight = lines.size * textSizePx + (lines.size - 1) * lineGap
        val top = height - totalTextHeight - pad * 2.2f
        val bottom = height - pad * 0.6f
        val rect = RectF(pad, top, pad * 2.4f + maxTextWidth, bottom)
        canvas.drawRoundRect(rect, 10f, 10f, bgPaint)

        var baselineY = top + pad * 0.72f + textSizePx * 0.85f
        lines.forEachIndexed { idx, line ->
            val p = if (idx > 0 || (!includeTimestamp && gpsLine != null)) gpsPaint else textPaint
            canvas.drawText(line, pad * 1.7f, baselineY, p)
            baselineY += textSizePx + lineGap
        }
    }

    suspend fun saveSnapshot(
        context: Context,
        bitmap: Bitmap,
        includeTimestamp: Boolean,
        colorFilter: ColorMatrixColorFilter? = null,
        hudLabel: String = "Borewell Cam",
        gpsCoordinate: GpsCoordinate? = null
    ): CapturedMediaItem? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "borewell_snap_${stamp}.jpg"
        val gpsLine = gpsCoordinate?.formatHudLine()
        val finalBitmap = processFrameForOutput(
            source = bitmap,
            colorFilter = colorFilter,
            includeTimestamp = includeTimestamp,
            label = hudLabel,
            gpsLine = gpsLine
        )

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, PHOTO_RELATIVE_PATH)
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
        try {
            var writtenBytes = 0L
            resolver.openOutputStream(uri)?.use { out ->
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, 95, out)
                out.flush()
            }
            if (finalBitmap !== bitmap) {
                finalBitmap.recycle()
            }

            // Write official EXIF GPS coordinates & Borewell depth description into the JPEG header
            if (gpsCoordinate != null) {
                runCatching {
                    resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                        val exif = ExifInterface(pfd.fileDescriptor)
                        exif.setLatLong(gpsCoordinate.latitude, gpsCoordinate.longitude)
                        gpsCoordinate.altitudeM?.let { alt ->
                            exif.setAttribute(
                                ExifInterface.TAG_GPS_ALTITUDE_REF,
                                if (alt >= 0.0) "0" else "1"
                            )
                            val altCm = (abs(alt) * 100.0).toLong()
                            exif.setAttribute(ExifInterface.TAG_GPS_ALTITUDE, "$altCm/100")
                        }
                        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION, "$hudLabel | ${gpsCoordinate.formatDecimalPair()}")
                        exif.saveAttributes()
                    }
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            resolver.openAssetFileDescriptor(uri, "r")?.use { writtenBytes = it.length.coerceAtLeast(0L) }
            CapturedMediaItem(
                uri = uri,
                displayName = fileName,
                isVideo = false,
                sizeBytes = writtenBytes,
                dateAddedSec = System.currentTimeMillis() / 1000L
            )
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    suspend fun publishVideoFile(context: Context, tempMp4: File): CapturedMediaItem? = withContext(Dispatchers.IO) {
        if (!tempMp4.exists() || tempMp4.length() <= 0L) return@withContext null
        val resolver = context.contentResolver
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "VID_${stamp}.mp4"

        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, VIDEO_RELATIVE_PATH)
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }

        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: return@withContext null
        try {
            val len = tempMp4.length()
            resolver.openOutputStream(uri)?.use { out ->
                FileInputStream(tempMp4).use { input ->
                    input.copyTo(out, bufferSize = 65536)
                }
                out.flush()
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            }
            tempMp4.delete()
            CapturedMediaItem(
                uri = uri,
                displayName = fileName,
                isVideo = true,
                sizeBytes = len,
                dateAddedSec = System.currentTimeMillis() / 1000L
            )
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    suspend fun listCapturedMedia(context: Context, limit: Int = 40): List<CapturedMediaItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<CapturedMediaItem>()
        val resolver = context.contentResolver

        fun queryCollection(collection: Uri, isVideo: Boolean, folderFilter: String) {
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED
            )
            val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?"
            } else {
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?"
            }
            val args = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                arrayOf("%$folderFilter%")
            } else {
                arrayOf(if (isVideo) "VID_%" else "borewell_%")
            }

            runCatching {
                resolver.query(
                    collection,
                    projection,
                    selection,
                    args,
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC"
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
                    val dateCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
                    var count = 0
                    while (cursor.moveToNext() && count < limit) {
                        val id = cursor.getLong(idCol)
                        items.add(
                            CapturedMediaItem(
                                uri = ContentUris.withAppendedId(collection, id),
                                displayName = cursor.getString(nameCol) ?: "media",
                                isVideo = isVideo,
                                sizeBytes = cursor.getLong(sizeCol),
                                dateAddedSec = cursor.getLong(dateCol)
                            )
                        )
                        count++
                    }
                }
            }
        }

        queryCollection(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, isVideo = false, folderFilter = "PiUsbCamera")
        queryCollection(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, isVideo = true, folderFilter = "PiUsbCamera")
        items.sortedByDescending { it.dateAddedSec }.take(limit)
    }
}

class FrameMp4Recorder(
    private val outputFile: File,
    rawWidth: Int,
    rawHeight: Int,
    private val fps: Int = 30,
    private val includeTimestamp: Boolean = true,
    private val colorFilterProvider: () -> ColorMatrixColorFilter? = { null },
    private val hudLabelProvider: () -> String = { "Borewell Cam" },
    private val gpsLineProvider: () -> String? = { null }
) {
    val width: Int = (rawWidth.coerceIn(320, 1920) / 2) * 2
    val height: Int = (rawHeight.coerceIn(240, 1080) / 2) * 2

    private val lock = Any()
    private var encoder: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var muxer: MediaMuxer? = null
    private var trackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var running: Boolean = false
    private val bufferInfo = MediaCodec.BufferInfo()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dstRect = Rect(0, 0, width, height)

    fun start() {
        synchronized(lock) {
            if (running) return
            val bitrate = (width * height * 4).coerceIn(1_500_000, 8_000_000)
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            encoder = codec
            inputSurface = surface
            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            trackIndex = -1
            muxerStarted = false
            running = true
        }
    }

    fun encodeFrame(bitmap: Bitmap) {
        synchronized(lock) {
            if (!running) return
            val surface = inputSurface ?: return
            try {
                paint.colorFilter = colorFilterProvider()
                val canvas = surface.lockCanvas(null)
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(bitmap, null, dstRect, paint)
                val gpsLine = gpsLineProvider()
                if (includeTimestamp || gpsLine != null) {
                    MediaStoreHelper.drawHudWatermark(
                        canvas = canvas,
                        width = width,
                        height = height,
                        includeTimestamp = includeTimestamp,
                        label = hudLabelProvider(),
                        gpsLine = gpsLine
                    )
                }
                surface.unlockCanvasAndPost(canvas)
                drainEncoder(endOfStream = false)
            } catch (_: Exception) {
            }
        }
    }

    fun stop(): File {
        synchronized(lock) {
            if (!running) return outputFile
            running = false
            runCatching { drainEncoder(endOfStream = true) }
            runCatching {
                encoder?.stop()
                encoder?.release()
            }
            runCatching { inputSurface?.release() }
            runCatching {
                if (muxerStarted) {
                    muxer?.stop()
                }
                muxer?.release()
            }
            encoder = null
            inputSurface = null
            muxer = null
            return outputFile
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val codec = encoder ?: return
        val mediaMuxer = muxer ?: return
        if (endOfStream) {
            codec.signalEndOfInputStream()
        }

        var spinCount = 0
        while (spinCount < 40) {
            val outIndex = codec.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    spinCount++
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = mediaMuxer.addTrack(codec.outputFormat)
                        mediaMuxer.start()
                        muxerStarted = true
                    }
                }
                outIndex >= 0 -> {
                    val encodedData = codec.getOutputBuffer(outIndex)
                    if (encodedData != null && bufferInfo.size > 0 && muxerStarted &&
                        (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    ) {
                        encodedData.position(bufferInfo.offset)
                        encodedData.limit(bufferInfo.offset + bufferInfo.size)
                        mediaMuxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }
}
