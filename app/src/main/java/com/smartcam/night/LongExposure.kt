package com.smartcam.night

import android.graphics.Bitmap
import android.media.Image
import com.smartcam.NightBlend
import com.smartcam.color.LogCurves
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.IntBuffer
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Phơi sáng dài bằng cách chồng nhiều khung phơi sáng thủ công (mỗi khung <= giới hạn phần cứng, tối đa 30s).
 * Chống crash:
 *  - Bộ cộng dồn nằm trong file ánh xạ bộ nhớ (cacheDir), KHÔNG nằm trong heap Java => không OOM dù 12MP x 240 khung.
 *  - Mỗi khung được xử lý theo từng hàng rồi đóng Image ngay, không giữ nhiều khung trong RAM.
 *  - Cộng trong không gian tuyến tính 12-bit (int) => không tràn, không clip sớm.
 */
class LongExposure(cacheDir: File, val w: Int, val h: Int, private val mode: NightBlend) {
    private val file = File(cacheDir, "night_acc.bin").also { it.delete() }
    private val raf = RandomAccessFile(file, "rw")
    private val buf: IntBuffer
    private val map: MappedByteBuffer
    var frames = 0; private set
    private val lin = IntArray(256) { (LogCurves.srgbToLinear(it / 255f) * 4095f + 0.5f).toInt() }

    init {
        val size = w.toLong() * h * 3 * 4
        raf.setLength(size)
        map = raf.channel.map(FileChannel.MapMode.READ_WRITE, 0, size)
        buf = map.order(ByteOrder.nativeOrder()).asIntBuffer()
    }

    fun add(img: Image) {
        val yP = img.planes[0]; val uP = img.planes[1]; val vP = img.planes[2]
        val yb = yP.buffer; val ub = uP.buffer; val vb = vP.buffer
        val ys = yP.rowStride; val us = uP.rowStride; val ups = uP.pixelStride; val vs = vP.rowStride; val vps = vP.pixelStride
        val row = IntArray(w * 3)
        val lighten = mode == NightBlend.LIGHTEN
        for (y in 0 until h) {
            buf.position(y * w * 3); buf.get(row)
            val yo = y * ys; val uo = (y shr 1) * us; val vo = (y shr 1) * vs
            for (x in 0 until w) {
                val Y = yb.get(yo + x).toInt() and 255
                val U = (ub.get(uo + (x shr 1) * ups).toInt() and 255) - 128
                val V = (vb.get(vo + (x shr 1) * vps).toInt() and 255) - 128
                val r = lin[(Y + (1.402f * V)).toInt().coerceIn(0, 255)]
                val g = lin[(Y - 0.344f * U - 0.714f * V).toInt().coerceIn(0, 255)]
                val b = lin[(Y + 1.772f * U).toInt().coerceIn(0, 255)]
                val i = x * 3
                if (lighten) { row[i] = max(row[i], r); row[i + 1] = max(row[i + 1], g); row[i + 2] = max(row[i + 2], b) }
                else { row[i] += r; row[i + 1] += g; row[i + 2] += b }
            }
            buf.position(y * w * 3); buf.put(row)
        }
        frames++
    }

    /** Ảnh theo hướng cảm biến (chưa xoay). */
    fun finish(): Bitmap {
        require(frames > 0)
        val div = if (mode == NightBlend.LIGHTEN) 4095f else frames * 4095f
        // gain tự động: đưa trung vị độ sáng về ~18% (chế độ cộng sáng), tối đa bằng số khung
        var gain = 1f
        if (mode == NightBlend.ACCUMULATE) {
            val hist = IntArray(1024); val row = IntArray(w * 3)
            for (y in 0 until h step 4) {
                buf.position(y * w * 3); buf.get(row)
                for (x in 0 until w step 4) {
                    val l = (0.2126f * row[x * 3] + 0.7152f * row[x * 3 + 1] + 0.0722f * row[x * 3 + 2]) / div
                    hist[(l * 1023f).toInt().coerceIn(0, 1023)]++
                }
            }
            val total = hist.sum(); var acc = 0; var med = 0
            while (med < 1023 && acc < total / 2) { acc += hist[med]; med++ }
            val m = med / 1023f
            gain = if (m < 1e-4f) frames.toFloat() else (0.18f / m).coerceIn(1f, frames.toFloat())
        }
        val lut = IntArray(4096) { (LogCurves.linearToSrgb(it / 4095f).coerceIn(0f, 1f) * 255f + 0.5f).toInt() }
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val row = IntArray(w * 3); val out = IntArray(w)
        for (y in 0 until h) {
            buf.position(y * w * 3); buf.get(row)
            for (x in 0 until w) {
                var px = 0xFF000000.toInt()
                for (c in 0 until 3) {
                    var v = row[x * 3 + c] / div * gain
                    if (v > 0.8f) v = 0.8f + 0.2f * (1f - exp(-(v - 0.8f) / 0.2f)) // vai mềm, không cháy sáng cứng
                    px = px or (lut[min(4095, (v * 4095f).toInt())] shl (16 - 8 * c))
                }
                out[x] = px
            }
            bmp.setPixels(out, 0, w, 0, y, w, 1)
        }
        return bmp
    }

    fun close() {
        try { raf.close() } catch (_: Exception) {}
        file.delete()
    }
}
