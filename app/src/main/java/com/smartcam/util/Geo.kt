package com.smartcam.util

import com.smartcam.HorizonMode
import com.smartcam.Settings
import kotlin.math.*

/** Hình học dùng chung cho preview GL, video và ảnh (CPU). Toạ độ: pixel, gốc ở tâm, y hướng xuống. */
object Geo {
    const val PI = Math.PI.toFloat()

    fun wrap(a: Float): Float {
        var x = a
        while (x > PI) x -= 2 * PI
        while (x < -PI) x += 2 * PI
        return x
    }

    /**
     * Hệ số K (pixel nguồn / đơn vị khung ra) lớn nhất sao cho hình chữ nhật ra (ow x oh) xoay [psi]
     * nằm gọn trong khung nguồn (aw x ah) * margin => không lộ viền đen.
     */
    fun fitK(psi: Float, aw: Float, ah: Float, ow: Float, oh: Float, margin: Float): Float {
        val c = abs(cos(psi)); val s = abs(sin(psi))
        val mx = c * ow / 2 + s * oh / 2
        val my = s * ow / 2 + c * oh / 2
        return min(aw / 2 * margin / mx, ah / 2 * margin / my)
    }

    /** K nhỏ nhất trên mọi góc xoay (khoá ngang 360°: zoom cố định, quay thế nào cũng không lộ đen). */
    fun fitK360(aw: Float, ah: Float, ow: Float, oh: Float, margin: Float): Float {
        var k = Float.MAX_VALUE
        var a = 0f
        while (a <= PI / 2 + 1e-4f) { k = min(k, fitK(a, aw, ah, ow, oh, margin)); a += PI / 360f }
        return k
    }

    /**
     * Góc xoay ảnh ra so với khung nguồn.
     * th = góc nghiêng thiết bị theo chiều kim đồng hồ (từ gia tốc kế + con quay).
     * Camera sau: scene xoay ngược th => psi = -th. Camera trước (ảnh gương) => psi = +th.
     */
    fun psiFor(s: Settings, th: Float, front: Boolean): Float {
        val base = if (front) 1f else -1f
        val sgn = if (s.invertRoll) -base else base
        val q = Math.round(th / (PI / 2)).toFloat() * (PI / 2)
        return when (s.horizon) {
            HorizonMode.OFF -> sgn * q
            HorizonMode.LIMITED -> {
                val lim = Math.toRadians(s.horizonLimitDeg.toDouble()).toFloat()
                sgn * (q + wrap(th - q).coerceIn(-lim, lim))
            }
            HorizonMode.FULL360 -> sgn * th
        }
    }
}
