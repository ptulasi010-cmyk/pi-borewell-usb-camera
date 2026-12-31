package com.antigravity.piusbcamera.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import kotlin.math.abs

/**
 * Color correction modes for borewell / IR-less UVC probes & LED-lit environments:
 * - AUTO: Smoothed live Gray-World Auto White Balance + LED glare highlight guard (~2 Hz sampling)
 * - BOREWELL_PRESET: Fixed manual borewell matrix neutralizing warm red/orange tint & LED glare
 * - OFF: Raw unmodified camera feed
 */
enum class ColorCorrectionMode(val chipLabel: String) {
    AUTO("AWB: AUTO"),
    BOREWELL_PRESET("AWB: BOREWELL"),
    OFF("AWB: OFF");

    fun next(): ColorCorrectionMode = when (this) {
        AUTO -> BOREWELL_PRESET
        BOREWELL_PRESET -> OFF
        OFF -> AUTO
    }
}

data class ColorBalanceState(
    val rGain: Float = 0.82f,
    val gGain: Float = 0.98f,
    val bGain: Float = 1.20f,
    val brightnessOffset: Float = -12f, // -100f..100f (negative reduces blown-out LED glare)
    val contrast: Float = 1.08f
) {
    companion object {
        val BorewellPreset = ColorBalanceState()
    }
}

/**
 * Raw 4x5 ColorMatrix array applying RGB white-balance gains, contrast scaling,
 * and brightness offset in a single GPU shader pass.
 */
fun buildColorMatrixValues(state: ColorBalanceState): FloatArray {
    val c = state.contrast
    val t = (-0.5f * c + 0.5f) * 255f + state.brightnessOffset
    return floatArrayOf(
        state.rGain * c, 0f, 0f, 0f, t,
        0f, state.gGain * c, 0f, 0f, t,
        0f, 0f, state.bGain * c, 0f, t,
        0f, 0f, 0f, 1f, 0f
    )
}

/**
 * Builds a Jetpack Compose [ColorMatrix] for GPU-accelerated Image rendering.
 */
fun buildGpuColorMatrix(state: ColorBalanceState): ColorMatrix {
    return ColorMatrix(buildColorMatrixValues(state))
}

/**
 * Builds a Compose [ColorFilter] if correction is active, or null when OFF.
 */
fun buildComposeColorFilter(mode: ColorCorrectionMode, state: ColorBalanceState): ColorFilter? {
    return when (mode) {
        ColorCorrectionMode.AUTO -> ColorFilter.colorMatrix(buildGpuColorMatrix(state))
        ColorCorrectionMode.BOREWELL_PRESET -> ColorFilter.colorMatrix(buildGpuColorMatrix(ColorBalanceState.BorewellPreset))
        ColorCorrectionMode.OFF -> null
    }
}

/**
 * Builds an Android framework [android.graphics.ColorMatrixColorFilter] for Android 12+
 * View RenderEffect (RTSP TextureView) as well as Snapshot / MP4 recording Paint passes.
 */
fun buildAndroidColorMatrixFilter(
    mode: ColorCorrectionMode,
    state: ColorBalanceState
): android.graphics.ColorMatrixColorFilter? {
    val active = when (mode) {
        ColorCorrectionMode.AUTO -> state
        ColorCorrectionMode.BOREWELL_PRESET -> ColorBalanceState.BorewellPreset
        ColorCorrectionMode.OFF -> return null
    }
    return android.graphics.ColorMatrixColorFilter(
        android.graphics.ColorMatrix(buildColorMatrixValues(active))
    )
}

/**
 * Pure-math Gray-World AWB + Highlight Guard step over an array of 0xAARRGGBB pixels
 * (extracted so both JVM unit tests and live 16x16 Bitmap downsampling share exact logic).
 */
internal fun estimateAutoBalanceFromPixels(
    pixels: IntArray,
    current: ColorBalanceState,
    alpha: Float = 0.15f,
    targetLuma: Float = 118f
): ColorBalanceState {
    if (pixels.isEmpty()) return current
    val count = pixels.size.toFloat()

    var sumR = 0f
    var sumG = 0f
    var sumB = 0f
    var brightCount = 0

    for (px in pixels) {
        val r = ((px shr 16) and 0xFF).toFloat()
        val g = ((px shr 8) and 0xFF).toFloat()
        val b = (px and 0xFF).toFloat()
        sumR += r
        sumG += g
        sumB += b
        if (0.299f * r + 0.587f * g + 0.114f * b > 225f) brightCount++
    }

    val meanR = (sumR / count).coerceAtLeast(1f)
    val meanG = (sumG / count).coerceAtLeast(1f)
    val meanB = (sumB / count).coerceAtLeast(1f)
    val avg = (meanR + meanG + meanB) / 3f

    val targetR = (avg / meanR).coerceIn(0.60f, 1.55f)
    val targetG = (avg / meanG).coerceIn(0.75f, 1.35f)
    val targetB = (avg / meanB).coerceIn(0.60f, 1.65f)

    // Pull down brightness slightly when white LED glare dominates (> ~9.3% of frame)
    val glareThreshold = (pixels.size * 24) / 256
    val glarePenalty = if (brightCount > glareThreshold) {
        -((brightCount - glareThreshold) * 1.2f).coerceAtMost(35f)
    } else {
        0f
    }
    val luma = 0.299f * meanR + 0.587f * meanG + 0.114f * meanB
    val targetOffset = ((targetLuma - luma) * 0.35f + glarePenalty).coerceIn(-45f, 25f)

    return ColorBalanceState(
        rGain = current.rGain + (targetR - current.rGain) * alpha,
        gGain = current.gGain + (targetG - current.gGain) * alpha,
        bGain = current.bGain + (targetB - current.bGain) * alpha,
        brightnessOffset = current.brightnessOffset + (targetOffset - current.brightnessOffset) * alpha,
        contrast = if (abs(targetOffset) > 15f) 1.12f else 1.05f
    )
}

/**
 * Fast, flicker-free Gray-World AWB + Highlight Guard estimator.
 * Call every ~500ms on an incoming MJPEG or RTSP Bitmap (cost < 0.5 ms).
 */
fun estimateAutoBalance(
    bitmap: Bitmap,
    current: ColorBalanceState,
    alpha: Float = 0.15f,
    targetLuma: Float = 118f
): ColorBalanceState {
    if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return current
    // Downscale to 16x16 so sampling only reads 256 pixels
    val tiny = Bitmap.createScaledBitmap(bitmap, 16, 16, false)
    val pixels = IntArray(256)
    tiny.getPixels(pixels, 0, 16, 0, 0, 16, 16)
    if (tiny !== bitmap) tiny.recycle()

    return estimateAutoBalanceFromPixels(
        pixels = pixels,
        current = current,
        alpha = alpha,
        targetLuma = targetLuma
    )
}
