package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.max

/**
 * Coordinates cutout PNG mask generation (via [NativeRustBridge]), smart/manual brush stroke baking,
 * timed frame mask lookup, and CPU/GIF alpha compositing.
 */
internal object CutoutMasks {
    private val maskBitmapCache = object : LruCache<String, Bitmap>(16) {
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: Bitmap, newValue: Bitmap?) {
            if (oldValue !== newValue && !oldValue.isRecycled) {
                oldValue.recycle()
            }
        }
    }

    fun trimCaches(evictAll: Boolean) {
        if (evictAll) {
            maskBitmapCache.evictAll()
        } else {
            maskBitmapCache.trimToSize(4)
        }
    }

    fun resolveMaskPath(clip: JSONObject, localTimeSec: Double): String? {
        val cutout = clip.optJSONObject("cutout") ?: return null
        val enabled = cutout.optBoolean("autoRemoved", false) ||
            cutout.optBoolean("applied", false) ||
            cutout.optString("maskPath").isNotEmpty() ||
            (cutout.optJSONArray("strokes")?.length() ?: 0) > 0
        if (!enabled) return null

        val frames = cutout.optJSONArray("frames")
        if (frames != null && frames.length() > 0) {
            var bestPath: String? = null
            var bestDist = Double.MAX_VALUE
            for (i in 0 until frames.length()) {
                val f = frames.optJSONObject(i) ?: continue
                val p = f.optString("maskPath").ifEmpty { f.optString("autoPath") }
                if (p.isEmpty()) continue
                val d = abs(f.optDouble("at", 0.0) - localTimeSec)
                if (d < bestDist) {
                    bestDist = d
                    bestPath = p
                }
            }
            if (bestPath != null && File(bestPath).isFile) return bestPath
        }

        val single = cutout.optString("maskPath").ifEmpty { cutout.optString("autoPath") }
        return single.takeIf { it.isNotEmpty() && File(it).isFile }
    }

    fun applyMaskToBitmap(src: Bitmap, clip: JSONObject, localTimeSec: Double): Bitmap? {
        val maskPath = resolveMaskPath(clip, localTimeSec) ?: return null
        val maskFile = File(maskPath)
        if (!maskFile.isFile) return null
        val cacheKey = "$maskPath#${maskFile.lastModified()}"
        var maskBmp = maskBitmapCache.get(cacheKey)?.takeIf { !it.isRecycled }
        if (maskBmp == null) {
            maskBmp = BitmapFactory.decodeFile(maskPath) ?: return null
            maskBitmapCache.put(cacheKey, maskBmp)
        }
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val scaledMask = if (maskBmp.width == w && maskBmp.height == h) {
            maskBmp
        } else {
            Bitmap.createScaledBitmap(maskBmp, w, h, true)
        }
        return try {
            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val srcPx = IntArray(w * h)
            val mskPx = IntArray(w * h)
            src.getPixels(srcPx, 0, w, 0, 0, w, h)
            scaledMask.getPixels(mskPx, 0, w, 0, 0, w, h)
            for (i in srcPx.indices) {
                val c = srcPx[i]
                val a = (c ushr 24) and 0xFF
                val m = mskPx[i] and 0xFF
                val na = (a * m + 127) / 255
                srcPx[i] = (na shl 24) or (c and 0x00FFFFFF)
            }
            out.setPixels(srcPx, 0, w, 0, 0, w, h)
            out
        } catch (_: Throwable) {
            null
        } finally {
            if (scaledMask !== maskBmp && !scaledMask.isRecycled) {
                scaledMask.recycle()
            }
        }
    }

    fun clearClipCutoutFiles(projectPath: String, clipId: String) {
        val dir = File(projectPath, "cutouts")
        if (!dir.isDirectory) return
        dir.listFiles()?.forEach { f ->
            if (f.name.startsWith("${clipId}_") || f.name == "$clipId.png") {
                f.delete()
            }
        }
    }

    fun generateAutoMasks(
        projectPath: String,
        clip: JSONObject,
        media: JSONObject,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean,
    ): Boolean {
        if (!NativeRustBridge.hasCapability("vision.cutout.selfie")) return false
        val clipId = clip.optString("id").ifEmpty { return false }
        val mediaPath = media.optString("path").ifEmpty { return false }
        val kind = clip.optString("kind")
        val dur = clip.optDouble("duration", 1.0).coerceAtLeast(0.05)
        val srcStart = clip.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
        val speed = clip.optDouble("speed", 1.0).coerceAtLeast(0.1)

        val dir = File(projectPath, "cutouts").apply { mkdirs() }
        val cutout = clip.optJSONObject("cutout") ?: JSONObject().also { clip.put("cutout", it) }

        val dim = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 320
            DeviceTier.BALANCED -> 448
            DeviceTier.HIGH -> 512
        }

        if (kind == "image") {
            onProgress(0.25f)
            val bmp = MediaProbe.decodeImage(mediaPath, dim) ?: return false
            if (isCancelled()) return false
            val png = NativeRustBridge.computeSelfieCutoutPng(bmp) ?: return false
            val autoFile = File(dir, "${clipId}_auto.png")
            val maskFile = File(dir, "$clipId.png")
            autoFile.writeBytes(png)
            val strokes = cutout.optJSONArray("strokes")
            val mw = media.optInt("width", bmp.width).coerceAtLeast(1)
            val mh = media.optInt("height", bmp.height).coerceAtLeast(1)
            val finalPng = if (strokes != null && strokes.length() > 0) {
                NativeRustBridge.applyBrushToPng(png, strokes, mw.toFloat() / mh.toFloat()) ?: png
            } else {
                png
            }
            maskFile.writeBytes(finalPng)
            cutout.put("autoPath", autoFile.absolutePath)
            cutout.put("maskPath", maskFile.absolutePath)
            cutout.remove("frames")
            onProgress(0.95f)
            return true
        }

        val sampleCount = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 4
            DeviceTier.BALANCED -> 6
            DeviceTier.HIGH -> 8
        }
        val framesArr = JSONArray()
        val strokes = cutout.optJSONArray("strokes")
        val mw = media.optInt("width", 16).coerceAtLeast(1)
        val mh = media.optInt("height", 9).coerceAtLeast(1)
        val aspect = mw.toFloat() / mh.toFloat()
        var firstAutoPath = ""
        var firstMaskPath = ""

        for (i in 0 until sampleCount) {
            if (isCancelled()) return false
            val frac = if (sampleCount == 1) 0.5 else i.toDouble() / (sampleCount - 1)
            val localSec = dur * frac
            val atUs = micros((srcStart + localSec * speed).coerceAtLeast(0.0))
            val bmp = MediaProbe.decodeVideoFrame(mediaPath, atUs, dim) ?: continue
            val png = NativeRustBridge.computeSelfieCutoutPng(bmp) ?: continue
            val autoFile = File(dir, "${clipId}_auto_$i.png")
            val maskFile = File(dir, "${clipId}_$i.png")
            autoFile.writeBytes(png)
            val finalPng = if (strokes != null && strokes.length() > 0) {
                NativeRustBridge.applyBrushToPng(png, strokes, aspect) ?: png
            } else {
                png
            }
            maskFile.writeBytes(finalPng)
            if (firstAutoPath.isEmpty()) {
                firstAutoPath = autoFile.absolutePath
                firstMaskPath = maskFile.absolutePath
            }
            framesArr.put(
                JSONObject()
                    .put("at", localSec)
                    .put("autoPath", autoFile.absolutePath)
                    .put("maskPath", maskFile.absolutePath),
            )
            onProgress(0.15f + 0.8f * ((i + 1).toFloat() / sampleCount))
        }
        if (framesArr.length() == 0) return false
        cutout.put("autoPath", firstAutoPath)
        cutout.put("maskPath", firstMaskPath)
        cutout.put("frames", framesArr)
        return true
    }

    private val maskSeq = java.util.concurrent.atomic.AtomicInteger(1)

    fun bakeStrokesOnClip(projectPath: String, clip: JSONObject, media: JSONObject?): Boolean {
        if (!NativeRustBridge.hasCapability("vision.brush.mask")) return false
        val clipId = clip.optString("id").ifEmpty { return false }
        val cutout = clip.optJSONObject("cutout") ?: return false
        val strokes = cutout.optJSONArray("strokes") ?: return false
        if (strokes.length() == 0) return false

        val mw = (media?.optInt("width", 16) ?: 16).coerceAtLeast(1)
        val mh = (media?.optInt("height", 9) ?: 9).coerceAtLeast(1)
        val aspect = mw.toFloat() / mh.toFloat()
        val dir = File(projectPath, "cutouts").apply { mkdirs() }

        val frames = cutout.optJSONArray("frames")
        var updatedAny = false
        if (frames != null && frames.length() > 0) {
            for (i in 0 until frames.length()) {
                val f = frames.optJSONObject(i) ?: continue
                val autoPath = f.optString("autoPath")
                val prevMaskPath = f.optString("maskPath")
                val basePng = File(autoPath).takeIf { it.isFile }?.readBytes()
                    ?: File(prevMaskPath).takeIf { it.isFile }?.readBytes()
                    ?: continue
                val brushed = NativeRustBridge.applyBrushToPng(basePng, strokes, aspect) ?: continue
                val nextMaskPath = File(dir, "${clipId}_${i}_m${maskSeq.getAndIncrement()}.png").absolutePath
                File(nextMaskPath).writeBytes(brushed)
                f.put("maskPath", nextMaskPath)
                if (i == 0) cutout.put("maskPath", nextMaskPath)
                updatedAny = true
            }
        }

        val singleAuto = cutout.optString("autoPath")
        val prevSingleMask = cutout.optString("maskPath")
        val basePng = File(singleAuto).takeIf { it.isFile }?.readBytes()
            ?: File(prevSingleMask).takeIf { it.isFile }?.readBytes()
            ?: if (!updatedAny) NativeRustBridge.createBlankGrayMaskPng(256, 256, fill = 255) else null
        if (basePng != null && (!updatedAny || frames == null || frames.length() == 0)) {
            if (singleAuto.isEmpty()) {
                val autoFile = File(dir, "${clipId}_auto.png")
                autoFile.writeBytes(basePng)
                cutout.put("autoPath", autoFile.absolutePath)
            }
            val brushed = NativeRustBridge.applyBrushToPng(basePng, strokes, aspect)
            if (brushed != null) {
                val nextSingleMask = File(dir, "${clipId}_m${maskSeq.getAndIncrement()}.png").absolutePath
                File(nextSingleMask).writeBytes(brushed)
                cutout.put("maskPath", nextSingleMask)
                updatedAny = true
            }
        }
        return updatedAny
    }
}
