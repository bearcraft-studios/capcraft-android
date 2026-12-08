package io.github.artcraftandroid.capcraft.core

import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/**
 * Stereo biquad filter (RBJ Audio EQ cookbook) with independent Left/Right state.
 */
internal class StereoBiquad {
    private var b0 = 1f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f

    private var lx1 = 0f
    private var lx2 = 0f
    private var ly1 = 0f
    private var ly2 = 0f
    private var rx1 = 0f
    private var rx2 = 0f
    private var ry1 = 0f
    private var ry2 = 0f

    fun setBypass() {
        b0 = 1f; b1 = 0f; b2 = 0f; a1 = 0f; a2 = 0f
    }

    fun setLowPass(sampleRate: Int, freqHz: Double, q: Double = 0.707) {
        val w0 = 2.0 * PI * freqHz.coerceIn(20.0, sampleRate * 0.45) / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val c = cos(w0)
        val norm = 1.0 / (1.0 + alpha)
        b0 = (((1.0 - c) * 0.5) * norm).toFloat()
        b1 = ((1.0 - c) * norm).toFloat()
        b2 = b0
        a1 = ((-2.0 * c) * norm).toFloat()
        a2 = ((1.0 - alpha) * norm).toFloat()
    }

    fun setHighPass(sampleRate: Int, freqHz: Double, q: Double = 0.707) {
        val w0 = 2.0 * PI * freqHz.coerceIn(20.0, sampleRate * 0.45) / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val c = cos(w0)
        val norm = 1.0 / (1.0 + alpha)
        b0 = (((1.0 + c) * 0.5) * norm).toFloat()
        b1 = (-(1.0 + c) * norm).toFloat()
        b2 = b0
        a1 = ((-2.0 * c) * norm).toFloat()
        a2 = ((1.0 - alpha) * norm).toFloat()
    }

    fun setBandPass(sampleRate: Int, freqHz: Double, q: Double = 1.2) {
        val w0 = 2.0 * PI * freqHz.coerceIn(40.0, sampleRate * 0.45) / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val c = cos(w0)
        val norm = 1.0 / (1.0 + alpha)
        b0 = (alpha * norm).toFloat()
        b1 = 0f
        b2 = (-alpha * norm).toFloat()
        a1 = ((-2.0 * c) * norm).toFloat()
        a2 = ((1.0 - alpha) * norm).toFloat()
    }

    fun setPeaking(sampleRate: Int, freqHz: Double, gainDb: Double, q: Double = 1.0) {
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * freqHz.coerceIn(30.0, sampleRate * 0.45) / sampleRate
        val alpha = sin(w0) / (2.0 * q)
        val c = cos(w0)
        val norm = 1.0 / (1.0 + alpha / a)
        b0 = ((1.0 + alpha * a) * norm).toFloat()
        b1 = ((-2.0 * c) * norm).toFloat()
        b2 = ((1.0 - alpha * a) * norm).toFloat()
        a1 = ((-2.0 * c) * norm).toFloat()
        a2 = ((1.0 - alpha / a) * norm).toFloat()
    }

    fun setLowShelf(sampleRate: Int, freqHz: Double, gainDb: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * freqHz.coerceIn(30.0, sampleRate * 0.45) / sampleRate
        val c = cos(w0)
        val s = sin(w0)
        val beta = sqrt(a) * s // slope = 1.0 -> sqrt(2*a)*s/sqrt(2) = sqrt(a)*s
        val ap1 = a + 1.0
        val am1 = a - 1.0
        val norm = 1.0 / (ap1 + am1 * c + beta)
        b0 = (a * (ap1 - am1 * c + beta) * norm).toFloat()
        b1 = (2.0 * a * (am1 - ap1 * c) * norm).toFloat()
        b2 = (a * (ap1 - am1 * c - beta) * norm).toFloat()
        a1 = (-2.0 * (am1 + ap1 * c) * norm).toFloat()
        a2 = ((ap1 + am1 * c - beta) * norm).toFloat()
    }

    fun setHighShelf(sampleRate: Int, freqHz: Double, gainDb: Double) {
        val a = 10.0.pow(gainDb / 40.0)
        val w0 = 2.0 * PI * freqHz.coerceIn(100.0, sampleRate * 0.45) / sampleRate
        val c = cos(w0)
        val s = sin(w0)
        val beta = sqrt(a) * s
        val ap1 = a + 1.0
        val am1 = a - 1.0
        val norm = 1.0 / (ap1 - am1 * c + beta)
        b0 = (a * (ap1 + am1 * c + beta) * norm).toFloat()
        b1 = (-2.0 * a * (am1 + ap1 * c) * norm).toFloat()
        b2 = (a * (ap1 + am1 * c - beta) * norm).toFloat()
        a1 = (2.0 * (am1 - ap1 * c) * norm).toFloat()
        a2 = ((ap1 - am1 * c - beta) * norm).toFloat()
    }

    fun reset() {
        lx1 = 0f; lx2 = 0f; ly1 = 0f; ly2 = 0f
        rx1 = 0f; rx2 = 0f; ry1 = 0f; ry2 = 0f
    }

    fun process(inOutLR: FloatArray) {
        val xL = inOutLR[0]
        val yL = b0 * xL + b1 * lx1 + b2 * lx2 - a1 * ly1 - a2 * ly2
        lx2 = lx1; lx1 = xL; ly2 = ly1; ly1 = yL

        val xR = inOutLR[1]
        val yR = b0 * xR + b1 * rx1 + b2 * rx2 - a1 * ry1 - a2 * ry2
        rx2 = rx1; rx1 = xR; ry2 = ry1; ry1 = yR

        inOutLR[0] = yL
        inOutLR[1] = yR
    }
}

/**
 * Low-CPU time-domain dual-tap overlap-add pitch shifter (works in real time on 32-bit entry SoCs).
 * Used for `preservePitch` on speed changes and voice character pitch shifts (`semitones`).
 */
internal class StereoPitchShifter(sampleRate: Int) {
    private val bufSize = 4096 // ~85ms at 48kHz
    private val mask = bufSize - 1
    private val bufL = FloatArray(bufSize)
    private val bufR = FloatArray(bufSize)
    private var writeIdx = 0
    private var phase = 0.0
    private val grainLen = (sampleRate * 0.032).coerceIn(512.0, 2048.0) // ~32ms grain

    fun reset() {
        bufL.fill(0f)
        bufR.fill(0f)
        writeIdx = 0
        phase = 0.0
    }

    fun process(inOutLR: FloatArray, pitchRatio: Float) {
        val ratio = pitchRatio.coerceIn(0.45f, 2.25f)
        if (abs(ratio - 1f) < 0.015f) return

        bufL[writeIdx] = inOutLR[0]
        bufR[writeIdx] = inOutLR[1]

        // Delay rate = (1 - ratio) samples per input sample
        val step = (1.0 - ratio) / grainLen
        phase += step
        if (phase >= 1.0) phase -= 1.0
        if (phase < 0.0) phase += 1.0

        val p1 = phase
        val p2 = (phase + 0.5).let { if (it >= 1.0) it - 1.0 else it }

        val w1 = (0.5 * (1.0 - cos(2.0 * PI * p1))).toFloat()
        val w2 = (0.5 * (1.0 - cos(2.0 * PI * p2))).toFloat()

        val d1 = p1 * grainLen
        val d2 = p2 * grainLen

        val r1 = sampleAt(d1)
        val r2 = sampleAt(d2)
        val norm = (w1 + w2).coerceAtLeast(1e-4f)
        inOutLR[0] = (r1.first * w1 + r2.first * w2) / norm
        inOutLR[1] = (r1.second * w1 + r2.second * w2) / norm

        writeIdx = (writeIdx + 1) and mask
    }

    private fun sampleAt(delaySamples: Double): Pair<Float, Float> {
        val pos = writeIdx - delaySamples
        val idx0 = pos.toInt()
        val frac = (pos - idx0).toFloat().let { if (it < 0f) it + 1f else it }
        val i0 = (if (pos < 0) idx0 - 1 else idx0) and mask
        val i1 = (i0 + 1) and mask
        val l = bufL[i0] + (bufL[i1] - bufL[i0]) * frac
        val r = bufR[i0] + (bufR[i1] - bufR[i0]) * frac
        return l to r
    }
}

/**
 * Stereo delay/echo and compact Schroeder-style diffuse reverb processor with pre-allocated memory.
 */
internal class StereoSpaceProcessor(
    private val sampleRate: Int,
    private val isReverb: Boolean,
    private val delaySec: Float,
    private val decay: Float,
    private val wetMix: Float,
) {
    private val delaySamplesL: Int = (delaySec.coerceIn(0.03f, 0.9f) * sampleRate).roundToInt().coerceAtLeast(64)
    private val delaySamplesR: Int = ((delaySec * 1.13f).coerceIn(0.035f, 0.95f) * sampleRate).roundToInt().coerceAtLeast(72)
    private val bufL = FloatArray(delaySamplesL)
    private val bufR = FloatArray(delaySamplesR)
    private var idxL = 0
    private var idxR = 0
    private var lpL = 0f
    private var lpR = 0f

    // Extra early diffuse tap for reverb rooms/halls
    private val earlyLen = (0.047f * sampleRate).roundToInt().coerceAtLeast(32)
    private val earlyL = if (isReverb) FloatArray(earlyLen) else FloatArray(0)
    private val earlyR = if (isReverb) FloatArray(earlyLen) else FloatArray(0)
    private var earlyIdx = 0

    fun reset() {
        bufL.fill(0f)
        bufR.fill(0f)
        earlyL.fill(0f)
        earlyR.fill(0f)
        idxL = 0; idxR = 0; earlyIdx = 0; lpL = 0f; lpR = 0f
    }

    fun process(inOutLR: FloatArray) {
        val dryL = inOutLR[0]
        val dryR = inOutLR[1]

        val tapL = bufL[idxL]
        val tapR = bufR[idxR]

        // Gentle HF damping in feedback path for natural room decay
        lpL += (tapL - lpL) * (if (isReverb) 0.35f else 0.55f)
        lpR += (tapR - lpR) * (if (isReverb) 0.35f else 0.55f)

        val fb = decay.coerceIn(0.05f, 0.88f)
        // Cross-feed slightly for lush stereo ping-pong
        bufL[idxL] = (dryL + lpL * fb * 0.72f + lpR * fb * 0.25f).coerceIn(-2f, 2f)
        bufR[idxR] = (dryR + lpR * fb * 0.72f + lpL * fb * 0.25f).coerceIn(-2f, 2f)

        idxL = if (idxL + 1 >= delaySamplesL) 0 else idxL + 1
        idxR = if (idxR + 1 >= delaySamplesR) 0 else idxR + 1

        var wetL = lpL
        var wetR = lpR
        if (isReverb && earlyLen > 0) {
            val eL = earlyL[earlyIdx]
            val eR = earlyR[earlyIdx]
            earlyL[earlyIdx] = (wetL + dryL * 0.35f - eR * 0.22f).coerceIn(-2f, 2f)
            earlyR[earlyIdx] = (wetR + dryR * 0.35f - eL * 0.22f).coerceIn(-2f, 2f)
            earlyIdx = if (earlyIdx + 1 >= earlyLen) 0 else earlyIdx + 1
            wetL = (wetL + eL) * 0.65f
            wetR = (wetR + eR) * 0.65f
        }

        val mix = wetMix.coerceIn(0f, 0.85f)
        inOutLR[0] = dryL * (1f - mix * 0.4f) + wetL * mix
        inOutLR[1] = dryR * (1f - mix * 0.4f) + wetR * mix
    }
}

/**
 * Per-clip stateful stereo DSP chain translating CapCraft clip parameters (`preservePitch`, `pan`,
 * `filters`: EQ, Voice, Denoise, Enhance Voice, Space/Reverb, Mod/Retro) into real-time audio.
 */
internal class ClipDspProcessor(
    clip: JSONObject,
    private val sampleRate: Int,
) {
    private val speed = clip.optDouble("speed", 1.0).coerceIn(0.1, 10.0)
    private val preservePitch = clip.optBoolean("preservePitch", false)
    private val pan = clip.optDouble("pan", 0.0).coerceIn(-1.0, 1.0).toFloat()
    private val panLeftGain = cos((pan + 1.0) * PI * 0.25).toFloat()
    private val panRightGain = sin((pan + 1.0) * PI * 0.25).toFloat()

    private val biquads = ArrayList<StereoBiquad>(2)
    private var spaceFx: StereoSpaceProcessor? = null
    private var pitchShifter: StereoPitchShifter? = null
    private var targetPitchRatio = 1f

    // Lightweight inline effect parameters
    private var enableNoiseGate = false
    private var gateEnv = 0f
    private var driveAmount = 0f
    private var ringModHz = 0f
    private var ringPhase = 0.0
    private var tremoloHz = 0f
    private var tremoloDepth = 0f
    private var tremoloPhase = 0.0
    private var lofiHoldSamples = 0
    private var lofiCounter = 0
    private var lofiHeldL = 0f
    private var lofiHeldR = 0f
    private var bitSteps = 0f

    // Short modulated delay for chorus/flanger/phaser
    private var modDelayMix = 0f
    private var modDelayRateHz = 0f
    private var modDelayPhase = 0.0
    private var modDelayBufL: FloatArray? = null
    private var modDelayBufR: FloatArray? = null
    private var modDelayIdx = 0

    init {
        var semitones = 0.0
        val filters = clip.optJSONArray("filters")
        if (filters != null) {
            for (i in 0 until filters.length()) {
                val link = filters.optJSONObject(i) ?: continue
                val id = link.optString("id").lowercase()
                val params = link.optJSONObject("params")
                when (id) {
                    "concat.denoise" -> {
                        val strength = ((params?.optDouble("strength", 50.0) ?: 50.0) / 100.0).coerceIn(0.1, 1.0)
                        biquads += StereoBiquad().apply { setHighPass(sampleRate, 80.0 + 45.0 * strength, 0.707) }
                        biquads += StereoBiquad().apply { setHighShelf(sampleRate, 6800.0, -3.5 * strength) }
                        enableNoiseGate = true
                    }
                    "concat.enhance-voice" -> {
                        val amt = ((params?.optDouble("amount", 60.0) ?: 60.0) / 100.0).coerceIn(0.2, 1.0)
                        biquads += StereoBiquad().apply { setHighPass(sampleRate, 90.0, 0.707) }
                        biquads += StereoBiquad().apply { setPeaking(sampleRate, 2800.0, 4.5 * amt, 1.1) }
                        biquads += StereoBiquad().apply { setLowShelf(sampleRate, 180.0, 2.0 * amt) }
                    }
                    "concat.pitch" -> {
                        semitones += params?.optDouble("semitones", 0.0) ?: 0.0
                    }
                    "concat.sweet" -> {
                        semitones += params?.optDouble("pitch", 2.0) ?: 2.0
                        biquads += StereoBiquad().apply { setHighShelf(sampleRate, 4500.0, 3.0) }
                    }
                    "concat.deep" -> {
                        semitones += params?.optDouble("pitch", -3.0) ?: -3.0
                        val body = params?.optDouble("body", 3.0) ?: 3.0
                        biquads += StereoBiquad().apply { setLowShelf(sampleRate, 160.0, body) }
                    }
                    "concat.chipmunk" -> {
                        semitones += params?.optDouble("pitch", 7.0) ?: 7.0
                    }
                    "capcraft.kid" -> {
                        semitones += 4.5
                    }
                    "capcraft.monster" -> {
                        semitones -= 5.5
                        biquads += StereoBiquad().apply { setLowShelf(sampleRate, 150.0, 5.0) }
                        driveAmount = 0.25f
                    }
                    "capcraft.alien" -> {
                        ringModHz = 42f
                        semitones += 2.5
                    }
                    "capcraft.ghost" -> {
                        ringModHz = 12f
                        spaceFx = StereoSpaceProcessor(sampleRate, isReverb = true, delaySec = 0.24f, decay = 0.65f, wetMix = 0.48f)
                    }
                    "concat.robot" -> {
                        val depth = (params?.optDouble("depth", 5.0) ?: 5.0).toFloat()
                        ringModHz = 55f + depth * 9f
                    }
                    "concat.megaphone" -> {
                        biquads += StereoBiquad().apply { setBandPass(sampleRate, 1450.0, 1.6) }
                        driveAmount = 0.55f
                    }
                    "concat.telephone", "capcraft.walkie-talkie" -> {
                        biquads += StereoBiquad().apply { setBandPass(sampleRate, 1250.0, 1.8) }
                        driveAmount = 0.35f
                    }
                    "concat.radio", "capcraft.gramophone" -> {
                        biquads += StereoBiquad().apply { setBandPass(sampleRate, 1100.0, 1.2) }
                        driveAmount = 0.22f
                    }
                    "concat.bass", "capcraft.sub-boost" -> {
                        val gain = params?.optDouble("gain", params.optDouble("boost", 5.0)) ?: 5.0
                        biquads += StereoBiquad().apply { setLowShelf(sampleRate, 110.0, gain.coerceIn(1.0, 12.0)) }
                    }
                    "concat.treble", "concat.bright", "capcraft.crisp", "capcraft.air" -> {
                        val gain = params?.optDouble("gain", params.optDouble("amount", 5.0)) ?: 5.0
                        biquads += StereoBiquad().apply { setHighShelf(sampleRate, 5200.0, gain.coerceIn(1.0, 12.0)) }
                    }
                    "capcraft.warm", "concat.vinyl" -> {
                        biquads += StereoBiquad().apply { setLowShelf(sampleRate, 200.0, 3.5) }
                        biquads += StereoBiquad().apply { setHighShelf(sampleRate, 6000.0, -2.5) }
                    }
                    "capcraft.broadcast" -> {
                        biquads += StereoBiquad().apply { setHighPass(sampleRate, 85.0, 0.707) }
                        biquads += StereoBiquad().apply { setLowShelf(sampleRate, 140.0, 3.5) }
                        biquads += StereoBiquad().apply { setPeaking(sampleRate, 3200.0, 4.0, 1.1) }
                    }
                    "concat.underwater", "capcraft.muffled" -> {
                        biquads += StereoBiquad().apply { setLowPass(sampleRate, 460.0, 0.9) }
                    }
                    "concat.lofi", "capcraft.arcade" -> {
                        lofiHoldSamples = 4
                        bitSteps = 24f
                        biquads += StereoBiquad().apply { setLowPass(sampleRate, 3800.0, 0.8) }
                    }
                    "concat.distorted" -> {
                        val drv = ((params?.optDouble("drive", 50.0) ?: 50.0) / 100.0).toFloat()
                        driveAmount = (0.35f + drv * 1.4f)
                    }
                    "concat.echo", "capcraft.mic-echo" -> {
                        val delay = (params?.optDouble("delay", 0.25) ?: 0.25).toFloat().let {
                            if (it > 1.5f) it * 0.05f else it
                        }
                        val decay = (params?.optDouble("decay", 0.42) ?: 0.42).toFloat()
                        spaceFx = StereoSpaceProcessor(sampleRate, isReverb = false, delaySec = delay, decay = decay, wetMix = 0.42f)
                    }
                    "concat.room", "concat.plate" -> {
                        spaceFx = StereoSpaceProcessor(sampleRate, isReverb = true, delaySec = 0.085f, decay = 0.45f, wetMix = 0.34f)
                    }
                    "concat.hall", "capcraft.concert", "capcraft.cave", "capcraft.tunnel" -> {
                        spaceFx = StereoSpaceProcessor(sampleRate, isReverb = true, delaySec = 0.16f, decay = 0.62f, wetMix = 0.42f)
                    }
                    "concat.cathedral", "concat.stadium", "capcraft.dream" -> {
                        spaceFx = StereoSpaceProcessor(sampleRate, isReverb = true, delaySec = 0.28f, decay = 0.74f, wetMix = 0.48f)
                    }
                    "capcraft.tremolo" -> {
                        tremoloHz = 5.5f
                        tremoloDepth = 0.45f
                    }
                    "capcraft.vibrato", "capcraft.chorus", "capcraft.flanger", "capcraft.phaser", "capcraft.orbit" -> {
                        val sz = (sampleRate * 0.035).roundToInt().coerceAtLeast(256)
                        modDelayBufL = FloatArray(sz)
                        modDelayBufR = FloatArray(sz)
                        modDelayMix = if (id.contains("vibrato")) 0.85f else 0.45f
                        modDelayRateHz = if (id.contains("vibrato")) 5.5f else 1.6f
                    }
                }
            }
        }

        val speedCompensation = if (preservePitch && abs(speed - 1.0) > 0.02) (1.0 / speed) else 1.0
        val semitoneRatio = if (abs(semitones) > 0.05) 2.0.pow(semitones / 12.0) else 1.0
        val combinedRatio = (speedCompensation * semitoneRatio).toFloat().coerceIn(0.45f, 2.25f)
        if (abs(combinedRatio - 1f) >= 0.02f) {
            targetPitchRatio = combinedRatio
            pitchShifter = StereoPitchShifter(sampleRate)
        }
    }

    fun resetState() {
        biquads.forEach { it.reset() }
        spaceFx?.reset()
        pitchShifter?.reset()
        modDelayBufL?.fill(0f)
        modDelayBufR?.fill(0f)
        gateEnv = 0f
    }

    fun processSample(inOutLR: FloatArray) {
        pitchShifter?.process(inOutLR, targetPitchRatio)

        for (i in 0 until biquads.size) {
            biquads[i].process(inOutLR)
        }

        if (enableNoiseGate) {
            val peak = max(abs(inOutLR[0]), abs(inOutLR[1]))
            gateEnv = gateEnv * 0.995f + peak * 0.005f
            if (gateEnv < 0.012f) {
                val att = (gateEnv / 0.012f).coerceIn(0.15f, 1f)
                inOutLR[0] *= att
                inOutLR[1] *= att
            }
        }

        if (ringModHz > 0f) {
            val mod = sin(2.0 * PI * ringPhase).toFloat()
            ringPhase += ringModHz.toDouble() / sampleRate
            if (ringPhase >= 1.0) ringPhase -= 1.0
            inOutLR[0] = inOutLR[0] * (0.4f + 0.6f * mod)
            inOutLR[1] = inOutLR[1] * (0.4f + 0.6f * mod)
        }

        if (lofiHoldSamples > 0) {
            if (lofiCounter == 0) {
                val step = bitSteps.coerceAtLeast(8f)
                lofiHeldL = ((inOutLR[0] * step).roundToInt() / step)
                lofiHeldR = ((inOutLR[1] * step).roundToInt() / step)
            }
            lofiCounter = (lofiCounter + 1) % lofiHoldSamples
            inOutLR[0] = lofiHeldL
            inOutLR[1] = lofiHeldR
        }

        if (driveAmount > 0.01f) {
            val k = 1f + driveAmount * 3.5f
            inOutLR[0] = tanh((inOutLR[0] * k).toDouble()).toFloat()
            inOutLR[1] = tanh((inOutLR[1] * k).toDouble()).toFloat()
        }

        val mL = modDelayBufL
        val mR = modDelayBufR
        if (mL != null && mR != null) {
            val len = mL.size
            mL[modDelayIdx] = inOutLR[0]
            mR[modDelayIdx] = inOutLR[1]
            modDelayPhase += modDelayRateHz.toDouble() / sampleRate
            if (modDelayPhase >= 1.0) modDelayPhase -= 1.0
            val lfo = 0.5 + 0.5 * sin(2.0 * PI * modDelayPhase)
            val delay = (len * (0.15 + 0.55 * lfo)).roundToInt().coerceIn(1, len - 1)
            val tapIdx = (modDelayIdx - delay + len) % len
            val dL = mL[tapIdx]
            val dR = mR[tapIdx]
            inOutLR[0] = inOutLR[0] * (1f - modDelayMix * 0.5f) + dL * modDelayMix
            inOutLR[1] = inOutLR[1] * (1f - modDelayMix * 0.5f) + dR * modDelayMix
            modDelayIdx = (modDelayIdx + 1) % len
        }

        if (tremoloHz > 0f) {
            val m = 1f - tremoloDepth * (0.5f + 0.5f * sin(2.0 * PI * tremoloPhase).toFloat())
            tremoloPhase += tremoloHz.toDouble() / sampleRate
            if (tremoloPhase >= 1.0) tremoloPhase -= 1.0
            inOutLR[0] *= m
            inOutLR[1] *= m
        }

        spaceFx?.process(inOutLR)

        if (abs(pan) > 0.01f) {
            val mono = (inOutLR[0] + inOutLR[1]) * 0.5f
            inOutLR[0] = (inOutLR[0] * (1f - abs(pan) * 0.35f) + mono * abs(pan) * 0.35f) * panLeftGain * 1.414f
            inOutLR[1] = (inOutLR[1] * (1f - abs(pan) * 0.35f) + mono * abs(pan) * 0.35f) * panRightGain * 1.414f
        }
    }
}

/**
 * Multi-track stereo master bus providing smooth speech-over-music Auto-Ducking and
 * broadcast-style Compressor + Soft-Knee Anti-Clipping Limiter.
 */
internal class StereoMasterBus(private val sampleRate: Int) {
    private var speechEnv = 0f
    private var duckGain = 1f
    private var compEnv = 0f

    private val speechAttack = 1f - exp(-1f / (sampleRate * 0.020f))
    private val speechRelease = 1f - exp(-1f / (sampleRate * 0.220f))
    private val duckSmoothAtk = 1f - exp(-1f / (sampleRate * 0.030f))
    private val duckSmoothRel = 1f - exp(-1f / (sampleRate * 0.320f))

    private val compAtk = 1f - exp(-1f / (sampleRate * 0.008f))
    private val compRel = 1f - exp(-1f / (sampleRate * 0.140f))

    fun reset() {
        speechEnv = 0f
        duckGain = 1f
        compEnv = 0f
    }

    fun mixAndMasterSample(
        fgL: Float,
        fgR: Float,
        bgL: Float,
        bgR: Float,
        hasFgActive: Boolean,
        hasBgActive: Boolean,
        outLR: FloatArray,
    ) {
        if (hasFgActive && hasBgActive) {
            val fgLevel = max(abs(fgL), abs(fgR))
            val coeff = if (fgLevel > speechEnv) speechAttack else speechRelease
            speechEnv += (fgLevel - speechEnv) * coeff

            val targetDuck = if (speechEnv > 0.032f) {
                val over = ((speechEnv - 0.032f) / 0.12f).coerceIn(0f, 1f)
                1f - over * 0.56f // up to -7 dB ducking when speech rises
            } else {
                1f
            }
            val dCoeff = if (targetDuck < duckGain) duckSmoothAtk else duckSmoothRel
            duckGain += (targetDuck - duckGain) * dCoeff
        } else {
            duckGain += (1f - duckGain) * duckSmoothRel
        }

        var l = fgL + bgL * duckGain
        var r = fgR + bgR * duckGain

        // Subtle bus compressor above -12 dBFS (~0.251) + brickwall soft-knee limiter at ~0.955
        val peak = max(abs(l), abs(r))
        val cCoeff = if (peak > compEnv) compAtk else compRel
        compEnv += (peak - compEnv) * cCoeff

        var gain = 1f
        if (compEnv > 0.35f) {
            val over = compEnv - 0.35f
            val compressedPeak = 0.35f + over * 0.45f
            gain = (compressedPeak / compEnv).coerceIn(0.35f, 1f)
        }
        l *= gain
        r *= gain

        val instantPeak = max(abs(l), abs(r))
        if (instantPeak > 0.94f) {
            val limitGain = (0.94f + 0.05f * tanh(((instantPeak - 0.94f) * 8f).toDouble()).toFloat()) / instantPeak
            l *= limitGain
            r *= limitGain
        }

        outLR[0] = l.coerceIn(-0.995f, 0.995f)
        outLR[1] = r.coerceIn(-0.995f, 0.995f)
    }
}
