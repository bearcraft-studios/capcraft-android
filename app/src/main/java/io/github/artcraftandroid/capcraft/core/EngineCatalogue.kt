package io.github.artcraftandroid.capcraft.core

import java.io.File
import java.util.concurrent.ConcurrentHashMap

internal class CubeLut(val size: Int, val data: FloatArray) {
    fun sample(rIn: Float, gIn: Float, bIn: Float): IntArray {
        val maxIdx = size - 1
        val r = rIn.coerceIn(0f, 1f) * maxIdx
        val g = gIn.coerceIn(0f, 1f) * maxIdx
        val b = bIn.coerceIn(0f, 1f) * maxIdx
        val r0 = r.toInt().coerceIn(0, maxIdx)
        val g0 = g.toInt().coerceIn(0, maxIdx)
        val b0 = b.toInt().coerceIn(0, maxIdx)
        val r1 = (r0 + 1).coerceAtMost(maxIdx)
        val g1 = (g0 + 1).coerceAtMost(maxIdx)
        val b1 = (b0 + 1).coerceAtMost(maxIdx)
        val fr = r - r0; val fg = g - g0; val fb = b - b0
        fun at(ri: Int, gi: Int, bi: Int, c: Int): Float {
            val idx = ((bi * size + gi) * size + ri) * 3 + c
            return data[idx]
        }
        fun trilinear(c: Int): Int {
            val c000 = at(r0, g0, b0, c); val c100 = at(r1, g0, b0, c)
            val c010 = at(r0, g1, b0, c); val c110 = at(r1, g1, b0, c)
            val c001 = at(r0, g0, b1, c); val c101 = at(r1, g0, b1, c)
            val c011 = at(r0, g1, b1, c); val c111 = at(r1, g1, b1, c)
            val c00 = c000 + (c100 - c000) * fr
            val c10 = c010 + (c110 - c010) * fr
            val c01 = c001 + (c101 - c001) * fr
            val c11 = c011 + (c111 - c011) * fr
            val c0 = c00 + (c10 - c00) * fg
            val c1 = c01 + (c11 - c01) * fg
            return ((c0 + (c1 - c0) * fb).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
        }
        return intArrayOf(trilinear(0), trilinear(1), trilinear(2))
    }
}

internal object EngineCatalogue {
    private val importedLooks = ConcurrentHashMap<String, PackageInfo>()
    private val importedLuts = ConcurrentHashMap<String, CubeLut>()
    @Volatile private var cachedFonts: List<FontFace>? = null

    private val builtin_audio: List<PackageInfo> by lazy {
        listOf(
            PackageInfo("concat.pitch", "Pitch", "audio", "Voice", listOf(), "semitones", listOf(ParamInfo("semitones", "Semitones", -12.0, 12.0, 0.0, 0.5, "st"))),
            PackageInfo("concat.sweet", "Sweet", "audio", "Voice", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 65.0, 1.0, "%"), ParamInfo("pitch", "Pitch", 0.0, 8.0, 0.0, 0.5, "st"))),
            PackageInfo("concat.deep", "Deep", "audio", "Voice", listOf(), "pitch", listOf(ParamInfo("pitch", "Pitch", -8.0, -1.0, -3.0, 0.5, "st"), ParamInfo("body", "Body", 0.0, 8.0, 3.0, 0.5, "dB"))),
            PackageInfo("concat.chipmunk", "Chipmunk", "audio", "Voice", listOf(), "pitch", listOf(ParamInfo("pitch", "Pitch", 3.0, 12.0, 7.0, 0.5, "st"))),
            PackageInfo("concat.robot", "Robot", "audio", "Voice", listOf(), "depth", listOf(ParamInfo("depth", "Depth", 1.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("concat.megaphone", "Megaphone", "audio", "Voice", listOf(), "drive", listOf(ParamInfo("drive", "Drive", 1.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("concat.bass", "Bass", "audio", "Tone", listOf(), "gain", listOf(ParamInfo("gain", "Gain", 0.0, 12.0, 5.0, 0.5, "dB"))),
            PackageInfo("concat.treble", "Treble", "audio", "Tone", listOf(), "gain", listOf(ParamInfo("gain", "Gain", 0.0, 12.0, 4.0, 0.5, "dB"))),
            PackageInfo("concat.bright", "Bright", "audio", "Tone", listOf(), "gain", listOf(ParamInfo("gain", "Gain", 0.0, 12.0, 5.0, 0.5, "dB"))),
            PackageInfo("concat.telephone", "Telephone", "audio", "Tone", listOf(), "drive", listOf(ParamInfo("drive", "Drive", 0.0, 10.0, 3.0, 0.5, ""))),
            PackageInfo("concat.radio", "Radio", "audio", "Tone", listOf(), "noise", listOf(ParamInfo("noise", "Noise", 0.0, 100.0, 30.0, 1.0, "%"))),
            PackageInfo("concat.vinyl", "Vinyl", "audio", "Tone", listOf(), "warmth", listOf(ParamInfo("warmth", "Warmth", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("concat.lofi", "Lo-fi", "audio", "Tone", listOf(), "bits", listOf(ParamInfo("bits", "Bits", 4.0, 12.0, 8.0, 1.0, ""))),
            PackageInfo("concat.distorted", "Distorted", "audio", "Tone", listOf(), "drive", listOf(ParamInfo("drive", "Drive", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.echo", "Echo", "audio", "Space", listOf(), "decay", listOf(ParamInfo("delay", "Delay", 0.05, 1.0, 0.25, 0.05, "s"), ParamInfo("decay", "Decay", 0.1, 0.9, 0.4, 0.05, ""))),
            PackageInfo("concat.room", "Room", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.hall", "Hall", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.plate", "Plate", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.cathedral", "Cathedral", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 0.0, 100.0, 55.0, 1.0, "%"))),
            PackageInfo("concat.underwater", "Underwater", "audio", "Space", listOf(), "depth", listOf(ParamInfo("depth", "Depth", 1.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("concat.stadium", "Stadium", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 1.0, 10.0, 6.0, 0.5, ""))),
            PackageInfo("concat.loudness", "Normalize Loudness", "audio", "Clean", listOf(), "target", listOf(ParamInfo("target", "Target", -30.0, -12.0, -23.0, 1.0, "dB"))),
            PackageInfo("concat.denoise", "Noise Reduction", "audio", "Clean", listOf(), "strength", listOf(ParamInfo("strength", "Strength", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.enhance-voice", "Enhance Voice", "audio", "Clean", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("capcraft.mic-echo", "Mic Echo", "audio", "Space", listOf(), "delay", listOf(ParamInfo("delay", "Delay", 0.0, 10.0, 4.0, 0.5, ""))),
            PackageInfo("capcraft.chorus", "Chorus", "audio", "Tone", listOf(), "mix", listOf(ParamInfo("mix", "Mix", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.vibrato", "Vibrato", "audio", "Voice", listOf(), "rate", listOf(ParamInfo("rate", "Rate", 0.0, 10.0, 4.0, 0.5, ""))),
            PackageInfo("capcraft.tremolo", "Tremolo", "audio", "Tone", listOf(), "rate", listOf(ParamInfo("rate", "Rate", 0.0, 10.0, 4.0, 0.5, ""))),
            PackageInfo("capcraft.crisp", "Crisp", "audio", "Tone", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.warm", "Warm", "audio", "Tone", listOf(), "warmth", listOf(ParamInfo("warmth", "Warmth", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.broadcast", "Broadcast", "audio", "Tone", listOf(), "presence", listOf(ParamInfo("presence", "Presence", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.arcade", "Arcade", "audio", "Tone", listOf(), "crush", listOf(ParamInfo("crush", "Crush", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.cave", "Cave", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.alien", "Alien", "audio", "Voice", listOf(), "shift", listOf(ParamInfo("shift", "Shift", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.monster", "Monster", "audio", "Voice", listOf(), "depth", listOf(ParamInfo("depth", "Depth", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.ghost", "Ghost", "audio", "Voice", listOf(), "haunt", listOf(ParamInfo("haunt", "Haunt", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.muffled", "Muffled", "audio", "Space", listOf(), "muffle", listOf(ParamInfo("muffle", "Muffle", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.concert", "Concert", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.phaser", "Phaser", "audio", "Tone", listOf(), "speed", listOf(ParamInfo("speed", "Speed", 0.0, 10.0, 4.0, 0.5, ""))),
            PackageInfo("capcraft.flanger", "Flanger", "audio", "Tone", listOf(), "depth", listOf(ParamInfo("depth", "Depth", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.sub-boost", "Sub Boost", "audio", "Tone", listOf(), "boost", listOf(ParamInfo("boost", "Boost", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.air", "Air", "audio", "Tone", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.walkie-talkie", "Walkie-Talkie", "audio", "Voice", listOf(), "crush", listOf(ParamInfo("crush", "Crush", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.dream", "Dream", "audio", "Space", listOf(), "depth", listOf(ParamInfo("depth", "Depth", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.tunnel", "Tunnel", "audio", "Space", listOf(), "size", listOf(ParamInfo("size", "Size", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.gramophone", "Gramophone", "audio", "Tone", listOf(), "age", listOf(ParamInfo("age", "Age", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.kid", "Kid", "audio", "Voice", listOf(), "height", listOf(ParamInfo("height", "Height", 0.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.orbit", "Orbit", "audio", "Voice", listOf(), "drift", listOf(ParamInfo("drift", "Drift", 0.0, 10.0, 5.0, 0.5, ""))),
        )
    }

    private val builtin_effect: List<PackageInfo> by lazy {
        listOf(
            PackageInfo("capcraft.shake", "Shake", "effect", "Motion", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 80.0, 20.0, 1.0, "px"), ParamInfo("speed", "Speed", 1.0, 10.0, 5.0, 0.5, ""))),
            PackageInfo("capcraft.flash", "Flash", "effect", "Light", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"), ParamInfo("speed", "Flashes a second", 0.25, 4.0, 1.0, 0.25, ""))),
            PackageInfo("capcraft.pulse", "Pulse", "effect", "Motion", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 50.0, 15.0, 1.0, "%"), ParamInfo("speed", "Beats a second", 0.25, 4.0, 1.0, 0.25, ""))),
            PackageInfo("capcraft.glitch", "Glitch", "effect", "Distort", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.vhs", "VHS", "effect", "Retro", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("capcraft.old-film", "Old Film", "effect", "Retro", listOf(), "tone", listOf(ParamInfo("tone", "Tone", 0.0, 100.0, 80.0, 1.0, "%"), ParamInfo("grain", "Grain", 0.0, 100.0, 35.0, 1.0, "%"))),
            PackageInfo("capcraft.rainbow", "Rainbow", "effect", "Stylize", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 2.0, 0.4, 0.1, ""))),
            PackageInfo("capcraft.split-screen", "Split Screen", "effect", "Split", listOf(), "", listOf(ParamInfo("panels", "Panels", 2.0, 6.0, 3.0, 1.0, ""))),
            PackageInfo("capcraft.mirror", "Mirror", "effect", "Split", listOf(), "", listOf()),
            PackageInfo("concat.exposure", "Exposure", "effect", "Color", listOf(), "stops", listOf(ParamInfo("stops", "Exposure", -4.0, 4.0, 0.0, 0.05, "EV"))),
            PackageInfo("concat.contrast", "Contrast", "effect", "Color", listOf(), "amount", listOf(ParamInfo("amount", "Contrast", -100.0, 100.0, 0.0, 1.0, "%"))),
            PackageInfo("concat.saturation", "Saturation", "effect", "Color", listOf(), "amount", listOf(ParamInfo("amount", "Saturation", -100.0, 100.0, 0.0, 1.0, "%"))),
            PackageInfo("concat.sharpen", "Sharpen", "effect", "Basic", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.2, 3.0, 1.0, 0.05, ""))),
            PackageInfo("concat.color-wheels", "Color Wheels", "effect", "Color", listOf(), "", listOf(ParamInfo("lift", "Lift", -1.0, 1.0, 0.0, 0.01, ""), ParamInfo("gamma", "Gamma", -1.0, 1.0, 0.0, 0.01, ""), ParamInfo("gain", "Gain", -1.0, 1.0, 0.0, 0.01, ""))),
            PackageInfo("concat.curves", "Curves", "effect", "Color", listOf(), "", listOf(ParamInfo("luma", "Luma", 0.0, 1.0, 0.0, 0.01, ""), ParamInfo("red", "Red", 0.0, 1.0, 0.0, 0.01, ""), ParamInfo("green", "Green", 0.0, 1.0, 0.0, 0.01, ""), ParamInfo("blue", "Blue", 0.0, 1.0, 0.0, 0.01, ""))),
            PackageInfo("concat.gaussian-blur", "Gaussian Blur", "effect", "Blur", listOf(), "radius", listOf(ParamInfo("radius", "Radius", 1.0, 50.0, 10.0, 1.0, "px"))),
            PackageInfo("concat.motion-blur", "Motion Blur", "effect", "Blur", listOf(), "length", listOf(ParamInfo("length", "Length", 2.0, 60.0, 18.0, 1.0, "px"), ParamInfo("angle", "Angle", -90.0, 90.0, 0.0, 1.0, "°"))),
            PackageInfo("capcraft.swing", "Swing", "effect", "Motion", listOf(), "angle", listOf(ParamInfo("angle", "Angle", 0.0, 30.0, 8.0, 1.0, "°"), ParamInfo("speed", "Speed", 0.2, 4.0, 1.0, 0.1, ""))),
            PackageInfo("capcraft.zoom-in", "Zoom In", "effect", "Motion", listOf(), "rate", listOf(ParamInfo("rate", "Speed", 1.0, 30.0, 6.0, 1.0, "%/s"))),
            PackageInfo("capcraft.kaleidoscope", "Kaleidoscope", "effect", "Split", listOf(), "", listOf(ParamInfo("segments", "Segments", 3.0, 12.0, 6.0, 1.0, ""), ParamInfo("speed", "Turn", 0.0, 2.0, 0.3, 0.1, ""))),
            PackageInfo("capcraft.blink", "Blink", "effect", "Light", listOf(), "amount", listOf(ParamInfo("amount", "Darkness", 0.0, 100.0, 85.0, 1.0, "%"), ParamInfo("speed", "Blinks a second", 0.5, 8.0, 2.0, 0.5, ""))),
            PackageInfo("capcraft.invert", "Invert", "effect", "Stylize", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 100.0, 1.0, "%"))),
            PackageInfo("capcraft.letterbox", "Letterbox", "effect", "Stylize", listOf(), "size", listOf(ParamInfo("size", "Bars", 0.0, 25.0, 12.0, 1.0, "%"))),
            PackageInfo("capcraft.wave", "Wave", "effect", "Distort", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 60.0, 16.0, 1.0, "px"), ParamInfo("speed", "Speed", 0.0, 5.0, 1.5, 0.1, ""))),
            PackageInfo("concat.vignette", "Vignette", "effect", "Stylize", listOf(), "strength", listOf(ParamInfo("strength", "Strength", 10.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.film-grain", "Film Grain", "effect", "Stylize", listOf("Retro & Film"), "amount", listOf(ParamInfo("amount", "Amount", 2.0, 40.0, 12.0, 1.0, ""))),
            PackageInfo("concat.glow", "Glow", "effect", "Stylize", listOf("Featured", "Light & Shadow"), "amount", listOf(ParamInfo("amount", "Amount", 10.0, 100.0, 45.0, 1.0, "%"))),
            PackageInfo("concat.posterize", "Posterize", "effect", "Stylize", listOf(), "levels", listOf(ParamInfo("levels", "Levels", 2.0, 8.0, 4.0, 1.0, ""))),
            PackageInfo("concat.pixelate", "Pixelate", "effect", "Distort", listOf(), "size", listOf(ParamInfo("size", "Size", 2.0, 64.0, 16.0, 1.0, "px"))),
            PackageInfo("concat.fisheye", "Fisheye", "effect", "Distort", listOf("Optical & Lens"), "strength", listOf(ParamInfo("strength", "Strength", 5.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.chromatic-aberration", "Chromatic Aberration", "effect", "Distort", listOf(), "shift", listOf(ParamInfo("shift", "Shift", 1.0, 24.0, 4.0, 1.0, "px"))),
            PackageInfo("concat.chroma-key", "Chroma Key", "effect", "Cutout", listOf(), "similarity", listOf(ParamInfo("color", "Key colour", 0.0, 4294967295.0, 11616511.0, 0.01, ""), ParamInfo("similarity", "Similarity", 1.0, 60.0, 30.0, 1.0, "%"), ParamInfo("softness", "Softness", 0.0, 50.0, 10.0, 1.0, "%"), ParamInfo("spill", "Spill", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.feather-edge", "Feather Edge", "effect", "Cutout", listOf(), "amount", listOf(ParamInfo("amount", "Feather", 0.0, 100.0, 30.0, 1.0, "%"))),
            PackageInfo("concat.luma-key", "Luma Key", "effect", "Cutout", listOf(), "threshold", listOf(ParamInfo("threshold", "Threshold", 0.0, 100.0, 10.0, 1.0, "%"), ParamInfo("softness", "Softness", 0.0, 50.0, 10.0, 1.0, "%"), ParamInfo("invert", "Invert", 0.0, 1.0, 0.0, 1.0, ""))),
            PackageInfo("concat.mask", "Mask", "effect", "Cutout", listOf(), "", listOf(ParamInfo("shape", "Shape", 0.0, 5.0, 2.0, 1.0, ""), ParamInfo("x", "Across", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("y", "Down", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("width", "Width", 1.0, 200.0, 60.0, 1.0, "%"), ParamInfo("height", "Height", 1.0, 200.0, 60.0, 1.0, "%"), ParamInfo("rotation", "Rotation", -180.0, 180.0, 0.0, 1.0, ""), ParamInfo("feather", "Feather", 0.0, 100.0, 0.0, 1.0, "%"), ParamInfo("round", "Round corners", 0.0, 100.0, 0.0, 1.0, "%"), ParamInfo("invert", "Invert", 0.0, 1.0, 0.0, 1.0, ""))),
            PackageInfo("capcraft.straighten", "Straighten", "effect", "Cutout", listOf(), "", listOf(ParamInfo("angle", "Angle", -45.0, 45.0, 0.0, 1.0, "°"))),
            PackageInfo("capcraft.clean-picture", "Reduce Image Noise", "effect", "Cutout", listOf(), "strength", listOf(ParamInfo("strength", "Strength", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.outline", "Outline Glow", "effect", "Cutout", listOf(), "strength", listOf(ParamInfo("width", "Width", 1.0, 30.0, 8.0, 1.0, "px"), ParamInfo("strength", "Strength", 0.0, 100.0, 90.0, 1.0, "%"), ParamInfo("hue", "Colour", 0.0, 360.0, 190.0, 1.0, "°"))),
            PackageInfo("capcraft.retouch", "Retouch", "effect", "Cutout", listOf(), "soften", listOf(ParamInfo("soften", "Smooth", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("brighten", "Brighten", 0.0, 100.0, 0.0, 1.0, "%"))),
            PackageInfo("capcraft.text-glow", "Text Glow", "effect", "Text", listOf(), "strength", listOf(ParamInfo("color", "Colour", 0.0, 4294967295.0, 4294967295.0, 0.01, ""), ParamInfo("strength", "Intensity", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("range", "Range", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.text-shadow", "Text Shadow", "effect", "Text", listOf(), "opacity", listOf(ParamInfo("color", "Colour", 0.0, 4294967295.0, 255.0, 0.01, ""), ParamInfo("opacity", "Opacity", 0.0, 100.0, 80.0, 1.0, "%"), ParamInfo("blur", "Blur", 0.0, 100.0, 20.0, 1.0, "%"), ParamInfo("distance", "Distance", 0.0, 100.0, 20.0, 1.0, "%"), ParamInfo("angle", "Angle", -180.0, 180.0, 45.0, 1.0, "°"))),
            PackageInfo("capcraft.text-curve", "Curved Text", "effect", "Text", listOf(), "bend", listOf(ParamInfo("bend", "Bend", -100.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.relight", "Relight", "effect", "Color", listOf(), "strength", listOf(ParamInfo("key", "Key light", 0.0, 4294967295.0, 4293445887.0, 0.01, ""), ParamInfo("fill", "Fill light", 0.0, 4294967295.0, 2325459199.0, 0.01, ""), ParamInfo("angle", "Direction", -180.0, 180.0, -45.0, 1.0, ""), ParamInfo("strength", "Strength", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("softness", "Softness", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("spot", "Spot", 0.0, 100.0, 0.0, 1.0, "%"))),
            PackageInfo("capcraft.word-reveal", "Word by Word", "effect", "Text", listOf(), "span", listOf(ParamInfo("color", "Colour", 0.0, 4294967295.0, 4291559679.0, 0.01, ""), ParamInfo("span", "Duration", 0.1, 30.0, 2.0, 0.1, "s"), ParamInfo("karaoke", "Karaoke", 0.0, 1.0, 0.0, 1.0, ""))),
            PackageInfo("capcraft.disco-lights", "Disco Lights", "effect", "Party", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.crt", "CRT", "effect", "Screen", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("capcraft.text-outline", "Text Outline", "effect", "Text", listOf(), "width", listOf(ParamInfo("color", "Colour", 0.0, 4294967295.0, 255.0, 0.01, ""), ParamInfo("width", "Width", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.bloom-pulse", "Bloom Pulse", "effect", "Light", listOf("Featured"), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.5, 5.0, 2.0, 0.1, ""))),
            PackageInfo("capcraft.comic-ink", "Comic Ink", "effect", "Comics", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"), ParamInfo("levels", "Steps", 3.0, 8.0, 5.0, 1.0, ""))),
            PackageInfo("capcraft.light-leak", "Light Leak", "effect", "Light", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("capcraft.confetti", "Confetti", "effect", "Celebrate", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("size", "Size", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.twinkle", "Twinkle", "effect", "Sparkle", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("size", "Size", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.halftone", "Halftone", "effect", "Retro", listOf(), "size", listOf(ParamInfo("size", "Dot size", 4.0, 40.0, 6.0, 1.0, "px"))),
            PackageInfo("capcraft.paper", "Paper", "effect", "Texture", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("capcraft.neon-edges", "Neon Edges", "effect", "Neon", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.bubbles", "Bubbles", "effect", "Dreamy", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("size", "Size", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.snow", "Snow", "effect", "Nature", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.rain", "Rain", "effect", "Nature", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.hearts", "Hearts", "effect", "Love", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.spotlight", "Spotlight", "effect", "Light", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.dreamy", "Dreamy", "effect", "Dreamy", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.light-sweep", "Light Sweep", "effect", "Light", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("speed", "Speed", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.fade-in", "Fade In", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.flash-in", "Flash In", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.open-up", "Open Up", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.iris-in", "Iris In", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.blur-in", "Blur In", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.zoom-out", "Zoom Out", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.fade-out", "Fade Out", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.flash-out", "Flash Out", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.close-down", "Close Down", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.iris-out", "Iris Out", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.blur-out", "Blur Out", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("capcraft.zoom-away", "Zoom Away", "effect", "Intro & Outro", listOf(), "", listOf(ParamInfo("span", "Duration", 0.2, 3.0, 0.8, 0.1, "s"))),
            PackageInfo("concat.halation", "Halation", "effect", "Film", listOf(), "amount", listOf(ParamInfo("threshold", "Threshold", 20.0, 95.0, 55.0, 1.0, "%"), ParamInfo("radius", "Radius", 4.0, 60.0, 22.0, 1.0, "%"), ParamInfo("amount", "Amount", 0.0, 100.0, 45.0, 1.0, "%"), ParamInfo("tint", "Tint", -100.0, 100.0, 0.0, 1.0, "%"))),
            PackageInfo("concat.corona", "Corona", "effect", "Film", listOf(), "amount", listOf(ParamInfo("threshold", "Threshold", 20.0, 95.0, 60.0, 1.0, "%"), ParamInfo("radius", "Radius", 4.0, 60.0, 18.0, 1.0, "%"), ParamInfo("amount", "Amount", 0.0, 100.0, 55.0, 1.0, "%"), ParamInfo("cool", "Coolness", 0.0, 100.0, 70.0, 1.0, "%"))),
        )
    }

    private val builtin_filter: List<PackageInfo> by lazy {
        listOf(
            PackageInfo("concat.adjust", "Adjust", "filter", "Adjust", listOf(), "exposure", listOf(ParamInfo("temperature", "Temperature", 2000.0, 11000.0, 6500.0, 50.0, "K"), ParamInfo("tint", "Tint", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("saturation", "Saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("exposure", "Exposure", -3.0, 3.0, 0.0, 0.05, "EV"), ParamInfo("brightness", "Brightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("contrast", "Contrast", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("highlights", "Highlights", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("shadows", "Shadows", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("whites", "Whites", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("blacks", "Blacks", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("sharpen", "Sharpen", 0.0, 100.0, 0.0, 1.0, "%"), ParamInfo("fade", "Fade", 0.0, 100.0, 0.0, 1.0, "%"), ParamInfo("vignette", "Vignette", 0.0, 100.0, 0.0, 1.0, "%"), ParamInfo("lift", "Lift", -1.0, 1.0, 0.0, 0.01, ""), ParamInfo("gamma", "Gamma", -1.0, 1.0, 0.0, 0.01, ""), ParamInfo("gain", "Gain", -1.0, 1.0, 0.0, 0.01, ""), ParamInfo("luma", "Luma", 0.0, 1.0, 0.0, 0.01, ""), ParamInfo("red", "Red", 0.0, 1.0, 0.0, 0.01, ""), ParamInfo("green", "Green", 0.0, 1.0, 0.0, 0.01, ""), ParamInfo("blue", "Blue", 0.0, 1.0, 0.0, 0.01, ""))),
            PackageInfo("capcraft.adjust-plus", "More Adjustments", "filter", "Adjust", listOf(), "clarity", listOf(ParamInfo("brilliance", "Brilliance", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("clarity", "Clarity", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("grain", "Grain", 0.0, 100.0, 0.0, 1.0, "%"), ParamInfo("red_hue", "Red hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("red_sat", "Red saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("red_light", "Red lightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("orange_hue", "Orange hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("orange_sat", "Orange saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("orange_light", "Orange lightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("yellow_hue", "Yellow hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("yellow_sat", "Yellow saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("yellow_light", "Yellow lightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("green_hue", "Green hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("green_sat", "Green saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("green_light", "Green lightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("cyan_hue", "Cyan hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("cyan_sat", "Cyan saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("cyan_light", "Cyan lightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("blue_hue", "Blue hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("blue_sat", "Blue saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("blue_light", "Blue lightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("purple_hue", "Purple hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("purple_sat", "Purple saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("purple_light", "Purple lightness", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("magenta_hue", "Magenta hue", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("magenta_sat", "Magenta saturation", -100.0, 100.0, 0.0, 1.0, "%"), ParamInfo("magenta_light", "Magenta lightness", -100.0, 100.0, 0.0, 1.0, "%"))),
            PackageInfo("concat.fresh", "Fresh", "filter", "Everyday", listOf(), "pop", listOf(ParamInfo("pop", "Pop", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("brightness", "Brightness", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.vivid", "Vivid", "filter", "Everyday", listOf(), "colour", listOf(ParamInfo("colour", "Colour", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("punch", "Punch", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.clean", "Clean", "filter", "Everyday", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.soft-light", "Soft Light", "filter", "Everyday", listOf(), "lift", listOf(ParamInfo("lift", "Lift", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("warmth", "Warmth", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.golden-hour", "Golden Hour", "filter", "Everyday", listOf(), "glow", listOf(ParamInfo("glow", "Glow", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("warmth", "Warmth", 3500.0, 6500.0, 4600.0, 50.0, "K"))),
            PackageInfo("concat.cloudless-sky", "Cloudless Sky", "filter", "Everyday", listOf(), "sky", listOf(ParamInfo("sky", "Sky", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("greens", "Greens", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.lagoon", "Lagoon", "filter", "Everyday", listOf(), "water", listOf(ParamInfo("water", "Water", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("brightness", "Brightness", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.milk", "Milk", "filter", "Everyday", listOf(), "matte", listOf(ParamInfo("matte", "Matte", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("cool", "Cool", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.ivory", "Ivory", "filter", "Everyday", listOf(), "matte", listOf(ParamInfo("matte", "Matte", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("warmth", "Warmth", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.umber", "Umber", "filter", "Everyday", listOf(), "warmth", listOf(ParamInfo("warmth", "Warmth", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("soften", "Soften", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.peach", "Peach", "filter", "Portrait", listOf(), "glow", listOf(ParamInfo("glow", "Glow", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("softness", "Softness", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.fair", "Fair", "filter", "Portrait", listOf(), "brighten", listOf(ParamInfo("brighten", "Brighten", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("even", "Even", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.teal-orange", "Teal & Orange", "filter", "Cinematic", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"), ParamInfo("contrast", "Contrast", 0.0, 100.0, 25.0, 1.0, "%"), ParamInfo("skin", "Protect skin", 0.0, 100.0, 80.0, 1.0, "%"))),
            PackageInfo("concat.cool", "Cool", "filter", "Color", listOf(), "temperature", listOf(ParamInfo("temperature", "Temperature", 7000.0, 11000.0, 8500.0, 50.0, "K"))),
            PackageInfo("concat.moody", "Moody", "filter", "Cinematic", listOf(), "depth", listOf(ParamInfo("depth", "Depth", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("warmth", "Warmth", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.cool-blue", "Cool Blue", "filter", "Cinematic", listOf(), "chill", listOf(ParamInfo("chill", "Chill", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("contrast", "Contrast", 0.0, 100.0, 30.0, 1.0, "%"))),
            PackageInfo("concat.vibrance", "Vibrance", "filter", "Color", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.1, 2.0, 0.7, 0.05, ""))),
            PackageInfo("concat.contrast-pop", "Contrast Pop", "filter", "Color", listOf(), "contrast", listOf(ParamInfo("contrast", "Contrast", 1.0, 2.0, 1.25, 0.05, ""))),
            PackageInfo("concat.night", "Night", "filter", "Cinematic", listOf(), "lift", listOf(ParamInfo("lift", "Lift", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("clarity", "Clarity", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.film", "Film", "filter", "Cinematic", listOf(), "grain", listOf(ParamInfo("grain", "Grain", 0.0, 100.0, 40.0, 1.0, "%"), ParamInfo("warmth", "Warmth", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.daydream", "Daydream", "filter", "Cinematic", listOf(), "haze", listOf(ParamInfo("haze", "Haze", 0.0, 100.0, 50.0, 1.0, "%"), ParamInfo("warmth", "Warmth", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.sage", "Sage", "filter", "Cinematic", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("concat.midnight", "Midnight", "filter", "Cinematic", listOf(), "depth", listOf(ParamInfo("depth", "Depth", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("grain", "Grain", 0.0, 100.0, 25.0, 1.0, "%"))),
            PackageInfo("concat.rain", "Rain", "filter", "Cinematic", listOf(), "haze", listOf(ParamInfo("haze", "Haze", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("chill", "Chill", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.vintage", "Vintage", "filter", "Retro", listOf(), "age", listOf(ParamInfo("age", "Age", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("tint", "Tint", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.polaroid", "Polaroid", "filter", "Retro", listOf(), "fade", listOf(ParamInfo("fade", "Fade", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("warmth", "Warmth", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.bronze", "Bronze", "filter", "Retro", listOf(), "tone", listOf(ParamInfo("tone", "Tone", 0.0, 100.0, 80.0, 1.0, "%"), ParamInfo("contrast", "Contrast", 0.0, 100.0, 30.0, 1.0, "%"))),
            PackageInfo("concat.mono", "Mono", "filter", "Retro", listOf(), "contrast", listOf(ParamInfo("colour", "Colour filter", -100.0, 100.0, 40.0, 1.0, "%"), ParamInfo("contrast", "Contrast", 0.0, 100.0, 40.0, 1.0, "%"), ParamInfo("grain", "Grain", 0.0, 100.0, 0.0, 1.0, "%"))),
            PackageInfo("concat.vhs", "VHS", "filter", "Retro", listOf(), "bleed", listOf(ParamInfo("bleed", "Bleed", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("lines", "Lines", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.digicam", "Digicam", "filter", "Retro", listOf(), "flash", listOf(ParamInfo("flash", "Flash", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("noise", "Noise", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.falling-dust", "Falling Dust", "filter", "Retro", listOf(), "dust", listOf(ParamInfo("dust", "Dust", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("leak", "Light leak", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.noir", "Noir", "filter", "Cinematic", listOf(), "", listOf()),
            PackageInfo("concat.pink-fuzz", "Pink Fuzz", "filter", "Stylised", listOf(), "haze", listOf(ParamInfo("haze", "Haze", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("blush", "Blush", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.bleach-bypass", "Bleach Bypass", "filter", "Cinematic", listOf(), "", listOf()),
            PackageInfo("concat.neon", "Neon", "filter", "Stylised", listOf("Party & Club"), "glow", listOf(ParamInfo("glow", "Glow", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("punch", "Punch", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("concat.cyberpunk", "Cyberpunk", "filter", "Cinematic", listOf(), "", listOf()),
            PackageInfo("concat.marquee", "Marquee", "filter", "Stylised", listOf(), "lights", listOf(ParamInfo("lights", "Lights", 0.0, 100.0, 60.0, 1.0, "%"), ParamInfo("depth", "Depth", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("concat.matcha", "Matcha", "filter", "Stylised", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("concat.sci-fi", "Sci-Fi", "filter", "Cinematic", listOf(), "", listOf()),
            PackageInfo("concat.delicious", "Delicious", "filter", "Food", listOf(), "", listOf()),
            PackageInfo("concat.spooky", "Spooky", "filter", "Stylised", listOf(), "dread", listOf(ParamInfo("dread", "Dread", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("concat.natural", "Natural", "filter", "Portrait", listOf(), "", listOf()),
            PackageInfo("concat.retro-cartoon", "Retro Cartoon", "filter", "Stylised", listOf(), "ink", listOf(ParamInfo("levels", "Levels", 2.0, 8.0, 5.0, 1.0, ""), ParamInfo("ink", "Ink", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("concat.rosy", "Rosy", "filter", "Portrait", listOf(), "", listOf()),
            PackageInfo("concat.landscape-pop", "Vivid Landscape", "filter", "Scenery", listOf(), "", listOf()),
            PackageInfo("concat.autumn", "Autumn", "filter", "Scenery", listOf(), "", listOf()),
            PackageInfo("concat.tropical", "Tropical", "filter", "Scenery", listOf(), "", listOf()),
            PackageInfo("concat.classic-chrome", "Classic Chrome", "filter", "Film", listOf(), "", listOf()),
            PackageInfo("concat.super-8", "Super 8", "filter", "Film", listOf(), "", listOf()),
            PackageInfo("concat.retro-70s", "Retro 70s", "filter", "Film", listOf(), "", listOf()),
            PackageInfo("concat.high-contrast-mono", "High-Contrast Mono", "filter", "Black & White", listOf(), "", listOf()),
            PackageInfo("concat.silver", "Silver", "filter", "Black & White", listOf(), "", listOf()),
            PackageInfo("concat.dreamy", "Dreamy", "filter", "Vibe", listOf(), "", listOf()),
            PackageInfo("concat.vaporwave", "Vaporwave", "filter", "Vibe", listOf(), "", listOf()),
            PackageInfo("capcraft.seaside", "Seaside", "filter", "Scenery", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.sunset-glow", "Sunset Glow", "filter", "Scenery", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.forest", "Forest", "filter", "Scenery", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.latte", "Latte", "filter", "Food", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.berry", "Berry", "filter", "Food", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.velvet", "Velvet", "filter", "Portrait", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 65.0, 1.0, "%"))),
            PackageInfo("capcraft.porcelain", "Porcelain", "filter", "Portrait", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 65.0, 1.0, "%"))),
            PackageInfo("capcraft.summer-98", "Summer '98", "filter", "Retro", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.night-drive", "Night Drive", "filter", "Cinematic", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.desert", "Desert", "filter", "Cinematic", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.ink", "Ink", "filter", "Black & White", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 80.0, 1.0, "%"))),
            PackageInfo("capcraft.soft-mono", "Soft Mono", "filter", "Black & White", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 80.0, 1.0, "%"))),
            PackageInfo("capcraft.pastel", "Pastel", "filter", "Vibe", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.neon-night", "Neon Night", "filter", "Vibe", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.blockbuster", "Blockbuster", "filter", "Movies", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.western", "Western", "filter", "Movies", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.cold-future", "Cold Future", "filter", "Movies", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.indie", "Indie", "filter", "Movies", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.thriller", "Thriller", "filter", "Movies", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.golden-noir", "Golden Noir", "filter", "Movies", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 80.0, 1.0, "%"))),
            PackageInfo("capcraft.city-lights", "City Lights", "filter", "Night", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.moonlight", "Moonlight", "filter", "Night", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 75.0, 1.0, "%"))),
            PackageInfo("capcraft.blue-hour", "Blue Hour", "filter", "Night", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.streetlamp", "Streetlamp", "filter", "Night", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.soft-day", "Soft Day", "filter", "Everyday", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("capcraft.fresh-air", "Fresh Air", "filter", "Everyday", listOf(), "amount", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 65.0, 1.0, "%"))),
        )
    }

    private val builtin_transition: List<PackageInfo> by lazy {
        listOf(
            PackageInfo("concat.dissolve", "Dissolve", "transition", "Basic", listOf(), "", listOf()),
            PackageInfo("concat.blur-dissolve", "Blur Dissolve", "transition", "Dissolve", listOf(), "", listOf(ParamInfo("strength", "Strength", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("concat.fade-black", "Fade to Black", "transition", "Basic", listOf(), "", listOf()),
            PackageInfo("concat.fade-white", "Fade to White", "transition", "Basic", listOf(), "", listOf()),
            PackageInfo("concat.film-burn", "Film Burn", "transition", "Dissolve", listOf(), "", listOf(ParamInfo("heat", "Heat", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("concat.slide", "Slide", "transition", "Slide", listOf(), "", listOf(ParamInfo("direction", "Direction", 0.0, 3.0, 0.0, 0.01, ""))),
            PackageInfo("concat.push", "Push", "transition", "Slide", listOf(), "", listOf(ParamInfo("direction", "Direction", 0.0, 3.0, 0.0, 0.01, ""))),
            PackageInfo("concat.spin", "Spin", "transition", "Spin", listOf(), "", listOf(ParamInfo("turns", "Turns", 0.5, 2.0, 1.0, 0.25, ""))),
            PackageInfo("concat.swirl", "Swirl", "transition", "Spin", listOf("Distortion & Glitch"), "", listOf(ParamInfo("twist", "Twist", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("concat.glitch-transition", "Glitch", "transition", "Glitch", listOf(), "", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("concat.rgb-split-wipe", "RGB Split", "transition", "Glitch", listOf(), "", listOf(ParamInfo("spread", "Spread", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("concat.linear-wipe", "Linear Wipe", "transition", "Wipe", listOf(), "", listOf(ParamInfo("direction", "Direction", 0.0, 3.0, 0.0, 0.01, ""), ParamInfo("softness", "Softness", 0.0, 100.0, 20.0, 1.0, "%"))),
            PackageInfo("concat.iris", "Iris", "transition", "Wipe", listOf(), "", listOf(ParamInfo("softness", "Softness", 0.0, 100.0, 15.0, 1.0, "%"))),
            PackageInfo("concat.shape-wipe", "Shape Wipe", "transition", "Wipe", listOf(), "", listOf(ParamInfo("shape", "Shape", 0.0, 2.0, 0.0, 0.01, ""), ParamInfo("softness", "Softness", 0.0, 100.0, 15.0, 1.0, "%"))),
            PackageInfo("concat.light-leak-transition", "Light Leak", "transition", "Light", listOf(), "", listOf(ParamInfo("warmth", "Warmth", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("concat.cube", "Cube", "transition", "Light", listOf(), "", listOf()),
            PackageInfo("concat.clock-wipe", "Clock Wipe", "transition", "Wipe", listOf(), "", listOf()),
            PackageInfo("concat.light-leak-flash", "Light Leak Flash", "transition", "Light", listOf(), "", listOf(ParamInfo("strength", "Strength", 0.0, 100.0, 80.0, 1.0, "%"))),
            PackageInfo("concat.glitch-warp", "Glitch Warp", "transition", "Glitch", listOf(), "", listOf(ParamInfo("amount", "Amount", 0.0, 100.0, 75.0, 1.0, "%"))),
            PackageInfo("capcraft.fade-black", "Fade Black", "transition", "Basic", listOf(), "", listOf(ParamInfo("hold", "Hold", 0.0, 100.0, 10.0, 1.0, "%"))),
            PackageInfo("capcraft.fade-white", "Fade White", "transition", "Basic", listOf(), "", listOf(ParamInfo("hold", "Hold", 0.0, 100.0, 10.0, 1.0, "%"))),
            PackageInfo("capcraft.heart", "Heart", "transition", "Mask", listOf(), "", listOf(ParamInfo("softness", "Softness", 0.0, 100.0, 15.0, 1.0, "%"))),
            PackageInfo("capcraft.blinds", "Blinds", "transition", "Wipe", listOf(), "", listOf(ParamInfo("count", "Slats", 4.0, 20.0, 10.0, 1.0, ""))),
            PackageInfo("capcraft.doors", "Doors", "transition", "Wipe", listOf(), "", listOf(ParamInfo("shadow", "Shadow", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.squeeze", "Squeeze", "transition", "Slide", listOf(), "", listOf(ParamInfo("depth", "Shadow", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("capcraft.camera-shake", "Camera Shake", "transition", "Camera", listOf(), "", listOf(ParamInfo("strength", "Strength", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.ripple", "Ripple", "transition", "Distort", listOf(), "", listOf(ParamInfo("strength", "Strength", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.star", "Star", "transition", "Mask", listOf(), "", listOf(ParamInfo("softness", "Softness", 0.0, 100.0, 15.0, 1.0, "%"))),
            PackageInfo("capcraft.diamond", "Diamond", "transition", "Mask", listOf(), "", listOf(ParamInfo("softness", "Softness", 0.0, 100.0, 10.0, 1.0, "%"))),
            PackageInfo("capcraft.flash-zoom", "Flash Zoom", "transition", "Zoom", listOf(), "", listOf(ParamInfo("flash", "Flash", 0.0, 100.0, 70.0, 1.0, "%"))),
            PackageInfo("capcraft.pull-in", "Pull In", "transition", "Zoom", listOf(), "", listOf(ParamInfo("dim", "Dim behind", 0.0, 100.0, 40.0, 1.0, "%"))),
            PackageInfo("capcraft.roll", "Roll", "transition", "Spin", listOf(), "", listOf(ParamInfo("turn", "Turn", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.soft-mix", "Soft Mix", "transition", "Dissolve", listOf(), "", listOf(ParamInfo("spread", "Spread", 0.0, 100.0, 30.0, 1.0, "%"))),
            PackageInfo("capcraft.wave-cut", "Wave", "transition", "Distort", listOf(), "", listOf(ParamInfo("strength", "Strength", 0.0, 100.0, 50.0, 1.0, "%"))),
            PackageInfo("capcraft.swing-cut", "Swing", "transition", "Camera", listOf(), "", listOf(ParamInfo("blur", "Blur", 0.0, 100.0, 60.0, 1.0, "%"))),
            PackageInfo("capcraft.split", "Split", "transition", "Slide", listOf(), "", listOf(ParamInfo("shade", "Shade", 0.0, 100.0, 30.0, 1.0, "%"))),
        )
    }

    private val filterIds: Set<String> by lazy { builtin_filter.map { it.id }.toSet() }
    fun isFilter(id: String): Boolean = id.startsWith("user.") || id in filterIds
    fun lut(id: String): CubeLut? = importedLuts[id]
    fun forKind(kind: String): List<PackageInfo> = when (kind) {
        "filter" -> builtin_filter + importedLooks.values.sortedBy { it.name.lowercase() }
        "effect" -> builtin_effect
        "audio" -> builtin_audio
        "transition" -> builtin_transition
        else -> emptyList()
    }

    fun reloadLooks() {
        importedLooks.clear()
        importedLuts.clear()
        if (!EngineEnv.initialized) return
        val dir = EngineEnv.looksDir
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { sub ->
            if (sub.isDirectory && sub.name.startsWith("user.")) {
                val cube = File(sub, "look.cube")
                val nameFile = File(sub, "name.txt")
                if (cube.isFile) {
                    runCatching {
                        val lut = parseCube(cube.readText())
                        val title = nameFile.takeIf { it.isFile }?.readText()?.trim()?.ifBlank { sub.name.removePrefix("user.") }
                            ?: sub.name.removePrefix("user.")
                        val id = sub.name
                        importedLuts[id] = lut
                        importedLooks[id] = PackageInfo(
                            id = id,
                            name = title,
                            kind = "filter",
                            category = "Imported",
                            shelves = emptyList(),
                            intensity = "intensity",
                            params = listOf(ParamInfo("intensity", "Intensity", 0.0, 100.0, 100.0, 1.0, "%")),
                        )
                    }
                }
            }
        }
    }

    fun parseCube(text: String): CubeLut {
        var size = 0
        val floats = ArrayList<Float>(33 * 33 * 33 * 3)
        for (raw in text.lineSequence()) {
            val line = raw.substringBefore("#").trim()
            if (line.isEmpty()) continue
            if (line.startsWith("LUT_3D_SIZE")) {
                size = line.split(Regex("\\s+")).getOrNull(1)?.toIntOrNull() ?: 0
                continue
            }
            if (line.startsWith("TITLE") || line.startsWith("DOMAIN_") || line.startsWith("LUT_1D")) continue
            val parts = line.split(Regex("\\s+"))
            if (parts.size >= 3) {
                val r = parts[0].toFloatOrNull()
                val g = parts[1].toFloatOrNull()
                val b = parts[2].toFloatOrNull()
                if (r != null && g != null && b != null) {
                    floats.add(r); floats.add(g); floats.add(b)
                }
            }
        }
        if (size < 2 || floats.size < size * size * size * 3) {
            throw MobileException("That file is not a valid 3D .cube table.")
        }
        return CubeLut(size, floats.toFloatArray())
    }

    fun fonts(): List<FontFace> {
        cachedFonts?.let { return it }
        val candidates = listOf(
            "Sans Serif" to "/system/fonts/Roboto-Regular.ttf",
            "Serif" to "/system/fonts/NotoSerif-Regular.ttf",
            "Monospace" to "/system/fonts/DroidSansMono.ttf",
            "Condensed" to "/system/fonts/RobotoCondensed-Regular.ttf",
            "Casual" to "/system/fonts/ComingSoon.ttf",
            "Slab" to "/system/fonts/RobotoSlab-Regular.ttf",
            "Rounded" to "/system/fonts/Roboto-Medium.ttf",
            "Display" to "/system/fonts/Roboto-Bold.ttf",
            "Light" to "/system/fonts/Roboto-Light.ttf",
            "Thin" to "/system/fonts/Roboto-Thin.ttf",
            "Black" to "/system/fonts/Roboto-Black.ttf",
            "Handwriting" to "/system/fonts/DancingScript-Regular.ttf",
        )
        val out = ArrayList<FontFace>()
        for ((family, path) in candidates) {
            if (File(path).isFile) out.add(FontFace(family, path))
        }
        val sysDir = File("/system/fonts")
        if (sysDir.isDirectory) {
            sysDir.listFiles()?.filter {
                it.isFile && (it.name.endsWith("-Regular.ttf") || it.name.endsWith("-Regular.otf"))
            }?.sortedBy { it.name }?.take(24)?.forEach { f ->
                val fam = f.nameWithoutExtension.removeSuffix("-Regular")
                    .replace(Regex("([a-z])([A-Z])"), "$1 $2")
                if (out.none { it.family.equals(fam, ignoreCase = true) || it.path == f.absolutePath }) {
                    out.add(FontFace(fam, f.absolutePath))
                }
            }
        }
        if (out.isEmpty()) out.add(FontFace("Sans Serif", ""))
        cachedFonts = out
        return out
    }
}

fun packages(kind: String): List<PackageInfo> = EngineCatalogue.forKind(kind)

fun fontFaces(): List<FontFace> {
    EngineEnv.requireInit()
    return EngineCatalogue.fonts()
}

fun importLook(path: String): String {
    EngineEnv.requireInit()
    val src = File(path)
    if (!src.isFile) throw MobileException("Could not read that .cube file.")
    val text = src.readText()
    EngineCatalogue.parseCube(text)
    val rawTitle = src.nameWithoutExtension.trim().ifBlank { "Custom Look" }
    val slug = rawTitle.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifBlank { "look" }
    val id = "user.$slug"
    val target = File(EngineEnv.looksDir, id).apply { mkdirs() }
    File(target, "look.cube").writeText(text)
    File(target, "name.txt").writeText(rawTitle)
    EngineCatalogue.reloadLooks()
    return id
}

fun removeLook(id: String) {
    EngineEnv.requireInit()
    val rest = id.removePrefix("user.")
    if (!id.startsWith("user.") || rest.isEmpty() || rest.contains("/") || rest.contains("\\") || rest.contains(".")) {
        throw MobileException("$id is not an imported look")
    }
    File(EngineEnv.looksDir, id).deleteRecursively()
    EngineCatalogue.reloadLooks()
}
