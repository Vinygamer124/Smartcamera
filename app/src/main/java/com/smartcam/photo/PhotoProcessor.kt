package com.smartcam.photo

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import com.smartcam.LogProfile
import com.smartcam.Settings
import com.smartcam.color.LogCurves
import com.smartcam.dehaze.Dehazer
import com.smartcam.util.Geo
import kotlin.math.roundToInt

object PhotoProcessor {
    fun decode(jpeg: ByteArray): Bitmap {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        var sample = 1
        while (o.outWidth.toLong() * o.outHeight / (sample * sample) > 64_000_000L) sample *= 2
        val d = BitmapFactory.Options().apply { inSampleSize = sample; inMutable = true; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, d)!!
    }

    /**
     * raw: ảnh nguyên hướng cảm biến (mutable). Thực hiện: dehaze -> xoay theo sensor + khoá ngang + cắt vừa khít 3:4/4:3 -> log.
     * Cùng công thức hình học với shader preview/video.
     */
    fun render(ctx: Context, raw: Bitmap, s: Settings, rollCw: Float, front: Boolean, sensor: Int): Bitmap {
        if (s.dehaze) Dehazer.apply(ctx, raw, s.dehazeStrength)
        val rw = raw.width.toFloat(); val rh = raw.height.toFloat()
        val swap = sensor % 180 == 90
        val aw = if (swap) rh else rw; val ah = if (swap) rw else rh
        val ow = s.aspect.w.toFloat(); val oh = s.aspect.h.toFloat()
        val psi = Geo.psiFor(s, rollCw, front)
        val k = Geo.fitK(psi, aw, ah, ow, oh, 1f)
        val outW = ((ow * k).roundToInt() and 1.inv()).coerceAtLeast(2)
        val outH = ((oh * k).roundToInt() and 1.inv()).coerceAtLeast(2)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val m = Matrix()
        m.postTranslate(-rw / 2f, -rh / 2f)
        m.postRotate(sensor.toFloat())
        if (front) m.postScale(-1f, 1f)
        m.postRotate(Math.toDegrees(-psi.toDouble()).toFloat())
        m.postTranslate(outW / 2f, outH / 2f)
        Canvas(out).drawBitmap(raw, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        raw.recycle()
        if (s.log != LogProfile.OFF) applyLut(out, LogCurves.lut8(s.log))
        return out
    }

    private fun applyLut(b: Bitmap, lut: IntArray) {
        val w = b.width; val band = 64; val buf = IntArray(w * band)
        var y = 0
        while (y < b.height) {
            val bh = minOf(band, b.height - y)
            b.getPixels(buf, 0, w, 0, y, w, bh)
            for (i in 0 until w * bh) {
                val p = buf[i]
                buf[i] = (p and 0xFF000000.toInt()) or (lut[(p shr 16) and 255] shl 16) or (lut[(p shr 8) and 255] shl 8) or lut[p and 255]
            }
            b.setPixels(buf, 0, w, 0, y, w, bh)
            y += bh
        }
    }
}

object Saver {
    fun saveJpeg(ctx: Context, bmp: Bitmap, name: String): Uri? {
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "$name.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/SmartCamera")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val r = ctx.contentResolver
        val uri = r.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        r.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        v.clear(); v.put(MediaStore.Images.Media.IS_PENDING, 0); r.update(uri, v, null, null)
        return uri
    }

    fun createVideo(ctx: Context, name: String): Pair<Uri, ParcelFileDescriptor>? {
        val v = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/SmartCamera")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, v) ?: return null
        val pfd = ctx.contentResolver.openFileDescriptor(uri, "w") ?: return null
        return uri to pfd
    }

    fun finishVideo(ctx: Context, uri: Uri, keep: Boolean) {
        if (!keep) { ctx.contentResolver.delete(uri, null, null); return }
        val v = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
        ctx.contentResolver.update(uri, v, null, null)
    }
}
