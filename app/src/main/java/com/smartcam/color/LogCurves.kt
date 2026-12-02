package com.smartcam.color

import com.smartcam.LogProfile
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.pow

/** Giả lập log: sRGB -> tuyến tính -> đường cong log. GLSL tương ứng nằm trong Shaders.kt. */
object LogCurves {
    fun srgbToLinear(c: Float): Float =
        if (c <= 0.04045f) c / 12.92f else ((c + 0.055f) / 1.055f).toDouble().pow(2.4).toFloat()

    fun linearToSrgb(x: Float): Float =
        if (x <= 0.0031308f) x * 12.92f else (1.055 * x.toDouble().pow(1 / 2.4) - 0.055).toFloat()

    fun encode(p: LogProfile, x0: Float): Float {
        val x = x0.coerceAtLeast(0f)
        return when (p) {
            LogProfile.OFF -> linearToSrgb(x)
            LogProfile.GENERIC -> ln(1f + 64f * x) / ln(65f)
            LogProfile.SLOG3 ->
                if (x >= 0.01125f) (420f + log10((x + 0.01f) / 0.19f) * 261.5f) / 1023f
                else (x * (171.2102946929f - 95f) / 0.01125f + 95f) / 1023f
            LogProfile.LOGC ->
                if (x > 0.010591f) 0.24719f * log10(5.555556f * x + 0.052272f) + 0.385537f
                else 5.367655f * x + 0.092809f
        }
    }

    fun lut8(p: LogProfile): IntArray = IntArray(256) { v ->
        (encode(p, srgbToLinear(v / 255f)).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
    }
}
