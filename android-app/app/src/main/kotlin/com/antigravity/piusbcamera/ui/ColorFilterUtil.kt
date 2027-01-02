package com.antigravity.piusbcamera.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import com.antigravity.piusbcamera.network.BorewellColorConfig
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * 9 GPU-accelerated Borewell & Inspection Filter Presets (0% Raspberry Pi 3B+ CPU usage).
 * Accessible inside the ☰ Borewell Controls slide-out drawer so the main video screen stays clean.
 */
enum class ColorCorrectionMode(val displayName: String, val subtitle: String) {
    PRESERVED_BOREWELL("Preserved Default", "Exact Borewell color & CSS sliders"),
    AUTO("Auto AWB", "Live Gray-World + LED glare guard"),
    WATER_CLARITY("Clear Water", "Cuts murky underwater haze"),
    CRACK_RUST("Crack & Rust", "High contrast for casing & joints"),
    DEEP_DARK_BOOST("Night / Deep Boost", "Brightens dark wide shafts"),
    ANTI_LED_GLARE("Anti-LED Glare", "Tames wet PVC/pipe reflections"),
    SHARP_BW("High-Contrast B&W", "Sharp monochrome crack view"),
    INVERT_NDT("Negative / NDT", "Inverts dark hairline fissures"),
    OFF("Raw / Off", "Unfiltered camera feed");
}

data class ColorBalanceState(
    val rGain: Float = 0.82f,
    val gGain: Float = 0.98f,
    val bGain: Float = 1.20f,
    val brightnessOffset: Float = -12f,
    val contrast: Float = 1.08f
) {
    companion object {
        val BorewellPreset = ColorBalanceState()
    }
}

internal fun concat4x5(a: FloatArray, b: FloatArray): FloatArray {
    val out = FloatArray(20)
    for (row in 0..3) {
        val rOff = row * 5
        for (col in 0..3) {
            out[rOff + col] =
                a[rOff + 0] * b[0 + col] +
                a[rOff + 1] * b[5 + col] +
                a[rOff + 2] * b[10 + col] +
                a[rOff + 3] * b[15 + col]
        }
        out[rOff + 4] =
            a[rOff + 0] * b[4] +
            a[rOff + 1] * b[9] +
            a[rOff + 2] * b[14] +
            a[rOff + 3] * b[19] +
            a[rOff + 4]
    }
    return out
}

private fun saturationMatrix(s: Float): FloatArray {
    val invS = 1f - s
    val rLum = 0.213f * invS
    val gLum = 0.715f * invS
    val bLum = 0.072f * invS
    return floatArrayOf(
        rLum + s, gLum, bLum, 0f, 0f,
        rLum, gLum + s, bLum, 0f, 0f,
        rLum, gLum, bLum + s, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )
}

private fun gainContrastOffsetMatrix(
    rGain: Float,
    gGain: Float,
    bGain: Float,
    contrast: Float,
    brightnessOffset: Float
): FloatArray {
    val t = (-0.5f * contrast + 0.5f) * 255f + brightnessOffset
    return floatArrayOf(
        rGain * contrast, 0f, 0f, 0f, t,
        0f, gGain * contrast, 0f, 0f, t,
        0f, 0f, bGain * contrast, 0f, t,
        0f, 0f, 0f, 1f, 0f
    )
}

/**
 * Builds the preserved Borewell frontend CSS/Display 4x5 GPU ColorMatrix.
 */
fun buildBorewellDisplayMatrixValues(
    cfg: BorewellColorConfig,
    applyRgbRatiosOnGpu: Boolean = false
): FloatArray {
    val rInit = if (applyRgbRatiosOnGpu) cfg.rRatio else 1f
    val gInit = if (applyRgbRatiosOnGpu) cfg.gRatio else 1f
    val bInit = if (applyRgbRatiosOnGpu) cfg.bRatio else 1f
    var m = floatArrayOf(
        rInit, 0f, 0f, 0f, 0f,
        0f, gInit, 0f, 0f, 0f,
        0f, 0f, bInit, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )

    if (!cfg.colorMode) {
        val bw = floatArrayOf(
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )
        m = concat4x5(bw, m)
    } else {
        val s = (cfg.cssSat / 100f).coerceIn(0f, 3f)
        m = concat4x5(saturationMatrix(s), m)

        if (abs(cfg.cssHue) > 0.5f) {
            val rad = Math.toRadians(cfg.cssHue.toDouble())
            val cosVal = cos(rad).toFloat()
            val sinVal = sin(rad).toFloat()
            val hueM = floatArrayOf(
                0.213f + cosVal * 0.787f - sinVal * 0.213f,
                0.715f - cosVal * 0.715f - sinVal * 0.715f,
                0.072f - cosVal * 0.072f + sinVal * 0.928f, 0f, 0f,
                0.213f - cosVal * 0.213f + sinVal * 0.143f,
                0.715f + cosVal * 0.285f + sinVal * 0.140f,
                0.072f - cosVal * 0.072f - sinVal * 0.283f, 0f, 0f,
                0.213f - cosVal * 0.213f - sinVal * 0.787f,
                0.715f - cosVal * 0.715f + sinVal * 0.715f,
                0.072f + cosVal * 0.928f + sinVal * 0.072f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
            m = concat4x5(hueM, m)
        }

        val sep = (cfg.cssSepia / 100f).coerceIn(0f, 1f)
        if (sep > 0.001f) {
            val inv = 1f - sep
            val sepM = floatArrayOf(
                inv + sep * 0.393f, sep * 0.769f, sep * 0.189f, 0f, 0f,
                sep * 0.349f, inv + sep * 0.686f, sep * 0.168f, 0f, 0f,
                sep * 0.272f, sep * 0.534f, inv + sep * 0.131f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
            m = concat4x5(sepM, m)
        }

        if (abs(cfg.yellowBal) > 0.5f) {
            val yb = cfg.yellowBal.coerceIn(-100f, 100f)
            val rY = (1f + yb * 0.0018f).coerceIn(0.6f, 1.4f)
            val gY = (1f + yb * 0.0015f).coerceIn(0.6f, 1.4f)
            val bY = (1f - yb * 0.0032f).coerceIn(0.6f, 1.5f)
            val ybM = floatArrayOf(
                rY, 0f, 0f, 0f, 0f,
                0f, gY, 0f, 0f, 0f,
                0f, 0f, bY, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
            m = concat4x5(ybM, m)
        }
    }

    val br = (cfg.cssBright / 100f).coerceIn(0.2f, 2.5f)
    val ct = (cfg.cssContrast / 100f).coerceIn(0.2f, 2.5f)
    val scale = br * ct
    val offset = (-0.5f * ct + 0.5f) * 255f * br
    val bcM = floatArrayOf(
        scale, 0f, 0f, 0f, offset,
        0f, scale, 0f, 0f, offset,
        0f, 0f, scale, 0f, offset,
        0f, 0f, 0f, 1f, 0f
    )
    return concat4x5(bcM, m)
}

/**
 * Resolves the 4x5 GPU ColorMatrix values for any of the 9 Borewell filter modes,
 * or returns null when [ColorCorrectionMode.OFF] is selected.
 */
fun resolveFilterMatrixValues(
    mode: ColorCorrectionMode,
    awbState: ColorBalanceState,
    borewellCfg: BorewellColorConfig = BorewellColorConfig.PreservedDefaults
): FloatArray? {
    return when (mode) {
        ColorCorrectionMode.PRESERVED_BOREWELL ->
            buildBorewellDisplayMatrixValues(borewellCfg)

        ColorCorrectionMode.AUTO ->
            buildColorMatrixValues(awbState)

        ColorCorrectionMode.WATER_CLARITY -> {
            // Cuts murky blue/cyan scatter under the water table and boosts warm rock contrast
            val sat = saturationMatrix(1.18f)
            val gain = gainContrastOffsetMatrix(
                rGain = 1.16f,
                gGain = 1.02f,
                bGain = 0.84f,
                contrast = 1.24f,
                brightnessOffset = -4f
            )
            concat4x5(gain, sat)
        }

        ColorCorrectionMode.CRACK_RUST -> {
            // High micro-contrast + iron/rust color separation for casing cracks, joints & corrosion
            val sat = saturationMatrix(1.30f)
            val gain = gainContrastOffsetMatrix(
                rGain = 1.08f,
                gGain = 0.98f,
                bGain = 0.94f,
                contrast = 1.38f,
                brightnessOffset = -8f
            )
            concat4x5(gain, sat)
        }

        ColorCorrectionMode.DEEP_DARK_BOOST -> {
            // Lifts shadows and distant dark borewell walls when LED light attenuates
            val sat = saturationMatrix(1.10f)
            val gain = gainContrastOffsetMatrix(
                rGain = 1.26f,
                gGain = 1.28f,
                bGain = 1.30f,
                contrast = 1.15f,
                brightnessOffset = 24f
            )
            concat4x5(gain, sat)
        }

        ColorCorrectionMode.ANTI_LED_GLARE -> {
            // Softens harsh close-range white LED hotspot reflections on wet PVC/steel pipes
            gainContrastOffsetMatrix(
                rGain = 0.86f,
                gGain = 0.90f,
                bGain = 0.96f,
                contrast = 1.14f,
                brightnessOffset = -24f
            )
        }

        ColorCorrectionMode.SHARP_BW -> {
            // High-contrast monochrome inspection view
            val bw = floatArrayOf(
                0.299f, 0.587f, 0.114f, 0f, 0f,
                0.299f, 0.587f, 0.114f, 0f, 0f,
                0.299f, 0.587f, 0.114f, 0f, 0f,
                0f, 0f, 0f, 1f, 0f
            )
            val ct = gainContrastOffsetMatrix(1f, 1f, 1f, contrast = 1.36f, brightnessOffset = -4f)
            concat4x5(ct, bw)
        }

        ColorCorrectionMode.INVERT_NDT -> {
            // Negative / Non-Destructive Testing (NDT) inversion makes dark hairline cracks stand out white
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )
        }

        ColorCorrectionMode.OFF -> null
    }
}

fun buildColorMatrixValues(state: ColorBalanceState): FloatArray {
    return gainContrastOffsetMatrix(
        rGain = state.rGain,
        gGain = state.gGain,
        bGain = state.bGain,
        contrast = state.contrast,
        brightnessOffset = state.brightnessOffset
    )
}

fun buildGpuColorMatrix(state: ColorBalanceState): ColorMatrix {
    return ColorMatrix(buildColorMatrixValues(state))
}

fun buildComposeColorFilter(
    mode: ColorCorrectionMode,
    awbState: ColorBalanceState,
    borewellCfg: BorewellColorConfig = BorewellColorConfig.PreservedDefaults
): ColorFilter? {
    val values = resolveFilterMatrixValues(mode, awbState, borewellCfg) ?: return null
    return ColorFilter.colorMatrix(ColorMatrix(values))
}

fun buildAndroidColorMatrixFilter(
    mode: ColorCorrectionMode,
    awbState: ColorBalanceState,
    borewellCfg: BorewellColorConfig = BorewellColorConfig.PreservedDefaults
): android.graphics.ColorMatrixColorFilter? {
    val values = resolveFilterMatrixValues(mode, awbState, borewellCfg) ?: return null
    return android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix(values))
}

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

fun estimateAutoBalance(
    bitmap: Bitmap,
    current: ColorBalanceState,
    alpha: Float = 0.15f,
    targetLuma: Float = 118f
): ColorBalanceState {
    if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return current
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
