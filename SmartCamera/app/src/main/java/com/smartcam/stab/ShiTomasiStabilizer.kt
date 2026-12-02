package com.smartcam.stab

import com.smartcam.HorizonMode
import com.smartcam.Settings
import kotlin.math.*

/**
 * Chống rung realtime, không phụ thuộc OpenCV:
 *  1. Shi-Tomasi (min eigenvalue của ma trận cấu trúc, cửa sổ 7x7) chọn ~80 góc, mỗi ô lưới 1 góc.
 *  2. Lucas-Kanade tháp 3 tầng theo dõi góc giữa 2 khung (320x240 độ sáng).
 *  3. RANSAC + Procrustes ước lượng chuyển động cứng (xoay + tịnh tiến), bỏ điểm ngoại lai.
 *  4. Quỹ đạo tích luỹ được lọc thông thấp (IIR, không cần nhìn trước => không trễ) và
 *     phần lệch (quỹ đạo thật - quỹ đạo mượt) là phép bù đưa vào shader.
 * Khi bật khoá ngang, phần xoay do gia tốc kế/con quay lo, bộ này chỉ bù tịnh tiến (tránh bù chồng).
 */
class ShiTomasiStabilizer(private val settings: Settings) {
    companion object { const val W = 320; const val H = 240; private const val LV = 3 }

    data class Corr(val delta: Float, val ux: Float, val uy: Float)

    @Volatile var corr = Corr(0f, 0f, 0f); private set
    @Volatile var airlight = 0.85f

    // cấu hình theo camera
    private var sensor = 90; private var mirror = false; private var toA = 1f
    private var aw = 1f; private var ah = 1f

    // tháp ảnh (2 bộ, hoán đổi)
    private var pyrPrev = Array(LV) { FloatArray((W shr it) * (H shr it)) }
    private var pyrCur = Array(LV) { FloatArray((W shr it) * (H shr it)) }
    private var havePrev = false

    // đặc trưng
    private val maxF = 96
    private val fx = FloatArray(maxF); private val fy = FloatArray(maxF); private var nf = 0
    private val px = FloatArray(maxF); private val py = FloatArray(maxF)
    private val qx = FloatArray(maxF); private val qy = FloatArray(maxF)

    // Shi-Tomasi buffers
    private val gxx = DoubleArray((W + 1) * (H + 1)); private val gxy = DoubleArray((W + 1) * (H + 1)); private val gyy = DoubleArray((W + 1) * (H + 1))
    private val ix = FloatArray(W * H); private val iy = FloatArray(W * H)

    // quỹ đạo
    private var cumTh = 0f; private var cumX = 0f; private var cumY = 0f
    private var smTh = 0f; private var smX = 0f; private var smY = 0f
    private val alpha = 0.93f
    private val rng = java.util.Random(1234)

    fun configure(sensorOrientation: Int, front: Boolean, rawWidth: Int) {
        sensor = sensorOrientation; mirror = front; toA = rawWidth / W.toFloat()
        if (sensor % 180 == 90) { aw = H * toA; ah = W * toA } else { aw = W * toA; ah = H * toA }
        reset()
    }

    fun reset() {
        havePrev = false; nf = 0
        cumTh = 0f; cumX = 0f; cumY = 0f; smTh = 0f; smX = 0f; smY = 0f
        corr = Corr(0f, 0f, 0f)
    }

    /** gray: W*H, giá trị 0..255. Gọi từ luồng phân tích. */
    fun process(gray: FloatArray) {
        if (!settings.stabilize) { if (havePrev) reset(); return }
        buildPyramid(gray, pyrCur)
        if (havePrev && nf >= 8) {
            val n = track()
            val est = if (n >= 8) estimate(n) else null
            if (est != null) accumulate(est[0], est[1], est[2])
        }
        detect(pyrCur[0])
        val t = pyrPrev; pyrPrev = pyrCur; pyrCur = t
        havePrev = true
        publish()
    }

    private fun buildPyramid(src: FloatArray, dst: Array<FloatArray>) {
        System.arraycopy(src, 0, dst[0], 0, W * H)
        for (l in 1 until LV) {
            val w = W shr l; val h = H shr l; val pw = W shr (l - 1)
            val p = dst[l - 1]; val o = dst[l]
            for (y in 0 until h) for (x in 0 until w) {
                val i = (2 * y) * pw + 2 * x
                o[y * w + x] = (p[i] + p[i + 1] + p[i + pw] + p[i + pw + 1]) * 0.25f
            }
        }
    }

    // ---------- Shi-Tomasi ----------
    private fun detect(img: FloatArray) {
        for (y in 1 until H - 1) for (x in 1 until W - 1) {
            val i = y * W + x
            ix[i] = (img[i - W + 1] + 2 * img[i + 1] + img[i + W + 1]) - (img[i - W - 1] + 2 * img[i - 1] + img[i + W - 1])
            iy[i] = (img[i + W - 1] + 2 * img[i + W] + img[i + W + 1]) - (img[i - W - 1] + 2 * img[i - W] + img[i - W + 1])
        }
        val s = W + 1
        for (y in 0 until H) {
            var ra = 0.0; var rb = 0.0; var rc = 0.0
            for (x in 0 until W) {
                val gx = ix[y * W + x].toDouble(); val gy = iy[y * W + x].toDouble()
                ra += gx * gx; rb += gx * gy; rc += gy * gy
                val j = (y + 1) * s + (x + 1)
                gxx[j] = gxx[j - s] + ra; gxy[j] = gxy[j - s] + rb; gyy[j] = gyy[j - s] + rc
            }
        }
        val r = 3; val m = 10
        val cols = 10; val rows = 8
        val cw = (W - 2 * m) / cols; val ch = (H - 2 * m) / rows
        val bestV = FloatArray(cols * rows); val bestX = IntArray(cols * rows); val bestY = IntArray(cols * rows)
        var gmax = 0f
        for (y in m until H - m) for (x in m until W - m) {
            val x0 = x - r; val y0 = y - r; val x1 = x + r + 1; val y1 = y + r + 1
            val a = box(gxx, s, x0, y0, x1, y1); val b = box(gxy, s, x0, y0, x1, y1); val c = box(gyy, s, x0, y0, x1, y1)
            val tr = (a + c) / 2; val d = sqrt(((a - c) / 2).pow(2) + b * b)
            val lam = (tr - d).toFloat()
            val cx = min(cols - 1, (x - m) / cw); val cy = min(rows - 1, (y - m) / ch)
            val k = cy * cols + cx
            if (lam > bestV[k]) { bestV[k] = lam; bestX[k] = x; bestY[k] = y }
            if (lam > gmax) gmax = lam
        }
        nf = 0
        val thr = gmax * 0.02f
        for (k in 0 until cols * rows) if (bestV[k] > thr && bestV[k] > 1f && nf < maxF) {
            fx[nf] = bestX[k].toFloat(); fy[nf] = bestY[k].toFloat(); nf++
        }
    }

    private fun box(t: DoubleArray, s: Int, x0: Int, y0: Int, x1: Int, y1: Int) =
        t[y1 * s + x1] - t[y0 * s + x1] - t[y1 * s + x0] + t[y0 * s + x0]

    // ---------- Lucas-Kanade ----------
    private fun bil(img: FloatArray, w: Int, h: Int, x0: Float, y0: Float): Float {
        val x = x0.coerceIn(0f, w - 1.001f); val y = y0.coerceIn(0f, h - 1.001f)
        val xi = x.toInt(); val yi = y.toInt(); val fx = x - xi; val fy = y - yi
        val i = yi * w + xi
        return (img[i] * (1 - fx) + img[i + 1] * fx) * (1 - fy) + (img[i + w] * (1 - fx) + img[i + w + 1] * fx) * fy
    }

    private fun track(): Int {
        val win = 6
        var n = 0
        for (f in 0 until nf) {
            var vx = 0f; var vy = 0f; var ok = true
            for (l in LV - 1 downTo 0) {
                val w = W shr l; val h = H shr l
                val sc = 1f / (1 shl l)
                val x0 = fx[f] * sc; val y0 = fy[f] * sc
                val a0 = pyrPrev[l]; val a1 = pyrCur[l]
                var a = 0f; var b = 0f; var c = 0f
                for (j in -win..win) for (i in -win..win) {
                    val xx = x0 + i; val yy = y0 + j
                    val gx = (bil(a0, w, h, xx + 1, yy) - bil(a0, w, h, xx - 1, yy)) * 0.5f
                    val gy = (bil(a0, w, h, xx, yy + 1) - bil(a0, w, h, xx, yy - 1)) * 0.5f
                    a += gx * gx; b += gx * gy; c += gy * gy
                }
                val det = a * c - b * b
                if (det < 1e-3f * (2 * win + 1) * (2 * win + 1)) { ok = false; break }
                for (it in 0 until 6) {
                    var bx = 0f; var by = 0f
                    for (j in -win..win) for (i in -win..win) {
                        val xx = x0 + i; val yy = y0 + j
                        val gx = (bil(a0, w, h, xx + 1, yy) - bil(a0, w, h, xx - 1, yy)) * 0.5f
                        val gy = (bil(a0, w, h, xx, yy + 1) - bil(a0, w, h, xx, yy - 1)) * 0.5f
                        val d = bil(a0, w, h, xx, yy) - bil(a1, w, h, xx + vx, yy + vy)
                        bx += d * gx; by += d * gy
                    }
                    val dx = (c * bx - b * by) / det; val dy = (a * by - b * bx) / det
                    vx += dx; vy += dy
                    if (dx * dx + dy * dy < 4e-4f) break
                }
                if (l > 0) { vx *= 2; vy *= 2 }
            }
            if (!ok) continue
            val ex = fx[f] + vx; val ey = fy[f] + vy
            if (ex < 2 || ey < 2 || ex > W - 3 || ey > H - 3) continue
            px[n] = fx[f] - W / 2f; py[n] = fy[f] - H / 2f
            qx[n] = ex - W / 2f; qy[n] = ey - H / 2f
            n++
        }
        return n
    }

    /** Trả về [theta, tx, ty] (p_cur = R(theta) p_prev + t, toạ độ tâm ảnh) hoặc null. */
    private fun estimate(n: Int): FloatArray? {
        var best = 0; var bt = 0f; var bx = 0f; var by = 0f
        repeat(50) {
            val i = rng.nextInt(n); val j = rng.nextInt(n)
            if (i == j) return@repeat
            val dpx = px[j] - px[i]; val dpy = py[j] - py[i]
            val dqx = qx[j] - qx[i]; val dqy = qy[j] - qy[i]
            if (dpx * dpx + dpy * dpy < 100f) return@repeat
            val th = atan2(dpx * dqy - dpy * dqx, dpx * dqx + dpy * dqy)
            val c = cos(th); val s = sin(th)
            val tx = qx[i] - (c * px[i] - s * py[i]); val ty = qy[i] - (s * px[i] + c * py[i])
            var cnt = 0
            for (k in 0 until n) {
                val ex = c * px[k] - s * py[k] + tx - qx[k]; val ey = s * px[k] + c * py[k] + ty - qy[k]
                if (ex * ex + ey * ey < 4f) cnt++
            }
            if (cnt > best) { best = cnt; bt = th; bx = tx; by = ty }
        }
        if (best < max(8f, n * 0.4f)) return null
        // tinh chỉnh bằng Procrustes trên inlier
        val c0 = cos(bt); val s0 = sin(bt)
        var mpx = 0f; var mpy = 0f; var mqx = 0f; var mqy = 0f; var m = 0
        val inl = BooleanArray(n)
        for (k in 0 until n) {
            val ex = c0 * px[k] - s0 * py[k] + bx - qx[k]; val ey = s0 * px[k] + c0 * py[k] + by - qy[k]
            if (ex * ex + ey * ey < 4f) { inl[k] = true; mpx += px[k]; mpy += py[k]; mqx += qx[k]; mqy += qy[k]; m++ }
        }
        mpx /= m; mpy /= m; mqx /= m; mqy /= m
        var num = 0f; var den = 0f
        for (k in 0 until n) if (inl[k]) {
            val ax = px[k] - mpx; val ay = py[k] - mpy; val bx2 = qx[k] - mqx; val by2 = qy[k] - mqy
            num += ax * by2 - ay * bx2; den += ax * bx2 + ay * by2
        }
        val th = atan2(num, den)
        val c = cos(th); val s = sin(th)
        val tx = mqx - (c * mpx - s * mpy); val ty = mqy - (s * mpx + c * mpy)
        if (abs(th) > 0.2f || hypot(tx, ty) > 40f) return null
        return floatArrayOf(th, tx, ty)
    }

    private fun mapVec(x: Float, y: Float): FloatArray {
        var vx: Float; var vy: Float
        when (sensor) { 90 -> { vx = -y; vy = x }; 180 -> { vx = -x; vy = -y }; 270 -> { vx = y; vy = -x }; else -> { vx = x; vy = y } }
        if (mirror) vx = -vx
        return floatArrayOf(vx, vy)
    }

    private fun accumulate(th: Float, tx: Float, ty: Float) {
        val thA = if (mirror) -th else th
        val t = mapVec(tx, ty)
        val tAx = t[0] * toA; val tAy = t[1] * toA
        val c = cos(thA); val s = sin(thA)
        val nx = c * cumX - s * cumY + tAx; val ny = s * cumX + c * cumY + tAy
        cumX = nx; cumY = ny; cumTh += thA
        smTh = alpha * smTh + (1 - alpha) * cumTh
        smX = alpha * smX + (1 - alpha) * cumX
        smY = alpha * smY + (1 - alpha) * cumY
    }

    private fun publish() {
        val rotOn = settings.horizon == HorizonMode.OFF
        var d = if (rotOn) (cumTh - smTh).coerceIn(-0.035f, 0.035f) else 0f
        if (rotOn) smTh = cumTh - d
        val c = cos(d); val s = sin(d)
        var ux = cumX - (c * smX - s * smY)
        var uy = cumY - (s * smX + c * smY)
        val lx = 0.03f * aw; val ly = 0.03f * ah
        val cx = ux.coerceIn(-lx, lx); val cy = uy.coerceIn(-ly, ly)
        if (cx != ux || cy != uy) {
            // kéo quỹ đạo mượt theo để không bị kẹt ở biên
            val rx = cumX - cx; val ry = cumY - cy
            smX = c * rx + s * ry; smY = -s * rx + c * ry
            ux = cx; uy = cy
        }
        corr = Corr(d, ux, uy)
    }
}
