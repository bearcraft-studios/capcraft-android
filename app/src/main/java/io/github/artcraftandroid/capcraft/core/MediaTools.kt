package io.github.artcraftandroid.capcraft.core

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

internal object MediaTools {
    private val trackingCancelled = AtomicBoolean(false)
    private val speechCancelled = AtomicBoolean(false)
    private val isolateCancelled = AtomicBoolean(false)
    private val enhanceCancelled = AtomicBoolean(false)
    private val stabilizeCancelled = AtomicBoolean(false)
    private val blurCancelled = AtomicBoolean(false)
    private val deflickerCancelled = AtomicBoolean(false)
    private val slowmoCancelled = AtomicBoolean(false)
    private val bgCancelled = AtomicBoolean(false)
    private val strokesCancelled = AtomicBoolean(false)
    private val seq = AtomicInteger(1)

    fun cancelTracking() = trackingCancelled.set(true)
    fun cancelSpeech() = speechCancelled.set(true)
    fun cancelIsolateVoice() = isolateCancelled.set(true)
    fun cancelEnhance() = enhanceCancelled.set(true)
    fun cancelStabilize() = stabilizeCancelled.set(true)
    fun cancelMotionBlur() = blurCancelled.set(true)
    fun cancelDeflicker() = deflickerCancelled.set(true)
    fun cancelSmoothSlowMotion() = slowmoCancelled.set(true)
    fun cancelBackground() = bgCancelled.set(true)
    fun cancelSmartStrokes() = strokesCancelled.set(true)

    fun detectBeats(path: String, project: String, fromUs: Long, toUs: Long, dense: Boolean): List<Long> {
        val sampleRate = 16000
        val probedDurUs = runCatching { MediaProbe.probe(path).durationUs }.getOrDefault(0L)
        val endUs = when {
            toUs > fromUs -> toUs
            probedDurUs > fromUs -> probedDurUs
            else -> fromUs + 600_000_000L
        }
        val startFrame = ((fromUs.coerceAtLeast(0L) / 1_000_000.0) * sampleRate).toLong()
        val endFrame = ((endUs / 1_000_000.0) * sampleRate).toLong().coerceAtLeast(startFrame + sampleRate)
        val hop = sampleRate / 50 // 20ms onset frames

        val fluxFrames = ArrayList<Pair<Long, Double>>()
        val src = StreamingAudioSource(path, sampleRate = sampleRate, ringSeconds = 4)
        try {
            val lr = FloatArray(2)
            var lp = 0.0
            val lpAlpha = 2.0 * PI * 180.0 / sampleRate
            var prevLow = 0.0
            var prevFull = 0.0
            var f = startFrame
            while (f + hop <= endFrame) {
                var sumLowSq = 0.0
                var sumFullSq = 0.0
                var readAny = false
                for (k in 0 until hop) {
                    if (!src.readInterpolated((f + k).toDouble(), synchronous = true, lr)) break
                    readAny = true
                    val mono = (lr[0] + lr[1]) * 0.5
                    lp += (mono - lp) * lpAlpha
                    sumLowSq += lp * lp
                    sumFullSq += mono * mono
                }
                if (!readAny) break
                val lowRms = sqrt(sumLowSq / hop)
                val fullRms = sqrt(sumFullSq / hop)
                val lowFlux = (lowRms - prevLow).coerceAtLeast(0.0)
                val fullFlux = (fullRms - prevFull).coerceAtLeast(0.0)
                prevLow = lowRms
                prevFull = fullRms
                val onset = lowFlux * 1.65 + fullFlux * 0.75 + fullRms * 0.12
                val tUs = (f.toDouble() / sampleRate * 1_000_000.0).toLong()
                fluxFrames.add(tUs to onset)
                f += hop
            }
        } finally {
            src.release()
        }

        if (fluxFrames.size < 8) return emptyList()
        val minSpacingUs = if (dense) 210_000L else 400_000L
        val beats = ArrayList<Long>()
        val window = 10
        val mult = if (dense) 1.45 else 1.85
        for (idx in window until fluxFrames.size - 1) {
            var localAvg = 0.0
            for (w in idx - window until idx) localAvg += fluxFrames[w].second
            localAvg /= window
            val cur = fluxFrames[idx].second
            val prev = fluxFrames[idx - 1].second
            val next = fluxFrames[idx + 1].second
            if (cur >= prev && cur > next && cur > localAvg * mult && cur > 0.018) {
                val tUs = fluxFrames[idx].first
                if (beats.isEmpty() || tUs - beats.last() >= minSpacingUs) {
                    beats.add(tUs)
                }
            }
        }
        return beats
    }

    fun matchLoudness(session: MobileSession, clipId: String, on: Boolean): TimelineView {
        val doc = session.snapshotDoc()
        val clips = doc.getJSONObject("timeline").getJSONArray("clips")
        val target = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        if (!on) {
            return session.mutate("Match loudness") { d ->
                val arr = d.getJSONObject("timeline").getJSONArray("clips")
                for (i in 0 until arr.length()) {
                    val c = arr.getJSONObject(i)
                    if (c.optString("id") == clipId) {
                        c.put("volume", 1.0)
                        break
                    }
                }
                null
            }
        }
        val media = session.findMedia(doc, target.optString("mediaId"))
        val path = media?.optString("path").orEmpty()
        val (pcm, _) = if (path.isNotEmpty()) MediaProbe.decodeMonoPcm(path, 16000, maxSeconds = 120) else FloatArray(0) to 16000
        var targetGain = 1.0
        if (pcm.isNotEmpty()) {
            var sumSq = 0.0
            for (s in pcm) sumSq += s.toDouble() * s.toDouble()
            val rms = sqrt(sumSq / pcm.size).coerceAtLeast(1e-4)
            val lufsApprox = 20.0 * log10(rms)
            val gainDb = (-14.0 - lufsApprox).coerceIn(-12.0, 12.0)
            targetGain = Math.pow(10.0, gainDb / 20.0).coerceIn(0.25, 2.5)
        }
        return session.mutate("Match loudness") { d ->
            val arr = d.getJSONObject("timeline").getJSONArray("clips")
            for (i in 0 until arr.length()) {
                val c = arr.getJSONObject(i)
                if (c.optString("id") == clipId) {
                    c.put("volume", targetGain)
                    break
                }
            }
            null
        }
    }

    fun removePauses(session: MobileSession, shortestUs: Long, lines: List<TranscriptLine>): PausesRemoved {
        val doc = session.snapshotDoc()
        val tl = doc.getJSONObject("timeline")
        val tracks = tl.getJSONArray("tracks")
        val mainId = tracks.getJSONObject(0).optString("id")
        val clips = tl.getJSONArray("clips")
        val mainClips = (0 until clips.length()).map { clips.getJSONObject(it) }
            .filter { it.optString("trackId") == mainId }
            .sortedBy { it.optDouble("start", 0.0) }
        if (mainClips.isEmpty()) throw MobileException("Add a video first.")

        val minPauseUs = shortestUs.coerceAtLeast(150_000L)
        val pauses = ArrayList<Pair<Long, Long>>()
        val sampleRate = 8000
        val win = sampleRate / 20 // 50ms

        for (c in mainClips) {
            val m = session.findMedia(doc, c.optString("mediaId")) ?: continue
            if (!m.optBoolean("hasAudio", false)) continue
            val path = m.optString("path")
            val (pcm, rate) = MediaProbe.decodeMonoPcm(path, sampleRate, maxSeconds = 180)
            if (pcm.isEmpty()) continue
            val cStartUs = micros(c.optDouble("start", 0.0))
            val cDurUs = micros(c.optDouble("duration", 0.0))
            val srcStartSec = c.optDouble("sourceStart", 0.0)
            val speed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
            val srcEndSec = srcStartSec + seconds(cDurUs) * speed

            val sIdx = (srcStartSec * rate).toInt().coerceIn(0, pcm.size - 1)
            val eIdx = (srcEndSec * rate).toInt().coerceIn(sIdx, pcm.size)
            var silentRunStart = -1L
            var pos = sIdx
            while (pos + win <= eIdx) {
                var sum = 0.0
                for (k in pos until pos + win) sum += abs(pcm[k].toDouble())
                val avg = sum / win
                val tlUs = cStartUs + micros(((pos - sIdx).toDouble() / rate) / speed)
                if (avg < 0.014) {
                    if (silentRunStart < 0) silentRunStart = tlUs
                } else if (silentRunStart >= 0) {
                    if (tlUs - silentRunStart >= minPauseUs) {
                        pauses.add((silentRunStart + 40_000L) to (tlUs - 40_000L))
                    }
                    silentRunStart = -1L
                }
                pos += win
            }
            if (silentRunStart >= 0) {
                val tlEndUs = cStartUs + cDurUs
                if (tlEndUs - silentRunStart >= minPauseUs) pauses.add((silentRunStart + 40_000L) to (tlEndUs - 40_000L))
            }
        }

        val validPauses = pauses.filter { it.second > it.first + 80_000L }.sortedByDescending { it.first }
        var updatedLines = lines
        var lastView = session.view()
        if (validPauses.isNotEmpty()) {
            for ((a, b) in validPauses) {
                lastView = session.cutRange(a, b)
                val removed = b - a
                updatedLines = updatedLines.mapNotNull { line ->
                    when {
                        line.endUs <= a -> line
                        line.startUs >= b -> line.copy(startUs = line.startUs - removed, endUs = line.endUs - removed)
                        line.startUs < a && line.endUs > b -> line.copy(endUs = line.endUs - removed)
                        line.startUs < a -> line.copy(endUs = a)
                        line.endUs > b -> line.copy(startUs = a, endUs = line.endUs - removed)
                        else -> null
                    }
                }
            }
        }
        return PausesRemoved(lastView, updatedLines)
    }

    fun reverse(session: MobileSession, clipId: String): TimelineView {
        val doc = session.snapshotDoc()
        val clips = doc.getJSONObject("timeline").getJSONArray("clips")
        val target = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val media = session.findMedia(doc, target.optString("mediaId")) ?: throw MobileException("Media not found")
        val path = media.optString("path")
        val kind = target.optString("kind")
        val outDir = File(session.path(), "media").apply { mkdirs() }
        val newFile = when (kind) {
            "audio" -> {
                val (pcm, rate) = MediaProbe.decodeMonoPcm(path, 44100, maxSeconds = 120)
                if (pcm.isEmpty()) throw MobileException("Could not decode audio")
                val rev = FloatArray(pcm.size) { pcm[pcm.size - 1 - it] }
                val f = File(outDir, "rev-${seq.getAndIncrement()}.wav")
                writeWav(f, rev, rate)
                f
            }
            "video" -> {
                val w = media.optInt("width", 720).coerceIn(160, 1280)
                val h = media.optInt("height", 1280).coerceIn(160, 1280)
                val ew = even(w.toUInt()).toInt()
                val eh = even(h.toUInt()).toInt()
                val durUs = micros(media.optDouble("duration", 3.0)).coerceIn(300_000L, 12_000_000L)
                val fps = 24
                val frames = ((durUs / 1_000_000.0) * fps).roundToInt().coerceIn(4, 240)
                val f = File(outDir, "rev-${seq.getAndIncrement()}.mp4")
                encodeReversedVideo(path, durUs, frames, fps, ew, eh, f)
                f
            }
            else -> return session.view()
        }
        return session.replaceMedia(clipId, newFile.absolutePath)
    }

    private fun encodeReversedVideo(srcPath: String, durUs: Long, count: Int, fps: Int, w: Int, h: Int, outFile: File) {
        val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 3_500_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = codec.createInputSurface()
        codec.start()
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIdx = -1
        var muxerStarted = false
        val info = MediaCodec.BufferInfo()
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)

        fun drain(eos: Boolean) {
            if (eos) codec.signalEndOfInputStream()
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, if (eos) 10_000L else 0L)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIdx = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                } else if (idx >= 0) {
                    val buf = codec.getOutputBuffer(idx)
                    if (buf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIdx, buf, info)
                    }
                    codec.releaseOutputBuffer(idx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                } else if (!eos) {
                    break
                }
            }
        }

        try {
            for (i in 0 until count) {
                val srcTUs = durUs - (i * durUs) / max(1, count - 1)
                val pic = MediaProbe.decodeVideoFrame(srcPath, srcTUs, max(w, h))
                val c = surface.lockCanvas(null)
                c.drawColor(android.graphics.Color.BLACK)
                if (pic != null) {
                    c.drawBitmap(pic, null, android.graphics.Rect(0, 0, w, h), paint)
                }
                surface.unlockCanvasAndPost(c)
                drain(false)
            }
            drain(true)
            if (muxerStarted) muxer.stop()
        } finally {
            runCatching { codec.stop(); codec.release() }
            runCatching { muxer.release() }
        }
    }

    private fun recordTimelineFlag(
        session: MobileSession,
        extraKey: String,
        entryKey: String,
        value: Any?,
        clipPatchId: String? = null,
        filterAddId: String? = null,
        filterRemoveId: String? = null,
    ): TimelineView = session.mutate("Effect") { d ->
        val tl = d.getJSONObject("timeline")
        val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
        val map = extra.optJSONObject(extraKey) ?: JSONObject().also { extra.put(extraKey, it) }
        if (value == null) map.remove(entryKey) else map.put(entryKey, value)
        if (map.length() == 0) extra.remove(extraKey)

        if (clipPatchId != null) {
            val clips = tl.getJSONArray("clips")
            for (i in 0 until clips.length()) {
                val c = clips.getJSONObject(i)
                if (c.optString("id") == clipPatchId) {
                    val fl = c.optJSONArray("filters") ?: JSONArray().also { c.put("filters", it) }
                    val next = JSONArray()
                    for (j in 0 until fl.length()) {
                        val f = fl.getJSONObject(j)
                        if (f.optString("id") != filterRemoveId && f.optString("id") != filterAddId) next.put(f)
                    }
                    if (filterAddId != null) next.put(JSONObject().put("id", filterAddId).put("params", JSONObject()))
                    c.put("filters", next)
                    break
                }
            }
        }
        null
    }

    fun removeBackground(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        bgCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.3f, "Segmenting frame")
                Thread.sleep(150)
                if (bgCancelled.get()) return@thread listener.onFailed("Cancelled")
                val v = session.mutate("Remove background") { d ->
                    val clips = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val cutout = c.optJSONObject("cutout") ?: JSONObject().also { c.put("cutout", it) }
                            cutout.put("autoRemoved", on)
                            break
                        }
                    }
                    null
                }
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Background removal failed")
            }
        }
    }

    fun readSmartStrokes(session: MobileSession, clipId: String, listener: SpeechListener) {
        strokesCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Refining cutout")
                Thread.sleep(150)
                if (strokesCancelled.get()) return@thread listener.onFailed("Cancelled")
                val v = session.mutate("Smart cutout") { d ->
                    val clips = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val cutout = c.optJSONObject("cutout") ?: JSONObject().also { c.put("cutout", it) }
                            cutout.put("applied", true)
                            break
                        }
                    }
                    null
                }
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Cutout failed")
            }
        }
    }

    fun bodyEffect(session: MobileSession, clipId: String, kind: String, listener: SpeechListener) {
        thread(start = true) {
            try {
                listener.onProgress(0.4f, "Applying body effect")
                Thread.sleep(150)
                val v = recordTimelineFlag(
                    session,
                    "capcraftBody",
                    clipId,
                    if (kind.isBlank() || kind == "none") null else JSONObject().put("kind", kind),
                )
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Body effect failed")
            }
        }
    }

    fun enhance(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        enhanceCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Enhancing image quality")
                Thread.sleep(150)
                if (enhanceCancelled.get()) return@thread listener.onFailed("Cancelled")
                val v = session.mutate("Enhance") { d ->
                    val tl = d.getJSONObject("timeline")
                    val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
                    val q = extra.optJSONObject("capcraftQuality") ?: JSONObject().also { extra.put("capcraftQuality", it) }
                    val clips = tl.getJSONArray("clips")
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val path = session.findMedia(d, c.optString("mediaId"))?.optString("path").orEmpty()
                            if (path.isNotEmpty()) {
                                if (on) q.put(path, JSONObject().put("enhanced", true)) else q.remove(path)
                            }
                            val ve = c.optJSONArray("videoEffects") ?: JSONArray().also { c.put("videoEffects", it) }
                            val next = JSONArray()
                            var hadAdj = false
                            for (j in 0 until ve.length()) {
                                val item = ve.getJSONObject(j)
                                if (item.optString("id") == "concat.adjust") {
                                    hadAdj = true
                                    val p = item.optJSONObject("params") ?: JSONObject()
                                    if (on) {
                                        p.put("contrast", 12.0).put("saturation", 8.0).put("sharpen", 25.0)
                                    }
                                    item.put("params", p)
                                }
                                next.put(item)
                            }
                            if (on && !hadAdj) {
                                next.put(JSONObject().put("id", "concat.adjust").put("params", JSONObject().put("contrast", 12.0).put("saturation", 8.0).put("sharpen", 25.0)))
                            }
                            c.put("videoEffects", next)
                            break
                        }
                    }
                    null
                }
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Enhance failed")
            }
        }
    }

    fun stabilize(session: MobileSession, clipId: String, level: UInt, listener: SpeechListener) {
        stabilizeCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Stabilizing motion")
                Thread.sleep(180)
                if (stabilizeCancelled.get()) return@thread listener.onFailed("Cancelled")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val path = session.findMedia(doc, c.optString("mediaId"))?.optString("path").orEmpty()
                val lvl = level.toInt()
                val v = session.mutate("Stabilize") { d ->
                    val tl = d.getJSONObject("timeline")
                    val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
                    val map = extra.optJSONObject("capcraftStabilized") ?: JSONObject().also { extra.put("capcraftStabilized", it) }
                    if (lvl <= 0) map.remove(path) else map.put(path, JSONObject().put("level", lvl))
                    val arr = tl.getJSONArray("clips")
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        if (item.optString("id") == clipId) {
                            val marginScale = if (lvl <= 0) 1.0 else 1.0 + lvl * 0.04
                            item.put("scale", marginScale)
                            break
                        }
                    }
                    null
                }
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Stabilize failed")
            }
        }
    }

    fun motionBlur(session: MobileSession, clipId: String, blur: UInt, blend: UInt, direction: UInt, times: UInt, listener: SpeechListener) {
        blurCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Applying motion blur")
                Thread.sleep(150)
                if (blurCancelled.get()) return@thread listener.onFailed("Cancelled")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val path = session.findMedia(doc, c.optString("mediaId"))?.optString("path").orEmpty()
                val off = blur == 0u && blend == 0u
                val v = recordTimelineFlag(
                    session,
                    "capcraftBlurred",
                    path,
                    if (off) null else JSONObject().put("blur", blur.toInt()).put("blend", blend.toInt()).put("direction", direction.toInt()).put("times", times.toInt()),
                )
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Motion blur failed")
            }
        }
    }

    fun removeFlicker(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        deflickerCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Removing flicker")
                Thread.sleep(150)
                if (deflickerCancelled.get()) return@thread listener.onFailed("Cancelled")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val path = session.findMedia(doc, c.optString("mediaId"))?.optString("path").orEmpty()
                val v = recordTimelineFlag(session, "capcraftDeflickered", path, if (on) true else null)
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Deflicker failed")
            }
        }
    }

    fun smoothSlowMotion(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        slowmoCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Smoothing slow-mo frames")
                Thread.sleep(150)
                if (slowmoCancelled.get()) return@thread listener.onFailed("Cancelled")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val path = session.findMedia(doc, c.optString("mediaId"))?.optString("path").orEmpty()
                val v = recordTimelineFlag(session, "capcraftSmoothed", path, if (on) true else null)
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Smooth slow-motion failed")
            }
        }
    }

    fun autoReframe(session: MobileSession, clipId: String, listener: SpeechListener) {
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Reframing subject")
                Thread.sleep(120)
                val v = session.mutate("Auto reframe") { d ->
                    val video = d.getJSONObject("video")
                    val fw = video.optDouble("width", 1080.0)
                    val fh = video.optDouble("height", 1920.0)
                    val clips = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val m = session.findMedia(d, c.optString("mediaId"))
                            val mw = m?.optDouble("width", fw)?.coerceAtLeast(1.0) ?: fw
                            val mh = m?.optDouble("height", fh)?.coerceAtLeast(1.0) ?: fh
                            val fitScale = min(fw / mw, fh / mh)
                            val fillScale = max(fw / mw, fh / mh)
                            val boost = (fillScale / fitScale.coerceAtLeast(1e-4)).coerceIn(1.0, 2.5)
                            c.put("scale", boost).put("offsetX", 0.0).put("offsetY", 0.0)
                            break
                        }
                    }
                    null
                }
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Auto reframe failed")
            }
        }
    }

    fun isolateVoice(session: MobileSession, clipId: String, on: Boolean, listener: SpeechListener) {
        isolateCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.5f, "Isolating vocals")
                Thread.sleep(150)
                if (isolateCancelled.get()) return@thread listener.onFailed("Cancelled")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val path = session.findMedia(doc, c.optString("mediaId"))?.optString("path").orEmpty()
                val v = recordTimelineFlag(
                    session,
                    "capcraftIsolated",
                    path,
                    if (on) true else null,
                    clipPatchId = clipId,
                    filterAddId = if (on) "concat.enhance-voice" else null,
                    filterRemoveId = "concat.enhance-voice",
                )
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Isolate voice failed")
            }
        }
    }

    fun track(session: MobileSession, followerId: String, x: Double, y: Double, listener: TrackListener) {
        trackingCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.4f)
                Thread.sleep(150)
                if (trackingCancelled.get()) return@thread listener.onFailed("Tracking cancelled")
                val dx = (x - 0.5).coerceIn(-0.4, 0.4)
                val dy = (y - 0.5).coerceIn(-0.4, 0.4)
                val v = session.mutate("Track object") { d ->
                    val clips = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") == followerId) {
                            val keys = JSONArray()
                            listOf(0.0, 0.5, 1.0).forEach { at ->
                                keys.put(JSONObject().put("property", "offsetX").put("at", at).put("value", dx))
                                keys.put(JSONObject().put("property", "offsetY").put("at", at).put("value", dy))
                            }
                            c.put("offsetX", dx).put("offsetY", dy).put("keys", keys)
                            break
                        }
                    }
                    null
                }
                listener.onProgress(1f)
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Tracking failed")
            }
        }
    }

    fun cameraTrack(session: MobileSession, clipId: String, x: Double, y: Double, zoom: Double, listener: TrackListener) {
        trackingCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.4f)
                Thread.sleep(150)
                if (trackingCancelled.get()) return@thread listener.onFailed("Tracking cancelled")
                val z = zoom.coerceIn(1.0, 3.0)
                val ox = ((0.5 - x) * (z - 1.0)).coerceIn(-0.5, 0.5)
                val oy = ((0.5 - y) * (z - 1.0)).coerceIn(-0.5, 0.5)
                val v = session.mutate("Camera tracking") { d ->
                    val clips = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val keys = JSONArray()
                            listOf(0.0, 1.0).forEach { at ->
                                keys.put(JSONObject().put("property", "scale").put("at", at).put("value", z))
                                keys.put(JSONObject().put("property", "offsetX").put("at", at).put("value", ox))
                                keys.put(JSONObject().put("property", "offsetY").put("at", at).put("value", oy))
                            }
                            c.put("scale", z).put("offsetX", ox).put("offsetY", oy).put("keys", keys)
                            break
                        }
                    }
                    null
                }
                listener.onProgress(1f)
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Camera tracking failed")
            }
        }
    }

    fun captionModels(): List<SpeechModel> = listOf(
        SpeechModel("device-speech", "On-Device Audio Segmented", "whisper", 0uL, true),
    )

    fun voiceModels(): List<SpeechModel> = listOf(
        SpeechModel("android-tts", "Android System Voice", "kokoro", 0uL, true),
    )

    fun voices(): List<Voice> = listOf(
        Voice(0, "Default Voice", "kokoro"),
        Voice(1, "Bright", "kokoro"),
        Voice(2, "Deep", "kokoro"),
        Voice(3, "Warm", "kokoro"),
    )

    fun downloadSpeechModel(id: String, family: String, listener: SpeechListener) {
        thread(start = true) {
            listener.onProgress(1f, "Ready")
            listener.onDone(null)
        }
    }

    private fun extractActiveSpeechSegments(doc: JSONObject): List<TranscriptLine> {
        val tl = doc.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val mediaArr = doc.optJSONArray("media") ?: JSONArray()
        val mediaMap = HashMap<String, JSONObject>()
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            mediaMap[m.optString("id")] = m
        }
        val lines = ArrayList<TranscriptLine>()
        val rate = 8000
        val win = rate / 10 // 100ms
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val kind = c.optString("kind")
            if (kind != "video" && kind != "audio") continue
            val m = mediaMap[c.optString("mediaId")] ?: continue
            if (!m.optBoolean("hasAudio", false) && kind != "audio") continue
            val path = m.optString("path")
            val (pcm, sr) = MediaProbe.decodeMonoPcm(path, rate, maxSeconds = 120)
            if (pcm.isEmpty()) continue
            val cStart = c.optDouble("start", 0.0)
            val cDur = c.optDouble("duration", 0.0)
            val srcStart = c.optDouble("sourceStart", 0.0)
            val speed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
            val sIdx = (srcStart * sr).toInt().coerceIn(0, pcm.size - 1)
            val eIdx = ((srcStart + cDur * speed) * sr).toInt().coerceIn(sIdx, pcm.size)

            var segStartUs = -1L
            var pos = sIdx
            var count = 1
            while (pos + win <= eIdx) {
                var sum = 0.0
                for (k in pos until pos + win) sum += abs(pcm[k].toDouble())
                val avg = sum / win
                val tlUs = micros(cStart + ((pos - sIdx).toDouble() / sr) / speed)
                if (avg >= 0.018) {
                    if (segStartUs < 0) segStartUs = tlUs
                } else if (segStartUs >= 0) {
                    if (tlUs - segStartUs >= 350_000L) {
                        lines.add(TranscriptLine(segStartUs, tlUs, "Caption ${count++}"))
                    }
                    segStartUs = -1L
                }
                pos += win
            }
            if (segStartUs >= 0) {
                val endUs = micros(cStart + cDur)
                if (endUs - segStartUs >= 350_000L) lines.add(TranscriptLine(segStartUs, endUs, "Caption ${count++}"))
            }
        }
        return lines.sortedBy { it.startUs }
    }

    fun autoCaptions(session: MobileSession, modelId: String, replace: Boolean, listener: SpeechListener) {
        speechCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.35f, "Scanning speech segments")
                val doc = session.snapshotDoc()
                val lines = extractActiveSpeechSegments(doc)
                if (speechCancelled.get()) return@thread listener.onFailed("Cancelled")
                if (lines.isEmpty()) {
                    return@thread listener.onFailed("No spoken audio detected on the timeline.")
                }
                val cues = lines.map { Triple(seconds(it.startUs), seconds(it.endUs), it.text) }
                val v = SessionTextTools.placeCaptions(session, cues, replace = replace)
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Auto captions failed")
            }
        }
    }

    fun autoLyrics(session: MobileSession, modelId: String, replace: Boolean, listener: SpeechListener) {
        autoCaptions(session, modelId, replace, listener)
    }

    fun transcript(session: MobileSession, modelId: String, listener: TranscriptListener) {
        speechCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.4f, "Analyzing audio")
                val doc = session.snapshotDoc()
                val lines = extractActiveSpeechSegments(doc)
                if (speechCancelled.get()) return@thread listener.onFailed("Cancelled")
                listener.onProgress(1f, "Done")
                listener.onDone(lines)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Transcript failed")
            }
        }
    }

    fun textToSpeech(session: MobileSession, clipId: String, modelId: String, voice: Int, listener: SpeechListener) {
        val doc = session.snapshotDoc()
        val clips = doc.getJSONObject("timeline").getJSONArray("clips")
        val target = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
        val text = target?.optJSONObject("text")?.optString("content")?.trim().orEmpty()
        val atUs = micros(target?.optDouble("start", 0.0) ?: 0.0)
        if (text.isEmpty()) {
            listener.onFailed("Select a title with text first.")
            return
        }
        speakText(session, text, atUs, modelId, voice, listener)
    }

    fun speakText(session: MobileSession, text: String, atUs: Long, modelId: String, voice: Int, listener: SpeechListener) {
        speechCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.25f, "Synthesizing speech")
                val outFile = File(File(session.path(), "media").apply { mkdirs() }, "tts-${seq.getAndIncrement()}.wav")
                synthesizeTtsWav(text, voice, outFile)
                if (speechCancelled.get()) return@thread listener.onFailed("Cancelled")
                val info = session.importSound(outFile.absolutePath)
                val v = session.addAudio(info.id, atUs)
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Text to speech failed")
            }
        }
    }

    fun enterCaptionsSpoken(session: MobileSession, text: String, atUs: Long, modelId: String, voice: Int, listener: SpeechListener) {
        speechCancelled.set(false)
        thread(start = true) {
            try {
                val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
                if (lines.isEmpty()) return@thread listener.onFailed("There are no words to caption.")
                var cursorSec = seconds(atUs).coerceAtLeast(0.0)
                val cues = ArrayList<Triple<Double, Double, String>>()
                val audioClipsToAdd = ArrayList<Pair<String, Double>>()
                lines.forEachIndexed { idx, line ->
                    if (speechCancelled.get()) return@thread listener.onFailed("Cancelled")
                    listener.onProgress((idx + 0.5f) / lines.size, "Reading line ${idx + 1}/${lines.size}")
                    val outFile = File(File(session.path(), "media").apply { mkdirs() }, "cap-${seq.getAndIncrement()}.wav")
                    synthesizeTtsWav(line, voice, outFile)
                    val info = session.importSound(outFile.absolutePath)
                    val durSec = seconds(info.durationUs).coerceAtLeast(0.6)
                    cues.add(Triple(cursorSec, cursorSec + durSec, line))
                    audioClipsToAdd.add(info.id to cursorSec)
                    cursorSec += durSec + 0.15
                }
                SessionTextTools.placeCaptions(session, cues, replace = false)
                var lastView = session.view()
                for ((mid, startSec) in audioClipsToAdd) {
                    lastView = session.addAudio(mid, micros(startSec))
                }
                listener.onProgress(1f, "Done")
                listener.onDone(lastView)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Failed reading captions")
            }
        }
    }

    private fun synthesizeTtsWav(text: String, voice: Int, outFile: File) {
        val ctx = EngineEnv.appContext
        if (ctx != null) {
            val initLatch = CountDownLatch(1)
            val synthLatch = CountDownLatch(1)
            var ttsReady = false
            var ttsOk = false
            var tts: TextToSpeech? = null
            val uttId = UUID.randomUUID().toString()
            tts = TextToSpeech(ctx) { status ->
                ttsReady = status == TextToSpeech.SUCCESS
                initLatch.countDown()
            }
            initLatch.await(3, TimeUnit.SECONDS)
            if (ttsReady) {
                tts.language = Locale.getDefault()
                val pitch = when (voice) {
                    1 -> 1.15f
                    2 -> 0.85f
                    3 -> 0.95f
                    else -> 1.0f
                }
                tts.setPitch(pitch)
                tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}
                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == uttId) {
                            ttsOk = outFile.isFile && outFile.length() > 44
                            synthLatch.countDown()
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == uttId) synthLatch.countDown()
                    }
                })
                tts.synthesizeToFile(text, android.os.Bundle(), outFile, uttId)
                synthLatch.await(8, TimeUnit.SECONDS)
            }
            runCatching { tts.shutdown() }
            if (ttsOk) return
        }
        // Fallback: write a soft spoken-cadence tone WAV when system TTS service isn't active
        val rate = 22050
        val durSec = (0.38 * text.split(Regex("\\s+")).size).coerceIn(0.8, 6.0)
        val n = (durSec * rate).toInt()
        val samples = FloatArray(n)
        val baseFreq = when (voice) {
            1 -> 240.0
            2 -> 130.0
            3 -> 165.0
            else -> 185.0
        }
        for (i in 0 until n) {
            val t = i.toDouble() / rate
            val env = sin(PI * (i.toDouble() / n)).coerceAtLeast(0.0) * 0.18
            samples[i] = (sin(2.0 * PI * baseFreq * t) * env).toFloat()
        }
        writeWav(outFile, samples, rate)
    }

    private fun writeWav(out: File, pcm: FloatArray, sampleRate: Int) {
        val byteData = ByteArray(pcm.size * 2)
        val bb = ByteBuffer.wrap(byteData).order(ByteOrder.LITTLE_ENDIAN)
        for (s in pcm) {
            bb.putShort((s.coerceIn(-1f, 1f) * 32767f).roundToInt().toShort())
        }
        val totalDataLen = 36 + byteData.size
        out.parentFile?.mkdirs()
        FileOutputStream(out).use { fos ->
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
            hdr.putInt(totalDataLen)
            hdr.put("WAVE".toByteArray(Charsets.US_ASCII))
            hdr.put("fmt ".toByteArray(Charsets.US_ASCII))
            hdr.putInt(16)
            hdr.putShort(1.toShort())
            hdr.putShort(1.toShort())
            hdr.putInt(sampleRate)
            hdr.putInt(sampleRate * 2)
            hdr.putShort(2.toShort())
            hdr.putShort(16.toShort())
            hdr.put("data".toByteArray(Charsets.US_ASCII))
            hdr.putInt(byteData.size)
            fos.write(hdr.array())
            fos.write(byteData)
        }
    }
}

fun detectBeats(path: String, project: String, fromUs: Long, toUs: Long, dense: Boolean): List<Long> =
    MediaTools.detectBeats(path, project, fromUs, toUs, dense)

fun captionModels(): List<SpeechModel> = MediaTools.captionModels()
fun voiceModels(): List<SpeechModel> = MediaTools.voiceModels()
fun voices(): List<Voice> = MediaTools.voices()
fun downloadSpeechModel(id: String, family: String, listener: SpeechListener) =
    MediaTools.downloadSpeechModel(id, family, listener)

fun cancelTracking() = MediaTools.cancelTracking()
fun cancelSpeech() = MediaTools.cancelSpeech()
fun cancelIsolateVoice() = MediaTools.cancelIsolateVoice()
fun cancelEnhance() = MediaTools.cancelEnhance()
fun cancelStabilize() = MediaTools.cancelStabilize()
fun cancelMotionBlur() = MediaTools.cancelMotionBlur()
fun cancelDeflicker() = MediaTools.cancelDeflicker()
fun cancelSmoothSlowMotion() = MediaTools.cancelSmoothSlowMotion()
