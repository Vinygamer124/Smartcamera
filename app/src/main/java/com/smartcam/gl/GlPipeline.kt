package com.smartcam.gl

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.Surface
import com.smartcam.Aspect
import com.smartcam.HorizonMode
import com.smartcam.Settings
import com.smartcam.sensor.HorizonLock
import com.smartcam.stab.ShiTomasiStabilizer
import com.smartcam.util.Geo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * camera (OES) -> [scene FBO: xoay/bù rung/zoom] -> [dehaze map] -> [final: dehaze+log+fade]
 *   -> SurfaceView preview  và  -> Surface của MediaRecorder (HEVC)
 * Chuyển camera: chụp khung cuối vào freeze texture, hiển thị mờ (mipmap) rồi cross-fade khi camera mới ra khung đầu.
 */
class GlPipeline(
    private val s: Settings,
    private val horizon: HorizonLock,
    private val stab: ShiTomasiStabilizer
) {
    private class Prog(val id: Int) {
        private val cache = HashMap<String, Int>()
        fun u(n: String) = cache.getOrPut(n) { GLES30.glGetUniformLocation(id, n) }
    }

    private val thread = HandlerThread("gl").apply { start() }
    private val h = Handler(thread.looper)

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var cfg: EGLConfig? = null
    private var pbuf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prevSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var recSurf: EGLSurface = EGL14.EGL_NO_SURFACE
    private var prevW = 0; private var prevH = 0

    private lateinit var progScene: Prog
    private lateinit var progT: Prog
    private lateinit var progFinal: Prog
    private var vbo = 0
    private var camTex = 0
    private var st: SurfaceTexture? = null
    private var camSurface: Surface? = null
    private val stm = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private var sceneTex = 0; private var sceneFbo = 0
    private var tTex = 0; private var tFbo = 0
    private var frzTex = 0; private var frzFbo = 0
    @Volatile var outW = 0; private set
    @Volatile var outH = 0; private set
    private var tW = 0; private var tH = 0; private var frzW = 0; private var frzH = 0

    private var rawW = 4000; private var rawH = 3000; private var sensor = 90; private var front = false
    private var ow = 3f; private var oh = 4f

    @Volatile var stmInfo = ""; private var stmLogged = false
    private var hasFrame = false; private var holding = false; private var awaiting = false
    private var fadeStart = 0L
    private var smoothRoll = 0f; private var kSmooth = 0f
    private var lastTs = 0L; private var lastPresented = 0L
    private var k360Key = ""; private var k360 = 1f

    init { onGl { initGl() } }

    private fun <T> onGl(block: () -> T): T {
        if (Looper.myLooper() == thread.looper) return block()
        val f = FutureTask(Callable { block() })
        h.post(f)
        return f.get()
    }

    // ------------------------------------------------------------ init
    private fun initGl() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2); EGL14.eglInitialize(dpy, v, 0, v, 1)
        val attr = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR,
            0x3142, 1, // EGL_RECORDABLE_ANDROID
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, n, 0)
        cfg = cfgs[0]
        ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
        pbuf = EGL14.eglCreatePbufferSurface(dpy, cfg, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
        cur(pbuf)
        progScene = prog(Shaders.VS, Shaders.SCENE)
        progT = prog(Shaders.VS, Shaders.TRANS)
        progFinal = prog(Shaders.VS, Shaders.FINAL)
        val b = IntArray(1); GLES30.glGenBuffers(1, b, 0); vbo = b[0]
        val q = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        val bb = ByteBuffer.allocateDirect(q.size * 4).order(ByteOrder.nativeOrder()); bb.asFloatBuffer().put(q)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, q.size * 4, bb, GLES30.GL_STATIC_DRAW)
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0); camTex = t[0]
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
    }

    private fun prog(vs: String, fs: String): Prog {
        fun sh(type: Int, src: String): Int {
            val id = GLES30.glCreateShader(type)
            GLES30.glShaderSource(id, src); GLES30.glCompileShader(id)
            val ok = IntArray(1); GLES30.glGetShaderiv(id, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) throw RuntimeException("Shader: " + GLES30.glGetShaderInfoLog(id))
            return id
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, sh(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, sh(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        return Prog(p)
    }

    private fun cur(sf: EGLSurface) { EGL14.eglMakeCurrent(dpy, sf, sf, ctx) }

    private fun makeTex(w: Int, hh: Int, mip: Boolean): Int {
        val t = IntArray(1); GLES30.glGenTextures(1, t, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t[0])
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA8, w, hh, 0, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, if (mip) GLES30.GL_LINEAR_MIPMAP_LINEAR else GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun makeFbo(tex: Int): Int {
        val f = IntArray(1); GLES30.glGenFramebuffers(1, f, 0)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, f[0])
        GLES30.glFramebufferTexture2D(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_TEXTURE_2D, tex, 0)
        return f[0]
    }

    private fun del(tex: Int, fbo: Int) {
        if (tex != 0) GLES30.glDeleteTextures(1, intArrayOf(tex), 0)
        if (fbo != 0) GLES30.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
    }

    private fun ensureTargets(w: Int, hh: Int) {
        if (w == outW && hh == outH) return
        del(sceneTex, sceneFbo); del(tTex, tFbo)
        outW = w; outH = hh
        sceneTex = makeTex(w, hh, false); sceneFbo = makeFbo(sceneTex)
        tW = maxOf(16, w / 8); tH = maxOf(16, hh / 8)
        tTex = makeTex(tW, tH, false); tFbo = makeFbo(tTex)
        val fw = if (w < hh) 360 else 480; val fh = if (w < hh) 480 else 360
        if (fw != frzW) {
            del(frzTex, frzFbo); frzW = fw; frzH = fh
            frzTex = makeTex(fw, fh, true); frzFbo = makeFbo(frzTex)
        }
        hasFrame = false
    }

    // ------------------------------------------------------------ API
    fun setPreviewSurface(surface: Surface?, w: Int, hh: Int) = onGl {
        if (prevSurf != EGL14.EGL_NO_SURFACE) { cur(pbuf); EGL14.eglDestroySurface(dpy, prevSurf); prevSurf = EGL14.EGL_NO_SURFACE }
        if (surface != null) {
            prevSurf = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
            cur(prevSurf); EGL14.eglSwapInterval(dpy, 0)
            prevW = w; prevH = hh
            if (hasFrame) present(SystemClock.elapsedRealtimeNanos())
        } else { prevW = 0; prevH = 0 }
    }

    fun setRecorderSurface(surface: Surface?) = onGl {
        if (recSurf != EGL14.EGL_NO_SURFACE) { cur(pbuf); EGL14.eglDestroySurface(dpy, recSurf); recSurf = EGL14.EGL_NO_SURFACE }
        if (surface != null) {
            recSurf = EGL14.eglCreateWindowSurface(dpy, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
            cur(recSurf); EGL14.eglSwapInterval(dpy, 0)
        }
    }

    /** Gọi sau khi đã đóng camera cũ. Trả về Surface để đưa vào session camera. */
    fun prepareCamera(camW: Int, camH: Int, outWidth: Int, outHeight: Int, sensorOrientation: Int, isFront: Boolean, aspect: Aspect): Surface = onGl {
        rawW = camW; rawH = camH; sensor = sensorOrientation; front = isFront
        ow = aspect.w.toFloat(); oh = aspect.h.toFloat()
        cur(pbuf)
        ensureTargets(outWidth, outHeight)
        kSmooth = 0f; stmLogged = false; stmInfo = ""
        st?.release(); camSurface?.release()
        val t = SurfaceTexture(camTex)
        t.setDefaultBufferSize(camW, camH)
        t.setOnFrameAvailableListener({ drawFrame(true) }, h)
        st = t
        Surface(t).also { camSurface = it }
    }

    /** Đóng băng khung cuối (nếu có) trước khi đổi camera/chế độ. */
    fun beginSwitch() = onGl {
        if (!hasFrame || outW == 0) return@onGl
        cur(pbuf)
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, frzFbo)
        GLES30.glViewport(0, 0, frzW, frzH)
        passFinal(1f, sceneTex)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, frzTex)
        GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
        holding = true; awaiting = false
        h.removeCallbacks(ticker); h.post(ticker)
    }

    /** Camera mới đã bắt đầu stream: khung đầu tiên sẽ kích hoạt cross-fade. */
    fun endSwitch() = onGl { if (holding) awaiting = true }

    val streaming get() = hasFrame

    fun release() {
        onGl {
            h.removeCallbacksAndMessages(null)
            st?.release(); camSurface?.release()
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroyContext(dpy, ctx); EGL14.eglTerminate(dpy)
        }
        thread.quitSafely()
    }

    private val ticker = object : Runnable {
        override fun run() {
            if (holding) { present(SystemClock.elapsedRealtimeNanos()); h.postDelayed(this, 33) }
        }
    }

    // ------------------------------------------------------------ vẽ
    private fun drawFrame(newFrame: Boolean) {
        val t = st ?: return
        cur(pbuf)
        try { t.updateTexImage() } catch (e: Exception) { return }
        t.getTransformMatrix(stm); lastTs = t.timestamp
        if (!stmLogged) { stmLogged = true; stmInfo = String.format("stm %.2f %.2f %.2f %.2f", stm[0], stm[1], stm[4], stm[5]) }
        if (awaiting) { awaiting = false; holding = false; fadeStart = SystemClock.uptimeMillis() }
        if (holding || outW == 0) return
        sceneParams()
        passScene()
        if (s.dehaze) passTrans()
        hasFrame = true
        present(if (lastTs > 0) lastTs else SystemClock.elapsedRealtimeNanos())
    }

    private fun sceneParams() {
        val th0 = horizon.rollCw
        smoothRoll = Geo.wrap(smoothRoll + Geo.wrap(th0 - smoothRoll) * 0.4f)
        val psi = Geo.psiFor(s, smoothRoll, front)
        val swap = sensor % 180 == 90
        val aw = (if (swap) rawH else rawW).toFloat(); val ah = (if (swap) rawW else rawH).toFloat()
        val stabOn = s.stabilize && stab.airlight >= 0f
        val margin = if (stabOn) 0.94f else 1f
        val extra = if (stabOn) 0.035f else 0f
        val k = if (s.horizon == HorizonMode.FULL360) {
            val key = "$aw $ah $ow $oh $margin"
            if (key != k360Key) { k360Key = key; k360 = Geo.fitK360(aw, ah, ow, oh, margin) }
            k360
        } else min(Geo.fitK(psi + extra, aw, ah, ow, oh, margin), Geo.fitK(psi - extra, aw, ah, ow, oh, margin))
        kSmooth = if (kSmooth == 0f || k < kSmooth) k else kSmooth + (k - kSmooth) * 0.1f
        val c = if (stabOn) stab.corr else ShiTomasiStabilizer.Corr(0f, 0f, 0f)
        val tot = psi + c.delta
        uTot = tot; uK = kSmooth; uAw = aw; uAh = ah; uCorr = c
    }
    private var uTot = 0f; private var uK = 1f; private var uAw = 1f; private var uAh = 1f
    private var uCorr = ShiTomasiStabilizer.Corr(0f, 0f, 0f)

    private fun drawQuad() {
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        enableAttr()
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
    }
    private fun enableAttr() {
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, 0)
    }

    private fun passScene() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, sceneFbo)
        GLES30.glViewport(0, 0, outW, outH)
        val p = progScene; GLES30.glUseProgram(p.id)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, camTex)
        GLES30.glUniform1i(p.u("uCam"), 0)
        GLES30.glUniformMatrix4fv(p.u("uSTM"), 1, false, stm, 0)
        GLES30.glUniform2f(p.u("uUnit"), ow * uK, oh * uK)
        val c = cos(uTot); val sn = sin(uTot)
        GLES30.glUniformMatrix2fv(p.u("uRot"), 1, false, floatArrayOf(c, sn, -sn, c), 0)
        GLES30.glUniform2f(p.u("uTrans"), uCorr.ux, uCorr.uy)
        GLES30.glUniform1f(p.u("uMirror"), if (front) -1f else 1f)
        val a = -Math.toRadians(sensor.toDouble()).toFloat()
        GLES30.glUniformMatrix2fv(p.u("uRawFromA"), 1, false, floatArrayOf(cos(a), sin(a), -sin(a), cos(a)), 0)
        GLES30.glUniform2f(p.u("uRaw"), rawW.toFloat(), rawH.toFloat())
        drawQuad()
    }

    private fun air() = stab.airlight.coerceIn(0.6f, 0.98f)

    private fun passTrans() {
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, tFbo)
        GLES30.glViewport(0, 0, tW, tH)
        val p = progT; GLES30.glUseProgram(p.id)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneTex)
        GLES30.glUniform1i(p.u("uScene"), 0)
        val a = air(); GLES30.glUniform3f(p.u("uA"), a, a, a)
        GLES30.glUniform1f(p.u("uOmega"), 0.95f * s.dehazeStrength)
        GLES30.glUniform1f(p.u("uSpacing"), 0.006f)
        drawQuad()
    }

    private fun passFinal(fade: Float, freezeSrc: Int) {
        val p = progFinal; GLES30.glUseProgram(p.id)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, sceneTex)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tTex)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2); GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, freezeSrc)
        GLES30.glUniform1i(p.u("uScene"), 0); GLES30.glUniform1i(p.u("uT"), 1); GLES30.glUniform1i(p.u("uFreeze"), 2)
        GLES30.glUniform1f(p.u("uDehaze"), if (s.dehaze) 1f else 0f)
        val a = air(); GLES30.glUniform3f(p.u("uA"), a, a, a)
        GLES30.glUniform1f(p.u("uT0"), 0.15f)
        GLES30.glUniform2f(p.u("uTT"), 1f / tW, 1f / tH)
        GLES30.glUniform1f(p.u("uFade"), fade)
        GLES30.glUniform1i(p.u("uLog"), s.log.ordinal)
        drawQuad()
    }

    private fun fade(): Float {
        if (holding) return 0f
        if (fadeStart == 0L) return 1f
        val p = ((SystemClock.uptimeMillis() - fadeStart) / 350f).coerceIn(0f, 1f)
        if (p >= 1f) fadeStart = 0L
        return p * p * (3 - 2 * p)
    }

    private fun present(tsIn: Long) {
        val f = fade()
        var ts = tsIn
        if (ts <= lastPresented) ts = lastPresented + 1
        lastPresented = ts
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        if (recSurf != EGL14.EGL_NO_SURFACE) {
            cur(recSurf)
            GLES30.glViewport(0, 0, outW, outH)
            passFinal(f, frzTex)
            EGLExt.eglPresentationTimeANDROID(dpy, recSurf, ts)
            EGL14.eglSwapBuffers(dpy, recSurf)
        }
        if (prevSurf != EGL14.EGL_NO_SURFACE && prevW > 0) {
            cur(prevSurf)
            GLES30.glViewport(0, 0, prevW, prevH)
            GLES30.glClearColor(0f, 0f, 0f, 1f); GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val sc = min(prevW / outW.toFloat(), prevH / outH.toFloat())
            val vw = (outW * sc).toInt(); val vh = (outH * sc).toInt()
            GLES30.glViewport((prevW - vw) / 2, (prevH - vh) / 2, vw, vh)
            passFinal(f, frzTex)
            EGL14.eglSwapBuffers(dpy, prevSurf)
        }
        cur(pbuf)
    }
}
