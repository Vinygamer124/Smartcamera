package com.smartcam.dehaze

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/**
 * Lọc sương mù cho ảnh tĩnh.
 *  - Nếu có app/src/main/assets/dehaze.tflite (vd. AOD-Net / bất kỳ model NHWC float [0..1] -> [0..1]) thì chạy model
 *    trên bản thu nhỏ rồi áp "hệ số khuếch đại" lên ảnh gốc (giữ nguyên độ phân giải).
 *  - Nếu không có model: Dark Channel Prior + Guided Filter (He et al.) chạy trên CPU.
 * Video realtime dùng bản xấp xỉ DCP trong shader (xem Shaders.TRANS / FINAL).
 */
object Dehazer {
    fun apply(ctx: Context, bmp: Bitmap, strength: Float) {
        TfliteDehazer.get(ctx)?.let { m ->
            try { m.run(bmp, strength); return } catch (_: Throwable) { /* rơi về DCP */ }
        }
        Dcp.run(bmp, strength)
    }
}

class TfliteDehazer private constructor(private val itp: Interpreter) {
    companion object {
        @Volatile private var inst: TfliteDehazer? = null
        private var tried = false
        @Synchronized fun get(ctx: Context): TfliteDehazer? {
            if (!tried) {
                tried = true
                try {
                    val fd = ctx.assets.openFd("dehaze.tflite")
                    val map = fd.createInputStream().channel.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                    inst = TfliteDehazer(Interpreter(map, Interpreter.Options().setNumThreads(4)))
                } catch (_: Exception) { inst = null }
            }
            return inst
        }
    }

    @Synchronized fun run(bmp: Bitmap, strength: Float) {
        val sig = itp.getInputTensor(0).shapeSignature() // [1,H,W,3], -1 = động
        val dynamic = sig.size == 4 && (sig[1] <= 0 || sig[2] <= 0)
        val tw: Int; val th: Int
        if (dynamic) {
            val sc = min(1f, 640f / max(bmp.width, bmp.height))
            tw = max(8, ((bmp.width * sc).toInt() / 8) * 8); th = max(8, ((bmp.height * sc).toInt() / 8) * 8)
            itp.resizeInput(0, intArrayOf(1, th, tw, 3)); itp.allocateTensors()
        } else { th = sig[1]; tw = sig[2] }
        val small = Bitmap.createScaledBitmap(bmp, tw, th, true)
        val px = IntArray(tw * th); small.getPixels(px, 0, tw, 0, 0, tw, th)
        if (small !== bmp) small.recycle()
        val inB = ByteBuffer.allocateDirect(tw * th * 12).order(ByteOrder.nativeOrder())
        val inF = inB.asFloatBuffer()
        for (p in px) { inF.put(((p shr 16) and 255) / 255f); inF.put(((p shr 8) and 255) / 255f); inF.put((p and 255) / 255f) }
        val outB = ByteBuffer.allocateDirect(tw * th * 12).order(ByteOrder.nativeOrder())
        itp.run(inB, outB)
        val o = outB.asFloatBuffer()
        val gain = FloatArray(tw * th * 3)
        for (i in 0 until tw * th) {
            val p = px[i]
            val ch = floatArrayOf(((p shr 16) and 255) / 255f, ((p shr 8) and 255) / 255f, (p and 255) / 255f)
            for (c in 0 until 3) {
                val g = (o.get(i * 3 + c) / max(ch[c], 0.03f)).coerceIn(0.5f, 4f)
                gain[i * 3 + c] = 1f + (g - 1f) * strength
            }
        }
        applyGain(bmp, gain, tw, th)
    }

    private fun applyGain(bmp: Bitmap, g: FloatArray, gw: Int, gh: Int) {
        val w = bmp.width; val h = bmp.height; val band = 128
        val buf = IntArray(w * band)
        var y0 = 0
        while (y0 < h) {
            val bh = min(band, h - y0)
            bmp.getPixels(buf, 0, w, 0, y0, w, bh)
            for (yy in 0 until bh) {
                val fy = ((y0 + yy) * (gh - 1f) / max(1, h - 1)).coerceIn(0f, gh - 1.001f)
                val yi = fy.toInt(); val ty = fy - yi
                for (x in 0 until w) {
                    val fx = (x * (gw - 1f) / max(1, w - 1)).coerceIn(0f, gw - 1.001f)
                    val xi = fx.toInt(); val tx = fx - xi
                    val p = buf[yy * w + x]
                    var out = p and 0xFF000000.toInt()
                    for (c in 0 until 3) {
                        val a = g[(yi * gw + xi) * 3 + c]; val b = g[(yi * gw + xi + 1) * 3 + c]
                        val cc = g[((yi + 1) * gw + xi) * 3 + c]; val d = g[((yi + 1) * gw + xi + 1) * 3 + c]
                        val gv = (a * (1 - tx) + b * tx) * (1 - ty) + (cc * (1 - tx) + d * tx) * ty
                        val sh = 16 - 8 * c
                        val v = (((p shr sh) and 255) * gv).toInt().coerceIn(0, 255)
                        out = out or (v shl sh)
                    }
                    buf[yy * w + x] = out
                }
            }
            bmp.setPixels(buf, 0, w, 0, y0, w, bh)
            y0 += bh
        }
    }
}

/** Dark Channel Prior + Guided Filter. */
object Dcp {
    fun run(bmp: Bitmap, strength: Float) {
        val w = bmp.width; val h = bmp.height
        val sc = min(1f, 720f / max(w, h))
        val sw = max(16, (w * sc).toInt()); val sh = max(16, (h * sc).toInt())
        val small = Bitmap.createScaledBitmap(bmp, sw, sh, true)
        val n = sw * sh
        val px = IntArray(n); small.getPixels(px, 0, sw, 0, 0, sw, sh)
        if (small !== bmp) small.recycle()
        val r = FloatArray(n); val g = FloatArray(n); val b = FloatArray(n); val d0 = FloatArray(n)
        for (i in 0 until n) {
            r[i] = ((px[i] shr 16) and 255) / 255f; g[i] = ((px[i] shr 8) and 255) / 255f; b[i] = (px[i] and 255) / 255f
            d0[i] = min(r[i], min(g[i], b[i]))
        }
        val rad = max(3, (min(sw, sh) * 0.02f).toInt())
        val dark = minFilter(d0, sw, sh, rad)
        // ánh sáng khí quyển: trong 0.1% pixel dark channel sáng nhất, lấy pixel sáng nhất
        val hist = IntArray(256)
        for (v in dark) hist[(v * 255f).toInt().coerceIn(0, 255)]++
        var acc = 0; var thr = 255; val need = max(1, n / 1000)
        while (thr > 0 && acc < need) { acc += hist[thr]; thr-- }
        var bi = 0; var bs = -1f
        for (i in 0 until n) if ((dark[i] * 255f).toInt() > thr) { val s = r[i] + g[i] + b[i]; if (s > bs) { bs = s; bi = i } }
        val ar = max(0.5f, r[bi]); val ag = max(0.5f, g[bi]); val ab = max(0.5f, b[bi])
        val nd = FloatArray(n) { min(r[it] / ar, min(g[it] / ag, b[it] / ab)) }
        val omega = 0.95f * strength
        var t = minFilter(nd, sw, sh, rad)
        for (i in 0 until n) t[i] = 1f - omega * t[i]
        val gray = FloatArray(n) { 0.299f * r[it] + 0.587f * g[it] + 0.114f * b[it] }
        t = guided(gray, t, sw, sh, max(8, rad * 3), 1e-3f)
        for (i in 0 until n) t[i] = t[i].coerceIn(0.12f, 1f)
        // áp lên ảnh gốc, theo dải
        val band = 128; val buf = IntArray(w * band)
        var y0 = 0
        while (y0 < h) {
            val bh = min(band, h - y0)
            bmp.getPixels(buf, 0, w, 0, y0, w, bh)
            for (yy in 0 until bh) {
                val fy = ((y0 + yy) * (sh - 1f) / max(1, h - 1)).coerceIn(0f, sh - 1.001f)
                val yi = fy.toInt(); val ty = fy - yi
                for (x in 0 until w) {
                    val fx = (x * (sw - 1f) / max(1, w - 1)).coerceIn(0f, sw - 1.001f)
                    val xi = fx.toInt(); val tx = fx - xi
                    val i = yi * sw + xi
                    val tv = (t[i] * (1 - tx) + t[i + 1] * tx) * (1 - ty) + (t[i + sw] * (1 - tx) + t[i + sw + 1] * tx) * ty
                    val p = buf[yy * w + x]
                    val rr = ((((p shr 16) and 255) / 255f - ar) / tv + ar)
                    val gg = ((((p shr 8) and 255) / 255f - ag) / tv + ag)
                    val bb = (((p and 255) / 255f - ab) / tv + ab)
                    buf[yy * w + x] = (p and 0xFF000000.toInt()) or
                        ((rr * 255f + 0.5f).toInt().coerceIn(0, 255) shl 16) or
                        ((gg * 255f + 0.5f).toInt().coerceIn(0, 255) shl 8) or
                        (bb * 255f + 0.5f).toInt().coerceIn(0, 255)
                }
            }
            bmp.setPixels(buf, 0, w, 0, y0, w, bh)
            y0 += bh
        }
    }

    private fun minFilter(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h); val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var m = 1e9f
            for (k in max(0, x - r)..min(w - 1, x + r)) m = min(m, src[y * w + k])
            tmp[y * w + x] = m
        }
        for (y in 0 until h) for (x in 0 until w) {
            var m = 1e9f
            for (k in max(0, y - r)..min(h - 1, y + r)) m = min(m, tmp[k * w + x])
            out[y * w + x] = m
        }
        return out
    }

    private fun box(src: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        val tmp = FloatArray(w * h); val out = FloatArray(w * h)
        for (y in 0 until h) {
            val base = y * w; var acc = 0.0
            for (x in 0..min(r, w - 1)) acc += src[base + x]
            for (x in 0 until w) {
                val cnt = min(w - 1, x + r) - max(0, x - r) + 1
                tmp[base + x] = (acc / cnt).toFloat()
                val add = x + r + 1; if (add < w) acc += src[base + add]
                val rem = x - r; if (rem >= 0) acc -= src[base + rem]
            }
        }
        for (x in 0 until w) {
            var acc = 0.0
            for (y in 0..min(r, h - 1)) acc += tmp[y * w + x]
            for (y in 0 until h) {
                val cnt = min(h - 1, y + r) - max(0, y - r) + 1
                out[y * w + x] = (acc / cnt).toFloat()
                val add = y + r + 1; if (add < h) acc += tmp[add * w + x]
                val rem = y - r; if (rem >= 0) acc -= tmp[rem * w + x]
            }
        }
        return out
    }

    private fun guided(I: FloatArray, p: FloatArray, w: Int, h: Int, r: Int, eps: Float): FloatArray {
        val n = w * h
        val mI = box(I, w, h, r); val mp = box(p, w, h, r)
        val mII = box(FloatArray(n) { I[it] * I[it] }, w, h, r)
        val mIp = box(FloatArray(n) { I[it] * p[it] }, w, h, r)
        val a = FloatArray(n); val b = FloatArray(n)
        for (i in 0 until n) {
            val v = mII[i] - mI[i] * mI[i]; val c = mIp[i] - mI[i] * mp[i]
            a[i] = c / (v + eps); b[i] = mp[i] - a[i] * mI[i]
        }
        val ma = box(a, w, h, r); val mb = box(b, w, h, r)
        return FloatArray(n) { ma[it] * I[it] + mb[it] }
    }
}
