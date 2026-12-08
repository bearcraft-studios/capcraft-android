package io.github.artcraftandroid.capcraft.core

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Generates lightweight 540p @ 30fps hardware-encoded preview proxies in the background
 * for heavy videos (e.g. 1080p50/60 or >1080p) so entry-level SoCs play & scrub smoothly
 * while [ExportEngine] always reads the full-resolution original source file.
 */
internal object ProxyManager {
    private data class ProxyRequest(
        val path: String,
        val width: Int,
        val height: Int,
        val fps: Int,
    )

    private val queue = LinkedBlockingQueue<ProxyRequest>()
    private val inFlightOrDone = ConcurrentHashMap.newKeySet<String>()
    private val readyMap = ConcurrentHashMap<String, String>()
    private val failedPaths = ConcurrentHashMap.newKeySet<String>()

    private val cbThread = HandlerThread("CapCraftProxyTexCb").apply { start() }
    private val cbHandler = Handler(cbThread.looper)

    @Volatile private var workerStarted = false
    @Volatile private var lastInteractionMs = 0L

    fun notifyUserActivity() {
        lastInteractionMs = SystemClock.uptimeMillis()
    }

    fun shouldProxy(width: Int, height: Int, fps: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val thresholdFps = AutoAdaptiveGovernor.budgets().proxy.heavyFpsThreshold
        val pixels = width.toLong() * height.toLong()
        return (pixels >= 1920L * 1080L && fps >= thresholdFps) || pixels > 1920L * 1080L
    }

    /**
     * Returns the proxy path if a ready 540p30 proxy exists for [sourcePath], otherwise returns
     * [sourcePath] as-is so playback is never blocked.
     */
    fun resolveForPreview(sourcePath: String): String {
        readyMap[sourcePath]?.let { cached ->
            if (File(cached).exists()) return cached
            readyMap.remove(sourcePath)
        }
        val target = proxyFileFor(sourcePath) ?: return sourcePath
        if (target.exists() && target.length() > 1024L) {
            readyMap[sourcePath] = target.absolutePath
            return target.absolutePath
        }
        return sourcePath
    }

    fun enqueueIfHeavy(path: String, width: Int, height: Int, fps: Int) {
        if (PlaybackEngine.isPlaying() || ExportEngine.isRunning()) return
        if (AutoAdaptiveGovernor.shouldPauseBackgroundWorkers()) return
        if (!shouldProxy(width, height, fps)) return
        if (path in failedPaths) return
        val target = proxyFileFor(path) ?: return
        if (target.exists() && target.length() > 1024L) {
            readyMap[path] = target.absolutePath
            return
        }
        if (path.contains("${File.separator}proxies${File.separator}")) return
        if (!inFlightOrDone.add(path)) return
        ensureWorker()
        PerfLog.i("Proxy", "queued '${path.substringAfterLast('/')}' (${width}x${height}@${fps}fps)")
        queue.offer(ProxyRequest(path, width, height, fps))
    }

    private fun ensureWorker() {
        if (workerStarted) return
        synchronized(this) {
            if (workerStarted) return
            workerStarted = true
            thread(start = true, isDaemon = true, name = "CapCraftProxyWorker") {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                while (true) {
                    val req = try {
                        queue.take()
                    } catch (_: InterruptedException) {
                        continue
                    }
                    val target = proxyFileFor(req.path) ?: continue
                    if (target.exists() && target.length() > 1024L) {
                        readyMap[req.path] = target.absolutePath
                        continue
                    }
                    val ok = buildProxy(req, target)
                    if (!ok && (ExportEngine.isRunning() || PlaybackEngine.isPlaying() || AutoAdaptiveGovernor.shouldPauseBackgroundWorkers())) {
                        // Interrupted because user started playing/exporting or device thermal throttled; allow re-queueing once idle
                        inFlightOrDone.remove(req.path)
                        Thread.sleep(1000L)
                    }
                }
            }
        }
    }

    private fun proxyFileFor(sourcePath: String): File? {
        if (!EngineEnv.initialized) return null
        val src = File(sourcePath)
        if (!src.exists()) return null
        val dir = File(EngineEnv.cacheDir, "proxies").apply { mkdirs() }
        val shortSide = AutoAdaptiveGovernor.budgets().proxy.targetShortSide
        val sig = "$sourcePath|${src.length()}|${src.lastModified()}|${shortSide}p"
        val digest = MessageDigest.getInstance("SHA-1").digest(sig.toByteArray())
        val hex = digest.joinToString("") { "%02x".format(it) }.take(20)
        return File(dir, "proxy-$hex.mp4")
    }

    private fun buildProxy(req: ProxyRequest, outFile: File): Boolean {
        val tmpFile = File(outFile.parentFile, "${outFile.name}.tmp.mp4")
        tmpFile.delete()

        val tStart = SystemClock.uptimeMillis()
        var extractor: MediaExtractor? = null
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var decSurface: Surface? = null
        var surfaceTexture: SurfaceTexture? = null
        var encSurface: Surface? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var prog: GpuShaders.Program? = null
        var oesTexId = 0

        try {
            // Wait until user is idle/paused and thermals are safe before claiming hardware codecs
            if (PlaybackEngine.isPlaying() || ExportEngine.isRunning() || AutoAdaptiveGovernor.shouldPauseBackgroundWorkers()) {
                return false
            }
            Thread.sleep(1500L)
            if (PlaybackEngine.isPlaying() ||
                ExportEngine.isRunning() ||
                AutoAdaptiveGovernor.shouldPauseBackgroundWorkers() ||
                SystemClock.uptimeMillis() - lastInteractionMs < 1200L
            ) {
                return false
            }

            val ext = MediaExtractor()
            ext.setDataSource(req.path)
            extractor = ext
            var track = -1
            var inFmt: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    track = i
                    inFmt = fmt
                    break
                }
            }
            if (track < 0 || inFmt == null) {
                failedPaths.add(req.path)
                return false
            }
            ext.selectTrack(track)

            val rawW = inFmt.getInteger(MediaFormat.KEY_WIDTH)
            val rawH = inFmt.getInteger(MediaFormat.KEY_HEIGHT)
            val rot = if (inFmt.containsKey(MediaFormat.KEY_ROTATION)) inFmt.getInteger(MediaFormat.KEY_ROTATION) else 0
            val orientedW = if (rot == 90 || rot == 270) rawH else rawW
            val orientedH = if (rot == 90 || rot == 270) rawW else rawH

            val proxy = AutoAdaptiveGovernor.budgets().proxy
            val shortSide = min(orientedW, orientedH).coerceAtLeast(2)
            val longSide = max(orientedW, orientedH).coerceAtLeast(2)
            val scale = min(proxy.targetShortSide.toDouble() / shortSide, proxy.targetLongSide.toDouble() / longSide).coerceAtMost(1.0)
            val outW = ((orientedW * scale).roundToInt().coerceAtLeast(2) / 2) * 2
            val outH = ((orientedH * scale).roundToInt().coerceAtLeast(2) / 2) * 2
            val targetFps = proxy.targetFps
            val targetBitrate = proxy.bitrateBps
            val stepUs = 1_000_000L / targetFps

            val encFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, targetBitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val eSurf = enc.createInputSurface()
            encSurface = eSurf
            enc.start()
            encoder = enc

            // Init EGL onto encoder surface
            val disp = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(disp != EGL14.EGL_NO_DISPLAY)
            val ver = IntArray(2)
            check(EGL14.eglInitialize(disp, ver, 0, ver, 1))
            eglDisplay = disp
            val cfg = chooseRecordableConfig(disp) ?: error("No proxy EGLConfig")
            val ctx = EGL14.eglCreateContext(disp, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            check(ctx != EGL14.EGL_NO_CONTEXT)
            eglContext = ctx
            val glSurf = EGL14.eglCreateWindowSurface(disp, cfg, eSurf, intArrayOf(EGL14.EGL_NONE), 0)
            check(glSurf != EGL14.EGL_NO_SURFACE)
            eglSurface = glSurf
            check(EGL14.eglMakeCurrent(disp, glSurf, glSurf, ctx))

            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            oesTexId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            val frameLock = Object()
            var frameReady = false
            val st = SurfaceTexture(oesTexId)
            st.setOnFrameAvailableListener({
                synchronized(frameLock) {
                    frameReady = true
                    frameLock.notifyAll()
                }
            }, cbHandler)
            surfaceTexture = st
            val dSurf = Surface(st)
            decSurface = dSurf

            val dec = MediaCodec.createDecoderByType(inFmt.getString(MediaFormat.KEY_MIME)!!)
            dec.configure(inFmt, dSurf, null, 0)
            dec.start()
            decoder = dec

            val p = GpuShaders.Program(external = true, es3Requested = false)
            prog = p
            val (posBuf, uvBuf) = GpuShaders.createQuadBuffers()
            val projMatrix = FloatArray(16)
            val modelMatrix = FloatArray(16)
            val mvpMatrix = FloatArray(16)
            val texMatrix = FloatArray(16)
            val identity4 = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
            val zero4 = floatArrayOf(0f, 0f, 0f, 0f)
            val fullCrop = floatArrayOf(0f, 1f, 1f, 0f)
            Matrix.orthoM(projMatrix, 0, 0f, outW.toFloat(), outH.toFloat(), 0f, -1f, 1f)
            Matrix.setIdentityM(modelMatrix, 0)
            Matrix.translateM(modelMatrix, 0, outW * 0.5f, outH * 0.5f, 0f)
            Matrix.scaleM(modelMatrix, 0, outW.toFloat(), outH.toFloat(), 1f)
            Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, modelMatrix, 0)

            val mx = MediaMuxer(tmpFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = mx
            var vTrack = -1
            var muxerStarted = false

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var inDone = false
            var decOutDone = false
            var encOutDone = false
            var nextEmitUs = Long.MIN_VALUE
            var encodedFrames = 0
            var emptyPolls = 0

            fun drainEncoder(eos: Boolean) {
                if (eos) enc.signalEndOfInputStream()
                while (!encOutDone) {
                    val idx = enc.dequeueOutputBuffer(encInfo, if (eos) 10_000L else 0L)
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (vTrack < 0) {
                            vTrack = mx.addTrack(enc.outputFormat)
                            mx.start()
                            muxerStarted = true
                        }
                    } else if (idx >= 0) {
                        val ob = enc.getOutputBuffer(idx)
                        if (ob != null && encInfo.size > 0 && (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                            ob.position(encInfo.offset)
                            ob.limit(encInfo.offset + encInfo.size)
                            mx.writeSampleData(vTrack, ob, encInfo)
                        }
                        enc.releaseOutputBuffer(idx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encOutDone = true
                            break
                        }
                    } else if (!eos) {
                        break
                    }
                }
            }

            while (!decOutDone) {
                if (ExportEngine.isRunning() || PlaybackEngine.isPlaying() || AutoAdaptiveGovernor.shouldPauseBackgroundWorkers()) {
                    PerfLog.i("Proxy", "yielded '${req.path.substringAfterLast('/')}' (${encodedFrames}f encoded so far)")
                    tmpFile.delete()
                    return false
                }

                while (!inDone) {
                    val inIdx = dec.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    val buf = dec.getInputBuffer(inIdx)
                    val sz = if (buf != null) ext.readSampleData(buf, 0) else -1
                    if (sz < 0) {
                        dec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inDone = true
                    } else {
                        dec.queueInputBuffer(inIdx, 0, sz, ext.sampleTime, 0)
                        ext.advance()
                    }
                }

                val outIdx = dec.dequeueOutputBuffer(decInfo, 5_000L)
                if (outIdx >= 0) {
                    emptyPolls = 0
                    val eos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    val pts = decInfo.presentationTimeUs
                    val keep = decInfo.size > 0 && (nextEmitUs == Long.MIN_VALUE || pts >= nextEmitUs - 4_000L)
                    if (keep) {
                        synchronized(frameLock) { frameReady = false }
                    }
                    dec.releaseOutputBuffer(outIdx, keep)
                    if (keep) {
                        nextEmitUs = if (nextEmitUs == Long.MIN_VALUE) pts + stepUs else max(nextEmitUs + stepUs, pts + stepUs / 2)
                        val arrived = synchronized(frameLock) {
                            if (!frameReady) runCatching { frameLock.wait(80L) }
                            val r = frameReady
                            frameReady = false
                            r
                        }
                        if (arrived) {
                            st.updateTexImage()
                            st.getTransformMatrix(texMatrix)
                            GLES20.glViewport(0, 0, outW, outH)
                            GLES20.glClearColor(0f, 0f, 0f, 1f)
                            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                            GLES20.glDisable(GLES20.GL_BLEND)
                            GLES20.glUseProgram(p.id)
                            GLES20.glUniformMatrix4fv(p.uMvpMatrix, 1, false, mvpMatrix, 0)
                            GLES20.glUniformMatrix4fv(p.uTexMatrix, 1, false, texMatrix, 0)
                            GLES20.glUniform4fv(p.uCropRect, 1, fullCrop, 0)
                            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                            GLES20.glUniform1i(p.uTexture, 0)
                            GLES20.glUniform1i(p.uLutTex, 1)
                            GLES20.glUniform1i(p.uBackdropTex, 2)
                            GLES20.glUniform1f(p.uOpacity, 1f)
                            GLES20.glUniform1f(p.uWipeProg, 1.1f)
                            GLES20.glUniform1i(p.uHasColorMatrix, 0)
                            GLES20.glUniformMatrix4fv(p.uColorMatrix, 1, false, identity4, 0)
                            GLES20.glUniform4fv(p.uColorOffset, 1, zero4, 0)
                            GLES20.glUniform1f(p.uLutMix, 0f)
                            GLES20.glUniform1f(p.uLutSize, 2f)
                            GLES20.glUniform1i(p.uMaskShape, -1)
                            GLES20.glUniform4fv(p.uMaskRect, 1, zero4, 0)
                            GLES20.glUniform4fv(p.uMaskExtra, 1, zero4, 0)
                            GLES20.glUniform1i(p.uKeyMode, 0)
                            GLES20.glUniform4fv(p.uKeyColor, 1, zero4, 0)
                            GLES20.glUniform4fv(p.uKeyParams, 1, zero4, 0)
                            GLES20.glUniform1i(p.uEffectMode, 0)
                            GLES20.glUniform1f(p.uEffectAmount, 0f)
                            GLES20.glUniform2f(p.uEffectDir, 1f, 0f)
                            GLES20.glUniform4fv(p.uEffectParams, 1, zero4, 0)
                            GLES20.glUniform1f(p.uTimeSec, 0f)
                            GLES20.glUniform1i(p.uBlendMode, 0)
                            GLES20.glUniform2f(p.uTexelSize, 1f / outW, 1f / outH)
                            GLES20.glUniform4fv(p.uTintColor, 1, zero4, 0)
                            GLES20.glUniform4fv(p.uFlashColor, 1, zero4, 0)
                            posBuf.position(0)
                            uvBuf.position(0)
                            GLES20.glEnableVertexAttribArray(p.aPos)
                            GLES20.glVertexAttribPointer(p.aPos, 2, GLES20.GL_FLOAT, false, 0, posBuf)
                            GLES20.glEnableVertexAttribArray(p.aTexCoord)
                            GLES20.glVertexAttribPointer(p.aTexCoord, 2, GLES20.GL_FLOAT, false, 0, uvBuf)
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                            GLES20.glDisableVertexAttribArray(p.aPos)
                            GLES20.glDisableVertexAttribArray(p.aTexCoord)
                            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, pts * 1000L)
                            EGL14.eglSwapBuffers(eglDisplay, eglSurface)
                            encodedFrames++
                        }
                    }
                    drainEncoder(false)
                    if (eos) decOutDone = true
                } else if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (++emptyPolls > 600) break
                }
            }

            drainEncoder(true)
            if (muxerStarted) mx.stop()
            muxer.release()
            muxer = null

            if (encodedFrames > 0 && tmpFile.exists() && tmpFile.length() > 1024L) {
                if (outFile.exists()) outFile.delete()
                if (tmpFile.renameTo(outFile)) {
                    readyMap[req.path] = outFile.absolutePath
                    val ms = SystemClock.uptimeMillis() - tStart
                    PerfLog.i("Proxy", "ready '${req.path.substringAfterLast('/')}' -> ${outW}x${outH}@30fps ($encodedFrames frames in ${ms}ms)")
                    return true
                }
            }
            tmpFile.delete()
            failedPaths.add(req.path)
            return false
        } catch (t: Throwable) {
            PerfLog.w("Proxy", "failed '${req.path.substringAfterLast('/')}'", t)
            tmpFile.delete()
            failedPaths.add(req.path)
            return false
        } finally {
            runCatching { prog?.release() }
            if (oesTexId != 0 && eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
            }
            runCatching { decoder?.stop(); decoder?.release() }
            runCatching { decSurface?.release() }
            runCatching { surfaceTexture?.release() }
            runCatching { encoder?.stop(); encoder?.release() }
            runCatching { encSurface?.release() }
            runCatching { extractor?.release() }
            runCatching { muxer?.release() }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
                    if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
                    EGL14.eglTerminate(eglDisplay)
                }
            }
        }
    }

    private fun chooseRecordableConfig(disp: EGLDisplay): EGLConfig? {
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (EGL14.eglChooseConfig(disp, attribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            return configs[0]
        }
        return null
    }
}
