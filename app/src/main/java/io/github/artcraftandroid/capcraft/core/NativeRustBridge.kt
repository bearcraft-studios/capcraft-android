package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

internal data class CameraStepResult(
    val moved: Boolean,
    val a: Double,
    val b: Double,
    val tx: Double,
    val ty: Double,
    val scale: Double,
    val rotationRadians: Double,
)

/**
 * JNI bridge to `libconcat_android.so` (Rust `concat-vision` + `concat-media` + `concat-speech`).
 * Safely loads `c++_shared`, `onnxruntime`, `sherpa-onnx-c-api`, and `concat_android` with
 * graceful fallback if an ABI (e.g., x86_64 emulator) does not ship `.so` binaries yet.
 */
object NativeRustBridge {
    private const val TAG = "RustBridge"

    @Volatile private var loadAttempted = false
    @Volatile var isAvailable: Boolean = false
        private set
    @Volatile var loadError: String? = null
        private set
    @Volatile var cachedVersion: String = ""
        private set
    @Volatile var capabilities: Set<String> = emptySet()
        private set

    init {
        ensureLoaded()
    }

    @Synchronized
    fun ensureLoaded(): Boolean {
        if (loadAttempted) return isAvailable
        loadAttempted = true
        try {
            runCatching { System.loadLibrary("c++_shared") }
            System.loadLibrary("onnxruntime")
            runCatching { System.loadLibrary("sherpa-onnx-c-api") }
            System.loadLibrary("concat_android")
            val ver = nativeVersion()
            val capsRaw = nativeCapabilitiesJson()
            val capsObj = runCatching { JSONObject(capsRaw) }.getOrNull()
            val capsSet = HashSet<String>()
            val arr = capsObj?.optJSONArray("capabilities")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    arr.optString(i).takeIf { it.isNotBlank() }?.let { capsSet.add(it) }
                }
            }
            cachedVersion = ver
            capabilities = capsSet
            isAvailable = capsObj?.optBoolean("bridge_ready", true) ?: true
            loadError = null
            PerfLog.i(TAG, "loaded concat_android v$ver caps=$capsSet")
        } catch (t: Throwable) {
            isAvailable = false
            loadError = t.message ?: t::class.java.simpleName
            PerfLog.w(TAG, "native Rust bridge unavailable (${loadError}); Kotlin fallback active")
        }
        return isAvailable
    }

    fun hasCapability(cap: String): Boolean = ensureLoaded() && cap in capabilities

    internal fun probeMediaFfmpeg(path: String): ProbedMedia? {
        if (!hasCapability("media.ffmpeg.probe") || path.isBlank()) return null
        return try {
            val raw = nativeProbeMedia(path)
            if (raw.isBlank()) return null
            val obj = JSONObject(raw)
            val video = obj.optJSONObject("video")
            val audio = obj.optJSONObject("audio")
            val hasVideo = video != null
            val hasAudio = audio != null
            val kind = when {
                hasVideo -> "video"
                hasAudio -> "audio"
                else -> return null
            }
            val durSec = if (obj.has("duration") && !obj.isNull("duration")) obj.optDouble("duration", 0.0) else 0.0
            val durUs = (durSec.coerceAtLeast(0.0) * 1_000_000.0).roundToLong()
                .coerceAtLeast(if (kind == "audio") 100_000L else 0L)
            val w = video?.optInt("width", 0)?.coerceAtLeast(0) ?: 0
            val h = video?.optInt("height", 0)?.coerceAtLeast(0) ?: 0
            ProbedMedia(kind = kind, durationUs = durUs, width = w, height = h, hasAudio = hasAudio)
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeProbeMedia failed: ${t.message}")
            null
        }
    }

    internal fun decodeMediaFrameFfmpeg(
        path: String,
        atUs: Long,
        knownWidth: Int = 0,
        knownHeight: Int = 0,
    ): Bitmap? {
        if (!hasCapability("media.ffmpeg.software-decode-frame") || path.isBlank()) return null
        return try {
            val timeSec = (atUs.coerceAtLeast(0L) / 1_000_000.0).toFloat()
            val bytes = nativeDecodeMediaFrame(path, timeSec)
            if (bytes.isEmpty()) return null

            // Check PNG magic just in case
            if (bytes.size >= 8 &&
                bytes[0] == 0x89.toByte() &&
                bytes[1] == 0x50.toByte() &&
                bytes[2] == 0x4E.toByte() &&
                bytes[3] == 0x47.toByte()
            ) {
                return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }

            // Check optional 8-byte [width LE, height LE] header followed by tightly packed RGBA
            if (bytes.size > 8) {
                val hdr = ByteBuffer.wrap(bytes, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
                val hw = hdr.int
                val hh = hdr.int
                if (hw in 1..16384 && hh in 1..16384 && hw.toLong() * hh * 4L == (bytes.size - 8).toLong()) {
                    val bmp = Bitmap.createBitmap(hw, hh, Bitmap.Config.ARGB_8888)
                    bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes, 8, bytes.size - 8))
                    return bmp
                }
            }

            // Tightly packed RGBA matching probed frame dimensions
            var w = knownWidth
            var h = knownHeight
            if (w <= 0 || h <= 0 || w.toLong() * h * 4L != bytes.size.toLong()) {
                val probed = probeMediaFfmpeg(path)
                if (probed != null) {
                    w = probed.width
                    h = probed.height
                }
            }
            if (w in 1..16384 && h in 1..16384 && w.toLong() * h * 4L == bytes.size.toLong()) {
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.copyPixelsFromBuffer(ByteBuffer.wrap(bytes))
                return bmp
            }
            PerfLog.w(TAG, "decodeMediaFrameFfmpeg size mismatch: ${bytes.size} bytes for ${w}x${h}")
            null
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeDecodeMediaFrame failed: ${t.message}")
            null
        }
    }

    internal fun whisperTranscribe(
        pcm16kMono: FloatArray,
        modelPath: String,
        language: String = "auto",
    ): List<Triple<Double, Double, String>>? {
        if (!hasCapability("speech.whisper.offline-captions")) return null
        if (pcm16kMono.isEmpty() || modelPath.isBlank()) return emptyList()
        return try {
            val raw = nativeWhisperTranscribe(
                floatArrayToF32LeBytes(pcm16kMono),
                modelPath,
                language.ifBlank { "auto" },
            )
            val arr = JSONArray(raw)
            val out = ArrayList<Triple<Double, Double, String>>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val start = obj.optDouble("start", -1.0)
                val end = obj.optDouble("end", -1.0)
                val text = obj.optString("text", "").replace(Regex("\\s+"), " ").trim()
                if (text.isNotEmpty() && start.isFinite() && end.isFinite() && end > start) {
                    out.add(Triple(start, end, text))
                }
            }
            out
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeWhisperTranscribe failed: ${t.message}", t)
            null
        }
    }

    internal fun kokoroTts(
        modelDir: String,
        text: String,
        speaker: Int,
        speed: Float,
        outputPath: String,
    ): Boolean {
        if (!hasCapability("speech.kokoro.tts-wav")) return false
        if (modelDir.isBlank() || text.isBlank() || outputPath.isBlank()) return false
        return try {
            val raw = nativeKokoroTts(modelDir, text, speaker.coerceAtLeast(0), speed.coerceIn(0.4f, 2.5f), outputPath)
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val outFile = java.io.File(outputPath)
            val dur = obj?.optDouble("durationSeconds", 0.0) ?: 0.0
            outFile.isFile && outFile.length() > 44 && dur > 0.0
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeKokoroTts failed: ${t.message}", t)
            false
        }
    }

    internal fun denoisePcm(
        pcmMono: FloatArray,
        sampleRate: Int,
        modelPath: String,
        outputPath: String,
    ): Boolean {
        if (!hasCapability("speech.gtcrn.voice-denoise-wav")) return false
        if (pcmMono.isEmpty() || modelPath.isBlank() || outputPath.isBlank()) return false
        return try {
            val raw = nativeDenoisePcm(
                floatArrayToF32LeBytes(pcmMono),
                sampleRate.coerceIn(8000, 96000),
                modelPath,
                outputPath,
            )
            val obj = runCatching { JSONObject(raw) }.getOrNull()
            val outFile = java.io.File(outputPath)
            val dur = obj?.optDouble("durationSeconds", 0.0) ?: 0.0
            outFile.isFile && outFile.length() > 44 && dur >= 0.0
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeDenoisePcm failed: ${t.message}", t)
            false
        }
    }

    internal fun computeSelfieCutoutPng(bitmap: Bitmap): ByteArray? {
        if (!hasCapability("vision.cutout.selfie")) return null
        val maxEdge = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 320
            DeviceTier.BALANCED -> 448
            DeviceTier.HIGH -> 512
        }
        val prepared = ensureScaledArgbBitmap(bitmap, maxEdge)
        return try {
            val rgba = bitmapToTightRgba(prepared)
            val png = nativeCutoutMask(rgba, prepared.width, prepared.height)
            if (png.isNotEmpty()) png else null
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeCutoutMask failed: ${t.message}", t)
            null
        } finally {
            if (prepared !== bitmap && !prepared.isRecycled) prepared.recycle()
        }
    }

    internal fun applyBrushToPng(
        maskPng: ByteArray,
        strokes: JSONArray,
        aspect: Float,
    ): ByteArray? {
        if (!hasCapability("vision.brush.mask")) return null
        if (maskPng.isEmpty()) return null
        val rustStrokes = JSONArray()
        for (i in 0 until strokes.length()) {
            val s = strokes.optJSONObject(i) ?: continue
            val rawTool = s.optString("tool", "brush")
            val tool = when (rawTool) {
                "smartBrush", "brush", "smartEraser", "eraser" -> rawTool
                else -> "brush"
            }
            val size = s.optDouble("size", 0.06).coerceIn(0.002, 1.0)
            val ptsIn = s.optJSONArray("points") ?: continue
            if (ptsIn.length() == 0) continue
            val ptsOut = JSONArray()
            for (j in 0 until ptsIn.length()) {
                val p = ptsIn.optJSONArray(j) ?: continue
                if (p.length() >= 2) {
                    ptsOut.put(JSONArray().put(p.optDouble(0, 0.5)).put(p.optDouble(1, 0.5)))
                }
            }
            if (ptsOut.length() == 0) continue
            rustStrokes.put(
                JSONObject()
                    .put("tool", tool)
                    .put("size", size)
                    .put("points", ptsOut),
            )
        }
        if (rustStrokes.length() == 0) return maskPng
        return try {
            val out = nativeApplyBrush(maskPng, rustStrokes.toString(), aspect.coerceIn(0.1f, 10f))
            if (out.isNotEmpty()) out else null
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeApplyBrush failed: ${t.message}", t)
            null
        }
    }

    internal fun trackCameraStep(
        previousFrame: Bitmap,
        nextFrame: Bitmap,
    ): CameraStepResult? {
        if (!hasCapability("vision.camera.motion")) return null
        val maxSide = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 320
            DeviceTier.BALANCED -> 400
            DeviceTier.HIGH -> 480
        }
        val prevScaled = ensureScaledArgbBitmap(previousFrame, maxSide)
        val nextScaled = if (nextFrame.width == prevScaled.width && nextFrame.height == prevScaled.height && nextFrame.config == Bitmap.Config.ARGB_8888) {
            nextFrame
        } else {
            Bitmap.createScaledBitmap(nextFrame, prevScaled.width, prevScaled.height, true).let { bmp ->
                if (bmp.config == Bitmap.Config.ARGB_8888) bmp
                else bmp.copy(Bitmap.Config.ARGB_8888, false).also { if (bmp !== nextFrame) bmp.recycle() }
            }
        }
        return try {
            val w = prevScaled.width
            val h = prevScaled.height
            val prevRgba = bitmapToTightRgba(prevScaled)
            val nextRgba = bitmapToTightRgba(nextScaled)
            val raw = nativeTrackCameraMotion(prevRgba, nextRgba, w, h)
            val obj = JSONObject(raw)
            val status = obj.optString("status", "flat")
            if (status != "moved") {
                return CameraStepResult(false, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
            }
            val tr = obj.optJSONObject("transform") ?: JSONObject()
            CameraStepResult(
                moved = true,
                a = tr.optDouble("a", 1.0),
                b = tr.optDouble("b", 0.0),
                tx = tr.optDouble("tx", 0.0),
                ty = tr.optDouble("ty", 0.0),
                scale = obj.optDouble("scale", 1.0),
                rotationRadians = obj.optDouble("rotationRadians", 0.0),
            )
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeTrackCameraMotion failed: ${t.message}", t)
            null
        } finally {
            if (prevScaled !== previousFrame && !prevScaled.isRecycled) prevScaled.recycle()
            if (nextScaled !== nextFrame && !nextScaled.isRecycled) nextScaled.recycle()
        }
    }

    /** Measures frame-to-frame optical-flow motion for motion effects. */
    internal fun estimateOpticalFlow(
        previousFrame: Bitmap,
        nextFrame: Bitmap,
    ): CameraStepResult? {
        if (!hasCapability("vision.optical-flow.motion")) return null
        val maxSide = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 224
            DeviceTier.BALANCED -> 288
            DeviceTier.HIGH -> 320
        }
        val prevScaled = ensureScaledArgbBitmap(previousFrame, maxSide)
        val nextScaled = if (nextFrame.width == prevScaled.width && nextFrame.height == prevScaled.height && nextFrame.config == Bitmap.Config.ARGB_8888) {
            nextFrame
        } else {
            Bitmap.createScaledBitmap(nextFrame, prevScaled.width, prevScaled.height, true).let { bmp ->
                if (bmp.config == Bitmap.Config.ARGB_8888) bmp
                else bmp.copy(Bitmap.Config.ARGB_8888, false).also { if (bmp !== nextFrame) bmp.recycle() }
            }
        }
        return try {
            val raw = nativeEstimateOpticalFlow(
                bitmapToTightRgba(prevScaled),
                bitmapToTightRgba(nextScaled),
                prevScaled.width,
                prevScaled.height,
            )
            val obj = JSONObject(raw)
            if (obj.optString("status", "flat") != "moved") {
                CameraStepResult(false, 1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
            } else {
                val tr = obj.optJSONObject("transform") ?: JSONObject()
                CameraStepResult(
                    moved = true,
                    a = tr.optDouble("a", 1.0),
                    b = tr.optDouble("b", 0.0),
                    tx = tr.optDouble("tx", 0.0),
                    ty = tr.optDouble("ty", 0.0),
                    scale = obj.optDouble("scale", 1.0),
                    rotationRadians = obj.optDouble("rotationRadians", 0.0),
                )
            }
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeEstimateOpticalFlow failed: ${t.message}")
            null
        } finally {
            if (prevScaled !== previousFrame && !prevScaled.isRecycled) prevScaled.recycle()
            if (nextScaled !== nextFrame && !nextScaled.isRecycled) nextScaled.recycle()
        }
    }

    internal fun enhanceBitmap(
        bitmap: Bitmap,
        modelPath: String,
        factor: Int = 2,
        strength: Float = 0.75f,
    ): Bitmap? {
        if (!hasCapability("vision.enhance.real-esrgan") || modelPath.isBlank()) return null
        val maxSide = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 512
            DeviceTier.BALANCED -> 768
            DeviceTier.HIGH -> 1024
        }
        val prepared = ensureScaledArgbBitmap(bitmap, maxSide)
        return try {
            val requestedFactor = when {
                factor >= 4 -> 4
                factor >= 2 -> 2
                else -> 1
            }
            val raw = nativeEnhanceFrame(
                bitmapToTightRgba(prepared),
                prepared.width,
                prepared.height,
                modelPath,
                requestedFactor,
                strength.coerceIn(0f, 1f),
            )
            if (raw.size < 8) return null
            val header = ByteBuffer.wrap(raw, 0, 8).order(ByteOrder.LITTLE_ENDIAN)
            val width = header.int
            val height = header.int
            if (width <= 0 || height <= 0 || width.toLong() * height * 4L != raw.size - 8L) return null
            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                it.copyPixelsFromBuffer(ByteBuffer.wrap(raw, 8, raw.size - 8))
            }
        } catch (t: Throwable) {
            PerfLog.w(TAG, "nativeEnhanceFrame failed: ${t.message}")
            null
        } finally {
            if (prepared !== bitmap && !prepared.isRecycled) prepared.recycle()
        }
    }

    internal fun createBlankGrayMaskPng(width: Int = 256, height: Int = 256, fill: Int = 255): ByteArray {
        val w = width.coerceIn(16, 512)
        val h = height.coerceIn(16, 512)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val v = fill.coerceIn(0, 255)
        bmp.eraseColor(android.graphics.Color.argb(255, v, v, v))
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    internal fun decodeMaskPngToAlphaBitmap(pngBytes: ByteArray): Bitmap? {
        if (pngBytes.isEmpty()) return null
        return BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
    }

    private fun floatArrayToF32LeBytes(samples: FloatArray): ByteArray {
        val bb = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        bb.asFloatBuffer().put(samples)
        return bb.array()
    }

    private fun ensureScaledArgbBitmap(src: Bitmap, maxEdge: Int): Bitmap {
        val side = max(src.width, src.height).coerceAtLeast(1)
        val needScale = side > maxEdge
        val targetW = if (needScale) (src.width.toFloat() * maxEdge / side).roundToInt().coerceAtLeast(16) else src.width
        val targetH = if (needScale) (src.height.toFloat() * maxEdge / side).roundToInt().coerceAtLeast(16) else src.height
        val scaled = if (needScale) Bitmap.createScaledBitmap(src, targetW, targetH, true) else src
        return if (scaled.config == Bitmap.Config.ARGB_8888) {
            scaled
        } else {
            scaled.copy(Bitmap.Config.ARGB_8888, false).also {
                if (scaled !== src && !scaled.isRecycled) scaled.recycle()
            }
        }
    }

    private fun bitmapToTightRgba(bitmap: Bitmap): ByteArray {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val rgba = ByteArray(w * h * 4)
        var outIdx = 0
        for (px in pixels) {
            rgba[outIdx++] = ((px ushr 16) and 0xFF).toByte() // R
            rgba[outIdx++] = ((px ushr 8) and 0xFF).toByte()  // G
            rgba[outIdx++] = (px and 0xFF).toByte()           // B
            rgba[outIdx++] = ((px ushr 24) and 0xFF).toByte() // A
        }
        return rgba
    }

    @JvmStatic
    private external fun nativeVersion(): String

    @JvmStatic
    private external fun nativeCapabilitiesJson(): String

    @JvmStatic
    private external fun nativeCutoutMask(rgba: ByteArray, width: Int, height: Int): ByteArray

    @JvmStatic
    private external fun nativeApplyBrush(maskPng: ByteArray, strokesJson: String, aspect: Float): ByteArray

    @JvmStatic
    private external fun nativeTrackCameraMotion(
        previousRgba: ByteArray,
        nextRgba: ByteArray,
        width: Int,
        height: Int,
    ): String

    @JvmStatic
    private external fun nativeEstimateOpticalFlow(
        previousRgba: ByteArray,
        nextRgba: ByteArray,
        width: Int,
        height: Int,
    ): String

    @JvmStatic
    private external fun nativeEnhanceFrame(
        rgba: ByteArray,
        width: Int,
        height: Int,
        modelPath: String,
        factor: Int,
        strength: Float,
    ): ByteArray

    @JvmStatic
    private external fun nativeProbeMedia(path: String): String

    @JvmStatic
    private external fun nativeDecodeMediaFrame(path: String, timeSeconds: Float): ByteArray

    @JvmStatic
    private external fun nativeWhisperTranscribe(
        pcmF32Le: ByteArray,
        modelPath: String,
        language: String,
    ): String

    @JvmStatic
    private external fun nativeKokoroTts(
        modelDir: String,
        text: String,
        speaker: Int,
        speed: Float,
        outputPath: String,
    ): String

    @JvmStatic
    private external fun nativeDenoisePcm(
        pcmF32Le: ByteArray,
        sampleRate: Int,
        modelPath: String,
        outputPath: String,
    ): String
}
