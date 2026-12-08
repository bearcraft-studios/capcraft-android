package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.TextureView
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

/**
 * Dedicated OpenGL ES 2.0 preview controller attached to a [TextureView].
 * Tuned for entry-level devices (max 3 concurrent hardware decoders and 720px texture cap)
 * while delegating compositing to [GpuSceneRenderer].
 */
internal class GpuPreviewRenderer(
    private val onFrameCaptured: (Bitmap) -> Unit,
) : TextureView.SurfaceTextureListener {

    private data class RenderRequest(
        val doc: JSONObject,
        val timeUs: Long,
        val motion: Motion,
        val captureStill: Boolean,
    )

    private val thread = HandlerThread("CapCraftGL").apply { start() }
    private val handler = Handler(thread.looper)

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE

    private var surfaceW = 0
    private var surfaceH = 0
    private var glReady = false

    private val scene = GpuSceneRenderer(
        maxDecoders = AutoAdaptiveGovernor.budgets().maxPreviewDecoders,
        maxImageDimCap = AutoAdaptiveGovernor.budgets().maxPreviewImageDim,
        exactMode = false,
    )

    @Volatile private var pending: RenderRequest? = null
    @Volatile private var drawScheduled = false
    @Volatile private var released = false
    private var captureBuf: ByteBuffer? = null

    @Volatile private var playingDoc: JSONObject? = null
    @Volatile private var playingFpsNum: Long = 30L
    @Volatile private var playingFpsDen: Long = 1L
    private var lastPlayedFrame: Long = -1L
    private val playTickRunnable = Runnable { runPlaybackTick() }

    fun requestRender(doc: JSONObject, timeUs: Long, motion: Motion, captureStill: Boolean = false) {
        if (released) return
        pending = RenderRequest(doc, timeUs, motion, captureStill)
        if (!drawScheduled) {
            drawScheduled = true
            handler.post { drainAndDraw() }
        }
    }

    fun startPlaybackLoop(doc: JSONObject, fpsNum: Long, fpsDen: Long) {
        if (released) return
        val safeNum = fpsNum.coerceAtLeast(1L)
        val safeDen = fpsDen.coerceAtLeast(1L)
        val rawFps = safeNum.toDouble() / safeDen.toDouble()
        val capFps = AutoAdaptiveGovernor.budgets().previewFpsCap.toLong().coerceIn(24L, 60L)
        val (num, den) = if (rawFps > capFps + 0.5) capFps to 1L else safeNum to safeDen
        handler.post {
            handler.removeCallbacks(playTickRunnable)
            playingDoc = doc
            playingFpsNum = num
            playingFpsDen = den
            lastPlayedFrame = -1L
            handler.post(playTickRunnable)
        }
    }

    fun stopPlaybackLoop() {
        playingDoc = null
        handler.post {
            handler.removeCallbacks(playTickRunnable)
            lastPlayedFrame = -1L
        }
    }

    private fun runPlaybackTick() {
        val doc = playingDoc
        if (released || doc == null || !PlaybackEngine.isPlaying()) return
        if (!glReady || surfaceW <= 0 || surfaceH <= 0) {
            handler.postDelayed(playTickRunnable, 16L)
            return
        }

        val num = playingFpsNum
        val den = playingFpsDen
        val posUs = PlaybackEngine.currentPositionUs()
        val frame = posUs * num / (den * 1_000_000L)
        if (frame != lastPlayedFrame) {
            lastPlayedFrame = frame
            val targetUs = (4 * frame + 1) * den * 1_000_000L / (4 * num)
            if (EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                val t0 = SystemClock.uptimeMillis()
                scene.renderFrame(doc, targetUs, surfaceW, surfaceH, Motion.PLAYING)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                val elapsedMs = SystemClock.uptimeMillis() - t0
                PerfLog.recordPreviewFrame(elapsedMs, Motion.PLAYING, surfaceW, surfaceH)
                AutoAdaptiveGovernor.recordFrameTime(elapsedMs, Motion.PLAYING, scene.lastActiveLayerCount)
                if (frame % 60L == 0L) AutoAdaptiveGovernor.refreshThermalStatus()
            } else {
                PerfLog.w("Preview", "eglMakeCurrent failed during playback tick")
            }
        }

        if (!released && playingDoc != null && PlaybackEngine.isPlaying()) {
            val nextFrameStartUs = (frame + 1) * den * 1_000_000L / num
            val nowUs = PlaybackEngine.currentPositionUs()
            val waitMs = ((nextFrameStartUs - nowUs) / 1000L).coerceIn(0L, 12L)
            if (waitMs <= 1L) {
                handler.post(playTickRunnable)
            } else {
                handler.postDelayed(playTickRunnable, waitMs)
            }
        }
    }

    fun releaseAll() {
        if (released) return
        released = true
        playingDoc = null
        val latch = CountDownLatch(1)
        handler.post {
            cleanupGl()
            latch.countDown()
        }
        runCatching { latch.await(400, TimeUnit.MILLISECONDS) }
        thread.quitSafely()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        handler.post {
            surfaceW = max(2, width)
            surfaceH = max(2, height)
            initEgl(surface)
            if (glReady && pending != null) {
                drainAndDraw()
            }
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        handler.post {
            surfaceW = max(2, width)
            surfaceH = max(2, height)
            if (glReady && pending != null) {
                drainAndDraw()
            }
        }
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        val latch = CountDownLatch(1)
        handler.post {
            cleanupGl()
            latch.countDown()
        }
        runCatching { latch.await(400, TimeUnit.MILLISECONDS) }
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    private fun initEgl(surface: SurfaceTexture) {
        cleanupGl()
        try {
            val disp = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (disp == EGL14.EGL_NO_DISPLAY) return
            val ver = IntArray(2)
            if (!EGL14.eglInitialize(disp, ver, 0, ver, 1)) return

            val es3Bit = 0x0040 // EGLExt.EGL_OPENGL_ES3_BIT_KHR
            val attribs3 = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, es3Bit,
                EGL14.EGL_NONE,
            )
            val attribs2 = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val num = IntArray(1)
            var tryEs3 = EGL14.eglChooseConfig(disp, attribs3, 0, configs, 0, 1, num, 0) && num[0] > 0 && configs[0] != null
            if (!tryEs3) {
                if (!EGL14.eglChooseConfig(disp, attribs2, 0, configs, 0, 1, num, 0) || num[0] <= 0) return
            }
            var cfg = configs[0] ?: return

            var ctx = if (tryEs3) {
                EGL14.eglCreateContext(
                    disp, cfg, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0,
                )
            } else {
                EGL14.EGL_NO_CONTEXT
            }
            if (ctx == EGL14.EGL_NO_CONTEXT) {
                tryEs3 = false
                if (!EGL14.eglChooseConfig(disp, attribs2, 0, configs, 0, 1, num, 0) || num[0] <= 0) return
                cfg = configs[0] ?: return
                ctx = EGL14.eglCreateContext(
                    disp, cfg, EGL14.EGL_NO_CONTEXT,
                    intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
                )
            }
            if (ctx == EGL14.EGL_NO_CONTEXT) return

            val surf = EGL14.eglCreateWindowSurface(disp, cfg, surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (surf == EGL14.EGL_NO_SURFACE) {
                EGL14.eglDestroyContext(disp, ctx)
                return
            }
            if (!EGL14.eglMakeCurrent(disp, surf, surf, ctx)) {
                EGL14.eglDestroySurface(disp, surf)
                EGL14.eglDestroyContext(disp, ctx)
                return
            }

            eglDisplay = disp
            eglContext = ctx
            eglSurface = surf
            val vendor = GLES20.glGetString(GLES20.GL_VENDOR)
            val rendererStr = GLES20.glGetString(GLES20.GL_RENDERER)
            val versionStr = GLES20.glGetString(GLES20.GL_VERSION)
            val maxTex = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, maxTex, 0)
            val es3Active = tryEs3 && (versionStr?.contains("ES 3", ignoreCase = true) == true)
            scene.initGl(es3Supported = es3Active)
            PerfLog.setGlInfo(vendor, rendererStr, versionStr)
            AutoAdaptiveGovernor.updateGpuInfo(vendor, rendererStr, versionStr, maxTex[0])
            PerfLog.i("Preview", "surface ready ${surfaceW}x${surfaceH} es3=$es3Active ($versionStr)")
            glReady = true
        } catch (t: Throwable) {
            PerfLog.w("Preview", "initEgl failed", t)
            cleanupGl()
        }
    }

    private fun cleanupGl() {
        glReady = false
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            runCatching {
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                }
                scene.releaseGl()
            }
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    private fun drainAndDraw() {
        drawScheduled = false
        if (released || !glReady) return
        val req = pending ?: return
        pending = null
        if (surfaceW <= 0 || surfaceH <= 0) return
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) return

        val t0 = SystemClock.uptimeMillis()
        scene.renderFrame(req.doc, req.timeUs, surfaceW, surfaceH, req.motion)
        EGL14.eglSwapBuffers(eglDisplay, eglSurface)
        val elapsedMs = SystemClock.uptimeMillis() - t0
        PerfLog.recordPreviewFrame(elapsedMs, req.motion, surfaceW, surfaceH)
        AutoAdaptiveGovernor.recordFrameTime(elapsedMs, req.motion, scene.lastActiveLayerCount)

        if (req.motion == Motion.STILL && req.captureStill && !released) {
            captureFrame()
        }

        if (pending != null && !drawScheduled && !released) {
            drawScheduled = true
            handler.post { drainAndDraw() }
        }
    }

    private fun captureFrame() {
        val w = surfaceW
        val h = surfaceH
        if (w <= 1 || h <= 1) return
        val needBytes = w * h * 4
        val buf = captureBuf?.takeIf { it.capacity() == needBytes }
            ?: ByteBuffer.allocateDirect(needBytes).order(ByteOrder.LITTLE_ENDIAN).also { captureBuf = it }
        buf.clear()
        GLES20.glReadPixels(0, 0, w, h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        buf.rewind()
        val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        raw.copyPixelsFromBuffer(buf)
        val flip = Matrix().apply { postScale(1f, -1f, w * 0.5f, h * 0.5f) }
        val upright = Bitmap.createBitmap(raw, 0, 0, w, h, flip, false)
        if (upright !== raw) raw.recycle()
        onFrameCaptured(upright)
    }
}
