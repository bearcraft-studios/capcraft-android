package io.github.artcraftandroid.capcraft.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal object PlaybackEngine {
    const val SAMPLE_RATE = 48000

    internal data class AudibleClip(
        val id: String,
        val json: JSONObject,
        val path: String,
        val startSec: Double,
        val durSec: Double,
        val srcStartSec: Double,
        val speed: Double,
        val baseVolume: Double,
        val fadeIn: Double,
        val fadeOut: Double,
        val hasKeys: Boolean,
        val isBackgroundBed: Boolean,
        val source: StreamingAudioSource,
        val dsp: ClipDspProcessor,
    )

    internal class StereoExportMixer(
        private val sampleRate: Int,
        private val totalFrames: Long,
        private val clips: List<AudibleClip>,
    ) : Closeable {
        private val masterBus = StereoMasterBus(sampleRate)
        private val tmpLR = FloatArray(2)
        private val invRate = 1.0 / sampleRate
        private var cursorFrame: Long = 0L

        fun currentPtsUs(): Long = (cursorFrame * 1_000_000L) / sampleRate

        /**
         * Mixes up to [maxFrames] stereo frames into interleaved 16-bit PCM [outShorts] (`length >= maxFrames * 2`).
         * Returns the number of stereo frames written (`0` indicates EOF).
         */
        fun readNextStereoChunk(outShorts: ShortArray, maxFrames: Int): Int {
            val remaining = totalFrames - cursorFrame
            if (remaining <= 0L) return 0
            val frames = min(maxFrames.toLong(), remaining).toInt()
            val tStartSec = cursorFrame * invRate
            val midT = tStartSec + (frames * 0.5) * invRate
            val gains = DoubleArray(clips.size)
            for (cIdx in clips.indices) {
                val ac = clips[cIdx]
                val localMid = (midT - ac.startSec).coerceIn(0.0, ac.durSec)
                gains[cIdx] = if (ac.hasKeys) {
                    TimelineEngine.valueAt(ac.json, "volume", (localMid / ac.durSec.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0))
                } else {
                    ac.baseVolume
                }
            }

            val outLR = FloatArray(2)
            for (i in 0 until frames) {
                val t = tStartSec + i * invRate
                var fgL = 0f
                var fgR = 0f
                var bgL = 0f
                var bgR = 0f
                var hasFg = false
                var hasBg = false

                for (cIdx in clips.indices) {
                    val ac = clips[cIdx]
                    if (t < ac.startSec || t >= ac.startSec + ac.durSec) continue
                    val local = t - ac.startSec
                    val srcFramePos = (ac.srcStartSec + local * ac.speed) * sampleRate
                    if (!ac.source.readInterpolated(srcFramePos, synchronous = true, tmpLR)) continue
                    ac.dsp.processSample(tmpLR)
                    var gain = gains[cIdx]
                    if (ac.fadeIn > 0.001 && local < ac.fadeIn) gain *= (local / ac.fadeIn).coerceIn(0.0, 1.0)
                    if (ac.fadeOut > 0.001 && ac.durSec - local < ac.fadeOut) gain *= ((ac.durSec - local) / ac.fadeOut).coerceIn(0.0, 1.0)
                    val g = gain.toFloat()
                    val sL = tmpLR[0] * g
                    val sR = tmpLR[1] * g
                    if (ac.isBackgroundBed) {
                        bgL += sL
                        bgR += sR
                        hasBg = true
                    } else {
                        fgL += sL
                        fgR += sR
                        hasFg = true
                    }
                }

                masterBus.mixAndMasterSample(fgL, fgR, bgL, bgR, hasFg, hasBg, outLR)
                outShorts[i * 2] = (outLR[0] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                outShorts[i * 2 + 1] = (outLR[1] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
            }
            cursorFrame += frames
            return frames
        }

        override fun close() {
            clips.forEach { runCatching { it.source.release() } }
        }
    }

    @Volatile private var listener: PlaybackListener? = null
    private val playingFlag = AtomicBoolean(false)
    private val mutedFlag = AtomicBoolean(false)
    private val basePosUs = AtomicLong(0L)
    private val startedNano = AtomicLong(0L)
    @Volatile private var durationUs = 0L
    @Volatile private var audibleClips: List<AudibleClip> = emptyList()
    private val streamSources = ConcurrentHashMap<String, StreamingAudioSource>()
    private val masterBus = StereoMasterBus(SAMPLE_RATE)
    @Volatile private var audioThread: Thread? = null

    fun setListener(l: PlaybackListener) {
        listener = l
    }

    fun syncSession(session: MobileSession) {
        val doc = session.snapshotDoc()
        val tl = doc.optJSONObject("timeline") ?: return
        val tracks = tl.optJSONArray("tracks") ?: JSONArray()
        val mainTrackId = if (tracks.length() > 0) tracks.getJSONObject(0).optString("id") else ""
        val mutedTracks = HashSet<String>()
        for (i in 0 until tracks.length()) {
            val tr = tracks.getJSONObject(i)
            if (tr.optBoolean("muted", false)) mutedTracks.add(tr.optString("id"))
        }
        val mediaMap = HashMap<String, JSONObject>()
        val mediaArr = doc.optJSONArray("media") ?: JSONArray()
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            mediaMap[m.optString("id")] = m
        }
        val isolatedMap = tl.optJSONObject("extra")?.optJSONObject("capcraftIsolated")
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        var maxEnd = 0.0
        val nextAudible = ArrayList<AudibleClip>()
        val activeIds = HashSet<String>()

        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val s = c.optDouble("start", 0.0)
            val d = c.optDouble("duration", 0.0)
            if (s + d > maxEnd) maxEnd = s + d
            if (c.optBoolean("muted", false) || c.optString("trackId") in mutedTracks) continue
            val kind = c.optString("kind")
            if (kind != "audio" && kind != "video") continue
            val m = mediaMap[c.optString("mediaId")] ?: continue
            if (!m.optBoolean("hasAudio", false) && kind != "audio") continue
            val origPath = m.optString("path")
            if (origPath.isEmpty()) continue
            val isoPath = isolatedMap?.optString(origPath).orEmpty()
            val path = if (isoPath.isNotEmpty() && java.io.File(isoPath).isFile) isoPath else origPath

            val cid = c.optString("id").ifEmpty { "clip_$i" }
            activeIds.add(cid)
            val existing = streamSources[cid]
            val source = if (existing != null && existing.path == path) {
                existing
            } else {
                existing?.release()
                StreamingAudioSource(path, SAMPLE_RATE).also { streamSources[cid] = it }
            }

            val srcStart = c.optDouble("sourceStart", 0.0)
            val speed = c.optDouble("speed", 1.0).coerceIn(0.1, 10.0)
            val isBgBed = kind == "audio" &&
                c.optString("trackId") != mainTrackId &&
                !hasEnhanceVoiceFilter(c) &&
                !c.optBoolean("isVoiceover", false)

            nextAudible.add(
                AudibleClip(
                    id = cid,
                    json = c,
                    path = path,
                    startSec = s,
                    durSec = d,
                    srcStartSec = srcStart,
                    speed = speed,
                    baseVolume = c.optDouble("volume", 1.0),
                    fadeIn = c.optDouble("fadeIn", 0.0),
                    fadeOut = c.optDouble("fadeOut", 0.0),
                    hasKeys = (c.optJSONArray("keys")?.length() ?: 0) > 0,
                    isBackgroundBed = isBgBed,
                    source = source,
                    dsp = ClipDspProcessor(c, SAMPLE_RATE),
                ),
            )
        }

        // Release ring buffers for deleted or muted clips
        val staleKeys = streamSources.keys.filter { it !in activeIds }
        for (key in staleKeys) {
            streamSources.remove(key)?.release()
        }

        audibleClips = nextAudible
        durationUs = micros(maxEnd)
    }

    private fun hasEnhanceVoiceFilter(clip: JSONObject): Boolean {
        val fl = clip.optJSONArray("filters") ?: return false
        for (i in 0 until fl.length()) {
            if (fl.optJSONObject(i)?.optString("id") == "concat.enhance-voice") return true
        }
        return false
    }

    fun play(atUs: Long) {
        val clamped = atUs.coerceIn(0L, max(0L, durationUs))
        basePosUs.set(clamped)
        startedNano.set(System.nanoTime())
        masterBus.reset()
        val tSec = clamped / 1_000_000.0
        for (ac in audibleClips) {
            ac.dsp.resetState()
            if (tSec >= ac.startSec - 1.5 && tSec < ac.startSec + ac.durSec) {
                val local = (tSec - ac.startSec).coerceAtLeast(0.0)
                val srcFrame = ((ac.srcStartSec + local * ac.speed) * SAMPLE_RATE).roundToLong().coerceAtLeast(0L)
                if (tSec >= ac.startSec - 0.1) {
                    ac.source.prefillForPlay(srcFrame, waitMs = 28L)
                } else {
                    ac.source.prepareAsync(srcFrame)
                }
            }
        }
        if (playingFlag.compareAndSet(false, true)) {
            val readyLatch = java.util.concurrent.CountDownLatch(1)
            startAudioLoop(readyLatch)
            val signalled = runCatching { readyLatch.await(150L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrDefault(false)
            if (!signalled) startedNano.set(System.nanoTime())
        }
    }

    fun pause() {
        val pos = currentPositionUs()
        basePosUs.set(pos)
        playingFlag.set(false)
        val t = audioThread
        audioThread = null
        t?.interrupt()
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(120L) }
        }
    }

    fun seek(atUs: Long) {
        val clamped = atUs.coerceIn(0L, max(0L, durationUs))
        basePosUs.set(clamped)
        startedNano.set(System.nanoTime())
        masterBus.reset()
        val tSec = clamped / 1_000_000.0
        for (ac in audibleClips) {
            ac.dsp.resetState()
            if (tSec >= ac.startSec - 1.5 && tSec < ac.startSec + ac.durSec) {
                val local = (tSec - ac.startSec).coerceAtLeast(0.0)
                val srcFrame = ((ac.srcStartSec + local * ac.speed) * SAMPLE_RATE).roundToLong().coerceAtLeast(0L)
                ac.source.prepareAsync(srcFrame)
            }
        }
    }

    fun currentPositionUs(): Long {
        if (!playingFlag.get()) return basePosUs.get()
        val elapsedUs = (System.nanoTime() - startedNano.get()) / 1000L
        val pos = basePosUs.get() + elapsedUs
        val end = durationUs
        return if (end > 0 && pos >= end) {
            basePosUs.set(end)
            playingFlag.set(false)
            end
        } else {
            pos
        }
    }

    fun isPlaying(): Boolean = playingFlag.get()

    fun setMuted(muted: Boolean) {
        mutedFlag.set(muted)
    }

    fun clear() {
        playingFlag.set(false)
        val t = audioThread
        audioThread = null
        t?.interrupt()
        if (t != null && t !== Thread.currentThread()) {
            runCatching { t.join(120L) }
        }
        basePosUs.set(0L)
        durationUs = 0L
        audibleClips = emptyList()
        streamSources.values.forEach { runCatching { it.release() } }
        streamSources.clear()
        masterBus.reset()
    }

    private fun startAudioLoop(readyLatch: java.util.concurrent.CountDownLatch? = null) {
        val prev = audioThread
        prev?.interrupt()
        if (prev != null && prev !== Thread.currentThread()) {
            runCatching { prev.join(120L) }
        }
        audioThread = thread(start = true, name = "CapCraftAudioPlayback") {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            val chunkFrames = 1024
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(chunkFrames * 4)
            // 4 bytes per stereo 16-bit frame -> ~6-8 chunks (~130-170ms) buffer prevents underruns on entry SoCs
            val bufBytes = max(minBuf, chunkFrames * 4 * 6)
            var track: AudioTrack? = null
            try {
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                            .build(),
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build(),
                    )
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()

                val pcmShorts = ShortArray(chunkFrames * 2)
                val tmpLR = FloatArray(2)
                val outLR = FloatArray(2)
                val invRate = 1.0 / SAMPLE_RATE
                val chunkVols = DoubleArray(16)
                var sampleCursor = ((basePosUs.get() / 1_000_000.0) * SAMPLE_RATE).roundToLong().coerceAtLeast(0L)
                var warmCheckCounter = 0

                fun fillChunk(startFrame: Long) {
                    val tStartSec = startFrame * invRate
                    val muted = mutedFlag.get()
                    val snapshot = audibleClips
                    val gains = if (snapshot.size <= chunkVols.size) chunkVols else DoubleArray(snapshot.size)

                    // Periodically pre-warm upcoming clips ~2 seconds ahead of playhead
                    if ((warmCheckCounter++ and 15) == 0) {
                        for (cIdx in snapshot.indices) {
                            val ac = snapshot[cIdx]
                            if (ac.startSec > tStartSec && ac.startSec - tStartSec <= 2.5) {
                                val srcF = (ac.srcStartSec * SAMPLE_RATE).roundToLong().coerceAtLeast(0L)
                                ac.source.prepareAsync(srcF)
                            }
                        }
                    }

                    if (!muted) {
                        val midT = tStartSec + (chunkFrames * 0.5) * invRate
                        for (cIdx in snapshot.indices) {
                            val ac = snapshot[cIdx]
                            val localMid = (midT - ac.startSec).coerceIn(0.0, ac.durSec)
                            gains[cIdx] = if (ac.hasKeys) {
                                TimelineEngine.valueAt(ac.json, "volume", (localMid / ac.durSec.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0))
                            } else {
                                ac.baseVolume
                            }
                        }
                    }
                    if (muted || snapshot.isEmpty()) {
                        pcmShorts.fill(0)
                        return
                    }

                    for (i in 0 until chunkFrames) {
                        val t = tStartSec + i * invRate
                        var fgL = 0f
                        var fgR = 0f
                        var bgL = 0f
                        var bgR = 0f
                        var hasFg = false
                        var hasBg = false

                        for (cIdx in snapshot.indices) {
                            val ac = snapshot[cIdx]
                            if (t < ac.startSec || t >= ac.startSec + ac.durSec) continue
                            val local = t - ac.startSec
                            val srcFramePos = (ac.srcStartSec + local * ac.speed) * SAMPLE_RATE
                            if (!ac.source.readInterpolated(srcFramePos, synchronous = false, tmpLR)) continue
                            ac.dsp.processSample(tmpLR)
                            var gain = gains[cIdx]
                            if (ac.fadeIn > 0.001 && local < ac.fadeIn) gain *= (local / ac.fadeIn).coerceIn(0.0, 1.0)
                            if (ac.fadeOut > 0.001 && ac.durSec - local < ac.fadeOut) gain *= ((ac.durSec - local) / ac.fadeOut).coerceIn(0.0, 1.0)
                            val g = gain.toFloat()
                            val sL = tmpLR[0] * g
                            val sR = tmpLR[1] * g
                            if (ac.isBackgroundBed) {
                                bgL += sL
                                bgR += sR
                                hasBg = true
                            } else {
                                fgL += sL
                                fgR += sR
                                hasFg = true
                            }
                        }

                        masterBus.mixAndMasterSample(fgL, fgR, bgL, bgR, hasFg, hasBg, outLR)
                        pcmShorts[i * 2] = (outLR[0] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                        pcmShorts[i * 2 + 1] = (outLR[1] * 32767f).roundToInt().coerceIn(-32768, 32767).toShort()
                    }
                }

                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    throw IllegalStateException("AudioTrack failed to initialize")
                }

                // Pre-fill 2 chunks so hardware DMA starts without an initial underrun
                repeat(2) {
                    if (playingFlag.get() && !Thread.currentThread().isInterrupted) {
                        fillChunk(sampleCursor)
                        sampleCursor += chunkFrames
                        track.write(pcmShorts, 0, chunkFrames * 2)
                    }
                }
                if (!playingFlag.get() || Thread.currentThread().isInterrupted) return@thread
                track.play()
                startedNano.set(System.nanoTime())
                readyLatch?.countDown()

                while (playingFlag.get() && !Thread.currentThread().isInterrupted) {
                    currentPositionUs()
                    if (!playingFlag.get()) break
                    fillChunk(sampleCursor)
                    sampleCursor += chunkFrames
                    val written = track.write(pcmShorts, 0, chunkFrames * 2)
                    if (written < 0) break
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                if (playingFlag.get()) listener?.onError(t.message ?: "Audio playback failed")
            } finally {
                readyLatch?.countDown()
                val underruns = runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
                if (underruns > 0) {
                    PerfLog.w("Audio", "AudioTrack stereo underruns=$underruns")
                }
                runCatching { track?.pause(); track?.flush(); track?.release() }
            }
        }
    }

    /** Opens a streaming stereo export mixer for [durationUs] at [sampleRate] Hz with zero full-track RAM buffering. */
    fun openStereoExportMixer(doc: JSONObject, durationUs: Long, sampleRate: Int): StereoExportMixer? {
        val totalFrames = ((durationUs / 1_000_000.0) * sampleRate).roundToLong().coerceAtLeast(1L)
        val tl = doc.optJSONObject("timeline") ?: return null
        val tracks = tl.optJSONArray("tracks") ?: return null
        val mainTrackId = if (tracks.length() > 0) tracks.getJSONObject(0).optString("id") else ""
        val mutedTracks = HashSet<String>()
        for (i in 0 until tracks.length()) {
            val tr = tracks.getJSONObject(i)
            if (tr.optBoolean("muted", false)) mutedTracks.add(tr.optString("id"))
        }
        val mediaMap = HashMap<String, JSONObject>()
        val mediaArr = doc.optJSONArray("media") ?: JSONArray()
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            mediaMap[m.optString("id")] = m
        }
        val isolatedMap = tl.optJSONObject("extra")?.optJSONObject("capcraftIsolated")
        val clips = tl.optJSONArray("clips") ?: return null
        val exportClips = ArrayList<AudibleClip>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optBoolean("muted", false) || c.optString("trackId") in mutedTracks) continue
            val kind = c.optString("kind")
            if (kind != "audio" && kind != "video") continue
            val m = mediaMap[c.optString("mediaId")] ?: continue
            if (!m.optBoolean("hasAudio", false) && kind != "audio") continue
            val origPath = m.optString("path")
            if (origPath.isEmpty()) continue
            val isoPath = isolatedMap?.optString(origPath).orEmpty()
            val path = if (isoPath.isNotEmpty() && java.io.File(isoPath).isFile) isoPath else origPath
            val cid = c.optString("id").ifEmpty { "exp_$i" }
            val isBgBed = kind == "audio" &&
                c.optString("trackId") != mainTrackId &&
                !hasEnhanceVoiceFilter(c) &&
                !c.optBoolean("isVoiceover", false)

            exportClips.add(
                AudibleClip(
                    id = cid,
                    json = c,
                    path = path,
                    startSec = c.optDouble("start", 0.0),
                    durSec = c.optDouble("duration", 0.0),
                    srcStartSec = c.optDouble("sourceStart", 0.0),
                    speed = c.optDouble("speed", 1.0).coerceIn(0.1, 10.0),
                    baseVolume = c.optDouble("volume", 1.0),
                    fadeIn = c.optDouble("fadeIn", 0.0),
                    fadeOut = c.optDouble("fadeOut", 0.0),
                    hasKeys = (c.optJSONArray("keys")?.length() ?: 0) > 0,
                    isBackgroundBed = isBgBed,
                    source = StreamingAudioSource(path, sampleRate, ringSeconds = 4),
                    dsp = ClipDspProcessor(c, sampleRate),
                ),
            )
        }
        if (exportClips.isEmpty()) return null
        return StereoExportMixer(sampleRate, totalFrames, exportClips)
    }
}

fun setPlaybackListener(listener: PlaybackListener) {
    PlaybackEngine.setListener(listener)
}

fun play(atUs: Long) {
    PlaybackEngine.play(atUs)
}

fun pause() {
    PlaybackEngine.pause()
}

fun seek(atUs: Long) {
    PlaybackEngine.seek(atUs)
}

fun positionUs(): Long = PlaybackEngine.currentPositionUs()

fun isPlaying(): Boolean = PlaybackEngine.isPlaying()

fun setMuted(muted: Boolean) {
    PlaybackEngine.setMuted(muted)
}

fun clearPlayback() {
    PlaybackEngine.clear()
}
