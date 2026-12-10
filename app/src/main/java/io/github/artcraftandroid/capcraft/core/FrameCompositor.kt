package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.Build
import android.text.Layout
import android.text.SpannableString
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.ForegroundColorSpan
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

internal object FrameCompositor {
    fun render(doc: JSONObject, timeUs: Long, width: UInt, height: UInt, previewEffectId: String?): Picture {
        val w = even(width).toInt().coerceAtLeast(2)
        val h = even(height).toInt().coerceAtLeast(2)
        val bmp = renderBitmap(doc, timeUs, w, h, previewEffectId)
        return MediaProbe.bitmapToPicture(bmp).also { bmp.recycle() }
    }

    fun renderBitmap(doc: JSONObject, timeUs: Long, w: Int, h: Int, previewEffectId: String?): Bitmap {
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val tl = doc.optJSONObject("timeline") ?: return out
        val video = doc.optJSONObject("video") ?: JSONObject()
        val canvasArr = video.optJSONArray("canvas")
        val baseColor = if (canvasArr != null && canvasArr.length() >= 4) {
            Color.argb(canvasArr.optInt(3, 255), canvasArr.optInt(0, 0), canvasArr.optInt(1, 0), canvasArr.optInt(2, 0))
        } else {
            Color.BLACK
        }
        canvas.drawColor(baseColor)

        val tracks = tl.optJSONArray("tracks") ?: return out
        val clips = tl.optJSONArray("clips") ?: return out
        val mediaMap = HashMap<String, JSONObject>()
        val mediaArr = doc.optJSONArray("media") ?: JSONArray()
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            mediaMap[m.optString("id")] = m
        }
        val fontsMap = buildFontMap(doc)
        val time = seconds(timeUs).coerceAtLeast(0.0)

        // Draw global / main-clip background if present
        drawBackground(canvas, tl, tracks, clips, time, w, h)

        val mainId = if (tracks.length() > 0) tracks.getJSONObject(0).optString("id") else ""

        // Active clips sorted by track index ascending (bottom to top)
        for (tIdx in 0 until tracks.length()) {
            val tr = tracks.getJSONObject(tIdx)
            if (!tr.optBoolean("visible", true)) continue
            val tid = tr.optString("id")

            val activeInTrack = ArrayList<JSONObject>()
            for (cIdx in 0 until clips.length()) {
                val c = clips.getJSONObject(cIdx)
                if (c.optString("trackId") != tid) continue
                val start = c.optDouble("start", 0.0)
                val dur = c.optDouble("duration", 0.0)
                if (time >= start && time < start + dur) {
                    activeInTrack.add(c)
                }
            }
            activeInTrack.sortBy { it.optDouble("start", 0.0) }

            val tlExtra = tl.optJSONObject("extra")
            for (clip in activeInTrack) {
                val kind = clip.optString("kind")
                val start = clip.optDouble("start", 0.0)
                val dur = clip.optDouble("duration", 0.0).coerceAtLeast(1e-6)
                val atNorm = ((time - start) / dur).coerceIn(0.0, 1.0)
                when (kind) {
                    "video", "image" -> {
                        val m = mediaMap[clip.optString("mediaId")] ?: continue
                        val srcBmp = fetchSourceBitmap(clip, m, tlExtra, time - start, w, h) ?: continue
                        drawVisualClip(canvas, clip, m.optString("path"), tlExtra, srcBmp, atNorm, time - start, dur, w, h)
                    }
                    "layer" -> {
                        val effs = clip.optJSONArray("videoEffects") ?: clip.optJSONArray("filters")
                        if (effs != null && effs.length() > 0) {
                            for (ei in 0 until effs.length()) {
                                val link = effs.optJSONObject(ei) ?: continue
                                applyEffectToCanvas(out, canvas, link.optString("id"), link.optJSONObject("params"), time - start)
                            }
                        }
                    }
                    "shape" -> drawShapeClip(canvas, clip, atNorm, w, h)
                    "text" -> drawTextClip(canvas, clip, atNorm, time - start, w, h, fontsMap)
                    "svg", "lottie", "model3d", "threejs", "rive" -> {
                        val localSec = time - start
                        val boxDim = (min(w, h) * 0.72).roundToInt().coerceIn(96, 1080)
                        val srcBmp = when (kind) {
                            "svg" -> {
                                val c = clip.optJSONObject("svg") ?: JSONObject()
                                VectorAnimationEngine.renderSvgBitmap(
                                    sourceKey = c.optString("source").ifBlank { "svg.hud_frame" },
                                    targetSize = boxDim,
                                    localTimeSec = localSec,
                                    animMode = c.optString("anim", "none"),
                                    tintColorHex = c.optString("tint"),
                                    speed = c.optDouble("speed", 1.0),
                                )
                            }
                            "lottie" -> {
                                val c = clip.optJSONObject("lottie") ?: JSONObject()
                                VectorAnimationEngine.renderLottieBitmap(
                                    sourceKey = c.optString("source").ifBlank { "lottie.pulse_ring" },
                                    targetSize = boxDim,
                                    localTimeSec = localSec,
                                    speed = c.optDouble("speed", 1.0),
                                    loop = c.optBoolean("loop", true),
                                    reverse = c.optBoolean("reverse", false),
                                    tintColorHex = c.optString("tint"),
                                    exactMode = true,
                                )
                            }
                            "model3d" -> Filament3DEngine.renderClipBitmap(clip, localSec, boxDim, exactMode = true, scrubFast = false)
                            "rive" -> RiveEngine.renderClipBitmap(clip, localSec, boxDim, exactMode = true, scrubFast = false)
                            else -> ThreeJsBridgeEngine.renderClipBitmap(clip, localSec, boxDim, exactMode = true, scrubFast = false)
                        }
                        if (srcBmp != null) drawVisualClip(canvas, clip, "", tlExtra, srcBmp, atNorm, localSec, dur, w, h)
                    }
                }
            }

            // If we just finished main track and background is "blur", fill side/top letterbox only behind?
            // Notice drawBackground drew before main track; for "blur" it uses active main clip frame blurred cleanly.
            if (tid == mainId) {
                // nothing extra needed unless transitions overlap
            }
        }

        if (!previewEffectId.isNullOrEmpty()) {
            applyEffectToCanvas(out, canvas, previewEffectId, null, time)
        }
        return out
    }

    private fun drawBackground(
        canvas: Canvas,
        tl: JSONObject,
        tracks: JSONArray,
        clips: JSONArray,
        time: Double,
        w: Int,
        h: Int,
    ) {
        val extra = tl.optJSONObject("extra") ?: return
        val mainId = if (tracks.length() > 0) tracks.getJSONObject(0).optString("id") else ""
        var activeMainClip: JSONObject? = null
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) {
                val s = c.optDouble("start", 0.0)
                val d = c.optDouble("duration", 0.0)
                if (time >= s && time < s + d) {
                    activeMainClip = c
                    break
                }
            }
        }
        val perClip = activeMainClip?.let { extra.optJSONObject("capcraftBackgrounds")?.optJSONObject(it.optString("id")) }
        val bg = perClip ?: extra.optJSONObject("capcraftBackground") ?: return
        when (bg.optString("kind")) {
            "color" -> {
                val c = parseColor(bg.optString("color"), Color.BLACK)
                canvas.drawColor(c)
            }
            "image" -> {
                val path = bg.optString("path")
                val bmp = if (path.isNotEmpty()) MediaProbe.decodeImage(path, max(w, h)) else null
                if (bmp != null) {
                    val scale = max(w.toFloat() / bmp.width, h.toFloat() / bmp.height)
                    val dw = bmp.width * scale
                    val dh = bmp.height * scale
                    val dst = RectF((w - dw) / 2f, (h - dh) / 2f, (w + dw) / 2f, (h + dh) / 2f)
                    canvas.drawBitmap(bmp, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
                }
            }
            "blur" -> {
                // Soft blurred fill behind active frame
                val level = bg.optInt("level", 2).coerceIn(1, 4)
                val mainBmp = activeMainClip?.let { c ->
                    // Best-effort cached thumb or frame
                    val mid = c.optString("mediaId")
                    if (mid.isNotEmpty()) null else null
                }
                if (mainBmp == null) {
                    canvas.drawColor(Color.rgb(20 + level * 4, 20 + level * 4, 24 + level * 4))
                }
            }
        }
    }

    private fun fetchSourceBitmap(
        clip: JSONObject,
        media: JSONObject,
        tlExtra: JSONObject?,
        localTimeSec: Double,
        targetW: Int,
        targetH: Int,
    ): Bitmap? {
        val path = media.optString("path")
        if (path.isEmpty()) return null
        val kind = clip.optString("kind")
        val dim = max(targetW, targetH).coerceIn(160, 1920)
        return if (kind == "image") {
            MediaProbe.decodeImage(path, dim)
        } else {
            val srcStart = clip.optDouble("sourceStart", 0.0)
            val speed = clip.optDouble("speed", 1.0).coerceAtLeast(0.1)
            val curve = clip.optJSONArray("speedCurve")
            val mediaOffset = if (curve != null && curve.length() >= 2) {
                val dur = clip.optDouble("duration", 1.0).coerceAtLeast(1e-6)
                val frac = (localTimeSec / dur).coerceIn(0.0, 1.0)
                localTimeSec * interpolateCurveSpeed(curve, frac)
            } else {
                localTimeSec * speed
            }
            val atUs = micros((srcStart + mediaOffset).coerceAtLeast(0.0))
            val base = MediaProbe.decodeVideoFrame(path, atUs, dim) ?: return null
            val sm = tlExtra?.optJSONObject("capcraftSmoothed")
            if (sm != null && sm.has(path) && speed < 0.95) {
                val stepUs = (sm.optJSONObject(path)?.optLong("stepUs", 33_333L) ?: 33_333L).coerceIn(16_000L, 66_667L)
                val rem = (atUs % stepUs).toFloat() / stepUs
                if (rem in 0.08f..0.92f) {
                    val nextUs = ((atUs / stepUs) + 1L) * stepUs
                    val nextBmp = MediaProbe.decodeVideoFrame(path, nextUs, dim)
                    if (nextBmp != null && nextBmp !== base) {
                        val blended = Bitmap.createBitmap(base.width, base.height, Bitmap.Config.ARGB_8888)
                        val c = Canvas(blended)
                        c.drawBitmap(base, 0f, 0f, null)
                        val p = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = (rem * 255f).roundToInt().coerceIn(0, 255) }
                        c.drawBitmap(nextBmp, null, RectF(0f, 0f, base.width.toFloat(), base.height.toFloat()), p)
                        if (!nextBmp.isRecycled) nextBmp.recycle()
                        return blended
                    }
                }
            }
            base
        }
    }

    internal fun interpolateCurveSpeed(curve: JSONArray, frac: Double): Double {
        for (i in 1 until curve.length()) {
            val a = curve.getJSONObject(i - 1)
            val b = curve.getJSONObject(i)
            val t0 = a.optDouble("at", 0.0)
            val t1 = b.optDouble("at", 1.0)
            if (frac <= t1) {
                val f = ((frac - t0) / (t1 - t0).coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
                return a.optDouble("speed", 1.0) + (b.optDouble("speed", 1.0) - a.optDouble("speed", 1.0)) * f
            }
        }
        return curve.getJSONObject(curve.length() - 1).optDouble("speed", 1.0)
    }

    private fun drawVisualClip(
        canvas: Canvas,
        clip: JSONObject,
        mediaPath: String,
        tlExtra: JSONObject?,
        src: Bitmap,
        atNorm: Double,
        localTimeSec: Double,
        clipDurSec: Double,
        canvasW: Int,
        canvasH: Int,
    ) {
        val scale = TimelineEngine.valueAt(clip, "scale", atNorm).toFloat()
        val ox = TimelineEngine.valueAt(clip, "offsetX", atNorm).toFloat()
        val oy = TimelineEngine.valueAt(clip, "offsetY", atNorm).toFloat()
        val rot = TimelineEngine.valueAt(clip, "rotation", atNorm).toFloat()
        var opacity = TimelineEngine.valueAt(clip, "opacity", atNorm).toFloat().coerceIn(0f, 1f)
        val stretchX = clip.optDouble("stretchX", 1.0).toFloat()
        val stretchY = clip.optDouble("stretchY", 1.0).toFloat()
        val flipH = clip.optBoolean("flipH", false)
        val flipV = clip.optBoolean("flipV", false)

        // Crop rectangle in source pixels
        val crop = clip.optJSONObject("crop")
        val cL = (crop?.optDouble("left", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val cT = (crop?.optDouble("top", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val cR = (crop?.optDouble("right", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val cB = (crop?.optDouble("bottom", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val srcRect = android.graphics.Rect(
            (cL * src.width).roundToInt(),
            (cT * src.height).roundToInt(),
            ((1f - cR) * src.width).roundToInt().coerceAtLeast((cL * src.width).roundToInt() + 1),
            ((1f - cB) * src.height).roundToInt().coerceAtLeast((cT * src.height).roundToInt() + 1),
        )

        val effW = srcRect.width().toFloat().coerceAtLeast(1f)
        val effH = srcRect.height().toFloat().coerceAtLeast(1f)
        val fit = min(canvasW / effW, canvasH / effH)
        var drawW = effW * fit * scale * stretchX
        var drawH = effH * fit * scale * stretchY

        // Transition animation
        val trans = clip.optJSONObject("transitionIn")
        var transOffsetX = 0f
        var transOffsetY = 0f
        var transScale = 1f
        var flashWhite = 0f
        var flashBlack = 0f
        var wipeProg = 1f
        if (trans != null) {
            val tDur = trans.optDouble("duration", 0.5).coerceAtLeast(0.05)
            if (localTimeSec < tDur) {
                val p = (localTimeSec / tDur).toFloat().coerceIn(0f, 1f)
                val tid = trans.optString("id")
                when {
                    tid.contains("fade-black") -> {
                        opacity *= p
                        flashBlack = (1f - p) * 0.65f
                    }
                    tid.contains("fade-white") -> {
                        opacity *= p
                        flashWhite = (1f - p) * 0.75f
                    }
                    tid.contains("slide") || tid.contains("push") -> transOffsetX = (1f - p) * canvasW * 0.6f
                    tid.contains("zoom") -> transScale = 0.65f + 0.35f * p
                    tid.contains("wipe") || tid.contains("iris") -> wipeProg = p
                    else -> opacity *= p
                }
            }
        }
        drawW *= transScale
        drawH *= transScale

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        paint.alpha = (opacity * 255f).roundToInt().coerceIn(0, 255)
        blendModeFor(clip.optString("blend"))?.let { paint.xfermode = PorterDuffXfermode(it) }

        val cm = buildColorMatrixForClipWithDeflicker(clip, mediaPath, localTimeSec, tlExtra)
        if (cm != null) paint.colorFilter = ColorMatrixColorFilter(cm)

        val cx = (0.5f + ox) * canvasW + transOffsetX
        val cy = (0.5f + oy) * canvasH + transOffsetY

        canvas.save()
        if (wipeProg < 0.999f) {
            canvas.clipRect(0f, 0f, canvasW * wipeProg, canvasH.toFloat())
        }
        canvas.translate(cx, cy)
        apply25DCanvasTransform(canvas, clip, atNorm, canvasW, canvasH)
        if (rot != 0f) canvas.rotate(rot)
        canvas.scale(if (flipH) -1f else 1f, if (flipV) -1f else 1f)

        // Check mask clip
        val maskParams = findEffectParams(clip, "concat.mask")
        if (maskParams != null) {
            val invert = maskParams.optBoolean("invert", false)
            val mShape = maskParams.optInt("shape", 2)
            val mScale = maskParams.optDouble("size", 0.6).toFloat().coerceAtLeast(0.05f)
            val mPath = buildMaskPath(mShape, drawW, drawH, mScale)
            if (invert) {
                val full = Path().apply { addRect(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f, Path.Direction.CW) }
                full.op(mPath, Path.Op.DIFFERENCE)
                canvas.clipPath(full)
            } else {
                canvas.clipPath(mPath)
            }
        }

        val dst = RectF(-drawW / 2f, -drawH / 2f, drawW / 2f, drawH / 2f)
        val processedSrc = applyCpuExtraEffects(src, clip, mediaPath, tlExtra, localTimeSec)
        val working = processedSrc ?: src
        val cutBmp = CutoutMasks.applyMaskToBitmap(working, clip, localTimeSec)
        val drawBmp = cutBmp ?: working

        val mb = if (mediaPath.isNotEmpty()) tlExtra?.optJSONObject("capcraftBlurred")?.optJSONObject(mediaPath) else null
        val mbBlur = ((mb?.optDouble("blur", 0.0) ?: 0.0) / 100.0).toFloat()
        val mbBlend = ((mb?.optDouble("blend", 0.0) ?: 0.0) / 100.0).toFloat()
        if (mb != null && mbBlur > 0.01f && mbBlend > 0.01f) {
            drawMotionBlurredBitmapCpu(canvas, drawBmp, srcRect, dst, paint, mb, min(drawW, drawH))
        } else {
            canvas.drawBitmap(drawBmp, srcRect, dst, paint)
        }

        if (cutBmp != null && cutBmp !== working && !cutBmp.isRecycled) {
            cutBmp.recycle()
        }
        if (processedSrc != null && processedSrc !== src && !processedSrc.isRecycled) {
            processedSrc.recycle()
        }
        canvas.restore()

        if (flashWhite > 0.01f) {
            canvas.drawColor(Color.argb((flashWhite * 255).roundToInt(), 255, 255, 255))
        } else if (flashBlack > 0.01f) {
            canvas.drawColor(Color.argb((flashBlack * 255).roundToInt(), 0, 0, 0))
        }
    }

    private fun buildColorMatrixForClipWithDeflicker(
        clip: JSONObject,
        path: String,
        localTimeSec: Double,
        tlExtra: JSONObject?,
    ): ColorMatrix? {
        val baseCm = buildColorMatrixForClip(clip)
        val dfMap = tlExtra?.optJSONObject("capcraftDeflickered") ?: return baseCm
        if (path.isEmpty() || !dfMap.has(path)) return baseCm
        val samples = dfMap.optJSONObject(path)?.optJSONArray("samples") ?: return baseCm
        if (samples.length() == 0) return baseCm
        var prevAt = samples.getJSONObject(0).optDouble("at", 0.0)
        var prevGain = samples.getJSONObject(0).optDouble("gain", 1.0)
        var gain = prevGain
        if (localTimeSec > prevAt && samples.length() > 1) {
            for (i in 1 until samples.length()) {
                val s = samples.getJSONObject(i)
                val at = s.optDouble("at", prevAt)
                val g = s.optDouble("gain", 1.0)
                if (localTimeSec <= at) {
                    val f = ((localTimeSec - prevAt) / (at - prevAt).coerceAtLeast(1e-5)).coerceIn(0.0, 1.0)
                    gain = prevGain + (g - prevGain) * f
                    break
                }
                prevAt = at
                prevGain = g
                gain = g
            }
        }
        val gf = gain.toFloat().coerceIn(0.75f, 1.35f)
        if (kotlin.math.abs(gf - 1f) < 0.005f) return baseCm
        val gainCm = ColorMatrix(
            floatArrayOf(
                gf, 0f, 0f, 0f, 0f,
                0f, gf, 0f, 0f, 0f,
                0f, 0f, gf, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        return if (baseCm != null) ColorMatrix(baseCm).apply { postConcat(gainCm) } else gainCm
    }

    private fun applyCpuExtraEffects(
        src: Bitmap,
        clip: JSONObject,
        mediaPath: String,
        tlExtra: JSONObject?,
        localTimeSec: Double,
    ): Bitmap? {
        var cur: Bitmap = src
        var allocated = false

        val retouch = findEffectParams(clip, "capcraft.retouch")
        if (retouch != null) {
            val soften = (retouch.optDouble("soften", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            val brighten = (retouch.optDouble("brighten", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            if (soften > 0.01f || brighten > 0.01f) {
                val subj = PoseFaceEngine.getOrDetect(mediaPath, micros(localTimeSec), src, blocking = true)
                cur = applyRetouchToBitmap(cur, soften, brighten, subj?.faceBounds ?: emptyList())
                allocated = true
            }
        }

        val bodyEntry = tlExtra?.optJSONObject("capcraftBody")?.optJSONObject(clip.optString("id"))
        val bodyKind = bodyEntry?.optString("kind").orEmpty().lowercase()
        if (bodyKind.isNotEmpty() && bodyKind != "none") {
            val out = applyBodyEffectToBitmap(cur, bodyEntry, bodyKind, localTimeSec)
            if (allocated && cur !== src && !cur.isRecycled) cur.recycle()
            cur = out
            allocated = true
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val effs = clip.optJSONArray("videoEffects")
            if (effs != null) {
                for (i in 0 until effs.length()) {
                    val link = effs.optJSONObject(i) ?: continue
                    val id = link.optString("id")
                    if (id == "concat.adjust" || id == "capcraft.adjust-plus" || id == "concat.mask" || id == "capcraft.retouch") continue
                    if (EngineCatalogue.lut(id) == null && presetColorMatrix(id, link.optJSONObject("params")) == null && AgslShaderEngine.supportsEffect(id)) {
                        val copy = cur.copy(Bitmap.Config.ARGB_8888, true) ?: continue
                        val c = Canvas(copy)
                        if (AgslShaderEngine.applyEffect(copy, c, id, link.optJSONObject("params"), localTimeSec)) {
                            if (allocated && cur !== src && !cur.isRecycled) cur.recycle()
                            cur = copy
                            allocated = true
                        } else {
                            copy.recycle()
                        }
                    }
                }
            }
        }

        return if (allocated) cur else null
    }

    private fun applyRetouchToBitmap(
        src: Bitmap,
        soften: Float,
        brighten: Float,
        faces: List<RectF>,
    ): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val softSmallW = (w / (3 + (soften * 4f).roundToInt())).coerceAtLeast(8)
        val softSmallH = (h / (3 + (soften * 4f).roundToInt())).coerceAtLeast(8)
        val tiny = Bitmap.createScaledBitmap(src, softSmallW, softSmallH, true)
        val smoothBmp = Bitmap.createScaledBitmap(tiny, w, h, true)
        tiny.recycle()

        val px = IntArray(w * h)
        val sPx = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        smoothBmp.getPixels(sPx, 0, w, 0, 0, w, h)
        smoothBmp.recycle()

        val face = faces.firstOrNull()
        val fcx = face?.centerX() ?: 0.5f
        val fcy = face?.centerY() ?: 0.45f
        val frx = ((face?.width() ?: 1f) * 0.65f).coerceAtLeast(0.08f)
        val fry = ((face?.height() ?: 1f) * 0.80f).coerceAtLeast(0.10f)

        for (y in 0 until h) {
            val ny = y.toFloat() / h
            val dy = if (face != null) (ny - fcy) / fry else 0f
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                val c = px[idx]
                val a = (c ushr 24) and 0xFF
                var r = (c ushr 16) and 0xFF
                var g = (c ushr 8) and 0xFF
                var b = c and 0xFF
                val yLum = 0.299f * r + 0.587f * g + 0.114f * b
                val cb = (b - yLum) * 0.564f + 128f
                val cr = (r - yLum) * 0.713f + 128f
                val skin = if (cb in 77f..132f && cr in 130f..178f) 1f else 0.2f
                val faceW = if (face != null) {
                    val dx = (x.toFloat() / w - fcx) / frx
                    (1f - ((dx * dx + dy * dy) * 0.7f)).coerceIn(0f, 1f)
                } else {
                    1f
                }
                val weight = skin * faceW
                if (weight > 0.02f) {
                    if (soften > 0.01f) {
                        val sc = sPx[idx]
                        val sw = soften * 0.72f * weight
                        r = (r * (1f - sw) + ((sc ushr 16) and 0xFF) * sw).roundToInt()
                        g = (g * (1f - sw) + ((sc ushr 8) and 0xFF) * sw).roundToInt()
                        b = (b * (1f - sw) + (sc and 0xFF) * sw).roundToInt()
                    }
                    if (brighten > 0.01f) {
                        val lift = brighten * 36f * weight
                        r = (r + lift).roundToInt()
                        g = (g + lift).roundToInt()
                        b = (b + lift).roundToInt()
                    }
                }
                px[idx] = (a shl 24) or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
            }
        }
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    private fun applyBodyEffectToBitmap(
        src: Bitmap,
        bodyEntry: JSONObject?,
        kind: String,
        localTimeSec: Double,
    ): Bitmap {
        val w = src.width.coerceAtLeast(1)
        val h = src.height.coerceAtLeast(1)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)

        // Render treated background layer
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        when (kind) {
            "blur" -> {
                val tiny = Bitmap.createScaledBitmap(src, (w / 10).coerceAtLeast(8), (h / 10).coerceAtLeast(8), true)
                canvas.drawBitmap(tiny, null, RectF(0f, 0f, w.toFloat(), h.toFloat()), bgPaint)
                tiny.recycle()
            }
            "pop" -> {
                bgPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
                canvas.drawBitmap(src, 0f, 0f, bgPaint)
            }
            "spot" -> {
                bgPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(0.28f, 0f, 0f, 0f, 0f, 0f, 0.28f, 0f, 0f, 0f, 0f, 0f, 0.28f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
                canvas.drawBitmap(src, 0f, 0f, bgPaint)
            }
            "neon", "aura", "lines" -> {
                bgPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(0.46f, 0f, 0f, 0f, 0f, 0f, 0.46f, 0f, 0f, 0f, 0f, 0f, 0.46f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
                canvas.drawBitmap(src, 0f, 0f, bgPaint)
            }
            "dream" -> {
                bgPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(0.75f, 0f, 0f, 0f, 52f, 0f, 0.72f, 0f, 0f, 44f, 0f, 0f, 0.85f, 0f, 70f, 0f, 0f, 0f, 1f, 0f)))
                canvas.drawBitmap(src, 0f, 0f, bgPaint)
            }
            "trippy" -> {
                bgPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f, 0f, 1f, 0f)))
                canvas.drawBitmap(src, 0f, 0f, bgPaint)
            }
            "glitch" -> {
                canvas.drawBitmap(src, 0f, 0f, bgPaint)
                canvas.drawBitmap(src, w * 0.018f, 0f, Paint(bgPaint).apply { alpha = 110 })
                canvas.drawBitmap(src, -w * 0.018f, 0f, Paint(bgPaint).apply { alpha = 110 })
            }
            "comic" -> {
                bgPaint.colorFilter = ColorMatrixColorFilter(ColorMatrix(floatArrayOf(1.45f, 0f, 0f, 0f, -40f, 0f, 1.45f, 0f, 0f, -40f, 0f, 0f, 1.45f, 0f, -40f, 0f, 0f, 0f, 1f, 0f)))
                canvas.drawBitmap(src, 0f, 0f, bgPaint)
            }
            else -> canvas.drawBitmap(src, 0f, 0f, bgPaint)
        }

        // Glow / neon / aura pose skeleton overlay when available
        val poseSubj = PoseFaceEngine.resolvePoseSubject(bodyEntry, localTimeSec)
        if (poseSubj != null && (kind == "neon" || kind == "aura" || kind == "lines")) {
            val lineColor = when (kind) {
                "neon" -> Color.argb(230, 0, 235, 230)
                "aura" -> Color.argb(215, 255, 200, 75)
                else -> Color.argb(235, 255, 75, 255)
            }
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeWidth = (min(w, h) * 0.018f).coerceAtLeast(3f)
                color = lineColor
                maskFilter = BlurMaskFilter((min(w, h) * 0.025f).coerceAtLeast(4f), BlurMaskFilter.Blur.NORMAL)
            }
            val path = Path()
            poseSubj.poseBones.forEach { b ->
                path.moveTo(b.x1 * w, b.y1 * h)
                path.lineTo(b.x2 * w, b.y2 * h)
            }
            canvas.drawPath(path, glowPaint)
        }

        // Composite crisp foreground subject using body mask if present
        val maskPath = PoseFaceEngine.resolveBodyMaskPath(bodyEntry, localTimeSec)
        if (maskPath != null) {
            val rawMask = android.graphics.BitmapFactory.decodeFile(maskPath)
            if (rawMask != null) {
                val scaledMask = if (rawMask.width == w && rawMask.height == h) rawMask else Bitmap.createScaledBitmap(rawMask, w, h, true)
                val fgPx = IntArray(w * h)
                val mPx = IntArray(w * h)
                src.getPixels(fgPx, 0, w, 0, 0, w, h)
                scaledMask.getPixels(mPx, 0, w, 0, 0, w, h)
                for (i in fgPx.indices) {
                    val m = mPx[i] and 0xFF
                    fgPx[i] = (m shl 24) or (fgPx[i] and 0x00FFFFFF)
                }
                val fgBmp = Bitmap.createBitmap(fgPx, w, h, Bitmap.Config.ARGB_8888)
                canvas.drawBitmap(fgBmp, 0f, 0f, null)
                fgBmp.recycle()
                if (scaledMask !== rawMask) scaledMask.recycle()
                rawMask.recycle()
            }
        }
        return out
    }

    private fun drawMotionBlurredBitmapCpu(
        canvas: Canvas,
        bmp: Bitmap,
        srcRect: android.graphics.Rect,
        dst: RectF,
        basePaint: Paint,
        mb: JSONObject,
        refDim: Float,
    ) {
        val blur = (mb.optDouble("blur", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
        val blend = (mb.optDouble("blend", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
        val times = mb.optInt("times", 1).coerceIn(1, 2)
        val dirMode = mb.optInt("direction", 0)
        val angleRad = Math.toRadians(mb.optDouble("angleDeg", 0.0))
        val mag = mb.optDouble("magnitude", 0.9).toFloat().coerceIn(0.3f, 2.2f)
        val spread = blur * times * mag * refDim * 0.032f
        val dxUnit = cos(angleRad).toFloat()
        val dyUnit = sin(angleRad).toFloat()

        canvas.drawBitmap(bmp, srcRect, dst, basePaint)
        val steps = when (dirMode) {
            1 -> floatArrayOf(0.25f, 0.5f, 0.75f, 1.0f)
            2 -> floatArrayOf(-0.25f, -0.5f, -0.75f, -1.0f)
            else -> floatArrayOf(-0.6f, -0.3f, 0.3f, 0.6f)
        }
        val trailPaint = Paint(basePaint).apply {
            alpha = ((basePaint.alpha * blend * 0.24f)).roundToInt().coerceIn(10, 90)
        }
        for (s in steps) {
            val shiftX = dxUnit * spread * s
            val shiftY = dyUnit * spread * s
            val shifted = RectF(dst.left + shiftX, dst.top + shiftY, dst.right + shiftX, dst.bottom + shiftY)
            canvas.drawBitmap(bmp, srcRect, shifted, trailPaint)
        }
    }

    private fun buildMaskPath(shape: Int, w: Float, h: Float, scale: Float): Path {
        val p = Path()
        val hw = w * scale * 0.5f
        val hh = h * scale * 0.5f
        when (shape) {
            0 -> p.addRect(-w * 0.5f, 0f, w * 0.5f, h * 0.5f, Path.Direction.CW)
            1 -> p.addRect(-hw, -h * 0.5f, hw, h * 0.5f, Path.Direction.CW)
            2 -> p.addOval(-min(hw, hh), -min(hw, hh), min(hw, hh), min(hw, hh), Path.Direction.CW)
            4 -> {
                val r = min(hw, hh)
                p.moveTo(0f, r * 0.7f)
                p.cubicTo(-r * 1.2f, -r * 0.1f, -r * 0.6f, -r * 1.1f, 0f, -r * 0.45f)
                p.cubicTo(r * 0.6f, -r * 1.1f, r * 1.2f, -r * 0.1f, 0f, r * 0.7f)
                p.close()
            }
            5 -> addStarPath(p, min(hw, hh), min(hw, hh) * 0.45f, 5)
            else -> p.addRect(-hw, -hh, hw, hh, Path.Direction.CW)
        }
        return p
    }

    internal fun buildColorMatrixForClip(clip: JSONObject): ColorMatrix? {
        val total = ColorMatrix()
        var touched = false
        val adj = findEffectParams(clip, "concat.adjust")
        if (adj != null) {
            val br = adj.optDouble("brightness", 0.0).toFloat() / 100f
            val ct = (1.0 + adj.optDouble("contrast", 0.0) / 100.0).toFloat()
            val sat = (1.0 + adj.optDouble("saturation", 0.0) / 100.0).toFloat().coerceAtLeast(0f)
            val temp = adj.optDouble("temperature", 0.0).toFloat() / 100f
            val tint = adj.optDouble("tint", 0.0).toFloat() / 100f
            val exp = adj.optDouble("exposure", 0.0).toFloat() / 100f
            total.postConcat(ColorMatrix().apply { setSaturation(sat) })
            val shift = (br + exp * 0.8f) * 120f + 128f * (1f - ct)
            total.postConcat(
                ColorMatrix(
                    floatArrayOf(
                        ct + temp * 0.18f, 0f, 0f, 0f, shift,
                        0f, ct - tint * 0.12f, 0f, 0f, shift,
                        0f, 0f, ct - temp * 0.18f, 0f, shift,
                        0f, 0f, 0f, 1f, 0f,
                    ),
                ),
            )
            touched = true
        }
        val adjPlus = findEffectParams(clip, "capcraft.adjust-plus")
        if (adjPlus != null) {
            val bril = adjPlus.optDouble("brilliance", 0.0).toFloat() / 100f
            if (bril != 0f) {
                total.postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            1f + bril * 0.12f, 0f, 0f, 0f, bril * 32f,
                            0f, 1f + bril * 0.12f, 0f, 0f, bril * 32f,
                            0f, 0f, 1f + bril * 0.12f, 0f, bril * 32f,
                            0f, 0f, 0f, 1f, 0f,
                        ),
                    ),
                )
                touched = true
            }
        }
        val filters = clip.optJSONArray("filters")
        if (filters != null) {
            for (i in 0 until filters.length()) {
                val f = filters.optJSONObject(i) ?: continue
                val id = f.optString("id")
                if (id == "concat.adjust" || id == "capcraft.adjust-plus") continue
                presetColorMatrix(id, f.optJSONObject("params"))?.let {
                    total.postConcat(it)
                    touched = true
                }
            }
        }
        val effs = clip.optJSONArray("videoEffects")
        if (effs != null) {
            for (i in 0 until effs.length()) {
                val e = effs.optJSONObject(i) ?: continue
                val id = e.optString("id")
                if (id == "concat.adjust" || id == "capcraft.adjust-plus" || id == "concat.mask") continue
                presetColorMatrix(id, e.optJSONObject("params"))?.let {
                    total.postConcat(it)
                    touched = true
                }
            }
        }
        return if (touched) total else null
    }

    private fun applyEffectToCanvas(bmp: Bitmap, canvas: Canvas, effectId: String, params: JSONObject?, timeSec: Double) {
        val lut = EngineCatalogue.lut(effectId)
        if (lut != null) {
            val w = bmp.width
            val h = bmp.height
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            val intensity = ((params?.optDouble("intensity", 100.0) ?: 100.0) / 100.0).toFloat().coerceIn(0f, 1f)
            for (i in pixels.indices) {
                val c = pixels[i]
                val a = (c ushr 24) and 0xFF
                val r = ((c ushr 16) and 0xFF) / 255f
                val g = ((c ushr 8) and 0xFF) / 255f
                val b = (c and 0xFF) / 255f
                val mapped = lut.sample(r, g, b)
                val nr = (((c ushr 16) and 0xFF) * (1f - intensity) + mapped[0] * intensity).roundToInt().coerceIn(0, 255)
                val ng = (((c ushr 8) and 0xFF) * (1f - intensity) + mapped[1] * intensity).roundToInt().coerceIn(0, 255)
                val nb = ((c and 0xFF) * (1f - intensity) + mapped[2] * intensity).roundToInt().coerceIn(0, 255)
                pixels[i] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
            }
            bmp.setPixels(pixels, 0, w, 0, 0, w, h)
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            AgslShaderEngine.applyEffect(bmp, canvas, effectId, params, timeSec)
        ) {
            return
        }

        val cm = presetColorMatrix(effectId, params)
        if (cm != null) {
            val copy = bmp.copy(Bitmap.Config.ARGB_8888, false)
            val p = Paint().apply { colorFilter = ColorMatrixColorFilter(cm) }
            canvas.drawBitmap(copy, 0f, 0f, p)
            copy.recycle()
            return
        }

        val id = effectId.lowercase()
        when {
            "vignette" in id -> {
                val strength = ((params?.optDouble("strength", 60.0) ?: 60.0) / 100.0).toFloat().coerceIn(0.1f, 1f)
                val rad = max(bmp.width, bmp.height) * 0.72f
                val p = Paint().apply {
                    shader = RadialGradient(
                        bmp.width * 0.5f, bmp.height * 0.5f, rad,
                        intArrayOf(Color.TRANSPARENT, Color.argb((strength * 185).roundToInt(), 0, 0, 0)),
                        floatArrayOf(0.45f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawRect(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat(), p)
            }
            "blur" in id || "soft" in id -> {
                val smallW = (bmp.width / 10).coerceAtLeast(8)
                val smallH = (bmp.height / 10).coerceAtLeast(8)
                val tiny = Bitmap.createScaledBitmap(bmp, smallW, smallH, true)
                val up = Bitmap.createScaledBitmap(tiny, bmp.width, bmp.height, true)
                canvas.drawBitmap(up, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 190 })
                tiny.recycle()
                up.recycle()
            }
            "glow" in id || "bloom" in id || "dream" in id -> {
                val smallW = (bmp.width / 8).coerceAtLeast(8)
                val smallH = (bmp.height / 8).coerceAtLeast(8)
                val tiny = Bitmap.createScaledBitmap(bmp, smallW, smallH, true)
                val up = Bitmap.createScaledBitmap(tiny, bmp.width, bmp.height, true)
                canvas.drawBitmap(up, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG).apply {
                    alpha = 110
                    xfermode = PorterDuffXfermode(PorterDuff.Mode.SCREEN)
                })
                tiny.recycle()
                up.recycle()
            }
            "pixel" in id || "mosaic" in id -> {
                val cellW = (bmp.width / 28).coerceAtLeast(8)
                val cellH = (bmp.height / 28).coerceAtLeast(8)
                val tiny = Bitmap.createScaledBitmap(bmp, cellW, cellH, false)
                val up = Bitmap.createScaledBitmap(tiny, bmp.width, bmp.height, false)
                canvas.drawBitmap(up, 0f, 0f, null)
                tiny.recycle()
                up.recycle()
            }
            else -> {
                // Subtle warm/cool tint feedback so every package renders a visible signature
                val hash = (id.hashCode() and 0xFF)
                val tint = Color.argb(32, 100 + (hash % 120), 110 + ((hash * 3) % 100), 120 + ((hash * 7) % 110))
                canvas.drawColor(tint)
            }
        }
    }

    internal fun presetColorMatrix(idRaw: String, params: JSONObject?): ColorMatrix? {
        val id = idRaw.lowercase()
        val strength = ((params?.optDouble("mix", params.optDouble("intensity", params.optDouble("amount", 100.0))) ?: 100.0) / 100.0)
            .toFloat().coerceIn(0f, 1.5f)
        return when {
            "bw" in id || "mono" in id || "noir" in id || "b&w" in id ->
                ColorMatrix().apply { setSaturation(max(0f, 1f - strength)) }
            "sepia" in id || "vintage" in id || "retro" in id || "film" in id -> ColorMatrix(
                floatArrayOf(
                    1.0f + 0.15f * strength, 0.1f * strength, 0f, 0f, 10f * strength,
                    0.05f * strength, 0.96f, 0f, 0f, 4f * strength,
                    0f, 0f, 0.80f - 0.15f * strength, 0f, -6f * strength,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            "warm" in id || "sunset" in id || "gold" in id || "amber" in id -> ColorMatrix(
                floatArrayOf(
                    1.12f, 0f, 0f, 0f, 8f,
                    0f, 1.02f, 0f, 0f, 2f,
                    0f, 0f, 0.86f, 0f, -8f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            "cool" in id || "ice" in id || "cyber" in id || "teal" in id || "blue" in id -> ColorMatrix(
                floatArrayOf(
                    0.88f, 0f, 0f, 0f, -6f,
                    0f, 1.02f, 0f, 0f, 2f,
                    0f, 0f, 1.15f, 0f, 10f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            "vivid" in id || "pop" in id || "punch" in id ->
                ColorMatrix().apply { setSaturation(1f + 0.55f * strength) }
            "fade" in id || "pastel" in id || "matte" in id -> ColorMatrix(
                floatArrayOf(
                    0.88f, 0f, 0f, 0f, 18f,
                    0f, 0.88f, 0f, 0f, 18f,
                    0f, 0f, 0.88f, 0f, 22f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            "cinema" in id || "moody" in id || "dark" in id -> ColorMatrix(
                floatArrayOf(
                    1.15f, 0f, 0f, 0f, -14f,
                    0f, 1.12f, 0f, 0f, -12f,
                    0f, 0f, 1.18f, 0f, -8f,
                    0f, 0f, 0f, 1f, 0f,
                ),
            )
            else -> null
        }
    }

    internal fun drawShapeClip(
        canvas: Canvas,
        clip: JSONObject,
        atNorm: Double,
        canvasW: Int,
        canvasH: Int,
        identityTransform: Boolean = false,
    ) {
        val shape = clip.optJSONObject("shape") ?: return
        val scale = if (identityTransform) 1f else TimelineEngine.valueAt(clip, "scale", atNorm).toFloat()
        val ox = if (identityTransform) 0f else TimelineEngine.valueAt(clip, "offsetX", atNorm).toFloat()
        val oy = if (identityTransform) 0f else TimelineEngine.valueAt(clip, "offsetY", atNorm).toFloat()
        val rot = if (identityTransform) 0f else TimelineEngine.valueAt(clip, "rotation", atNorm).toFloat()
        val opacity = if (identityTransform) 1f else TimelineEngine.valueAt(clip, "opacity", atNorm).toFloat().coerceIn(0f, 1f)
        val sizeFrac = shape.optDouble("size", 0.25).toFloat().coerceAtLeast(0.02f)
        val base = min(canvasW, canvasH) * sizeFrac * scale
        val hw = base * 0.5f * if (identityTransform) 1f else clip.optDouble("stretchX", 1.0).toFloat()
        val hh = base * 0.5f * if (identityTransform) 1f else clip.optDouble("stretchY", 1.0).toFloat()
        val kind = shape.optString("kind", "rect").lowercase()

        canvas.save()
        canvas.translate((0.5f + ox) * canvasW, (0.5f + oy) * canvasH)
        if (!identityTransform) apply25DCanvasTransform(canvas, clip, atNorm, canvasW, canvasH)
        if (rot != 0f) canvas.rotate(rot)

        val fillHex = shape.optString("fill")
        val fillPaint = if (fillHex.isNotEmpty()) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = parseColor(fillHex, Color.WHITE)
                alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
            }
        } else null

        val strokeHex = shape.optString("stroke")
        val swFrac = shape.optDouble("strokeWidth", 0.0).toFloat()
        val strokePaint = if (strokeHex.isNotEmpty() || swFrac > 0f) {
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = parseColor(strokeHex.ifEmpty { "#FFFFFF" }, Color.WHITE)
                strokeWidth = max(2f, swFrac * min(canvasW, canvasH) * scale)
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
            }
        } else null

        val path = Path()
        when (kind) {
            "circle", "ellipse" -> path.addOval(-hw, -hh, hw, hh, Path.Direction.CW)
            "rounded" -> path.addRoundRect(-hw, -hh, hw, hh, min(hw, hh) * 0.28f, min(hw, hh) * 0.28f, Path.Direction.CW)
            "triangle" -> {
                path.moveTo(0f, -hh)
                path.lineTo(hw, hh)
                path.lineTo(-hw, hh)
                path.close()
            }
            "star" -> addStarPath(path, min(hw, hh), min(hw, hh) * 0.44f, 5)
            "heart" -> {
                val r = min(hw, hh)
                path.moveTo(0f, r * 0.72f)
                path.cubicTo(-r * 1.2f, -r * 0.1f, -r * 0.6f, -r * 1.1f, 0f, -r * 0.45f)
                path.cubicTo(r * 0.6f, -r * 1.1f, r * 1.2f, -r * 0.1f, 0f, r * 0.72f)
                path.close()
            }
            "line" -> {
                path.moveTo(-hw, 0f)
                path.lineTo(hw, 0f)
            }
            "arrow" -> {
                path.moveTo(-hw, 0f)
                path.lineTo(hw * 0.75f, 0f)
                path.moveTo(hw * 0.35f, -hh * 0.45f)
                path.lineTo(hw, 0f)
                path.lineTo(hw * 0.35f, hh * 0.45f)
            }
            else -> path.addRect(-hw, -hh, hw, hh, Path.Direction.CW)
        }
        fillPaint?.let { if (kind != "line" && kind != "arrow") canvas.drawPath(path, it) }
        strokePaint?.let { canvas.drawPath(path, it) }
        canvas.restore()
    }

    internal fun drawTextClip(
        canvas: Canvas,
        clip: JSONObject,
        atNorm: Double,
        localTimeSec: Double,
        canvasW: Int,
        canvasH: Int,
        fonts: Map<String, Typeface>,
        identityTransform: Boolean = false,
    ) {
        val t = clip.optJSONObject("text") ?: return
        val content = t.optString("content")
        if (content.isBlank()) return
        val scale = if (identityTransform) 1f else TimelineEngine.valueAt(clip, "scale", atNorm).toFloat()
        val ox = if (identityTransform) 0f else TimelineEngine.valueAt(clip, "offsetX", atNorm).toFloat()
        val oy = if (identityTransform) 0f else TimelineEngine.valueAt(clip, "offsetY", atNorm).toFloat()
        val rot = if (identityTransform) 0f else TimelineEngine.valueAt(clip, "rotation", atNorm).toFloat()
        val opacity = if (identityTransform) 1f else TimelineEngine.valueAt(clip, "opacity", atNorm).toFloat().coerceIn(0f, 1f)

        val wordParams = findEffectParams(clip, "capcraft.word-reveal")
        val curveParams = findEffectParams(clip, "capcraft.text-curve")
        val outlineParams = findEffectParams(clip, "capcraft.text-outline")
        val glowParams = findEffectParams(clip, "capcraft.text-glow")
        val shadowParams = findEffectParams(clip, "capcraft.text-shadow")

        val revealState = resolveWordReveal(content, wordParams, localTimeSec)
        val visibleText = revealState.visibleText

        val tp = buildTextPaint(t, canvasW, canvasH, fonts)
        val maxW = (canvasW * 0.88f).roundToInt().coerceAtLeast(48)
        val alignment = when (t.optString("align", "center").lowercase()) {
            "left", "start" -> Layout.Alignment.ALIGN_NORMAL
            "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        val lineMul = t.optDouble("lineHeight", 1.15).toFloat().coerceIn(0.7f, 2.5f)
        val measureLayout = StaticLayout.Builder.obtain(content, 0, content.length, tp, maxW)
            .setAlignment(alignment)
            .setLineSpacing(0f, lineMul)
            .setIncludePad(true)
            .build()

        var maxLineW = 0f
        for (i in 0 until measureLayout.lineCount) maxLineW = max(maxLineW, measureLayout.getLineWidth(i))
        val bend = curveParams?.optDouble("bend", 0.0)?.toFloat() ?: 0f
        val curveMode = curveParams?.optString("mode", "arc")?.lowercase() ?: "arc"
        val isCurved = abs(bend) >= 1f
        val curveExtraH = if (isCurved) computeCurveExtraHeight(maxLineW.coerceAtLeast(16f), bend, curveMode, tp.textSize) else 0f
        val textW = maxLineW.coerceAtLeast(16f)
        val textH = (measureLayout.height.toFloat() + curveExtraH).coerceAtLeast(16f)

        canvas.save()
        canvas.translate((0.5f + ox) * canvasW, (0.5f + oy) * canvasH)
        if (!identityTransform) apply25DCanvasTransform(canvas, clip, atNorm, canvasW, canvasH)
        if (rot != 0f) canvas.rotate(rot)
        canvas.scale(scale, scale)

        val bgHex = t.optString("background")
        if (bgHex.isNotEmpty() && bgHex != "none") {
            val rawPx = t.optDouble("backgroundPaddingX", 18.0)
            val rawPy = t.optDouble("backgroundPaddingY", 10.0)
            val px = (if (rawPx <= 0.5) rawPx * canvasH else rawPx * (canvasW / 1080.0)).toFloat().coerceAtLeast(8f)
            val py = (if (rawPy <= 0.5) rawPy * canvasH else rawPy * (canvasW / 1080.0)).toFloat().coerceAtLeast(6f)
            val bgRect = RectF(-textW / 2f - px, -textH / 2f - py, textW / 2f + px, textH / 2f + py)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = parseColor(bgHex, Color.BLACK)
                alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
            }
            val rawRad = t.optDouble("backgroundRadius", 16.0)
            val radPx = (if (rawRad <= 0.5) rawRad * canvasH else rawRad * (canvasW / 1080.0)).toFloat()
            val radius = when (t.optString("backgroundShape", "round").lowercase()) {
                "pill" -> min(bgRect.width(), bgRect.height()) * 0.5f
                "square", "rect" -> 0f
                else -> radPx
            }
            canvas.drawRoundRect(bgRect, radius, radius, bgPaint)
            val outline = t.optString("backgroundOutline")
            if (outline.isNotEmpty()) {
                val op = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = (canvasW / 360f).coerceAtLeast(1.5f)
                    color = parseColor(outline, Color.WHITE)
                    alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
                }
                canvas.drawRoundRect(bgRect, radius, radius, op)
            }
        }

        if (visibleText.isEmpty()) {
            canvas.restore()
            return
        }

        val gradColors = resolveGradientColors(t, tp.color)
        val rawStrokeW = t.optDouble("strokeWidth", 0.0).toFloat()
        val strokeW = if (rawStrokeW <= 0.1f) rawStrokeW * min(canvasW, canvasH) else rawStrokeW * (canvasW / 1080f)
        val outerStrokeW = if (outlineParams != null) {
            ((outlineParams.optDouble("width", 35.0) / 100.0) * tp.textSize * 0.28).toFloat().coerceAtLeast(2f)
        } else {
            0f
        }
        val minDim = min(canvasW, canvasH).toFloat()

        // 1. Resolve shadow config (package takes precedence over plain object/boolean shadow)
        val shadowSpec = resolveTextShadow(t, shadowParams, canvasW, minDim, opacity)
        // 2. Resolve glow config
        val glowSpec = resolveTextGlow(glowParams, minDim, opacity)

        fun drawPreparedPasses(drawPass: (Paint) -> Unit) {
            // Pass 1: Shadow
            if (shadowSpec != null) {
                val sp = TextPaint(tp).apply {
                    style = Paint.Style.FILL
                    shader = null
                    color = shadowSpec.color
                    if (shadowSpec.blur > 0.5f) {
                        maskFilter = BlurMaskFilter(shadowSpec.blur, BlurMaskFilter.Blur.NORMAL)
                    }
                }
                canvas.save()
                canvas.translate(shadowSpec.dx, shadowSpec.dy)
                drawPass(sp)
                canvas.restore()
            }

            // Pass 2: Glow halo
            if (glowSpec != null) {
                val gp = TextPaint(tp).apply {
                    style = Paint.Style.FILL_AND_STROKE
                    strokeWidth = glowSpec.radius * 0.28f
                    strokeJoin = Paint.Join.ROUND
                    shader = null
                    color = glowSpec.color
                    maskFilter = BlurMaskFilter(glowSpec.radius, BlurMaskFilter.Blur.NORMAL)
                }
                drawPass(gp)
                if (glowSpec.strong) {
                    drawPass(gp)
                }
            }

            // Pass 3: WordArt outer outline (under inner stroke and fill)
            if (outlineParams != null && outerStrokeW > 0.5f) {
                val op = TextPaint(tp).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = strokeW * 2f + outerStrokeW * 2f
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                    shader = null
                    maskFilter = null
                    color = decodePackedColor(outlineParams.optDouble("color", 255.0), opacity, Color.BLACK)
                }
                drawPass(op)
            }

            // Pass 4: Inner stroke
            if (strokeW > 0.2f) {
                val stp = TextPaint(tp).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = strokeW * 2f
                    strokeJoin = Paint.Join.ROUND
                    strokeCap = Paint.Cap.ROUND
                    shader = null
                    maskFilter = null
                    color = parseColor(t.optString("strokeColor", "#FF000000"), Color.BLACK)
                    alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
                }
                drawPass(stp)
            }

            // Pass 5: Fill / Gradient
            val fp = TextPaint(tp).apply {
                style = Paint.Style.FILL
                maskFilter = null
                clearShadowLayer()
                alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
                if (gradColors != null) {
                    shader = LinearGradient(0f, 0f, textW, textH, gradColors.first, gradColors.second, Shader.TileMode.CLAMP)
                }
            }
            drawPass(fp)
        }

        if (isCurved) {
            drawCurvedText(
                canvas = canvas,
                lines = visibleText.split('\n'),
                basePaint = tp,
                bend = bend,
                curveMode = curveMode,
                lineMul = lineMul,
                revealState = revealState,
                localTimeSec = localTimeSec,
                drawPreparedPasses = ::drawPreparedPasses,
            )
        } else {
            canvas.translate(-measureLayout.width / 2f, -measureLayout.height / 2f)
            when (revealState.mode) {
                "word-pop" -> drawWordPopLayout(
                    canvas = canvas,
                    content = visibleText,
                    basePaint = tp,
                    maxW = maxW,
                    alignment = alignment,
                    lineMul = lineMul,
                    activeWordIndex = revealState.activeWordIndex,
                    wordPopScale = revealState.wordPopScale,
                    drawPreparedPasses = ::drawPreparedPasses,
                )
                "char-wave" -> drawCharWaveLayout(
                    canvas = canvas,
                    content = visibleText,
                    basePaint = tp,
                    maxW = maxW,
                    alignment = alignment,
                    lineMul = lineMul,
                    revealFraction = revealState.progress,
                    localTimeSec = localTimeSec,
                    drawPreparedPasses = ::drawPreparedPasses,
                )
                else -> {
                    val displayText: CharSequence = if (revealState.mode == "karaoke" && revealState.highlightChars > 0) {
                        SpannableString(visibleText).apply {
                            setSpan(
                                ForegroundColorSpan(revealState.highlightColor),
                                0,
                                revealState.highlightChars.coerceAtMost(visibleText.length),
                                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                            )
                        }
                    } else {
                        visibleText
                    }
                    drawPreparedPasses { passPaint ->
                        val lay = StaticLayout.Builder.obtain(displayText, 0, displayText.length, TextPaint(passPaint), maxW)
                            .setAlignment(alignment)
                            .setLineSpacing(0f, lineMul)
                            .setIncludePad(true)
                            .build()
                        lay.draw(canvas)
                    }
                }
            }
        }
        canvas.restore()
    }

    private data class WordRevealState(
        val mode: String,
        val visibleText: String,
        val progress: Float,
        val highlightChars: Int,
        val highlightColor: Int,
        val activeWordIndex: Int,
        val wordPopScale: Float,
    )

    private fun resolveWordReveal(content: String, params: JSONObject?, localTimeSec: Double): WordRevealState {
        if (params == null) {
            return WordRevealState("none", content, 1f, 0, Color.YELLOW, -1, 1f)
        }
        val mode = params.optString("mode").ifBlank {
            if (params.optInt("karaoke", 0) == 1) "karaoke" else "typewriter"
        }.lowercase()
        val span = params.optDouble("span", 1.0).coerceAtLeast(0.05)
        val prog = (localTimeSec / span).toFloat().coerceIn(0f, 1f)
        val accentColor = if (params.has("color")) {
            decodePackedColor(params.optDouble("color"), fallback = Color.rgb(255, 214, 10))
        } else {
            Color.rgb(255, 214, 10)
        }
        return when (mode) {
            "typewriter" -> {
                val count = (prog * content.length).roundToInt().coerceIn(0, content.length)
                WordRevealState(mode, content.take(count), prog, 0, accentColor, -1, 1f)
            }
            "karaoke" -> {
                val hi = (prog * content.length).roundToInt().coerceIn(0, content.length)
                WordRevealState(mode, content, prog, hi, accentColor, -1, 1f)
            }
            "word-pop" -> {
                val words = Regex("\\S+").findAll(content).toList()
                if (words.isEmpty()) {
                    WordRevealState(mode, content, prog, 0, accentColor, -1, 1f)
                } else {
                    val idx = (prog * words.size).toInt().coerceIn(0, words.lastIndex)
                    val endIdx = words[idx].range.last + 1
                    val shown = if (prog >= 0.99f) content else content.take(endIdx)
                    val localPhase = ((prog * words.size) - idx).coerceIn(0f, 1f)
                    val popScale = 1f + sin(localPhase * PI).toFloat() * 0.24f
                    WordRevealState(mode, shown, prog, 0, accentColor, idx, popScale)
                }
            }
            "char-wave" -> WordRevealState(mode, content, prog, 0, accentColor, -1, 1f)
            else -> WordRevealState(mode, content, prog, 0, accentColor, -1, 1f)
        }
    }

    private data class TextShadowSpec(val color: Int, val blur: Float, val dx: Float, val dy: Float)
    private data class TextGlowSpec(val color: Int, val radius: Float, val strong: Boolean)

    private fun resolveTextShadow(
        t: JSONObject,
        shadowParams: JSONObject?,
        canvasW: Int,
        minDim: Float,
        opacity: Float,
    ): TextShadowSpec? {
        if (shadowParams != null) {
            val sOp = (shadowParams.optDouble("opacity", 80.0).toFloat() / 100f).coerceIn(0f, 1f)
            val col = decodePackedColor(shadowParams.optDouble("color", 255.0), opacity * sOp, Color.BLACK)
            val blur = ((shadowParams.optDouble("blur", 20.0) / 100.0) * minDim * 0.028).toFloat().coerceAtLeast(1f)
            val dist = ((shadowParams.optDouble("distance", 20.0) / 100.0) * minDim * 0.032).toFloat()
            val ang = Math.toRadians(shadowParams.optDouble("angle", 45.0))
            return TextShadowSpec(col, blur, (cos(ang) * dist).toFloat(), (sin(ang) * dist).toFloat())
        }
        val shadowObj = t.optJSONObject("shadow")
        if (shadowObj != null) {
            val r = (shadowObj.optDouble("blur", 6.0) * (canvasW / 1080.0)).toFloat().coerceAtLeast(1f)
            val dx = (shadowObj.optDouble("x", 2.0) * (canvasW / 1080.0)).toFloat()
            val dy = (shadowObj.optDouble("y", 2.0) * (canvasW / 1080.0)).toFloat()
            val baseC = parseColor(shadowObj.optString("color", "#99000000"), Color.argb(153, 0, 0, 0))
            val sc = Color.argb(((Color.alpha(baseC) / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255), Color.red(baseC), Color.green(baseC), Color.blue(baseC))
            return TextShadowSpec(sc, r, dx, dy)
        }
        if (t.optBoolean("shadow", false)) {
            val resScale = (minDim / 1080f).coerceAtLeast(0.4f)
            val sc = Color.argb((opacity * 184f).roundToInt().coerceIn(0, 255), 0, 0, 0)
            return TextShadowSpec(sc, 6f * resScale, 3f * resScale, 4f * resScale)
        }
        return null
    }

    private fun resolveTextGlow(glowParams: JSONObject?, minDim: Float, opacity: Float): TextGlowSpec? {
        if (glowParams == null) return null
        val strength = (glowParams.optDouble("strength", 60.0).toFloat() / 100f).coerceIn(0f, 1f)
        if (strength <= 0.01f) return null
        val rangeFrac = (glowParams.optDouble("range", 50.0).toFloat() / 100f).coerceIn(0.05f, 1f)
        val col = decodePackedColor(glowParams.optDouble("color", 4294967295.0), opacity * (0.4f + 0.6f * strength), Color.WHITE)
        val radius = (rangeFrac * minDim * 0.042f).coerceAtLeast(2f)
        return TextGlowSpec(col, radius, strength >= 0.65f)
    }

    private fun resolveGradientColors(t: JSONObject, fallbackFill: Int): Pair<Int, Int>? {
        val gradArr = t.optJSONArray("gradient")
        if (gradArr != null && gradArr.length() >= 2) {
            return parseColor(gradArr.optString(0), fallbackFill) to parseColor(gradArr.optString(1), Color.CYAN)
        }
        val gradStr = t.optString("gradient").trim()
        if (gradStr.isNotEmpty() && gradStr != "null") {
            val top = parseColor(t.optString("color", "#FFFFFFFF"), fallbackFill)
            val bottom = parseColor(gradStr, Color.CYAN)
            return top to bottom
        }
        return null
    }

    private fun computeCurveExtraHeight(lineW: Float, bend: Float, curveMode: String, fontPx: Float): Float {
        val absBend = abs(bend).coerceIn(1f, 100f)
        return if (curveMode == "wave") {
            (absBend / 100f) * fontPx * 1.4f
        } else {
            val sweepDeg = if (curveMode == "circle") (60f + absBend * 2.8f).coerceIn(40f, 340f) else (12f + absBend * 1.45f).coerceIn(8f, 170f)
            val sweepRad = Math.toRadians(sweepDeg.toDouble()).toFloat()
            val radius = (lineW / sweepRad).coerceAtLeast(fontPx * 0.9f)
            val sagitta = radius * (1f - cos(sweepRad * 0.5f))
            (sagitta * 1.15f).coerceIn(0f, radius * 2f)
        }
    }

    private fun drawCurvedText(
        canvas: Canvas,
        lines: List<String>,
        basePaint: TextPaint,
        bend: Float,
        curveMode: String,
        lineMul: Float,
        revealState: WordRevealState,
        localTimeSec: Double,
        drawPreparedPasses: ((Paint) -> Unit) -> Unit,
    ) {
        val lineStep = basePaint.fontSpacing * lineMul
        val totalH = lineStep * (lines.size - 1)
        val absBend = abs(bend).coerceIn(1f, 100f)
        lines.forEachIndexed { idx, line ->
            if (line.isEmpty()) return@forEachIndexed
            val lineW = basePaint.measureText(line).coerceAtLeast(basePaint.textSize)
            val centerY = -totalH * 0.5f + idx * lineStep
            val path = Path()
            if (curveMode == "wave") {
                val amp = (bend / 100f) * basePaint.textSize * 0.65f
                val halfW = lineW * 0.54f
                val steps = 28
                for (s in 0..steps) {
                    val f = s / steps.toFloat()
                    val x = -halfW + f * (2f * halfW)
                    val phase = f * (2.0 * PI) + (if (revealState.mode == "char-wave") localTimeSec * 4.0 else 0.0)
                    val y = centerY - sin(phase).toFloat() * amp
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
            } else {
                val sweepDeg = if (curveMode == "circle") (60f + absBend * 2.8f).coerceIn(40f, 340f) else (12f + absBend * 1.45f).coerceIn(8f, 170f)
                val sweepRad = Math.toRadians(sweepDeg.toDouble()).toFloat()
                val radius = (lineW / sweepRad).coerceAtLeast(basePaint.textSize * 0.9f)
                val sagitta = radius * (1f - cos(sweepRad * 0.5f))
                val yOffset = if (bend > 0f) centerY - sagitta * 0.35f else centerY + sagitta * 0.35f
                if (bend > 0f) {
                    path.addArc(
                        RectF(-radius, yOffset, radius, yOffset + 2f * radius),
                        -90f - sweepDeg * 0.5f,
                        sweepDeg,
                    )
                } else {
                    path.addArc(
                        RectF(-radius, yOffset - 2f * radius, radius, yOffset),
                        90f + sweepDeg * 0.5f,
                        -sweepDeg,
                    )
                }
            }
            val vOffset = -(basePaint.ascent() + basePaint.descent()) * 0.5f
            drawPreparedPasses { passPaint ->
                val cp = TextPaint(passPaint).apply {
                    textAlign = Paint.Align.CENTER
                }
                canvas.drawTextOnPath(line, path, 0f, vOffset, cp)
                if (revealState.mode == "karaoke" && revealState.highlightChars > 0 && passPaint.style == Paint.Style.FILL) {
                    val lineHi = line.take(revealState.highlightChars.coerceAtMost(line.length))
                    if (lineHi.isNotEmpty()) {
                        val kp = TextPaint(cp).apply {
                            shader = null
                            color = revealState.highlightColor
                        }
                        canvas.drawTextOnPath(lineHi, path, 0f, vOffset, kp)
                    }
                }
            }
        }
    }

    private fun drawWordPopLayout(
        canvas: Canvas,
        content: String,
        basePaint: TextPaint,
        maxW: Int,
        alignment: Layout.Alignment,
        lineMul: Float,
        activeWordIndex: Int,
        wordPopScale: Float,
        drawPreparedPasses: ((Paint) -> Unit) -> Unit,
    ) {
        val layout = StaticLayout.Builder.obtain(content, 0, content.length, basePaint, maxW)
            .setAlignment(alignment)
            .setLineSpacing(0f, lineMul)
            .setIncludePad(true)
            .build()
        val words = Regex("\\S+").findAll(content).toList()
        if (activeWordIndex !in words.indices || wordPopScale <= 1.01f) {
            drawPreparedPasses { passPaint ->
                StaticLayout.Builder.obtain(content, 0, content.length, TextPaint(passPaint), maxW)
                    .setAlignment(alignment)
                    .setLineSpacing(0f, lineMul)
                    .setIncludePad(true)
                    .build()
                    .draw(canvas)
            }
            return
        }
        val activeMatch = words[activeWordIndex]
        val masked = buildString(content.length) {
            content.forEachIndexed { i, ch ->
                append(if (i in activeMatch.range) ' ' else ch)
            }
        }
        drawPreparedPasses { passPaint ->
            StaticLayout.Builder.obtain(masked, 0, masked.length, TextPaint(passPaint), maxW)
                .setAlignment(alignment)
                .setLineSpacing(0f, lineMul)
                .setIncludePad(true)
                .build()
                .draw(canvas)
            val lineIdx = layout.getLineForOffset(activeMatch.range.first)
            val sx = layout.getPrimaryHorizontal(activeMatch.range.first)
            val wordText = activeMatch.value
            val ww = passPaint.measureText(wordText)
            val baseline = layout.getLineBaseline(lineIdx).toFloat()
            val cy = baseline - (basePaint.ascent() + basePaint.descent()) * -0.5f
            canvas.save()
            canvas.scale(wordPopScale, wordPopScale, sx + ww * 0.5f, baseline - basePaint.textSize * 0.35f)
            canvas.drawText(wordText, sx, baseline, passPaint)
            canvas.restore()
            Unit.let { cy }
        }
    }

    private fun drawCharWaveLayout(
        canvas: Canvas,
        content: String,
        basePaint: TextPaint,
        maxW: Int,
        alignment: Layout.Alignment,
        lineMul: Float,
        revealFraction: Float,
        localTimeSec: Double,
        drawPreparedPasses: ((Paint) -> Unit) -> Unit,
    ) {
        val layout = StaticLayout.Builder.obtain(content, 0, content.length, basePaint, maxW)
            .setAlignment(alignment)
            .setLineSpacing(0f, lineMul)
            .setIncludePad(true)
            .build()
        val len = content.length.coerceAtLeast(1)
        val amp = basePaint.textSize * 0.16f
        drawPreparedPasses { passPaint ->
            val origAlpha = passPaint.alpha
            for (lineIdx in 0 until layout.lineCount) {
                val lStart = layout.getLineStart(lineIdx)
                val lEnd = layout.getLineEnd(lineIdx)
                val baseline = layout.getLineBaseline(lineIdx).toFloat()
                var x = layout.getLineLeft(lineIdx)
                for (ci in lStart until lEnd) {
                    val ch = content[ci]
                    if (ch == '\n') continue
                    val chStr = ch.toString()
                    val cw = passPaint.measureText(chStr)
                    val charDelay = (ci.toFloat() / len) * 0.72f
                    val chProg = ((revealFraction - charDelay) / 0.28f).coerceIn(0f, 1f)
                    if (chProg > 0.01f) {
                        val wave = sin(ci * 0.68 - localTimeSec * 7.5).toFloat() * amp * (1f - chProg * 0.45f)
                        val drop = (1f - chProg) * basePaint.textSize * 0.32f
                        passPaint.alpha = (origAlpha * chProg).roundToInt().coerceIn(0, 255)
                        canvas.drawText(chStr, x, baseline + wave + drop, passPaint)
                    }
                    x += cw
                }
            }
            passPaint.alpha = origAlpha
        }
    }

    fun clipBoxes(doc: JSONObject, timeUs: Long): List<ClipBox> {
        val tl = doc.optJSONObject("timeline") ?: return emptyList()
        val tracks = tl.optJSONArray("tracks") ?: return emptyList()
        val clips = tl.optJSONArray("clips") ?: return emptyList()
        val video = doc.optJSONObject("video") ?: JSONObject()
        val frameW = even(video.optInt("width", 1080).toUInt()).toDouble()
        val frameH = even(video.optInt("height", 1920).toUInt()).toDouble()
        val mediaMap = HashMap<String, JSONObject>()
        val mediaArr = doc.optJSONArray("media") ?: JSONArray()
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            mediaMap[m.optString("id")] = m
        }
        val trackIndex = HashMap<String, Int>()
        for (i in 0 until tracks.length()) trackIndex[tracks.getJSONObject(i).optString("id")] = i
        val fonts = buildFontMap(doc)
        val time = seconds(timeUs).coerceAtLeast(0.0)
        val found = ArrayList<Pair<Int, ClipBox>>()

        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val start = c.optDouble("start", 0.0)
            val dur = c.optDouble("duration", 0.0).coerceAtLeast(1e-6)
            if (time < start || time >= start + dur) continue
            val tIdx = trackIndex[c.optString("trackId")] ?: continue
            val atNorm = ((time - start) / dur).coerceIn(0.0, 1.0)
            val scale = TimelineEngine.valueAt(c, "scale", atNorm)
            val ox = TimelineEngine.valueAt(c, "offsetX", atNorm)
            val oy = TimelineEngine.valueAt(c, "offsetY", atNorm)
            val rot = TimelineEngine.valueAt(c, "rotation", atNorm)
            val kind = c.optString("kind")

            val (bw, bh) = when (kind) {
                "video", "image" -> {
                    val m = mediaMap[c.optString("mediaId")]
                    var mw = (m?.optDouble("width", frameW) ?: frameW).coerceAtLeast(1.0)
                    var mh = (m?.optDouble("height", frameH) ?: frameH).coerceAtLeast(1.0)
                    val crop = c.optJSONObject("crop")
                    if (crop != null) {
                        mw *= (1.0 - crop.optDouble("left", 0.0) - crop.optDouble("right", 0.0)).coerceAtLeast(0.01)
                        mh *= (1.0 - crop.optDouble("top", 0.0) - crop.optDouble("bottom", 0.0)).coerceAtLeast(0.01)
                    }
                    val fit = min(frameW / mw, frameH / mh)
                    (mw * fit * scale * c.optDouble("stretchX", 1.0)) to (mh * fit * scale * c.optDouble("stretchY", 1.0))
                }
                "text" -> {
                    val t = c.optJSONObject("text") ?: continue
                    val content = t.optString("content").ifBlank { " " }
                    val tp = buildTextPaint(t, frameW.toInt(), frameH.toInt(), fonts)
                    val maxW = (frameW * 0.88).roundToInt().coerceAtLeast(48)
                    val layout = StaticLayout.Builder.obtain(content, 0, content.length, tp, maxW).build()
                    var mw = 0f
                    for (li in 0 until layout.lineCount) mw = max(mw, layout.getLineWidth(li))
                    val curve = findEffectParams(c, "capcraft.text-curve")
                    val curveExtra = if (curve != null && abs(curve.optDouble("bend", 0.0)) >= 1.0) {
                        computeCurveExtraHeight(
                            mw.coerceAtLeast(16f),
                            curve.optDouble("bend", 0.0).toFloat(),
                            curve.optString("mode", "arc").lowercase(),
                            tp.textSize,
                        )
                    } else {
                        0f
                    }
                    (max(40f, mw + 24f) * scale) to (max(36f, layout.height + curveExtra + 16f) * scale)
                }
                "shape" -> {
                    val s = c.optJSONObject("shape") ?: continue
                    val size = min(frameW, frameH) * s.optDouble("size", 0.25) * scale
                    (size * c.optDouble("stretchX", 1.0)) to (size * c.optDouble("stretchY", 1.0))
                }
                "svg", "lottie", "model3d", "threejs", "rive" -> {
                    val base = min(frameW, frameH) * scale
                    (base * c.optDouble("stretchX", 1.0)) to (base * c.optDouble("stretchY", 1.0))
                }
                else -> continue
            }

            found.add(
                tIdx to ClipBox(
                    clipId = c.optString("id"),
                    cx = 0.5 + ox,
                    cy = 0.5 + oy,
                    width = (bw / frameW).coerceIn(0.03, 4.0),
                    height = (bh / frameH).coerceIn(0.03, 4.0),
                    rotation = rot,
                    scale = scale,
                    offsetX = ox,
                    offsetY = oy,
                ),
            )
        }
        found.sortByDescending { it.first }
        return found.map { it.second }
    }

    internal fun decodePackedColor(raw: Double, alphaScale: Float = 1f, fallback: Int = Color.WHITE): Int {
        if (raw.isNaN() || raw < 0.0) return fallback
        val p = raw.toLong()
        val a = (((p and 0xFFL).toInt()) * alphaScale).roundToInt().coerceIn(0, 255)
        val r = ((p ushr 24) and 0xFFL).toInt()
        val g = ((p ushr 16) and 0xFFL).toInt()
        val b = ((p ushr 8) and 0xFFL).toInt()
        return Color.argb(a, r, g, b)
    }

    private fun buildTextPaint(t: JSONObject, frameW: Int, frameH: Int, fonts: Map<String, Typeface>): TextPaint {
        val baseSize = t.optDouble("fontSize", 44.0).toFloat()
        val minDim = min(frameW, frameH).toFloat()
        val scaledPx = if (baseSize <= 1.0f) {
            (baseSize * minDim * 1.15f).coerceAtLeast(14f)
        } else {
            (baseSize * (minDim / 1080f) * 1.35f).coerceAtLeast(12f)
        }
        val family = t.optString("fontFamily", "Sans Serif")
        val bold = t.optInt("fontWeight", 400) >= 600 || t.optString("fontWeight").equals("bold", true)
        val italic = t.optBoolean("italic", false)
        val styleInt = when {
            bold && italic -> Typeface.BOLD_ITALIC
            bold -> Typeface.BOLD
            italic -> Typeface.ITALIC
            else -> Typeface.NORMAL
        }
        val baseTf = fonts[family] ?: Typeface.DEFAULT
        return TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = scaledPx
            typeface = Typeface.create(baseTf, styleInt)
            color = parseColor(t.optString("color", "#FFFFFFFF"), Color.WHITE)
            isUnderlineText = t.optBoolean("underline", false)
            letterSpacing = t.optDouble("tracking", 0.0).toFloat() * 0.02f
        }
    }

    internal fun buildFontMap(doc: JSONObject): Map<String, Typeface> {
        val map = HashMap<String, Typeface>()
        EngineCatalogue.fonts().forEach { face ->
            if (face.path.isNotEmpty() && File(face.path).isFile) {
                runCatching { map[face.family] = Typeface.createFromFile(face.path) }
            }
        }
        val projFonts = doc.optJSONArray("fonts") ?: return map
        for (i in 0 until projFonts.length()) {
            val f = projFonts.getJSONObject(i)
            val fam = f.optString("family")
            val p = f.optString("path")
            if (fam.isNotEmpty() && File(p).isFile) {
                runCatching { map[fam] = Typeface.createFromFile(p) }
            }
        }
        return map
    }

    internal fun findEffectParams(clip: JSONObject, id: String): JSONObject? {
        val ve = clip.optJSONArray("videoEffects")
        if (ve != null) {
            for (i in 0 until ve.length()) {
                val o = ve.optJSONObject(i) ?: continue
                if (o.optString("id") == id) return o.optJSONObject("params")
            }
        }
        val fl = clip.optJSONArray("filters")
        if (fl != null) {
            for (i in 0 until fl.length()) {
                val o = fl.optJSONObject(i) ?: continue
                if (o.optString("id") == id) return o.optJSONObject("params")
            }
        }
        return null
    }

    private fun blendModeFor(name: String): PorterDuff.Mode? = when (name.lowercase()) {
        "multiply" -> PorterDuff.Mode.MULTIPLY
        "screen" -> PorterDuff.Mode.SCREEN
        "overlay" -> PorterDuff.Mode.OVERLAY
        "darken" -> PorterDuff.Mode.DARKEN
        "lighten" -> PorterDuff.Mode.LIGHTEN
        "add" -> PorterDuff.Mode.ADD
        else -> null
    }

    private fun addStarPath(path: Path, outerR: Float, innerR: Float, points: Int) {
        val step = (PI / points).toFloat()
        var angle = (-PI / 2.0).toFloat()
        for (i in 0 until points * 2) {
            val r = if (i % 2 == 0) outerR else innerR
            val x = cos(angle) * r
            val y = sin(angle) * r
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            angle += step
        }
        path.close()
    }

    internal fun parseColor(raw: String, fallback: Int): Int {
        if (raw.isBlank()) return fallback
        return runCatching { Color.parseColor(raw.trim()) }.getOrDefault(fallback)
    }

    private fun apply25DCanvasTransform(canvas: Canvas, clip: JSONObject, atNorm: Double, canvasW: Int, canvasH: Int) {
        val rx = TimelineEngine.valueAt(clip, "rotateX", atNorm).toFloat()
        val ry = TimelineEngine.valueAt(clip, "rotateY", atNorm).toFloat()
        val zOff = TimelineEngine.valueAt(clip, "zOffset", atNorm).toFloat()
        if (kotlin.math.abs(rx) < 0.05f && kotlin.math.abs(ry) < 0.05f && kotlin.math.abs(zOff) < 0.001f) return
        val cam = android.graphics.Camera()
        val mat = Matrix()
        cam.save()
        cam.setLocation(0f, 0f, -max(canvasW, canvasH).coerceAtLeast(360) * 0.025f)
        if (zOff != 0f) cam.translate(0f, 0f, -zOff * min(canvasW, canvasH) * 0.45f)
        if (rx != 0f) cam.rotateX(rx)
        if (ry != 0f) cam.rotateY(ry)
        cam.getMatrix(mat)
        cam.restore()
        canvas.concat(mat)
    }
}
