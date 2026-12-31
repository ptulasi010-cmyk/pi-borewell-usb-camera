package com.antigravity.piusbcamera.streaming

import android.graphics.Bitmap
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.rtsp.RtspMediaSource
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class RtspSurfaceGrabber {
    @Volatile
    var surfaceView: SurfaceView? = null

    @Volatile
    var videoWidth: Int = 1280

    @Volatile
    var videoHeight: Int = 720

    private val copyThread = HandlerThread("rtsp-pixelcopy").apply { start() }
    private val copyHandler = Handler(copyThread.looper)

    suspend fun captureBitmap(): Bitmap? = suspendCancellableCoroutine { cont ->
        val sv = surfaceView
        if (sv == null || sv.width <= 0 || sv.height <= 0 || !sv.holder.surface.isValid) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        val w = videoWidth.coerceAtLeast(320)
        val h = videoHeight.coerceAtLeast(240)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            PixelCopy.request(
                sv,
                bmp,
                { result ->
                    if (cont.isActive) {
                        if (result == PixelCopy.SUCCESS) cont.resume(bmp) else cont.resume(null)
                    }
                },
                copyHandler
            )
        } catch (_: Exception) {
            if (cont.isActive) cont.resume(null)
        }
    }

    fun release() {
        surfaceView = null
        copyThread.quitSafely()
    }
}

@OptIn(UnstableApi::class)
@Composable
fun RtspPlayerView(
    rtspUrl: String,
    forceTcp: Boolean,
    grabber: RtspSurfaceGrabber,
    onVideoSizeChanged: (Int, Int) -> Unit,
    onStateChanged: (isPlaying: Boolean, error: String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    val exoPlayer = remember(context) {
        // Ultra-low-latency buffering tuned for real-time Wi-Fi camera monitoring from Pi 3B+
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 150,
                /* maxBufferMs = */ 600,
                /* bufferForPlaybackMs = */ 80,
                /* bufferForPlaybackAfterRebufferMs = */ 120
            )
            .build()

        ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .build()
            .apply {
                playWhenReady = true
            }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    grabber.videoWidth = videoSize.width
                    grabber.videoHeight = videoSize.height
                    onVideoSizeChanged(videoSize.width, videoSize.height)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_READY -> onStateChanged(true, null)
                    Player.STATE_ENDED -> onStateChanged(false, "RTSP stream ended")
                    else -> {}
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                onStateChanged(false, error.localizedMessage ?: "RTSP playback error")
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            exoPlayer.removeListener(listener)
            grabber.surfaceView = null
            exoPlayer.release()
        }
    }

    LaunchedEffect(rtspUrl, forceTcp) {
        val mediaSource = RtspMediaSource.Factory()
            .setForceUseRtpTcp(forceTcp)
            .setTimeoutMs(4000L)
            .createMediaSource(MediaItem.fromUri(rtspUrl))
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.prepare()
        exoPlayer.playWhenReady = true
    }

    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                exoPlayer.setVideoSurfaceView(this)
                grabber.surfaceView = this
            }
        },
        update = { sv ->
            grabber.surfaceView = sv
        }
    )
}
