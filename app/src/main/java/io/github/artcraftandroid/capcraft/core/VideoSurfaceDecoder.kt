package io.github.artcraftandroid.capcraft.core

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import kotlin.concurrent.thread

/**
 * Hardware-accelerated video decoder backed by [MediaExtractor] + [MediaCodec] targeting a
 * [SurfaceTexture] bound to a `GL_TEXTURE_EXTERNAL_OES` texture.
 *
 * During playback (`isPlaying && !exactMode && !scrubFast`), runs an asynchronous background
 * decode pump so [MediaCodec] feeding/draining executes in parallel with OpenGL rendering and
 * `eglSwapBuffers`, decimating 60fps streams to ~30fps at codec output with zero GL stalls.
 * For still, scrubbing, and export (`exactMode`) paths, runs synchronously for exact frame accuracy.
 */
internal class VideoSurfaceDecoder(val path: String) {
    companion object {
        private val callbackThread = HandlerThread("CapCraftTexCb").apply { start() }
        private val callbackHandler = Handler(callbackThread.looper)
    }

    var oesTexId: Int = 0
        private set
    private var surfaceTexture: SurfaceTexture? = null
    private var surface: Surface? = null
    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var inputDone: Boolean = false
    private var outputDone: Boolean = false

    @Volatile private var currentPtsUs: Long = Long.MIN_VALUE
    @Volatile private var decoderPtsUs: Long = Long.MIN_VALUE
    @Volatile private var lastFedSyncUs: Long = Long.MIN_VALUE
    @Volatile private var lastRenderedPtsUs: Long = Long.MIN_VALUE
    @Volatile private var lastRenderedWallMs: Long = 0L
    @Volatile private var hasValidFrame: Boolean = false
    @Volatile private var consecutiveErrors: Int = 0

    private val frameLock = Object()
    private var pendingTexCount: Int = 0

    private val pumpLock = Object()
    @Volatile private var pumpActive: Boolean = false
    @Volatile private var pumpNeedsReinit: Boolean = false
    @Volatile private var desiredTargetUs: Long = 0L
    @Volatile private var lastPlayCallMs: Long = 0L
    private var pumpThread: Thread? = null

    val texMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    var durationUs: Long = 0L
        private set
    var videoWidth: Int = 0
        private set
    var videoHeight: Int = 0
        private set
    var videoFps: Int = 0
        private set

    private var effectivePath: String = path

    fun init(): Boolean {
        if (consecutiveErrors >= 3) return false
        if (codec != null && oesTexId != 0) return true
        return try {
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            oesTexId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

            val st = SurfaceTexture(oesTexId)
            st.setOnFrameAvailableListener({
                synchronized(frameLock) {
                    pendingTexCount++
                    frameLock.notifyAll()
                }
            }, callbackHandler)
            surfaceTexture = st
            surface = Surface(st)

            val ext = MediaExtractor()
            val src = Media3TranscodeFallback.cachedNormalizedPath(path) ?: effectivePath
            effectivePath = src
            ext.setDataSource(src)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    track = i
                    format = fmt
                    break
                }
            }
            if (track < 0 || format == null) {
                ext.release()
                release()
                consecutiveErrors++
                return false
            }
            ext.selectTrack(track)
            extractor = ext
            videoWidth = format.getInteger(MediaFormat.KEY_WIDTH)
            videoHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
            durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                format.setInteger(MediaFormat.KEY_PRIORITY, 0)
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, 120)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val fpsHint = if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                runCatching { format.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrElse {
                    runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }.getOrDefault(0)
                }
            } else 0
            videoFps = fpsHint
            val mc = MediaCodec.createDecoderByType(mime)
            mc.configure(format, surface, null, 0)
            mc.start()
            codec = mc
            inputDone = false
            outputDone = false
            currentPtsUs = Long.MIN_VALUE
            decoderPtsUs = Long.MIN_VALUE
            lastFedSyncUs = Long.MIN_VALUE
            lastRenderedPtsUs = Long.MIN_VALUE
            lastRenderedWallMs = 0L
            hasValidFrame = false
            consecutiveErrors = 0
            pumpNeedsReinit = false
            synchronized(frameLock) { pendingTexCount = 0 }
            val shortName = src.substringAfterLast('/')
            PerfLog.i("Decoder", "init OK '$shortName' ${videoWidth}x${videoHeight}@${fpsHint}fps mime=$mime codec=${mc.name} dur=${durationUs / 1000}ms")
            true
        } catch (t: Throwable) {
            PerfLog.w("Decoder", "init FAILED '${effectivePath.substringAfterLast('/')}'", t)
            release()
            if (effectivePath == path) {
                val fallback = Media3TranscodeFallback.normalizeToMp4(path)
                if (fallback != null && fallback != effectivePath) {
                    effectivePath = fallback
                    return init()
                }
            }
            consecutiveErrors++
            false
        }
    }

    fun updateFrame(
        targetUs: Long,
        scrubFast: Boolean,
        exactMode: Boolean = false,
        isPlaying: Boolean = false,
    ): Boolean {
        if (isPlaying && !exactMode && !scrubFast) {
            return updateFrameAsync(targetUs)
        }
        if (!pumpNeedsReinit && !stopPump()) {
            pumpNeedsReinit = true
        }
        if (pumpNeedsReinit) {
            pumpNeedsReinit = false
            PerfLog.w("Decoder", "reinitializing '${path.substringAfterLast('/')}' before sync")
            release()
        }
        val ok = updateFrameSync(targetUs, scrubFast, exactMode)
        if (ok) return true
        // Self-heal if the codec died or was reclaimed mid-session
        if (consecutiveErrors < 3) {
            PerfLog.w("Decoder", "reinitializing '${path.substringAfterLast('/')}' after error")
            release()
            if (init()) {
                return updateFrameSync(targetUs, scrubFast, exactMode)
            }
        }
        return false
    }

    private fun clampTarget(targetUs: Long): Long {
        return if (durationUs > 0L) {
            targetUs.coerceIn(0L, (durationUs - 1_000L).coerceAtLeast(0L))
        } else {
            targetUs.coerceAtLeast(0L)
        }
    }

    private fun updateFrameAsync(targetUs: Long): Boolean {
        if (pumpNeedsReinit) {
            pumpNeedsReinit = false
            stopPump()
            if (consecutiveErrors < 3) {
                PerfLog.w("Decoder", "reinitializing async '${path.substringAfterLast('/')}' after error")
                release()
            } else {
                return false
            }
        }
        if (!init()) return false
        val clampedTarget = clampTarget(targetUs)
        desiredTargetUs = clampedTarget
        lastPlayCallMs = SystemClock.uptimeMillis()

        startOrWakePump()

        if (!hasValidFrame) {
            val deadline = SystemClock.uptimeMillis() + 60L
            synchronized(frameLock) {
                while (pendingTexCount == 0 && pumpActive && !hasValidFrame) {
                    val rem = deadline - SystemClock.uptimeMillis()
                    if (rem <= 0L) break
                    runCatching { frameLock.wait(rem) }
                }
            }
        }

        consumePendingTex()
        return hasValidFrame
    }

    private fun startOrWakePump() {
        synchronized(pumpLock) {
            val alive = pumpThread?.isAlive == true
            if (pumpActive && alive) {
                pumpLock.notifyAll()
                return
            }
            if (alive) {
                // Old thread is winding down; wait briefly so it does not touch codec concurrently
                runCatching { pumpLock.wait(120L) }
            }
            pumpActive = true
            pumpThread = thread(
                start = true,
                isDaemon = true,
                name = "CapCraftDec-${path.substringAfterLast('/').take(12)}",
            ) {
                pumpLoop()
            }
        }
    }

    private fun stopPump(): Boolean {
        val t: Thread?
        synchronized(pumpLock) {
            if (!pumpActive && pumpThread == null) return true
            pumpActive = false
            t = pumpThread
            pumpLock.notifyAll()
        }
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(500L) }
            if (t.isAlive) {
                PerfLog.w("Decoder", "pump did not stop within 500ms for '${path.substringAfterLast('/')}'")
                return false
            }
        }
        synchronized(pumpLock) {
            if (pumpThread === t) pumpThread = null
        }
        return true
    }

    private fun pumpLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        val info = MediaCodec.BufferInfo()
        var lastSummaryMs = SystemClock.uptimeMillis()
        var lastFrameOutMs = lastSummaryMs
        var winDecoded = 0
        var winRendered = 0
        var winDropped = 0
        var winStepMs = 0L
        var winMaxStepMs = 0L

        try {
            while (pumpActive) {
                val now = SystemClock.uptimeMillis()
                if (now - lastPlayCallMs > 2000L) {
                    break
                }
                val mc = codec ?: break
                val ext = extractor ?: break
                val target = desiredTargetUs

                val lagUs = target - decoderPtsUs
                var needSeek = !hasValidFrame || target < decoderPtsUs - 50_000L
                if (!needSeek && lagUs > 6_000_000L) {
                    if (lastFedSyncUs == Long.MIN_VALUE || target - lastFedSyncUs > 1_200_000L) {
                        needSeek = true
                    }
                }

                if (needSeek) {
                    try {
                        ext.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                        val syncTime = ext.sampleTime
                        if (hasValidFrame && lagUs > 0L && syncTime in 0L..decoderPtsUs) {
                            needSeek = false
                        } else {
                            mc.flush()
                            inputDone = false
                            outputDone = false
                            currentPtsUs = Long.MIN_VALUE
                            decoderPtsUs = Long.MIN_VALUE
                            lastFedSyncUs = Long.MIN_VALUE
                            lastRenderedPtsUs = Long.MIN_VALUE
                            PerfLog.i("Decode", "async seek->${syncTime / 1000}ms (target=${target / 1000}ms)")
                        }
                    } catch (t: Throwable) {
                        if (pumpActive) {
                            PerfLog.w("Decoder", "async seek/flush failed '${path.substringAfterLast('/')}'", t)
                            consecutiveErrors++
                            pumpNeedsReinit = true
                        }
                        break
                    }
                }

                if (outputDone) {
                    synchronized(pumpLock) {
                        if (pumpActive && desiredTargetUs >= decoderPtsUs - 50_000L) {
                            runCatching { pumpLock.wait(25L) }
                        }
                    }
                    continue
                }

                val unconsumed = synchronized(frameLock) { pendingTexCount }
                if (hasValidFrame && (decoderPtsUs >= target + 28_000L || (unconsumed >= 2 && decoderPtsUs >= target))) {
                    synchronized(pumpLock) {
                        if (pumpActive && desiredTargetUs == target) {
                            runCatching { pumpLock.wait(10L) }
                        }
                    }
                    continue
                }

                try {
                    while (!inputDone && pumpActive) {
                        val inIdx = mc.dequeueInputBuffer(0L)
                        if (inIdx < 0) break
                        val buf = mc.getInputBuffer(inIdx)
                        val sampleSize = if (buf != null) ext.readSampleData(buf, 0) else -1
                        if (sampleSize < 0) {
                            mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val pts = ext.sampleTime
                            if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                lastFedSyncUs = pts
                            }
                            mc.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                            ext.advance()
                        }
                    }

                    var pollUs = 1_500L
                    while (pumpActive && !outputDone) {
                        val outIdx = mc.dequeueOutputBuffer(info, pollUs)
                        pollUs = 0L
                        when {
                            outIdx >= 0 -> {
                                val outNow = SystemClock.uptimeMillis()
                                val stepMs = outNow - lastFrameOutMs
                                lastFrameOutMs = outNow
                                if (stepMs < 500L) {
                                    winStepMs += stepMs
                                    if (stepMs > winMaxStepMs) winMaxStepMs = stepMs
                                }
                                winDecoded++

                                val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                val pts = info.presentationTimeUs
                                val liveTarget = desiredTargetUs
                                val sinceLastRenderMs = outNow - lastRenderedWallMs
                                val ptsDeltaSinceRender = if (lastRenderedPtsUs == Long.MIN_VALUE) {
                                    Long.MAX_VALUE
                                } else {
                                    pts - lastRenderedPtsUs
                                }
                                val behind = pts < liveTarget - 20_000L
                                val noStarve = behind && sinceLastRenderMs >= 28L
                                if (lastRenderedPtsUs != Long.MIN_VALUE && pts < lastRenderedPtsUs - 40_000L) {
                                    lastRenderedPtsUs = Long.MIN_VALUE
                                }
                                // Decimate >30fps streams cleanly at codec output (render=false skips SurfaceTexture push)
                                val keepAtCadence = !behind && (lastRenderedPtsUs == Long.MIN_VALUE || (pts - lastRenderedPtsUs) >= 24_000L)
                                val wantRender = !hasValidFrame || eos || noStarve || keepAtCadence
                                val shouldRender = wantRender && synchronized(frameLock) { pendingTexCount < 3 }

                                mc.releaseOutputBuffer(outIdx, shouldRender)
                                decoderPtsUs = pts
                                if (shouldRender) {
                                    currentPtsUs = pts
                                    lastRenderedPtsUs = pts
                                    lastRenderedWallMs = outNow
                                    if (!hasValidFrame) {
                                        hasValidFrame = true
                                        synchronized(frameLock) { frameLock.notifyAll() }
                                    }
                                    winRendered++
                                } else {
                                    winDropped++
                                }
                                if (eos) {
                                    outputDone = true
                                    break
                                }
                                if (hasValidFrame && pts >= liveTarget + 28_000L) {
                                    break
                                }
                            }
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                if (inputDone && hasValidFrame) {
                                    Thread.sleep(1L)
                                }
                                break
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (pumpActive) {
                        PerfLog.w("Decoder", "async step failed '${path.substringAfterLast('/')}'", t)
                        consecutiveErrors++
                        pumpNeedsReinit = true
                    }
                    break
                }

                val summaryNow = SystemClock.uptimeMillis()
                val span = summaryNow - lastSummaryMs
                if (span >= 2000L && winDecoded > 0) {
                    val lagMs = (desiredTargetUs - currentPtsUs) / 1000L
                    val avgMs = winStepMs / winDecoded
                    PerfLog.i(
                        "Decode",
                        "async (${span}ms): dec=$winDecoded ren=$winRendered drop=$winDropped avg=${avgMs}ms max=${winMaxStepMs}ms ptsLag=${lagMs}ms",
                    )
                    lastSummaryMs = summaryNow
                    winDecoded = 0
                    winRendered = 0
                    winDropped = 0
                    winStepMs = 0L
                    winMaxStepMs = 0L
                }
            }
        } finally {
            synchronized(pumpLock) {
                if (pumpThread === Thread.currentThread()) {
                    pumpActive = false
                    pumpThread = null
                }
                pumpLock.notifyAll()
            }
        }
    }

    private fun updateFrameSync(targetUs: Long, scrubFast: Boolean, exactMode: Boolean): Boolean {
        if (!init()) return false
        val mc = codec ?: return false
        val ext = extractor ?: return false
        val clampedTarget = clampTarget(targetUs)

        // Reuse already-rendered frame if close enough (wider tolerance on pause to avoid flushing GOP)
        val reuseWindowUs = if (!exactMode && !scrubFast) 50_000L else 16_000L
        if (hasValidFrame && currentPtsUs != Long.MIN_VALUE &&
            clampedTarget >= currentPtsUs - reuseWindowUs && clampedTarget <= currentPtsUs + reuseWindowUs
        ) {
            consumePendingTex()
            return true
        }

        val refPts = if (decoderPtsUs != Long.MIN_VALUE) decoderPtsUs else currentPtsUs
        val lagUs = clampedTarget - refPts
        val forwardThresholdUs = if (exactMode || scrubFast) 1_500_000L else 10_000_000L
        var needSeek = !hasValidFrame || clampedTarget < refPts - 25_000L
        if (!needSeek && lagUs > forwardThresholdUs) {
            if (lastFedSyncUs == Long.MIN_VALUE || clampedTarget - lastFedSyncUs > 1_200_000L) {
                needSeek = true
            }
        }

        if (needSeek) {
            try {
                ext.seekTo(clampedTarget, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val syncTime = ext.sampleTime
                if (hasValidFrame && lagUs > 0L && syncTime in 0L..refPts) {
                    needSeek = false
                } else {
                    mc.flush()
                    inputDone = false
                    outputDone = false
                    currentPtsUs = Long.MIN_VALUE
                    decoderPtsUs = Long.MIN_VALUE
                    lastFedSyncUs = Long.MIN_VALUE
                    lastRenderedPtsUs = Long.MIN_VALUE
                    synchronized(frameLock) { pendingTexCount = 0 }
                }
            } catch (t: Throwable) {
                PerfLog.w("Decoder", "seek/flush failed '${path.substringAfterLast('/')}'", t)
                consecutiveErrors++
                return false
            }
        }

        val startMs = SystemClock.uptimeMillis()
        val info = MediaCodec.BufferInfo()
        var decodedFrames = 0
        var emptyPolls = 0
        var texTimeout = false
        val maxDecodedFrames = when {
            exactMode -> 240
            scrubFast -> 6
            needSeek -> 300
            else -> 4
        }
        val maxBurstMs = 26L
        val maxEmptyPolls = if (exactMode) 80 else if (needSeek) 45 else 10
        val dequeueTimeoutUs = if (exactMode) 5_000L else if (needSeek) 2_000L else 1_000L
        val waitMs = if (exactMode) 80L else 8L

        var rendered = hasValidFrame

        try {
            while (!outputDone && decodedFrames < maxDecodedFrames && emptyPolls < maxEmptyPolls) {
                var fedAny = false
                while (!inputDone) {
                    val inIdx = mc.dequeueInputBuffer(0L)
                    if (inIdx < 0) break
                    fedAny = true
                    val buf = mc.getInputBuffer(inIdx)
                    val sampleSize = if (buf != null) ext.readSampleData(buf, 0) else -1
                    if (sampleSize < 0) {
                        mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        val pts = ext.sampleTime
                        if ((ext.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                            lastFedSyncUs = pts
                        }
                        mc.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                        ext.advance()
                    }
                }

                val outIdx = mc.dequeueOutputBuffer(info, dequeueTimeoutUs)
                when {
                    outIdx >= 0 -> {
                        decodedFrames++
                        emptyPolls = 0
                        val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        val pts = info.presentationTimeUs
                        val reached = pts >= clampedTarget - 16_000L
                        val timeUp = !exactMode && !needSeek && decodedFrames >= 1 && (SystemClock.uptimeMillis() - startMs) >= maxBurstMs
                        val isLastAllowed = !exactMode && !needSeek && (decodedFrames >= maxDecodedFrames || timeUp)
                        val shouldRender = scrubFast || reached || eos || !hasValidFrame || isLastAllowed
                        if (shouldRender) {
                            synchronized(frameLock) { pendingTexCount = 0 }
                        }
                        mc.releaseOutputBuffer(outIdx, shouldRender)
                        decoderPtsUs = pts
                        if (shouldRender) {
                            currentPtsUs = pts
                            lastRenderedPtsUs = pts
                            lastRenderedWallMs = SystemClock.uptimeMillis()
                            hasValidFrame = true
                            rendered = true
                            if (!waitForTexImage(waitMs)) {
                                texTimeout = true
                            }
                        }
                        if (eos) {
                            outputDone = true
                            break
                        }
                        if (scrubFast && rendered) break
                        if (reached) break
                        if (isLastAllowed && rendered) break
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> Unit
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (!fedAny) emptyPolls++
                        if (inputDone && rendered) break
                    }
                }
            }
        } catch (t: Throwable) {
            PerfLog.w("Decoder", "codec step failed '${path.substringAfterLast('/')}'", t)
            consecutiveErrors++
            return false
        }

        consumePendingTex()
        PerfLog.recordDecode(
            elapsedMs = SystemClock.uptimeMillis() - startMs,
            decodedFrames = decodedFrames,
            emptyPolls = emptyPolls,
            needSeek = needSeek,
            scrubFast = scrubFast,
            exactMode = exactMode,
            rendered = rendered,
            texTimeout = texTimeout,
            targetUs = clampedTarget,
            actualPtsUs = currentPtsUs,
        )
        return rendered
    }

    private fun waitForTexImage(timeoutMs: Long): Boolean {
        val st = surfaceTexture ?: return false
        val count = synchronized(frameLock) {
            if (pendingTexCount <= 0) {
                runCatching { frameLock.wait(timeoutMs) }
            }
            val c = pendingTexCount
            pendingTexCount = 0
            c
        }
        if (count > 0) {
            return runCatching {
                for (i in 0 until count) {
                    st.updateTexImage()
                }
                st.getTransformMatrix(texMatrix)
                true
            }.getOrDefault(false)
        }
        return false
    }

    private fun consumePendingTex(): Boolean {
        val st = surfaceTexture ?: return false
        val count = synchronized(frameLock) {
            val c = pendingTexCount
            pendingTexCount = 0
            c
        }
        if (count <= 0) return false
        val ok = runCatching {
            for (i in 0 until count) {
                st.updateTexImage()
            }
            st.getTransformMatrix(texMatrix)
            true
        }.getOrDefault(false)
        if (ok) {
            synchronized(pumpLock) { pumpLock.notifyAll() }
        }
        return ok
    }

    fun release() {
        stopPump()
        runCatching { codec?.stop() }
        runCatching { codec?.release() }
        codec = null
        runCatching { extractor?.release() }
        extractor = null
        runCatching { surface?.release() }
        surface = null
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        if (oesTexId != 0) {
            GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0)
            oesTexId = 0
        }
        hasValidFrame = false
        currentPtsUs = Long.MIN_VALUE
        decoderPtsUs = Long.MIN_VALUE
        lastFedSyncUs = Long.MIN_VALUE
        lastRenderedPtsUs = Long.MIN_VALUE
        synchronized(frameLock) { pendingTexCount = 0 }
    }
}
