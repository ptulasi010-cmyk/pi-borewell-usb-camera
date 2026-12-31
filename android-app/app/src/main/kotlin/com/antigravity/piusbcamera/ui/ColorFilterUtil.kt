package com.antigravity.piusbcamera.ui

import android.graphics.Bitmap
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import com.antigravity.piusbcamera.network.BorewellColorConfig
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * GPU Display Filter Modes:
 * - PRESERVED_BOREWELL: Applies preserved Borewell display sliders (css_bright=108, css_contrast=88,
 *   css_sat=110, css_hue=0, css_sepia=8, yellow_bal=-19, plus Color/B&W mode) on the Android GPU.
 * - AUTO_AWB: Dynamic 500ms Gray-World Auto White Balance + white LED hotspot glare guard.
 * - OFF: Unfiltered raw frame pass-through.
 */
enum class ColorCorrectionMode(val chipLabel: String) {
    PRESERVED_BOREWELL("FILTER: BOREWELL"),
    AUTO("FILTER: AUTO AWB"),
    OFF("FILTER: OFF");

    fun next(): ColorCorrectionMode = when (this) {
        PRESERVED_BOREWELL -> AUTO
        AUTO -> OFF
        OFF -> PRESERVED_BOREWELL
    }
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

/**
 * Multiplies two 4x5 Android/Compose ColorMatrices (a after b: result = a * b).
 */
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

/**
 * Builds a single 4x5 GPU ColorMatrix implementing the preserved Borewell frontend CSS/Display
 * filters (css_bright, css_contrast, css_sat, css_hue, css_sepia, yellow_bal, and B&W mode).
 * Runs completely on the Android phone/tablet GPU in one pass!
 */
fun buildBorewellDisplayMatrixValues(
    cfg: BorewellColorConfig,
    applyRgbRatiosOnGpu: Boolean = false
): FloatArray {
    // Start with Identity (or optional client-side RGB ratios when streaming raw non-OpenCV MJPEG)
    val rInit = if (applyRgbRatiosOnGpu) cfg.rRatio else 1f
    val gInit = if (applyRgbRatiosOnGpu) cfg.gRatio else 1f
    val bInit = if (applyRgbRatiosOnGpu) cfg.bRatio else 1f
    var m = floatArrayOf(
        rInit, 0f, 0f, 0f, 0f,
        0f, gInit, 0f, 0f, 0f,
        0f, 0f, bInit, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )

    // 1. B&W Mode (color_mode == false)
    if (!cfg.colorMode) {
        val bw = floatArrayOf(
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0.299f, 0.587f, 0.114f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )
        m = concat4x5(bw, m)
    } else {
        // 2. Display Saturation (css_sat %, 100 = 1.0)
        val s = (cfg.cssSat / 100f).coerceIn(0f, 3f)
        val invS = 1f - s
        val rLum = 0.213f * invS
        val gLum = 0.715f * invS
        val bLum = 0.072f * invS
        val satM = floatArrayOf(
            rLum + s, gLum, bLum, 0f, 0f,
            rLum, gLum + s, bLum, 0f, 0f,
            rLum, gLum, bLum + s, 0f, 0f,
            0f, 0f, 0f, 1f, 0f
        )
        m = concat4x5(satM, m)

        // 3. Display Hue Rotation (css_hue degrees)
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

        // 4. Sepia Blend (css_sepia %, default 8%)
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

        // 5. Yellow Balance (yellow_bal, default -19 cools warm yellow/amber cast)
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

    // 6. Display Brightness (css_bright %, default 108%) & Contrast (css_contrast %, default 88%)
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

fun buildGpuColorMatrix(state: ColorBalanceState): ColorMatrix {
    return ColorMatrix(buildColorMatrixValues(state))
}

fun buildComposeColorFilter(
    mode: ColorCorrectionMode,
    awbState: ColorBalanceState,
    borewellCfg: BorewellColorConfig = BorewellColorConfig.PreservedDefaults
): ColorFilter? {
    return when (mode) {
        ColorCorrectionMode.PRESERVED_BOREWELL ->
            ColorFilter.colorMatrix(ColorMatrix(buildBorewellDisplayMatrixValues(borewellCfg)))
        ColorCorrectionMode.AUTO ->
            ColorFilter.colorMatrix(buildGpuColorMatrix(awbState))
        ColorCorrectionMode.OFF -> null
    }
}

fun buildAndroidColorMatrixFilter(
    mode: ColorCorrectionMode,
    awbState: ColorBalanceState,
    borewellCfg: BorewellColorConfig = BorewellColorConfig.PreservedDefaults
): android.graphics.ColorMatrixColorFilter? {
    val values = when (mode) {
        ColorCorrectionMode.PRESERVED_BOREWELL -> buildBorewellDisplayMatrixValues(borewellCfg)
        ColorCorrectionMode.AUTO -> buildColorMatrixValues(awbState)
        ColorCorrectionMode.OFF -> return null
    }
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
