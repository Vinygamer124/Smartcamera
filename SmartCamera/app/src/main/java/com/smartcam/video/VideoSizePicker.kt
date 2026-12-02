package com.smartcam.video

import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Size
import com.smartcam.Aspect
import kotlin.math.abs

/** Chọn kích thước camera 4:3 lớn nhất mà bộ mã hoá HEVC phần cứng của máy thực sự nhận (full cảm biến nếu có thể). */
object VideoSizePicker {
    class Pick(val cam: Size, val out: Size)

    fun hevcCaps(): MediaCodecInfo.VideoCapabilities? {
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder) continue
            if (info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) })
                return info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).videoCapabilities
        }
        return null
    }

    fun outOf(cam: Size, a: Aspect) = if (a == Aspect.R3_4) Size(cam.height, cam.width) else cam

    fun pick(c: CameraCharacteristics, aspect: Aspect, fps: Int): Pick? {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val caps = hevcCaps()
        val sizes = (map.getOutputSizes(SurfaceTexture::class.java) ?: return null)
            .filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f }
            .sortedByDescending { it.width.toLong() * it.height }
        for (s in sizes) {
            val minDur = map.getOutputMinFrameDuration(SurfaceTexture::class.java, s)
            if (minDur > 1_000_000_000L / fps + 1_500_000L) continue
            val o = outOf(s, aspect)
            val ok = try { caps == null || caps.areSizeAndRateSupported(o.width, o.height, fps.toDouble()) } catch (_: Exception) { false }
            if (ok) return Pick(s, o)
        }
        return null
    }

    fun bitrate(out: Size, fps: Int): Int {
        val want = (out.width.toLong() * out.height * fps * 0.07).toLong()
        val range = hevcCaps()?.bitrateRange
        return (if (range != null) want.coerceIn(range.lower.toLong(), range.upper.toLong()) else want).toInt()
    }
}
