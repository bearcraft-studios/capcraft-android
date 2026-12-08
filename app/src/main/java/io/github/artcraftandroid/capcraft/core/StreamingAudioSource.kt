package io.github.artcraftandroid.capcraft.core

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Process
import android.os.SystemClock
import java.nio.ByteOrder
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/**
 * Bounded stereo PCM ring-buffer decoder backed by [MediaExtractor] + [MediaCodec].
 *
 * Streams audio incrementally at [sampleRate] Hz (2 interleaved float channels: L, R) so clips of
 * any duration (minutes or hours) stay within a fixed ~1.5-2.5 MB RAM window instead of caching
 * entire audio tracks in memory.
 */
internal class StreamingAudioSource(
    val path: String,
    val sampleRate: Int = 48000,
    ringSeconds: Int = if (AutoAdaptiveGovernor.budgets().tier == DeviceTier.CONSTRAINED) 4 else 6,
) {
    private val ringCapacityFrames: Int = (sampleRate * ringSeconds.coerceIn(3, 8))
    private val ring = FloatArray(ringCapacityFrames * 2)

    private val lock = Object()
    @Volatile private var released = false
    @Volatile private var hasAudio = true
    @Volatile private var workerStarted = false
    private var workerThread: Thread? = null

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var srcRate: Int = sampleRate
    private var srcChannels: Int = 1
    private var pcmEncoding: Int = AudioFormat.ENCODING_PCM_16BIT
    private var ratio: Double = 1.0
    private var inputDone: Boolean = false
    private var outputDone: Boolean = false

    // Resampler state in source-sample domain
    private var srcSampleCount: Long = 0L
    private var nextOutSrcPos: Double = 0.0
    private var prevL: Float = 0f
    private var prevR: Float = 0f
    private var hasPrev: Boolean = false

    // Ring buffer frame bounds in timeline-source-rate domain [ringStartFrame, ringEndFrame)
    private var ringStartFrame: Long = 0L
    private var ringEndFrame: Long = 0L
    @Volatile private var desiredReadFrame: Long = 0L
    @Volatile private var pendingSeekFrame: Long = -1L

    fun prepareAsync(initialFrame: Long = 0L) {
        if (released || !hasAudio) return
        synchronized(lock) {
            if (initialFrame < ringStartFrame || initialFrame > ringEndFrame + sampleRate) {
                pendingSeekFrame = initialFrame.coerceAtLeast(0L)
            }
            desiredReadFrame = initialFrame.coerceAtLeast(0L)
            ensureWorkerLocked()
            lock.notifyAll()
        }
    }

    /**
     * Reads an interpolated stereo sample at fractional [framePos] (in [sampleRate] Hz frames).
     * When [synchronous] is true (Export), blocks to decode any missing frames deterministically;
     * during real-time playback (`synchronous = false`), reads non-blockingly from the ring buffer
     * and wakes the background producer when running low.
     */
    fun readInterpolated(framePos: Double, synchronous: Boolean, outLR: FloatArray): Boolean {
        if (released || !hasAudio || framePos < 0.0) {
            outLR[0] = 0f
            outLR[1] = 0f
            return false
        }
        val f0 = framePos.toLong()
        val f1 = f0 + 1L
        val frac = (framePos - f0).toFloat()

        if (synchronous) {
            ensureFrameDecodedSync(f1)
        } else {
            ensureAsyncBuffered(f0)
        }

        synchronized(lock) {
            if (f0 < ringStartFrame || f0 >= ringEndFrame) {
                outLR[0] = 0f
                outLR[1] = 0f
                return false
            }
            val i0 = ((f0 % ringCapacityFrames).toInt()) * 2
            val l0 = ring[i0]
            val r0 = ring[i0 + 1]
            if (f1 < ringEndFrame && f1 >= ringStartFrame) {
                val i1 = ((f1 % ringCapacityFrames).toInt()) * 2
                val l1 = ring[i1]
                val r1 = ring[i1 + 1]
                outLR[0] = l0 + (l1 - l0) * frac
                outLR[1] = r0 + (r1 - r0) * frac
            } else {
                outLR[0] = l0
                outLR[1] = r0
            }
            return true
        }
    }

    /** Prefills at least [waitMs] worth of frames at [framePos] before starting playback. */
    fun prefillForPlay(framePos: Long, waitMs: Long = 35L) {
        if (released || !hasAudio) return
        val target = framePos.coerceAtLeast(0L)
        synchronized(lock) {
            val needSeek = target < ringStartFrame || target >= ringEndFrame
            if (needSeek) {
                pendingSeekFrame = target
            }
            desiredReadFrame = target
            ensureWorkerLocked()
            lock.notifyAll()
            val deadline = SystemClock.uptimeMillis() + waitMs
            while (!released && hasAudio && !outputDone && ringEndFrame <= target + 512L) {
                val rem = deadline - SystemClock.uptimeMillis()
                if (rem <= 0L) break
                runCatching { lock.wait(rem) }
            }
        }
    }

    private fun ensureAsyncBuffered(readFrame: Long) {
        synchronized(lock) {
            desiredReadFrame = readFrame
            if (readFrame < ringStartFrame || readFrame > ringEndFrame + sampleRate) {
                pendingSeekFrame = readFrame
                ensureWorkerLocked()
                lock.notifyAll()
            } else if (ringEndFrame - readFrame < sampleRate * 2L && !outputDone) {
                ensureWorkerLocked()
                lock.notifyAll()
            }
        }
    }

    private fun ensureFrameDecodedSync(targetFrame: Long) {
        synchronized(lock) {
            if (released || !hasAudio) return
            if (targetFrame < ringStartFrame || targetFrame > ringEndFrame + sampleRate * 2L) {
                seekLocked(max(0L, targetFrame - 64L))
            }
            desiredReadFrame = targetFrame
            if (codec == null && !initCodecLocked()) {
                hasAudio = false
                return
            }
            var guard = 0
            while (!released && hasAudio && !outputDone && ringEndFrame <= targetFrame && guard < 4096) {
                guard++
                if (!decodeNextOutputLocked(timeoutUs = 5_000L)) {
                    if (outputDone) break
                }
            }
        }
    }

    private fun ensureWorkerLocked() {
        if (workerStarted && workerThread?.isAlive == true) return
        workerStarted = true
        workerThread = thread(
            start = true,
            isDaemon = true,
            name = "CapCraftAudDec-${path.substringAfterLast('/').take(10)}",
        ) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            workerLoop()
        }
    }

    private fun workerLoop() {
        try {
            while (!released && hasAudio) {
                synchronized(lock) {
                    if (released || !hasAudio) return
                    val seekTarget = pendingSeekFrame
                    if (seekTarget >= 0L) {
                        pendingSeekFrame = -1L
                        seekLocked(max(0L, seekTarget - 128L))
                    }
                    if (codec == null && !initCodecLocked()) {
                        hasAudio = false
                        lock.notifyAll()
                        return
                    }
                    val keepAhead = (ringCapacityFrames * 3) / 4
                    val targetFill = desiredReadFrame + keepAhead
                    if (outputDone || ringEndFrame >= targetFill) {
                        runCatching { lock.wait(80L) }
                        return@synchronized
                    }
                    decodeNextOutputLocked(timeoutUs = 2_000L)
                    lock.notifyAll()
                }
            }
        } catch (_: InterruptedException) {
        } catch (t: Throwable) {
            PerfLog.w("AudioStream", "worker failed '${path.substringAfterLast('/')}'", t)
        } finally {
            synchronized(lock) {
                if (workerThread === Thread.currentThread()) {
                    workerStarted = false
                    workerThread = null
                }
                lock.notifyAll()
            }
        }
    }

    private fun initCodecLocked(): Boolean {
        releaseCodecLocked()
        return try {
            val ext = MediaExtractor()
            ext.setDataSource(path)
            var trackIdx = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ext.trackCount) {
                val f = ext.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    fmt = f
                    break
                }
            }
            if (trackIdx < 0 || fmt == null) {
                ext.release()
                return false
            }
            ext.selectTrack(trackIdx)
            extractor = ext
            srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
            srcChannels = if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            } else 1
            pcmEncoding = if (fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else AudioFormat.ENCODING_PCM_16BIT
            ratio = srcRate.toDouble() / sampleRate.toDouble()

            val mc = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            mc.configure(fmt, null, null, 0)
            mc.start()
            codec = mc
            inputDone = false
            outputDone = false
            srcSampleCount = 0L
            nextOutSrcPos = 0.0
            hasPrev = false
            ringStartFrame = 0L
            ringEndFrame = 0L
            true
        } catch (t: Throwable) {
            PerfLog.w("AudioStream", "init failed '${path.substringAfterLast('/')}'", t)
            releaseCodecLocked()
            false
        }
    }

    private fun seekLocked(frame: Long) {
        if (codec == null && !initCodecLocked()) {
            hasAudio = false
            return
        }
        val ext = extractor ?: return
        val mc = codec ?: return
        val targetUs = ((frame.toDouble() / sampleRate.toDouble()) * 1_000_000.0).roundToLong().coerceAtLeast(0L)
        runCatching {
            ext.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            mc.flush()
            inputDone = false
            outputDone = false
            val syncUs = ext.sampleTime.coerceAtLeast(0L)
            val syncFrame = ((syncUs / 1_000_000.0) * sampleRate).roundToLong().coerceAtLeast(0L)
            ringStartFrame = syncFrame
            ringEndFrame = syncFrame
            srcSampleCount = ((syncFrame.toDouble() / sampleRate) * srcRate).roundToLong()
            nextOutSrcPos = srcSampleCount.toDouble()
            hasPrev = false
        }.onFailure {
            initCodecLocked()
        }
    }

    private fun decodeNextOutputLocked(timeoutUs: Long): Boolean {
        val mc = codec ?: return false
        val ext = extractor ?: return false

        while (!inputDone) {
            val inIdx = mc.dequeueInputBuffer(0L)
            if (inIdx < 0) break
            val ib = mc.getInputBuffer(inIdx)
            val sz = if (ib != null) ext.readSampleData(ib, 0) else -1
            if (sz < 0) {
                mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                inputDone = true
            } else {
                mc.queueInputBuffer(inIdx, 0, sz, ext.sampleTime, 0)
                ext.advance()
            }
        }

        val info = MediaCodec.BufferInfo()
        val outIdx = mc.dequeueOutputBuffer(info, timeoutUs)
        if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
            val nf = mc.outputFormat
            if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                srcRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE).coerceAtLeast(8000)
                ratio = srcRate.toDouble() / sampleRate.toDouble()
            }
            if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                srcChannels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
            }
            if (nf.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                pcmEncoding = nf.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }
            return true
        }
        if (outIdx < 0) return false

        val ob = mc.getOutputBuffer(outIdx)
        if (ob != null && info.size > 0) {
            ob.position(info.offset)
            ob.limit(info.offset + info.size)
            val slice = ob.slice().order(ByteOrder.LITTLE_ENDIAN)
            if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
                val fb = slice.asFloatBuffer()
                val frames = fb.remaining() / srcChannels
                for (f in 0 until frames) {
                    val l: Float
                    val r: Float
                    when (srcChannels) {
                        1 -> {
                            l = fb.get()
                            r = l
                        }
                        2 -> {
                            l = fb.get()
                            r = fb.get()
                        }
                        else -> {
                            val c0 = fb.get()
                            val c1 = fb.get()
                            for (c in 2 until srcChannels) fb.get()
                            l = c0
                            r = c1
                        }
                    }
                    pushStereoSrcSample(l, r)
                }
            } else {
                val sb = slice.asShortBuffer()
                val frames = sb.remaining() / srcChannels
                for (f in 0 until frames) {
                    val l: Float
                    val r: Float
                    when (srcChannels) {
                        1 -> {
                            l = sb.get() / 32768f
                            r = l
                        }
                        2 -> {
                            l = sb.get() / 32768f
                            r = sb.get() / 32768f
                        }
                        else -> {
                            val c0 = sb.get() / 32768f
                            val c1 = sb.get() / 32768f
                            for (c in 2 until srcChannels) sb.get()
                            l = c0
                            r = c1
                        }
                    }
                    pushStereoSrcSample(l, r)
                }
            }
        }
        mc.releaseOutputBuffer(outIdx, false)
        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
            outputDone = true
        }
        return true
    }

    private fun pushStereoSrcSample(l: Float, r: Float) {
        if (!hasPrev) {
            prevL = l
            prevR = r
            hasPrev = true
        }
        val prevSrc = (srcSampleCount - 1L).toDouble()
        while (nextOutSrcPos <= srcSampleCount.toDouble()) {
            val frac = (nextOutSrcPos - prevSrc).coerceIn(0.0, 1.0).toFloat()
            val outL = if (srcSampleCount == 0L) l else prevL + (l - prevL) * frac
            val outR = if (srcSampleCount == 0L) r else prevR + (r - prevR) * frac

            val idx = ((ringEndFrame % ringCapacityFrames).toInt()) * 2
            ring[idx] = outL
            ring[idx + 1] = outR
            ringEndFrame++
            if (ringEndFrame - ringStartFrame > ringCapacityFrames) {
                ringStartFrame = ringEndFrame - ringCapacityFrames
            }
            nextOutSrcPos += ratio
        }
        prevL = l
        prevR = r
        srcSampleCount++
    }

    private fun releaseCodecLocked() {
        runCatching { codec?.stop(); codec?.release() }
        codec = null
        runCatching { extractor?.release() }
        extractor = null
    }

    fun release() {
        released = true
        val t = workerThread
        synchronized(lock) {
            lock.notifyAll()
        }
        t?.interrupt()
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(80L) }
        }
        synchronized(lock) {
            releaseCodecLocked()
        }
    }
}
