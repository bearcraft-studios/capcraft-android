package io.github.artcraftandroid.capcraft.core

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object PlaybackEngine {
    const val SAMPLE_RATE = 44100

    private data class AudibleClip(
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
        val pcm: FloatArray,
    )

    @Volatile private var listener: PlaybackListener? = null
    private val playingFlag = AtomicBoolean(false)
    private val mutedFlag = AtomicBoolean(false)
    private val basePosUs = AtomicLong(0L)
    private val startedNano = AtomicLong(0L)
    @Volatile private var durationUs = 0L
    @Volatile private var audibleClips: List<AudibleClip> = emptyList()
    private val decodedCache = ConcurrentHashMap<String, FloatArray>()
    @Volatile private var audioThread: Thread? = null

    fun setListener(l: PlaybackListener) {
        listener = l
    }

    fun syncSession(session: MobileSession) {
        val doc = session.snapshotDoc()
        val tl = doc.optJSONObject("timeline") ?: return
        val tracks = tl.optJSONArray("tracks") ?: JSONArray()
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
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        var maxEnd = 0.0
        val nextAudible = ArrayList<AudibleClip>()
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
            val path = m.optString("path")
            if (path.isEmpty()) continue
            val pcm = decodedCache.getOrPut(path) {
                MediaProbe.decodeMonoPcm(path, SAMPLE_RATE, maxSeconds = 180).first
            }
            if (pcm.isNotEmpty()) {
                nextAudible.add(
                    AudibleClip(
                        json = c,
                        path = path,
                        startSec = s,
                        durSec = d,
                        srcStartSec = c.optDouble("sourceStart", 0.0),
                        speed = c.optDouble("speed", 1.0).coerceIn(0.1, 10.0),
                        baseVolume = c.optDouble("volume", 1.0),
                        fadeIn = c.optDouble("fadeIn", 0.0),
                        fadeOut = c.optDouble("fadeOut", 0.0),
                        hasKeys = (c.optJSONArray("keys")?.length() ?: 0) > 0,
                        pcm = pcm,
                    ),
                )
            }
        }
        audibleClips = nextAudible
        durationUs = micros(maxEnd)
    }

    fun play(atUs: Long) {
        val clamped = atUs.coerceIn(0L, max(0L, durationUs))
        basePosUs.set(clamped)
        startedNano.set(System.nanoTime())
        if (playingFlag.compareAndSet(false, true)) {
            val readyLatch = java.util.concurrent.CountDownLatch(1)
            startAudioLoop(readyLatch)
            runCatching { readyLatch.await(120L, java.util.concurrent.TimeUnit.MILLISECONDS) }
            startedNano.set(System.nanoTime())
        }
    }

    fun pause() {
        val pos = currentPositionUs()
        basePosUs.set(pos)
        playingFlag.set(false)
        audioThread?.interrupt()
        audioThread = null
    }

    fun seek(atUs: Long) {
        val clamped = atUs.coerceIn(0L, max(0L, durationUs))
        basePosUs.set(clamped)
        startedNano.set(System.nanoTime())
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
        audioThread?.interrupt()
        audioThread = null
        basePosUs.set(0L)
        durationUs = 0L
        audibleClips = emptyList()
        decodedCache.clear()
    }

    private fun startAudioLoop(readyLatch: java.util.concurrent.CountDownLatch? = null) {
        audioThread?.interrupt()
        audioThread = thread(start = true, name = "CapCraftAudioPlayback") {
            val chunkSamples = 1024
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(chunkSamples * 4)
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
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    )
                    .setBufferSizeInBytes(minBuf)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                readyLatch?.countDown()

                val pcmShorts = ShortArray(chunkSamples)
                val invRate = 1.0 / SAMPLE_RATE
                val chunkVols = DoubleArray(16)
                while (playingFlag.get() && !Thread.currentThread().isInterrupted) {
                    val nowUs = currentPositionUs()
                    if (!playingFlag.get()) break
                    val tStartSec = seconds(nowUs)
                    val muted = mutedFlag.get()
                    val snapshot = audibleClips
                    val gains = if (snapshot.size <= chunkVols.size) chunkVols else DoubleArray(snapshot.size)
                    if (!muted) {
                        for (cIdx in snapshot.indices) {
                            val ac = snapshot[cIdx]
                            val midT = tStartSec + (chunkSamples * 0.5) * invRate
                            val localMid = (midT - ac.startSec).coerceIn(0.0, ac.durSec)
                            gains[cIdx] = if (ac.hasKeys) {
                                TimelineEngine.valueAt(ac.json, "volume", (localMid / ac.durSec.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0))
                            } else {
                                ac.baseVolume
                            }
                        }
                    }
                    for (i in 0 until chunkSamples) {
                        if (muted || snapshot.isEmpty()) {
                            pcmShorts[i] = 0
                        } else {
                            val t = tStartSec + i * invRate
                            var mixed = 0.0
                            for (cIdx in snapshot.indices) {
                                val ac = snapshot[cIdx]
                                if (t < ac.startSec || t >= ac.startSec + ac.durSec) continue
                                val local = t - ac.startSec
                                val srcT = ac.srcStartSec + local * ac.speed
                                val idx = (srcT * SAMPLE_RATE).toInt()
                                if (idx < 0 || idx >= ac.pcm.size) continue
                                var gain = gains[cIdx]
                                if (ac.fadeIn > 0.001 && local < ac.fadeIn) gain *= (local / ac.fadeIn).coerceIn(0.0, 1.0)
                                if (ac.fadeOut > 0.001 && ac.durSec - local < ac.fadeOut) gain *= ((ac.durSec - local) / ac.fadeOut).coerceIn(0.0, 1.0)
                                mixed += ac.pcm[idx] * gain
                            }
                            pcmShorts[i] = (mixed.coerceIn(-1.0, 1.0) * 32767.0).roundToInt().toShort()
                        }
                    }
                    track.write(pcmShorts, 0, chunkSamples)
                }
            } catch (_: InterruptedException) {
            } catch (t: Throwable) {
                if (playingFlag.get()) listener?.onError(t.message ?: "Audio playback failed")
            } finally {
                readyLatch?.countDown()
                runCatching { track?.pause(); track?.flush(); track?.release() }
            }
        }
    }

    /** Renders mixed mono PCM floats for [durationUs] at [sampleRate] for export muxing. */
    fun renderMixForExport(doc: JSONObject, durationUs: Long, sampleRate: Int): FloatArray? {
        val totalSamples = ((durationUs / 1_000_000.0) * sampleRate).roundToInt().coerceAtLeast(1)
        val tl = doc.optJSONObject("timeline") ?: return null
        val tracks = tl.optJSONArray("tracks") ?: return null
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
        val clips = tl.optJSONArray("clips") ?: return null
        val mix = FloatArray(totalSamples)
        var anyAudio = false
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optBoolean("muted", false) || c.optString("trackId") in mutedTracks) continue
            val kind = c.optString("kind")
            if (kind != "audio" && kind != "video") continue
            val m = mediaMap[c.optString("mediaId")] ?: continue
            if (!m.optBoolean("hasAudio", false) && kind != "audio") continue
            val path = m.optString("path")
            if (path.isEmpty()) continue
            val srcPcm = MediaProbe.decodeMonoPcm(path, sampleRate, maxSeconds = 600).first
            if (srcPcm.isEmpty()) continue
            anyAudio = true
            val cs = c.optDouble("start", 0.0)
            val cd = c.optDouble("duration", 0.0)
            val srcStart = c.optDouble("sourceStart", 0.0)
            val speed = c.optDouble("speed", 1.0).coerceIn(0.1, 10.0)
            val fi = c.optDouble("fadeIn", 0.0)
            val fo = c.optDouble("fadeOut", 0.0)
            val startIdx = (cs * sampleRate).roundToInt().coerceAtLeast(0)
            val endIdx = min(totalSamples, ((cs + cd) * sampleRate).roundToInt())
            for (sIdx in startIdx until endIdx) {
                val local = sIdx.toDouble() / sampleRate - cs
                val srcPos = ((srcStart + local * speed) * sampleRate).toInt()
                if (srcPos !in srcPcm.indices) continue
                var gain = TimelineEngine.valueAt(c, "volume", (local / cd.coerceAtLeast(1e-6)).coerceIn(0.0, 1.0))
                if (fi > 0.001 && local < fi) gain *= (local / fi).coerceIn(0.0, 1.0)
                if (fo > 0.001 && cd - local < fo) gain *= ((cd - local) / fo).coerceIn(0.0, 1.0)
                mix[sIdx] = (mix[sIdx] + srcPcm[srcPos] * gain.toFloat()).coerceIn(-1f, 1f)
            }
        }
        return if (anyAudio) mix else null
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
