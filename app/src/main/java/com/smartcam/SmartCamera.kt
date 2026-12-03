package com.smartcam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.smartcam.gl.GlPipeline
import com.smartcam.night.LongExposure
import com.smartcam.photo.PhotoProcessor
import com.smartcam.photo.Saver
import com.smartcam.sensor.HorizonLock
import com.smartcam.stab.ShiTomasiStabilizer
import com.smartcam.video.VideoSizePicker
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min

class SmartCamera(private val app: Context, val settings: Settings) {
    private val mgr = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val horizon = HorizonLock(app)
    val stab = ShiTomasiStabilizer(settings)
    val gl = GlPipeline(settings, horizon, stab)

    private val thread = HandlerThread("cam2").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mutex = Mutex()

    var status by mutableStateOf("")
    var recording by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var progress by mutableFloatStateOf(0f)
    var recSeconds by mutableIntStateOf(0)
    var cameraLabel by mutableStateOf("")
    var rotOffset by mutableIntStateOf(0)

    private val ids: List<String> = try {
        mgr.cameraIdList.filter { id ->
            val c = mgr.getCameraCharacteristics(id)
            c.get(CameraCharacteristics.LENS_FACING) != null &&
                c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                    ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE) == true
        }.sortedBy { if (mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) 0 else 1 }
    } catch (_: Exception) { emptyList() }
    private var idx = 0

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var chars: CameraCharacteristics? = null
    private var camSurface: Surface? = null
    private var analysisReader: ImageReader? = null
    private var photoReader: ImageReader? = null
    private var nightReader: ImageReader? = null
    private var photoWait: CompletableDeferred<ByteArray>? = null
    private var nightChan: Channel<Image>? = null
    private var isFront = false
    private var sensorOri = 90
    private var sensorRaw = 90
    private var analysisOn = false

    private var surfaceReady = false; private var resumed = false; private var hasPerm = false
    @Volatile private var cancelNight = false

    private var recorder: MediaRecorder? = null
    private var recUri: android.net.Uri? = null
    private var recPfd: android.os.ParcelFileDescriptor? = null
    private var recTimer: Job? = null

    // ------------------------------------------------------------ vòng đời
    fun onSurface(ready: Boolean) { surfaceReady = ready; if (ready) reopenIfNeeded() }
    fun onResume(perm: Boolean) { resumed = true; hasPerm = perm; horizon.start(); reopenIfNeeded() }
    fun onPause() {
        resumed = false; horizon.stop()
        scope.launch { mutex.withLock { if (recording) stopRecordingLocked(); closeLocked() } }
    }
    fun destroy() { scope.cancel(); gl.release(); thread.quitSafely() }

    private fun reopenIfNeeded() { if (resumed && hasPerm && surfaceReady && device == null) scope.launch { open() } }

    fun setMode(m: Mode) { if (busy || recording) return; settings.mode = m; scope.launch { open() } }
    fun setAspect(a: Aspect) { if (busy || recording) return; settings.aspect = a; scope.launch { open() } }
    fun switchCamera() { if (busy || ids.size < 2) return; idx = (idx + 1) % ids.size; scope.launch { open() } }
    fun applyRotOffset(v: Int) {
        if (busy || recording || ids.isEmpty()) return
        app.getSharedPreferences("cal", Context.MODE_PRIVATE).edit().putInt("rot_${ids[idx]}", v).apply()
        scope.launch { open() }
    }
    fun cancelNightCapture() { cancelNight = true }

    suspend fun open() = mutex.withLock { openLocked() }

    // ------------------------------------------------------------ mở camera
    @SuppressLint("MissingPermission")
    private suspend fun openLocked() {
        if (ids.isEmpty()) { status = "Không tìm thấy camera"; return }
        val id = ids[idx]
        try {
            gl.beginSwitch()
            closeLocked()
            delay(60)
            val c = mgr.getCameraCharacteristics(id); chars = c
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            sensorRaw = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            rotOffset = app.getSharedPreferences("cal", Context.MODE_PRIVATE).getInt("rot_$id", 0)
            sensorOri = (sensorRaw + rotOffset) % 360
            isFront = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val mode = settings.mode; val aspect = settings.aspect
            val cam: Size; val out: Size
            if (mode == Mode.VIDEO) {
                val keep = if (recording) Size(gl.outW, gl.outH) else null
                val p = VideoSizePicker.pick(c, aspect, 30)
                    ?: largest43(map.getOutputSizes(SurfaceTexture::class.java), 2_100_000)?.let { VideoSizePicker.Pick(it, VideoSizePicker.outOf(it, aspect)) }
                    ?: throw IOException("Không có kích thước video phù hợp")
                cam = p.cam; out = keep ?: p.out
            } else {
                cam = largest43(map.getOutputSizes(SurfaceTexture::class.java), 1_600_000)
                    ?: map.getOutputSizes(SurfaceTexture::class.java).minByOrNull { it.width.toLong() * it.height }!!
                out = VideoSizePicker.outOf(cam, aspect)
            }
            val surf = gl.prepareCamera(cam.width, cam.height, out.width, out.height, sensorOri, isFront, aspect)
            camSurface = surf
            stab.configure(sensorOri, isFront, cam.width)
            val outputs = mutableListOf(surf)
            analysisOn = false
            when (mode) {
                Mode.VIDEO -> {
                    val a = largest43(map.getOutputSizes(ImageFormat.YUV_420_888), 480_000) ?: Size(640, 480)
                    analysisReader = ImageReader.newInstance(a.width, a.height, ImageFormat.YUV_420_888, 3).also {
                        it.setOnImageAvailableListener({ r -> onAnalysis(r) }, handler)
                    }
                    outputs += analysisReader!!.surface; analysisOn = true
                }
                Mode.PHOTO -> {
                    val j = largest43(map.getOutputSizes(ImageFormat.JPEG), Long.MAX_VALUE) ?: map.getOutputSizes(ImageFormat.JPEG).first()
                    photoReader = ImageReader.newInstance(j.width, j.height, ImageFormat.JPEG, 2).also {
                        it.setOnImageAvailableListener({ r -> onPhoto(r) }, handler)
                    }
                    outputs += photoReader!!.surface
                }
                Mode.NIGHT -> {
                    val y = largest43(map.getOutputSizes(ImageFormat.YUV_420_888), 12_600_000) ?: map.getOutputSizes(ImageFormat.YUV_420_888).first()
                    nightReader = ImageReader.newInstance(y.width, y.height, ImageFormat.YUV_420_888, 2).also {
                        it.setOnImageAvailableListener({ r -> onNight(r) }, handler)
                    }
                    outputs += nightReader!!.surface
                }
            }
            val dev = openDevice(id); device = dev
            session = try { createSession(dev, outputs) } catch (e: IOException) {
                if (!analysisOn) throw e
                // máy không cho phép luồng phân tích + luồng lớn cùng lúc: bỏ chống rung
                outputs.removeAt(1); analysisReader?.close(); analysisReader = null; analysisOn = false
                status = "Máy không hỗ trợ luồng phân tích kèm 4:3 full: tắt chống rung Shi-Tomasi"
                createSession(dev, outputs)
            }
            startPreview()
            gl.endSwitch()
            val base = (if (isFront) "Trước" else "Sau") + " #" + id + " · " + cam.width + "x" + cam.height + " · sensor " + sensorRaw + "°"
            cameraLabel = base
            scope.launch { delay(900); if (cameraLabel == base) cameraLabel = base + " · " + gl.stmInfo }
            if (mode == Mode.VIDEO) status = "HEVC ${out.width}x${out.height} @30" else if (status.startsWith("Lỗi")) status = ""
        } catch (e: Throwable) {
            status = "Lỗi mở camera: ${e.message}"
            try { closeLocked() } catch (_: Throwable) {}
        }
    }

    private fun largest43(a: Array<Size>?, maxPx: Long): Size? =
        a?.filter { abs(it.width.toFloat() / it.height - 4f / 3f) < 0.02f && it.width.toLong() * it.height <= maxPx }
            ?.maxByOrNull { it.width.toLong() * it.height }

    @SuppressLint("MissingPermission")
    private suspend fun openDevice(id: String): CameraDevice = suspendCancellableCoroutine { cont ->
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { if (cont.isActive) cont.resume(d) else d.close() }
            override fun onDisconnected(d: CameraDevice) {
                d.close()
                if (cont.isActive) cont.resumeWithException(IOException("camera bị ngắt")) else onCamLost("camera bị ngắt")
            }
            override fun onError(d: CameraDevice, e: Int) {
                d.close()
                if (cont.isActive) cont.resumeWithException(IOException("camera lỗi $e")) else onCamLost("camera lỗi $e")
            }
        }, handler)
    }

    private suspend fun createSession(dev: CameraDevice, surfaces: List<Surface>): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val cfg = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR, surfaces.map { OutputConfiguration(it) }, executor,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) { cont.resume(s) }
                    override fun onConfigureFailed(s: CameraCaptureSession) { cont.resumeWithException(IOException("createSession thất bại")) }
                })
            dev.createCaptureSession(cfg)
        }

    private fun onCamLost(why: String) {
        device = null; session = null
        status = "Lỗi: $why, đang mở lại…"
        if (busy) return  // luồng chụp đêm tự xử lý
        scope.launch { delay(600); if (resumed) open() }
    }

    private suspend fun closeLocked() {
        try { session?.stopRepeating() } catch (_: Throwable) {}
        try { session?.close() } catch (_: Throwable) {}
        session = null
        val d = device; device = null
        try { d?.close() } catch (_: Throwable) {}
        analysisReader?.close(); photoReader?.close(); nightReader?.close()
        analysisReader = null; photoReader = null; nightReader = null
        nightChan?.close(); nightChan = null
        if (d != null) delay(80)
    }

    private fun fpsRange(c: CameraCharacteristics): Range<Int>? {
        val r = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return r.filter { it.upper == 30 }.maxByOrNull { it.lower } ?: r.maxByOrNull { it.upper }
    }

    private fun startPreview() {
        val d = device ?: return; val s = session ?: return; val c = chars ?: return
        val video = settings.mode == Mode.VIDEO
        val b = d.createCaptureRequest(if (video) CameraDevice.TEMPLATE_RECORD else CameraDevice.TEMPLATE_PREVIEW)
        b.addTarget(camSurface!!)
        if (analysisOn) b.addTarget(analysisReader!!.surface)
        val af = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
        val want = if (video) CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        if (af?.contains(want) == true) b.set(CaptureRequest.CONTROL_AF_MODE, want)
        fpsRange(c)?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF) // tự chống rung
        if (c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)?.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON) == true)
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
        s.setRepeatingRequest(b.build(), null, handler)
    }

    // ------------------------------------------------------------ đọc ảnh từ các reader
    private val gray = FloatArray(ShiTomasiStabilizer.W * ShiTomasiStabilizer.H)

    private fun onAnalysis(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            val p = img.planes[0]; val buf = p.buffer; val rs = p.rowStride; val ps = p.pixelStride
            val W = ShiTomasiStabilizer.W; val H = ShiTomasiStabilizer.H
            val sx = img.width.toFloat() / W; val sy = img.height.toFloat() / H
            val hist = IntArray(256)
            for (y in 0 until H) {
                val y0 = min(img.height - 2, (y * sy).toInt())
                for (x in 0 until W) {
                    val x0 = min(img.width - 2, (x * sx).toInt())
                    val i = y0 * rs + x0 * ps
                    val v = ((buf.get(i).toInt() and 255) + (buf.get(i + ps).toInt() and 255) +
                        (buf.get(i + rs).toInt() and 255) + (buf.get(i + rs + ps).toInt() and 255)) * 0.25f
                    gray[y * W + x] = v; hist[v.toInt().coerceIn(0, 255)]++
                }
            }
            // ánh sáng khí quyển cho dehaze realtime: phân vị 99.5 của độ sáng, làm mượt theo thời gian
            var acc = 0; var t = 255; val need = (W * H * 0.005f).toInt()
            while (t > 0 && acc < need) { acc += hist[t]; t-- }
            stab.airlight = stab.airlight * 0.9f + (t / 255f) * 0.1f
            stab.process(gray)
        } catch (_: Throwable) { } finally { img.close() }
    }

    private fun onPhoto(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        try {
            val b = img.planes[0].buffer; val bytes = ByteArray(b.remaining()); b.get(bytes)
            photoWait?.complete(bytes)
        } finally { img.close() }
    }

    private fun onNight(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        val ch = nightChan
        if (ch == null || !ch.trySend(img).isSuccess) img.close()
    }

    // ------------------------------------------------------------ nút chụp
    fun shutter() {
        scope.launch {
            when (settings.mode) {
                Mode.PHOTO -> takePhoto()
                Mode.VIDEO -> mutex.withLock { if (recording) stopRecordingLocked() else startRecordingLocked() }
                Mode.NIGHT -> takeNight()
            }
        }
    }

    private fun stamp() = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())

    private suspend fun takePhoto() {
        if (busy) return
        busy = true
        try {
            val d = device; val s = session; val reader = photoReader
            if (d == null || s == null || reader == null) return
            val roll = horizon.rollCw; val front = isFront; val sensor = sensorOri
            val wait = CompletableDeferred<ByteArray>(); photoWait = wait
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            b.addTarget(reader.surface)
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte()); b.set(CaptureRequest.JPEG_ORIENTATION, 0)
            val af = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            if (af?.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            s.capture(b.build(), null, handler)
            val bytes = withTimeout(10_000) { wait.await() }
            status = "Đang xử lý ảnh…"
            val bmp = withContext(Dispatchers.Default) {
                PhotoProcessor.render(app, PhotoProcessor.decode(bytes), settings, roll, front, sensor)
            }
            Saver.saveJpeg(app, bmp, "IMG_" + stamp()); bmp.recycle()
            status = "Đã lưu ảnh"
        } catch (e: Throwable) { status = "Lỗi chụp: ${e.message ?: e.javaClass.simpleName}" }
        finally { photoWait = null; busy = false }
    }

    // ------------------------------------------------------------ quay video HEVC
    private suspend fun startRecordingLocked() {
        if (recording || device == null || settings.mode != Mode.VIDEO) return
        try {
            val w = gl.outW; val h = gl.outH
            val (uri, pfd) = Saver.createVideo(app, "VID_" + stamp()) ?: throw IOException("Không tạo được file")
            recUri = uri; recPfd = pfd
            val audio = ContextCompat.checkSelfPermission(app, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED
            val rec = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(app) else @Suppress("DEPRECATION") MediaRecorder()
            if (audio) rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(pfd.fileDescriptor)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.HEVC)
            rec.setVideoSize(w, h); rec.setVideoFrameRate(30)
            rec.setVideoEncodingBitRate(VideoSizePicker.bitrate(Size(w, h), 30))
            if (audio) { rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC); rec.setAudioEncodingBitRate(192_000); rec.setAudioSamplingRate(48_000) }
            rec.prepare()
            gl.setRecorderSurface(rec.surface)
            rec.start()
            recorder = rec; recording = true; recSeconds = 0
            recTimer = scope.launch { while (isActive) { delay(1000); recSeconds++ } }
            status = "Đang quay HEVC ${w}x$h"
        } catch (e: Throwable) {
            status = "Lỗi quay: ${e.message}"
            gl.setRecorderSurface(null)
            try { recorder?.release() } catch (_: Throwable) {}
            recorder = null; recPfd?.close(); recUri?.let { Saver.finishVideo(app, it, false) }
        }
    }

    private suspend fun stopRecordingLocked() {
        if (!recording) return
        recTimer?.cancel(); recording = false
        gl.setRecorderSurface(null)
        var ok = true
        try { recorder?.stop() } catch (_: RuntimeException) { ok = false }
        try { recorder?.release() } catch (_: Throwable) {}
        recorder = null
        try { recPfd?.close() } catch (_: Throwable) {}
        recUri?.let { Saver.finishVideo(app, it, ok) }
        status = if (ok) "Đã lưu video" else "Video quá ngắn, đã huỷ"
    }

    // ------------------------------------------------------------ chụp đêm > 1 phút
    private class NightAbort : Exception()

    private suspend fun takeNight() {
        if (busy) return
        busy = true; cancelNight = false
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smartcam:night").apply { acquire(3 * 60 * 60 * 1000L) }
        var le: LongExposure? = null
        try {
            val c = chars ?: return
            val range = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoR = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val manual = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
            if (!manual || range == null || isoR == null) { status = "Máy không hỗ trợ phơi sáng thủ công"; return }
            val totalNs = settings.nightSeconds * 1_000_000_000L
            val perFrame = min(min(range.upper, 30_000_000_000L), totalNs).coerceAtLeast(range.lower)
            val frames = ceil(totalNs / perFrame.toDouble()).toInt().coerceIn(1, 240)
            val iso = settings.nightIso.coerceIn(isoR.lower, isoR.upper)
            val front = isFront; val sensor = sensorOri; val roll = horizon.rollCw
            val sz = Size(nightReader!!.width, nightReader!!.height)
            le = LongExposure(app.cacheDir, sz.width, sz.height, settings.nightBlend)
            try { session?.stopRepeating(); session?.abortCaptures() } catch (_: Throwable) {}
            var done = 0; var retries = 0
            while (done < frames && !cancelNight) {
                status = "Đêm: khung ${done + 1}/$frames (${perFrame / 1_000_000_000L}s/khung)"
                progress = done / frames.toFloat()
                try {
                    val img = captureNightFrame(perFrame, iso)
                    try { le.add(img) } finally { img.close() }
                    done++; retries = 0
                } catch (e: NightAbort) { break }
                catch (e: CancellationException) { throw e }
                catch (e: Throwable) {
                    if (++retries > 3) break
                    status = "Lỗi camera ($retries/3), đang khôi phục…"
                    nightChan?.close()
                    mutex.withLock { openLocked() }   // mở lại camera + session, giữ nguyên phần đã cộng
                    try { session?.stopRepeating() } catch (_: Throwable) {}
                    if (device == null) break
                }
            }
            if (le.frames == 0) { status = "Không chụp được khung nào"; return }
            status = "Đang ghép ${le.frames} khung…"; progress = 1f
            val bmp = withContext(Dispatchers.Default) {
                val raw = le.finish()
                val m = Matrix(); // đưa về hướng cảm biến mutable để dùng chung render()
                val mut = raw.copy(Bitmap.Config.ARGB_8888, true); raw.recycle()
                PhotoProcessor.render(app, mut, settings, roll, front, sensor)
            }
            Saver.saveJpeg(app, bmp, "NIGHT_" + stamp()); bmp.recycle()
            status = "Đã lưu ảnh đêm (${le.frames} khung)"
        } catch (e: OutOfMemoryError) {
            status = "Hết bộ nhớ khi ghép ảnh — thử giảm thời gian"
        } catch (e: Throwable) { status = "Lỗi chụp đêm: ${e.message ?: e.javaClass.simpleName}" }
        finally {
            le?.close(); try { wl.release() } catch (_: Throwable) {}
            progress = 0f; busy = false
            mutex.withLock { openLocked() }
        }
    }

    private suspend fun captureNightFrame(expNs: Long, iso: Int): Image {
        val d = device ?: throw IOException("camera đã đóng")
        val s = session ?: throw IOException("session đã đóng")
        val r = nightReader ?: throw IOException("reader đã đóng")
        val c = chars!!
        val ch = Channel<Image>(1); nightChan = ch
        val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
        b.addTarget(r.surface)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, expNs)
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
        if ((c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f) // vô cực
        }
        s.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureFailed(se: CameraCaptureSession, rq: CaptureRequest, f: CaptureFailure) { ch.close(IOException("capture failed")) }
        }, handler)
        val deadline = System.currentTimeMillis() + expNs / 1_000_000 + 20_000
        while (true) {
            if (cancelNight) { try { s.abortCaptures() } catch (_: Throwable) {}; throw NightAbort() }
            val img = withTimeoutOrNull(500) { ch.receive() }
            if (img != null) return img
            if (System.currentTimeMillis() > deadline) throw IOException("hết thời gian chờ khung")
        }
    }
}
