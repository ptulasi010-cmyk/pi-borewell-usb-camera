package com.antigravity.piusbcamera.streaming

import android.graphics.Bitmap
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.os.Build
import android.view.TextureView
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Holds a reference to the active RTSP [TextureView] so we can:
 * 1. Apply Android 12+ GPU [RenderEffect.createColorFilterEffect] directly to the H.264 video layer
 *    (unlike SurfaceView, TextureView participates in the View RenderNode GPU shader pipeline).
 * 2. Sample a tiny 16x16 Bitmap every 500ms for zero-flicker live Auto-AWB in RTSP mode.
 * 3. Capture full-resolution Bitmaps for JPEG Snapshots and H.264 MP4 Video Recording.
 */
class RtspSurfaceGrabber {
    @Volatile
    var textureView: TextureView? = null

    @Volatile
    var videoWidth: Int = 1280

    @Volatile
    var videoHeight: Int = 720

    suspend fun sampleTinyBitmap16x16(): Bitmap? = withContext(Dispatchers.Main) {
        val tv = textureView
        if (tv == null || !tv.isAvailable || tv.width <= 0 || tv.height <= 0) {
            null
        } else {
            runCatching { tv.getBitmap(16, 16) }.getOrNull()
        }
    }

    suspend fun captureBitmap(): Bitmap? = withContext(Dispatchers.Main) {
        val tv = textureView
        if (tv == null || !tv.isAvailable || tv.width <= 0 || tv.height <= 0) {
            null
        } else {
            val w = videoWidth.coerceAtLeast(320)
            val h = videoHeight.coerceAtLeast(240)
            runCatching { tv.getBitmap(w, h) }.getOrNull()
        }
    }

    fun release() {
        textureView = null
    }
}

@OptIn(UnstableApi::class)
@Composable
fun RtspPlayerView(
    rtspUrl: String,
    forceTcp: Boolean,
    colorFilter: ColorMatrixColorFilter?,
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
            grabber.textureView = null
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
            TextureView(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                exoPlayer.setVideoTextureView(this)
                grabber.textureView = this
                applyGpuRenderEffect(this, colorFilter)
            }
        },
        update = { tv ->
            grabber.textureView = tv
            applyGpuRenderEffect(tv, colorFilter)
        }
    )
}

private fun applyGpuRenderEffect(view: TextureView, colorFilter: ColorMatrixColorFilter?) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val effect = if (colorFilter != null) {
            RenderEffect.createColorFilterEffect(colorFilter)
        } else {
            null
        }
        view.setRenderEffect(effect)
    }
}
