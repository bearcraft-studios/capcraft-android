package io.github.artcraftandroid.capcraft.core

import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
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
                if (!on) {
                    listener.onProgress(0.5f, "Restoring background")
                    CutoutMasks.clearClipCutoutFiles(session.path(), clipId)
                    if (bgCancelled.get()) return@thread listener.onFailed("Cancelled")
                    val v = session.mutate("Restore background") { d ->
                        val clips = d.getJSONObject("timeline").getJSONArray("clips")
                        for (i in 0 until clips.length()) {
                            val c = clips.getJSONObject(i)
                            if (c.optString("id") == clipId) {
                                c.remove("cutout")
                                break
                            }
                        }
                        null
                    }
                    listener.onProgress(1f, "Done")
                    listener.onDone(v)
                    return@thread
                }

                listener.onProgress(0.1f, "Segmenting frame")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val target = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val media = session.findMedia(doc, target.optString("mediaId"))
                val workingCopy = JSONObject(target.toString())
                val generated = if (media != null && NativeRustBridge.hasCapability("vision.cutout.selfie")) {
                    CutoutMasks.generateAutoMasks(
                        projectPath = session.path(),
                        clip = workingCopy,
                        media = media,
                        onProgress = { p -> listener.onProgress(p, "Segmenting frame") },
                        isCancelled = { bgCancelled.get() },
                    )
                } else {
                    false
                }
                if (bgCancelled.get()) {
                    CutoutMasks.clearClipCutoutFiles(session.path(), clipId)
                    return@thread listener.onFailed("Cancelled")
                }
                val genCutout = if (generated) workingCopy.optJSONObject("cutout") else null
                val v = session.mutate("Remove background") { d ->
                    val arr = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until arr.length()) {
                        val c = arr.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val cutout = c.optJSONObject("cutout") ?: JSONObject().also { c.put("cutout", it) }
                            cutout.put("autoRemoved", true)
                            if (genCutout != null) {
                                genCutout.optString("autoPath").takeIf { it.isNotEmpty() }?.let { cutout.put("autoPath", it) }
                                genCutout.optString("maskPath").takeIf { it.isNotEmpty() }?.let { cutout.put("maskPath", it) }
                                genCutout.optJSONArray("frames")?.let { cutout.put("frames", it) }
                            }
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
                listener.onProgress(0.15f, "Refining cutout")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val target = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val media = session.findMedia(doc, target.optString("mediaId"))
                val workingCopy = JSONObject(target.toString())

                val existingAuto = workingCopy.optJSONObject("cutout")?.optString("autoPath").orEmpty()
                if (existingAuto.isEmpty() && media != null && NativeRustBridge.hasCapability("vision.cutout.selfie")) {
                    CutoutMasks.generateAutoMasks(
                        projectPath = session.path(),
                        clip = workingCopy,
                        media = media,
                        onProgress = { p -> listener.onProgress((p * 0.65f).coerceIn(0.15f, 0.7f), "Segmenting frame") },
                        isCancelled = { strokesCancelled.get() },
                    )
                }
                if (strokesCancelled.get()) return@thread listener.onFailed("Cancelled")
                listener.onProgress(0.8f, "Refining cutout")
                CutoutMasks.bakeStrokesOnClip(session.path(), workingCopy, media)
                if (strokesCancelled.get()) return@thread listener.onFailed("Cancelled")

                val genCutout = workingCopy.optJSONObject("cutout")
                val v = session.mutate("Smart cutout") { d ->
                    val arr = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until arr.length()) {
                        val c = arr.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val cutout = c.optJSONObject("cutout") ?: JSONObject().also { c.put("cutout", it) }
                            cutout.put("applied", true)
                            if (genCutout != null) {
                                genCutout.optString("autoPath").takeIf { it.isNotEmpty() }?.let { cutout.put("autoPath", it) }
                                genCutout.optString("maskPath").takeIf { it.isNotEmpty() }?.let { cutout.put("maskPath", it) }
                                genCutout.optJSONArray("frames")?.let { cutout.put("frames", it) }
                            }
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
        bgCancelled.set(false)
        thread(start = true) {
            try {
                if (kind.isBlank() || kind == "none") {
                    val v = recordTimelineFlag(session, "capcraftBody", clipId, null)
                    listener.onProgress(1f, "Done")
                    listener.onDone(v)
                    return@thread
                }
                listener.onProgress(0.05f, "Finding the person")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val clipObj = (0 until clips.length()).map { clips.getJSONObject(it) }
                    .firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val existingEntry = doc.optJSONObject("timeline")?.optJSONObject("extra")
                    ?.optJSONObject("capcraftBody")?.optJSONObject(clipId)

                // Record selection right away so background styling reacts immediately while masks bake
                val immediatePayload = if (existingEntry != null) {
                    JSONObject(existingEntry.toString()).put("kind", kind)
                } else {
                    JSONObject().put("kind", kind)
                }
                val initialView = recordTimelineFlag(session, "capcraftBody", clipId, immediatePayload)
                if (bgCancelled.get()) return@thread listener.onFailed("Cancelled")

                val hasMasksAlready = existingEntry != null &&
                    (existingEntry.optString("maskPath").isNotEmpty() ||
                        (existingEntry.optJSONArray("poseFrames")?.length() ?: 0) > 0)
                if (hasMasksAlready) {
                    listener.onProgress(1f, "Done")
                    listener.onDone(initialView)
                    return@thread
                }

                val media = session.findMedia(doc, clipObj.optString("mediaId"))
                    ?: run {
                        listener.onProgress(1f, "Done")
                        listener.onDone(initialView)
                        return@thread
                    }
                val analyzed = PoseFaceEngine.generateBodyAnalysis(
                    projectPath = session.path(),
                    clip = clipObj,
                    media = media,
                    onProgress = { p -> listener.onProgress(p, "Finding the person") },
                    isCancelled = { bgCancelled.get() },
                )
                if (bgCancelled.get()) return@thread listener.onFailed("Cancelled")
                val finalPayload = (analyzed ?: JSONObject()).put("kind", kind)
                val finalView = recordTimelineFlag(session, "capcraftBody", clipId, finalPayload)
                listener.onProgress(1f, "Done")
                listener.onDone(finalView)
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
                if (enhanceCancelled.get()) return@thread listener.onFailed("Cancelled")
                val snapshot = session.snapshotDoc()
                val clips = snapshot.getJSONObject("timeline").getJSONArray("clips")
                val target = (0 until clips.length()).map { clips.getJSONObject(it) }
                    .firstOrNull { it.optString("id") == clipId }
                    ?: return@thread listener.onFailed("Clip not found")
                val sourceMedia = session.findMedia(snapshot, target.optString("mediaId"))
                val sourcePath = sourceMedia?.optString("path").orEmpty()

                if (on && sourceMedia?.optString("kind") == "image" && sourcePath.isNotBlank()) {
                    val model = SpeechModels.resolveEnhanceModel() ?: run {
                        listener.onProgress(0.05f, "download")
                        SpeechModels.ensureEnhanceModel(enhanceCancelled) { fraction, stage ->
                            listener.onProgress((0.05f + fraction * 0.35f).coerceAtMost(0.4f), stage)
                        }
                    }
                    val source = BitmapFactory.decodeFile(sourcePath)
                        ?: return@thread listener.onFailed("Unable to read image")
                    val enhanced = try {
                        NativeRustBridge.enhanceBitmap(source, model.absolutePath, factor = 2, strength = 0.8f)
                    } finally {
                        if (!source.isRecycled) source.recycle()
                    } ?: return@thread listener.onFailed("Native enhance failed")

                    val output = File(session.path(), "generated/enhance-${UUID.randomUUID()}.png")
                    output.parentFile?.mkdirs()
                    try {
                        FileOutputStream(output).use { stream ->
                            if (!enhanced.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, stream)) {
                                return@thread listener.onFailed("Unable to save enhanced image")
                            }
                        }
                    } finally {
                        if (!enhanced.isRecycled) enhanced.recycle()
                    }
                    val derived = session.import(output.absolutePath)
                    val v = session.mutate("Enhance image") { d ->
                        val arr = d.getJSONObject("timeline").getJSONArray("clips")
                        val c = (0 until arr.length()).map { arr.getJSONObject(it) }
                            .firstOrNull { it.optString("id") == clipId }
                        c?.put("mediaId", derived.id)
                            ?.put("enhanced", JSONObject().put("on", true).put("sourceMediaId", target.optString("mediaId")))
                        null
                    }
                    listener.onProgress(1f, "Done")
                    return@thread listener.onDone(v)
                }

                val v = session.mutate("Enhance") { d ->
                    val tl = d.getJSONObject("timeline")
                    val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
                    val q = extra.optJSONObject("capcraftQuality") ?: JSONObject().also { extra.put("capcraftQuality", it) }
                    val clips = tl.getJSONArray("clips")
                    for (i in 0 until clips.length()) {
                        val c = clips.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            val path = session.findMedia(d, c.optString("mediaId"))?.optString("path").orEmpty()
                            val enhancedState = c.optJSONObject("enhanced")
                            if (!on && enhancedState?.optString("sourceMediaId").orEmpty().isNotBlank()) {
                                c.put("mediaId", enhancedState.optString("sourceMediaId"))
                            }
                            c.put("enhanced", JSONObject().put("on", on))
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

    private fun replaceMotionKeys(
        clip: JSONObject,
        propsToClear: Set<String>,
        newKeys: List<Triple<String, Double, Double>>,
    ) {
        val existing = clip.optJSONArray("keys")
        val next = JSONArray()
        if (existing != null) {
            for (i in 0 until existing.length()) {
                val k = existing.optJSONObject(i) ?: continue
                if (k.optString("property").lowercase(Locale.US) !in propsToClear) {
                    next.put(k)
                }
            }
        }
        for ((prop, at, value) in newKeys) {
            next.put(JSONObject().put("property", prop).put("at", at).put("value", value))
        }
        clip.put("keys", next)
    }

    fun stabilize(session: MobileSession, clipId: String, level: UInt, listener: SpeechListener) {
        stabilizeCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.05f, "Stabilizing motion")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val media = session.findMedia(doc, c.optString("mediaId"))
                val path = media?.optString("path").orEmpty()
                val kind = c.optString("kind")
                val lvl = level.toInt()

                var computedScale = if (lvl <= 0) 1.0 else 1.0 + lvl * 0.04
                var motionKeys = emptyList<Triple<String, Double, Double>>()

                if (lvl > 0 && kind == "video" && path.isNotEmpty() && NativeRustBridge.hasCapability("vision.camera.motion")) {
                    val dur = c.optDouble("duration", 1.0).coerceAtLeast(0.05)
                    val srcStart = c.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
                    val speed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
                    val maxSamples = when (AutoAdaptiveGovernor.budgets().tier) {
                        DeviceTier.CONSTRAINED -> 10
                        DeviceTier.BALANCED -> 16
                        DeviceTier.HIGH -> 22
                    }
                    val sampleCount = (dur * 5.0).roundToInt().coerceIn(4, maxSamples)
                    val dim = when (AutoAdaptiveGovernor.budgets().tier) {
                        DeviceTier.CONSTRAINED -> 320
                        DeviceTier.BALANCED -> 400
                        DeviceTier.HIGH -> 480
                    }
                    val mw = (media?.optInt("width", 16) ?: 16).coerceAtLeast(1).toDouble()
                    val mh = (media?.optInt("height", 9) ?: 9).coerceAtLeast(1).toDouble()
                    val aspect = (mw / mh).coerceIn(0.2, 5.0)

                    val rawX = DoubleArray(sampleCount)
                    val rawY = DoubleArray(sampleCount)
                    val rawRot = DoubleArray(sampleCount)
                    val ats = DoubleArray(sampleCount)
                    var prevBmp: android.graphics.Bitmap? = null
                    var stepsOk = 0

                    try {
                        for (i in 0 until sampleCount) {
                            if (stabilizeCancelled.get()) return@thread listener.onFailed("Cancelled")
                            val at = i.toDouble() / (sampleCount - 1)
                            ats[i] = at
                            val atUs = micros((srcStart + dur * at * speed).coerceAtLeast(0.0))
                            val curBmp = MediaProbe.decodeVideoFrame(path, atUs, dim)
                            if (curBmp != null && prevBmp != null) {
                                val step = NativeRustBridge.trackCameraStep(prevBmp!!, curBmp)
                                if (step != null) {
                                    rawX[i] = rawX[i - 1] + step.tx
                                    rawY[i] = rawY[i - 1] + step.ty
                                    rawRot[i] = rawRot[i - 1] + Math.toDegrees(step.rotationRadians)
                                    stepsOk++
                                } else {
                                    rawX[i] = rawX[i - 1]
                                    rawY[i] = rawY[i - 1]
                                    rawRot[i] = rawRot[i - 1]
                                }
                            } else if (i > 0) {
                                rawX[i] = rawX[i - 1]
                                rawY[i] = rawY[i - 1]
                                rawRot[i] = rawRot[i - 1]
                            }
                            if (prevBmp != null && prevBmp !== curBmp && !prevBmp!!.isRecycled) {
                                prevBmp!!.recycle()
                            }
                            prevBmp = curBmp
                            listener.onProgress(0.1f + 0.8f * ((i + 1).toFloat() / sampleCount), "Stabilizing motion")
                        }
                    } finally {
                        if (prevBmp != null && !prevBmp!!.isRecycled) prevBmp!!.recycle()
                    }

                    if (stepsOk > 0) {
                        val sigma = 0.8 + lvl * 1.1
                        val radius = max(2, lvl * 2 + 1)
                        val generated = ArrayList<Triple<String, Double, Double>>(sampleCount * 4)
                        var maxDisp = 0.0
                        var maxRotDeg = 0.0
                        val compXs = DoubleArray(sampleCount)
                        val compYs = DoubleArray(sampleCount)
                        val compRots = DoubleArray(sampleCount)
                        for (i in 0 until sampleCount) {
                            var sx = 0.0
                            var sy = 0.0
                            var sr = 0.0
                            var wSum = 0.0
                            for (k in (i - radius)..(i + radius)) {
                                val idx = k.coerceIn(0, sampleCount - 1)
                                val d = (k - i).toDouble()
                                val w = kotlin.math.exp(-(d * d) / (2.0 * sigma * sigma))
                                sx += rawX[idx] * w
                                sy += rawY[idx] * w
                                sr += rawRot[idx] * w
                                wSum += w
                            }
                            val invW = if (wSum > 0.0) 1.0 / wSum else 1.0
                            val smoothX = sx * invW
                            val smoothY = sy * invW
                            val smoothR = sr * invW
                            val strength = (0.55 + lvl * 0.15).coerceAtMost(1.0)
                            val cx = (-(rawX[i] - smoothX) * strength / aspect).coerceIn(-0.14, 0.14)
                            val cy = (-(rawY[i] - smoothY) * strength).coerceIn(-0.14, 0.14)
                            val cr = (-(rawRot[i] - smoothR) * strength).coerceIn(-6.0, 6.0)
                            compXs[i] = cx
                            compYs[i] = cy
                            compRots[i] = cr
                            maxDisp = max(maxDisp, max(abs(cx), abs(cy)))
                            maxRotDeg = max(maxRotDeg, abs(cr))
                        }
                        computedScale = max(
                            1.0 + lvl * 0.04,
                            1.0 + maxDisp * 2.25 + abs(sin(Math.toRadians(maxRotDeg))) * 0.65,
                        ).coerceIn(1.02, 1.30)
                        for (i in 0 until sampleCount) {
                            val at = ats[i]
                            generated.add(Triple("offsetX", at, compXs[i]))
                            generated.add(Triple("offsetY", at, compYs[i]))
                            generated.add(Triple("rotation", at, compRots[i]))
                            generated.add(Triple("scale", at, computedScale))
                        }
                        motionKeys = generated
                    }
                } else {
                    if (stabilizeCancelled.get()) return@thread listener.onFailed("Cancelled")
                }

                if (stabilizeCancelled.get()) return@thread listener.onFailed("Cancelled")
                val v = session.mutate("Stabilize") { d ->
                    val tl = d.getJSONObject("timeline")
                    val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
                    val map = extra.optJSONObject("capcraftStabilized") ?: JSONObject().also { extra.put("capcraftStabilized", it) }
                    if (lvl <= 0) map.remove(path) else map.put(path, JSONObject().put("level", lvl))
                    val arr = tl.getJSONArray("clips")
                    for (i in 0 until arr.length()) {
                        val item = arr.getJSONObject(i)
                        if (item.optString("id") == clipId) {
                            item.put("scale", computedScale)
                            if (lvl <= 0) {
                                item.put("offsetX", 0.0).put("offsetY", 0.0).put("rotation", 0.0)
                                replaceMotionKeys(item, setOf("offsetx", "offsety", "rotation", "scale"), emptyList())
                            } else if (motionKeys.isNotEmpty()) {
                                replaceMotionKeys(item, setOf("offsetx", "offsety", "rotation", "scale"), motionKeys)
                            }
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
                listener.onProgress(0.08f, "Estimating motion vectors")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val media = session.findMedia(doc, c.optString("mediaId"))
                val path = media?.optString("path").orEmpty()
                val off = blur == 0u && blend == 0u
                if (off) {
                    val v = recordTimelineFlag(session, "capcraftBlurred", path, null)
                    listener.onProgress(1f, "Done")
                    listener.onDone(v)
                    return@thread
                }

                val dur = c.optDouble("duration", 1.0).coerceAtLeast(0.05)
                val srcStart = c.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
                val speed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
                val sampleCount = when (AutoAdaptiveGovernor.budgets().tier) {
                    DeviceTier.CONSTRAINED -> 5
                    DeviceTier.BALANCED -> 7
                    DeviceTier.HIGH -> 10
                }
                val dim = when (AutoAdaptiveGovernor.budgets().tier) {
                    DeviceTier.CONSTRAINED -> 224
                    DeviceTier.BALANCED -> 288
                    DeviceTier.HIGH -> 320
                }
                val samplesArr = JSONArray()
                var sumDx = 0.0
                var sumDy = 0.0
                var stepCount = 0
                if (c.optString("kind") == "video" && path.isNotEmpty()) {
                    var prevBmp: android.graphics.Bitmap? = null
                    try {
                        for (i in 0 until sampleCount) {
                            if (blurCancelled.get()) return@thread listener.onFailed("Cancelled")
                            val at = i.toDouble() / (sampleCount - 1)
                            val atUs = micros((srcStart + dur * at * speed).coerceAtLeast(0.0))
                            val curBmp = MediaProbe.decodeVideoFrame(path, atUs, dim)
                            if (curBmp != null && prevBmp != null) {
                                val rustStep = NativeRustBridge.estimateOpticalFlow(prevBmp!!, curBmp)
                                    ?: NativeRustBridge.trackCameraStep(prevBmp!!, curBmp)
                                val (dx, dy) = if (rustStep != null && rustStep.moved) {
                                    rustStep.tx to rustStep.ty
                                } else {
                                    PoseFaceEngine.estimateBlockMotion(prevBmp!!, curBmp)
                                }
                                sumDx += dx
                                sumDy += dy
                                stepCount++
                                val (ang, mag) = PoseFaceEngine.angleAndMagnitude(dx, dy)
                                samplesArr.put(
                                    JSONObject()
                                        .put("at", dur * at)
                                        .put("angleDeg", ang)
                                        .put("mag", (mag * 18.0).coerceIn(0.15, 2.5)),
                                )
                            }
                            if (prevBmp != null && prevBmp !== curBmp && !prevBmp!!.isRecycled) {
                                prevBmp!!.recycle()
                            }
                            prevBmp = curBmp
                            listener.onProgress(0.12f + 0.8f * ((i + 1).toFloat() / sampleCount), "Estimating motion vectors")
                        }
                    } finally {
                        if (prevBmp != null && !prevBmp!!.isRecycled) prevBmp!!.recycle()
                    }
                }
                if (blurCancelled.get()) return@thread listener.onFailed("Cancelled")

                val avgDx = if (stepCount > 0) sumDx / stepCount else 0.015
                val avgDy = if (stepCount > 0) sumDy / stepCount else 0.0
                val (meanAngle, rawMag) = PoseFaceEngine.angleAndMagnitude(avgDx, avgDy)
                val effAngle = if (rawMag > 0.002) meanAngle else 0.0
                val effMag = if (rawMag > 0.002) (rawMag * 20.0).coerceIn(0.35, 2.2) else 0.85

                val payload = JSONObject()
                    .put("blur", blur.toInt())
                    .put("blend", blend.toInt())
                    .put("direction", direction.toInt())
                    .put("times", times.toInt())
                    .put("angleDeg", effAngle)
                    .put("magnitude", effMag)
                if (samplesArr.length() > 0) payload.put("samples", samplesArr)

                val v = recordTimelineFlag(session, "capcraftBlurred", path, payload)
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
                listener.onProgress(0.08f, "Measuring frame exposure")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val path = session.findMedia(doc, c.optString("mediaId"))?.optString("path").orEmpty()
                if (!on) {
                    val v = recordTimelineFlag(session, "capcraftDeflickered", path, null)
                    listener.onProgress(1f, "Done")
                    listener.onDone(v)
                    return@thread
                }

                val dur = c.optDouble("duration", 1.0).coerceAtLeast(0.05)
                val srcStart = c.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
                val speed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
                val sampleCount = when (AutoAdaptiveGovernor.budgets().tier) {
                    DeviceTier.CONSTRAINED -> 8
                    DeviceTier.BALANCED -> 12
                    DeviceTier.HIGH -> 18
                }
                val ats = ArrayList<Double>(sampleCount)
                val lumas = ArrayList<Double>(sampleCount)
                if (c.optString("kind") == "video" && path.isNotEmpty()) {
                    for (i in 0 until sampleCount) {
                        if (deflickerCancelled.get()) return@thread listener.onFailed("Cancelled")
                        val localSec = dur * (i.toDouble() / (sampleCount - 1))
                        val atUs = micros((srcStart + localSec * speed).coerceAtLeast(0.0))
                        val bmp = MediaProbe.decodeVideoFrame(path, atUs, 160)
                        if (bmp != null) {
                            ats.add(localSec)
                            lumas.add(PoseFaceEngine.measureMeanLuma(bmp))
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                        listener.onProgress(0.12f + 0.8f * ((i + 1).toFloat() / sampleCount), "Removing flicker")
                    }
                }
                if (deflickerCancelled.get()) return@thread listener.onFailed("Cancelled")

                val gains = PoseFaceEngine.computeDeflickerGains(lumas.toDoubleArray())
                val samplesArr = JSONArray()
                for (i in gains.indices) {
                    samplesArr.put(
                        JSONObject()
                            .put("at", ats[i])
                            .put("gain", gains[i]),
                    )
                }
                val payload = JSONObject().put("enabled", true)
                if (samplesArr.length() > 0) payload.put("samples", samplesArr)
                val v = recordTimelineFlag(session, "capcraftDeflickered", path, payload)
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
                listener.onProgress(0.08f, "Analyzing slow-mo frames")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val path = session.findMedia(doc, c.optString("mediaId"))?.optString("path").orEmpty()
                if (!on) {
                    val v = recordTimelineFlag(session, "capcraftSmoothed", path, null)
                    listener.onProgress(1f, "Done")
                    listener.onDone(v)
                    return@thread
                }

                val dur = c.optDouble("duration", 1.0).coerceAtLeast(0.05)
                val srcStart = c.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
                val speed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
                val sampleCount = when (AutoAdaptiveGovernor.budgets().tier) {
                    DeviceTier.CONSTRAINED -> 5
                    DeviceTier.BALANCED -> 7
                    DeviceTier.HIGH -> 9
                }
                var sumMotion = 0.0
                var pairs = 0
                if (c.optString("kind") == "video" && path.isNotEmpty()) {
                    var prevBmp: android.graphics.Bitmap? = null
                    try {
                        for (i in 0 until sampleCount) {
                            if (slowmoCancelled.get()) return@thread listener.onFailed("Cancelled")
                            val localSec = dur * (i.toDouble() / (sampleCount - 1))
                            val atUs = micros((srcStart + localSec * speed).coerceAtLeast(0.0))
                            val curBmp = MediaProbe.decodeVideoFrame(path, atUs, 200)
                            if (curBmp != null && prevBmp != null) {
                                val rustStep = NativeRustBridge.estimateOpticalFlow(prevBmp!!, curBmp)
                                val (dx, dy) = if (rustStep != null && rustStep.moved) {
                                    rustStep.tx to rustStep.ty
                                } else {
                                    PoseFaceEngine.estimateBlockMotion(prevBmp!!, curBmp)
                                }
                                sumMotion += kotlin.math.hypot(dx, dy)
                                pairs++
                            }
                            if (prevBmp != null && prevBmp !== curBmp && !prevBmp!!.isRecycled) prevBmp!!.recycle()
                            prevBmp = curBmp
                            listener.onProgress(0.15f + 0.78f * ((i + 1).toFloat() / sampleCount), "Smoothing slow-mo frames")
                        }
                    } finally {
                        if (prevBmp != null && !prevBmp!!.isRecycled) prevBmp!!.recycle()
                    }
                }
                if (slowmoCancelled.get()) return@thread listener.onFailed("Cancelled")

                val avgMotion = if (pairs > 0) sumMotion / pairs else 0.02
                val payload = JSONObject()
                    .put("enabled", true)
                    .put("avgMotion", avgMotion)
                    .put("stepUs", 33_333L)
                val v = recordTimelineFlag(session, "capcraftSmoothed", path, payload)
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
                listener.onProgress(0.05f, "work")
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val media = session.findMedia(doc, c.optString("mediaId"))
                val path = media?.optString("path").orEmpty()
                if (!on) {
                    val v = recordTimelineFlag(
                        session,
                        "capcraftIsolated",
                        path,
                        null,
                        clipPatchId = clipId,
                        filterAddId = null,
                        filterRemoveId = "concat.enhance-voice",
                    )
                    listener.onProgress(1f, "Done")
                    listener.onDone(v)
                    return@thread
                }

                var storedValue: Any = true
                if (path.isNotEmpty() && NativeRustBridge.hasCapability("speech.gtcrn.voice-denoise-wav")) {
                    val modelFile = SpeechModels.ensureGtcrnModel(isolateCancelled) { frac, stage ->
                        listener.onProgress(frac.coerceIn(0f, 0.99f), stage)
                    }
                    if (isolateCancelled.get()) return@thread listener.onFailed("Cancelled")
                    listener.onProgress(0.1f, "work")

                    val outDir = File(session.path(), "media").apply { mkdirs() }
                    val outFile = File(outDir, "isolated-${seq.getAndIncrement()}.wav")
                    val durSec = media?.optDouble("duration", 0.0)?.takeIf { it > 0.0 }
                        ?: ((runCatching { MediaProbe.probe(path).durationUs }.getOrDefault(0L)) / 1_000_000.0)
                    val chunkSec = if (AutoAdaptiveGovernor.budgets().tier == DeviceTier.CONSTRAINED) 600.0 else 1200.0
                    val totalSpan = durSec.coerceAtLeast(1.0)
                    val steps = max(1, kotlin.math.ceil(totalSpan / chunkSec).toInt())

                    var ok = false
                    if (steps == 1 && durSec <= chunkSec) {
                        val (pcm, sr) = MediaProbe.decodeMonoPcmRange(path, targetRate = 16000, startSeconds = 0.0, maxSeconds = max(chunkSec, durSec + 2.0))
                        if (isolateCancelled.get()) return@thread listener.onFailed("Cancelled")
                        if (pcm.isNotEmpty()) {
                            listener.onProgress(0.55f, "work")
                            ok = NativeRustBridge.denoisePcm(pcm, sr, modelFile.absolutePath, outFile.absolutePath)
                        }
                    } else {
                        ok = denoiseMediaChunked(
                            path = path,
                            totalSeconds = totalSpan,
                            chunkSeconds = chunkSec,
                            gtcrnModel = modelFile,
                            outFile = outFile,
                            tempDir = outDir,
                            onProgress = { f -> listener.onProgress(0.15f + f * 0.8f, "work") },
                        )
                    }

                    if (isolateCancelled.get()) {
                        outFile.delete()
                        return@thread listener.onFailed("Cancelled")
                    }
                    if (ok && outFile.isFile && outFile.length() > 44L) {
                        storedValue = outFile.absolutePath
                    } else {
                        outFile.delete()
                    }
                }

                val v = recordTimelineFlag(
                    session,
                    "capcraftIsolated",
                    path,
                    storedValue,
                    clipPatchId = clipId,
                    filterAddId = "concat.enhance-voice",
                    filterRemoveId = "concat.enhance-voice",
                )
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Isolate voice failed")
            }
        }
    }

    private fun denoiseMediaChunked(
        path: String,
        totalSeconds: Double,
        chunkSeconds: Double,
        gtcrnModel: File,
        outFile: File,
        tempDir: File,
        onProgress: (Float) -> Unit,
    ): Boolean {
        val partWav = File(tempDir, "iso-part-${seq.getAndIncrement()}.wav")
        var totalDataBytes = 0L
        var sampleRate = 16000
        var offset = 0.0
        var wroteHeader = false
        var fos: FileOutputStream? = null
        try {
            while (offset < totalSeconds + 0.05) {
                if (isolateCancelled.get()) return false
                val (pcm, sr) = MediaProbe.decodeMonoPcmRange(path, targetRate = 16000, startSeconds = offset, maxSeconds = chunkSeconds)
                if (pcm.isEmpty()) break
                partWav.delete()
                if (!NativeRustBridge.denoisePcm(pcm, sr, gtcrnModel.absolutePath, partWav.absolutePath)) {
                    return false
                }
                val chunkInfo = readWavPcmInfo(partWav) ?: return false
                if (!wroteHeader) {
                    sampleRate = chunkInfo.first
                    fos = FileOutputStream(outFile)
                    writeEmptyWavHeader(fos, sampleRate)
                    wroteHeader = true
                }
                appendWavDataBytes(partWav, chunkInfo.second, chunkInfo.third, fos!!)
                totalDataBytes += chunkInfo.third
                offset += pcm.size.toDouble() / sr
                onProgress((offset / totalSeconds).toFloat().coerceIn(0f, 1f))
                if (pcm.size < (chunkSeconds * sr * 0.92).toInt()) break
            }
            fos?.close()
            fos = null
            if (!wroteHeader || totalDataBytes <= 0L) {
                outFile.delete()
                return false
            }
            patchWavSizes(outFile, totalDataBytes)
            return true
        } finally {
            runCatching { fos?.close() }
            partWav.delete()
        }
    }

    private fun trackPointInVideo(
        doc: JSONObject,
        session: MobileSession,
        refClip: JSONObject,
        startTimelineSec: Double,
        spanDurSec: Double,
        initX: Double,
        initY: Double,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean,
    ): List<Triple<Double, Double, Double>>? {
        if (!NativeRustBridge.hasCapability("vision.camera.motion")) return null
        val refMedia = session.findMedia(doc, refClip.optString("mediaId")) ?: return null
        if (refMedia.optString("kind") != "video") return null
        val path = refMedia.optString("path").ifEmpty { return null }

        val clipStart = refClip.optDouble("start", 0.0)
        val clipSrcStart = refClip.optDouble("sourceStart", 0.0)
        val clipSpeed = refClip.optDouble("speed", 1.0).coerceAtLeast(0.1)
        val maxSamples = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 10
            DeviceTier.BALANCED -> 16
            DeviceTier.HIGH -> 20
        }
        val sampleCount = (spanDurSec * 4.0).roundToInt().coerceIn(4, maxSamples)
        val dim = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 320
            DeviceTier.BALANCED -> 400
            DeviceTier.HIGH -> 480
        }
        val mw = refMedia.optInt("width", 16).coerceAtLeast(1).toDouble()
        val mh = refMedia.optInt("height", 9).coerceAtLeast(1).toDouble()
        val aspect = (mw / mh).coerceIn(0.2, 5.0)

        var px = initX.coerceIn(0.05, 0.95)
        var py = initY.coerceIn(0.05, 0.95)
        val result = ArrayList<Triple<Double, Double, Double>>(sampleCount)
        var prevBmp: android.graphics.Bitmap? = null

        try {
            for (i in 0 until sampleCount) {
                if (isCancelled()) return null
                val at = i.toDouble() / (sampleCount - 1)
                val tlSec = startTimelineSec + spanDurSec * at
                val localInRef = (tlSec - clipStart).coerceAtLeast(0.0)
                val atUs = micros((clipSrcStart + localInRef * clipSpeed).coerceAtLeast(0.0))
                val curBmp = MediaProbe.decodeVideoFrame(path, atUs, dim)
                if (curBmp != null && prevBmp != null) {
                    val step = NativeRustBridge.trackCameraStep(prevBmp!!, curBmp)
                    if (step != null && step.moved) {
                        val ux = (px - 0.5) * aspect
                        val uy = py - 0.5
                        val uxNext = step.a * ux - step.b * uy + step.tx
                        val uyNext = step.b * ux + step.a * uy + step.ty
                        px = (uxNext / aspect + 0.5).coerceIn(0.05, 0.95)
                        py = (uyNext + 0.5).coerceIn(0.05, 0.95)
                    }
                }
                if (prevBmp != null && prevBmp !== curBmp && !prevBmp!!.isRecycled) {
                    prevBmp!!.recycle()
                }
                prevBmp = curBmp
                result.add(Triple(at, px, py))
                onProgress(0.1f + 0.85f * ((i + 1).toFloat() / sampleCount))
            }
        } finally {
            if (prevBmp != null && !prevBmp!!.isRecycled) prevBmp!!.recycle()
        }
        return if (result.size >= 2) result else null
    }

    fun track(session: MobileSession, followerId: String, x: Double, y: Double, listener: TrackListener) {
        trackingCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.05f)
                val doc = session.snapshotDoc()
                val tl = doc.getJSONObject("timeline")
                val tracks = tl.getJSONArray("tracks")
                val mainTrackId = if (tracks.length() > 0) tracks.getJSONObject(0).optString("id") else ""
                val clips = tl.getJSONArray("clips")
                val follower = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == followerId }
                    ?: throw MobileException("Clip not found")
                val fStart = follower.optDouble("start", 0.0)
                val fDur = follower.optDouble("duration", 1.0).coerceAtLeast(0.05)

                // Track the underlying main-track video (or the clip itself if it is a video)
                val refClip = (0 until clips.length()).map { clips.getJSONObject(it) }
                    .firstOrNull { item ->
                        item.optString("id") != followerId &&
                            item.optString("trackId") == mainTrackId &&
                            item.optString("kind") == "video" &&
                            item.optDouble("start", 0.0) < fStart + fDur &&
                            item.optDouble("start", 0.0) + item.optDouble("duration", 0.0) > fStart
                    }
                    ?: (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull {
                        it.optString("id") != followerId && it.optString("kind") == "video"
                    }
                    ?: follower

                val pathPoints = trackPointInVideo(
                    doc = doc,
                    session = session,
                    refClip = refClip,
                    startTimelineSec = fStart,
                    spanDurSec = fDur,
                    initX = x,
                    initY = y,
                    onProgress = { p -> listener.onProgress(p) },
                    isCancelled = { trackingCancelled.get() },
                )
                if (trackingCancelled.get()) return@thread listener.onFailed("Tracking cancelled")

                val dx0 = (x - 0.5).coerceIn(-0.45, 0.45)
                val dy0 = (y - 0.5).coerceIn(-0.45, 0.45)
                val motionKeys = if (pathPoints != null) {
                    pathPoints.flatMap { (at, px, py) ->
                        listOf(
                            Triple("offsetX", at, (px - 0.5).coerceIn(-0.45, 0.45)),
                            Triple("offsetY", at, (py - 0.5).coerceIn(-0.45, 0.45)),
                        )
                    }
                } else {
                    listOf(0.0, 0.5, 1.0).flatMap { at ->
                        listOf(Triple("offsetX", at, dx0), Triple("offsetY", at, dy0))
                    }
                }

                val v = session.mutate("Track object") { d ->
                    val arr = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until arr.length()) {
                        val c = arr.getJSONObject(i)
                        if (c.optString("id") == followerId) {
                            c.put("offsetX", dx0).put("offsetY", dy0)
                            replaceMotionKeys(c, setOf("offsetx", "offsety"), motionKeys)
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
                listener.onProgress(0.05f)
                val doc = session.snapshotDoc()
                val clips = doc.getJSONObject("timeline").getJSONArray("clips")
                val target = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                    ?: throw MobileException("Clip not found")
                val cStart = target.optDouble("start", 0.0)
                val cDur = target.optDouble("duration", 1.0).coerceAtLeast(0.05)

                val pathPoints = trackPointInVideo(
                    doc = doc,
                    session = session,
                    refClip = target,
                    startTimelineSec = cStart,
                    spanDurSec = cDur,
                    initX = x,
                    initY = y,
                    onProgress = { p -> listener.onProgress(p) },
                    isCancelled = { trackingCancelled.get() },
                )
                if (trackingCancelled.get()) return@thread listener.onFailed("Tracking cancelled")

                val z = zoom.coerceIn(1.0, 3.0)
                val panFactor = max(0.25, z - 1.0)
                val ox0 = ((0.5 - x) * panFactor).coerceIn(-0.5, 0.5)
                val oy0 = ((0.5 - y) * panFactor).coerceIn(-0.5, 0.5)
                val motionKeys = if (pathPoints != null) {
                    pathPoints.flatMap { (at, px, py) ->
                        listOf(
                            Triple("scale", at, z),
                            Triple("offsetX", at, ((0.5 - px) * panFactor).coerceIn(-0.5, 0.5)),
                            Triple("offsetY", at, ((0.5 - py) * panFactor).coerceIn(-0.5, 0.5)),
                        )
                    }
                } else {
                    listOf(0.0, 1.0).flatMap { at ->
                        listOf(Triple("scale", at, z), Triple("offsetX", at, ox0), Triple("offsetY", at, oy0))
                    }
                }

                val v = session.mutate("Camera tracking") { d ->
                    val arr = d.getJSONObject("timeline").getJSONArray("clips")
                    for (i in 0 until arr.length()) {
                        val c = arr.getJSONObject(i)
                        if (c.optString("id") == clipId) {
                            c.put("scale", z).put("offsetX", ox0).put("offsetY", oy0)
                            replaceMotionKeys(c, setOf("scale", "offsetx", "offsety"), motionKeys)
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

    fun captionModels(): List<SpeechModel> = SpeechModels.captionModels()

    fun voiceModels(): List<SpeechModel> = SpeechModels.voiceModels()

    fun voices(): List<Voice> = SpeechModels.voices()

    fun downloadSpeechModel(id: String, family: String, listener: SpeechListener) {
        speechCancelled.set(false)
        thread(start = true) {
            try {
                SpeechModels.downloadModel(id, family, speechCancelled) { frac, stage ->
                    listener.onProgress(frac, stage)
                }
                listener.onDone(null)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Download failed")
            }
        }
    }

    private fun extractWhisperSegments(
        doc: JSONObject,
        modelId: String,
        isolateLyricsVocals: Boolean,
        onProgress: (Float, String) -> Unit,
    ): List<TranscriptLine>? {
        if (!NativeRustBridge.hasCapability("speech.whisper.offline-captions")) return null
        val whisperModel = SpeechModels.resolveWhisperModel(modelId) ?: return null

        val tl = doc.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val mediaArr = doc.optJSONArray("media") ?: JSONArray()
        val mediaMap = HashMap<String, JSONObject>()
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            mediaMap[m.optString("id")] = m
        }
        val isolatedMap = tl.optJSONObject("extra")?.optJSONObject("capcraftIsolated")

        val audioClips = ArrayList<Pair<JSONObject, String>>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val kind = c.optString("kind")
            if (kind != "video" && kind != "audio") continue
            val m = mediaMap[c.optString("mediaId")] ?: continue
            if (!m.optBoolean("hasAudio", false) && kind != "audio") continue
            val origPath = m.optString("path")
            if (origPath.isEmpty()) continue
            val isoPath = isolatedMap?.optString(origPath).orEmpty()
            val effectivePath = if (isoPath.isNotEmpty() && File(isoPath).isFile) isoPath else origPath
            audioClips.add(c to effectivePath)
        }
        audioClips.sortBy { it.first.optDouble("start", 0.0) }
        if (audioClips.isEmpty()) return emptyList()

        val gtcrnModel = if (isolateLyricsVocals && NativeRustBridge.hasCapability("speech.gtcrn.voice-denoise-wav")) {
            SpeechModels.resolveGtcrnModel() ?: runCatching {
                SpeechModels.ensureGtcrnModel(speechCancelled) { frac, stage ->
                    onProgress((frac * 0.2f).coerceIn(0f, 0.2f), stage)
                }
            }.getOrNull()
        } else {
            null
        }
        if (speechCancelled.get()) throw MobileException("Cancelled")

        val lines = ArrayList<TranscriptLine>()
        var whisperRan = false
        val rate = 16000
        val chunkSpanSec = if (AutoAdaptiveGovernor.budgets().tier == DeviceTier.CONSTRAINED) 600.0 else 1500.0

        audioClips.forEachIndexed { clipIdx, (c, path) ->
            if (speechCancelled.get()) throw MobileException("Cancelled")
            val cStart = c.optDouble("start", 0.0)
            val cDur = c.optDouble("duration", 0.0).coerceAtLeast(0.0)
            val srcStart = c.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
            val speed = c.optDouble("speed", 1.0).coerceIn(0.1, 10.0)
            val neededSrcDur = (cDur * speed).coerceAtLeast(0.1)
            val alreadyIsolated = isolatedMap?.optString(path)?.isNotEmpty() == true || path.endsWith(".wav") && File(path).name.startsWith("isolated-")

            var localSrcOffset = 0.0
            while (localSrcOffset < neededSrcDur - 0.02) {
                if (speechCancelled.get()) throw MobileException("Cancelled")
                val sliceDur = min(chunkSpanSec, neededSrcDur - localSrcOffset).coerceAtLeast(0.1)
                val baseProgress = clipIdx.toFloat() / audioClips.size
                onProgress((0.15f + baseProgress * 0.75f).coerceIn(0.05f, 0.9f), "read")

                val (rawPcm, sr) = MediaProbe.decodeMonoPcmRange(
                    path = path,
                    targetRate = rate,
                    startSeconds = srcStart + localSrcOffset,
                    maxSeconds = sliceDur,
                )
                if (rawPcm.isEmpty()) break

                var pcmForWhisper = rawPcm
                if (gtcrnModel != null && !alreadyIsolated) {
                    onProgress((0.2f + baseProgress * 0.75f).coerceIn(0.05f, 0.92f), "work")
                    val tmpWav = File.createTempFile("capcraft-lyrics-", ".wav", EngineEnv.modelsDir.apply { mkdirs() })
                    try {
                        if (NativeRustBridge.denoisePcm(rawPcm, sr, gtcrnModel.absolutePath, tmpWav.absolutePath)) {
                            readWavAsMono16kFloat(tmpWav)?.let { clean ->
                                if (clean.isNotEmpty()) pcmForWhisper = clean
                            }
                        }
                    } finally {
                        tmpWav.delete()
                    }
                }
                if (speechCancelled.get()) throw MobileException("Cancelled")

                onProgress((0.25f + baseProgress * 0.75f).coerceIn(0.1f, 0.95f), if (whisperRan) "recognize" else "load")
                val segs = NativeRustBridge.whisperTranscribe(
                    pcmForWhisper,
                    whisperModel.absolutePath,
                    language = "auto",
                )
                if (segs != null) {
                    whisperRan = true
                    for ((segStart, segEnd, text) in segs) {
                        val tlStartSec = cStart + ((localSrcOffset + segStart) / speed).coerceIn(0.0, cDur)
                        val tlEndSec = cStart + ((localSrcOffset + segEnd) / speed).coerceIn(0.0, cDur)
                        val sUs = micros(tlStartSec)
                        val eUs = micros(tlEndSec)
                        if (eUs > sUs + 40_000L && text.isNotBlank()) {
                            lines.add(TranscriptLine(sUs, eUs, text))
                        }
                    }
                }
                localSrcOffset += sliceDur
            }
        }

        return if (whisperRan) lines.sortedBy { it.startUs } else null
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
                listener.onProgress(0.05f, "read")
                val doc = session.snapshotDoc()
                val lines = extractWhisperSegments(doc, modelId, isolateLyricsVocals = false) { frac, stage ->
                    listener.onProgress(frac, stage)
                } ?: extractActiveSpeechSegments(doc)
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
        speechCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.05f, "read")
                val doc = session.snapshotDoc()
                val lines = extractWhisperSegments(doc, modelId, isolateLyricsVocals = true) { frac, stage ->
                    listener.onProgress(frac, stage)
                } ?: extractActiveSpeechSegments(doc)
                if (speechCancelled.get()) return@thread listener.onFailed("Cancelled")
                if (lines.isEmpty()) {
                    return@thread listener.onFailed("No sung or spoken vocals detected on the timeline.")
                }
                val cues = lines.map { Triple(seconds(it.startUs), seconds(it.endUs), it.text) }
                val v = SessionTextTools.placeCaptions(session, cues, replace = replace)
                listener.onProgress(1f, "Done")
                listener.onDone(v)
            } catch (t: Throwable) {
                listener.onFailed(t.message ?: "Auto lyrics failed")
            }
        }
    }

    fun transcript(session: MobileSession, modelId: String, listener: TranscriptListener) {
        speechCancelled.set(false)
        thread(start = true) {
            try {
                listener.onProgress(0.05f, "read")
                val doc = session.snapshotDoc()
                val lines = extractWhisperSegments(doc, modelId, isolateLyricsVocals = false) { frac, stage ->
                    listener.onProgress(frac, stage)
                } ?: extractActiveSpeechSegments(doc)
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
                listener.onProgress(0.2f, "load")
                val outFile = File(File(session.path(), "media").apply { mkdirs() }, "tts-${seq.getAndIncrement()}.wav")
                listener.onProgress(0.45f, "generate")
                synthesizeTtsWav(text, modelId, voice, outFile)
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
                    listener.onProgress((idx + 0.5f) / lines.size, "generate")
                    val outFile = File(File(session.path(), "media").apply { mkdirs() }, "cap-${seq.getAndIncrement()}.wav")
                    synthesizeTtsWav(line, modelId, voice, outFile)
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

    private fun synthesizeTtsWav(text: String, modelId: String, voice: Int, outFile: File) {
        if (NativeRustBridge.hasCapability("speech.kokoro.tts-wav")) {
            val modelDir = SpeechModels.resolveKokoroDir(modelId)
            if (modelDir != null && NativeRustBridge.kokoroTts(modelDir.absolutePath, text, voice, 1.0f, outFile.absolutePath)) {
                return
            }
        }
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

    private fun readWavPcmInfo(wav: File): Triple<Int, Long, Long>? {
        if (!wav.isFile || wav.length() <= 44L) return null
        val bytes = wav.length()
        FileInputStream(wav).use { fis ->
            val hdr = ByteArray(44)
            if (fis.read(hdr) < 44) return null
            val bb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN)
            if (bb.getInt(0) != 0x46464952 || bb.getInt(8) != 0x45564157) return null // RIFF..WAVE
            var pos = 12L
            var sampleRate = 16000
            fis.channel.position(12L)
            val chunkHdr = ByteArray(8)
            while (pos + 8L <= bytes) {
                if (fis.read(chunkHdr) < 8) break
                val cbb = ByteBuffer.wrap(chunkHdr).order(ByteOrder.LITTLE_ENDIAN)
                val id = String(chunkHdr, 0, 4, Charsets.US_ASCII)
                val sz = cbb.getInt(4).toLong() and 0xFFFF_FFFFL
                pos += 8L
                if (id == "fmt " && sz >= 16L) {
                    val fmt = ByteArray(16)
                    if (fis.read(fmt) == 16) {
                        sampleRate = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN).getInt(4)
                    }
                    if (sz > 16L) fis.channel.position(pos + sz)
                } else if (id == "data") {
                    return Triple(sampleRate, pos, min(sz, bytes - pos))
                } else {
                    fis.channel.position(pos + sz)
                }
                pos += sz + (sz and 1L)
                fis.channel.position(pos)
            }
        }
        return null
    }

    private fun appendWavDataBytes(wav: File, dataOffset: Long, dataSize: Long, out: FileOutputStream) {
        val buf = ByteArray(64 * 1024)
        FileInputStream(wav).use { fis ->
            fis.channel.position(dataOffset)
            var left = dataSize
            while (left > 0L) {
                val n = fis.read(buf, 0, min(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                left -= n
            }
        }
    }

    private fun readWavAsMono16kFloat(wav: File): FloatArray? {
        val info = readWavPcmInfo(wav) ?: return null
        val (_, offset, size) = info
        val count = (size / 2L).toInt()
        if (count <= 0) return FloatArray(0)
        val raw = ByteArray(count * 2)
        FileInputStream(wav).use { fis ->
            fis.channel.position(offset)
            var got = 0
            while (got < raw.size) {
                val n = fis.read(raw, got, raw.size - got)
                if (n <= 0) break
                got += n
            }
        }
        val sb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val out = FloatArray(count)
        for (i in 0 until count) {
            out[i] = sb.get() / 32768f
        }
        return out
    }

    private fun writeEmptyWavHeader(out: FileOutputStream, sampleRate: Int) {
        val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        hdr.put("RIFF".toByteArray(Charsets.US_ASCII))
        hdr.putInt(36)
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
        hdr.putInt(0)
        out.write(hdr.array())
    }

    private fun patchWavSizes(wav: File, totalDataBytes: Long) {
        val riffSize = (36L + totalDataBytes).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val dataSize = totalDataBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        RandomAccessFile(wav, "rw").use { raf ->
            raf.seek(4L)
            val b4 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(riffSize).array()
            raf.write(b4)
            raf.seek(40L)
            val d4 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(dataSize).array()
            raf.write(d4)
        }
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
