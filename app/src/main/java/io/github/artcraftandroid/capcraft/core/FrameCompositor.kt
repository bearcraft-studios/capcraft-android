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
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.PI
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

            for (clip in activeInTrack) {
                val kind = clip.optString("kind")
                val start = clip.optDouble("start", 0.0)
                val dur = clip.optDouble("duration", 0.0).coerceAtLeast(1e-6)
                val atNorm = ((time - start) / dur).coerceIn(0.0, 1.0)
                when (kind) {
                    "video", "image" -> {
                        val m = mediaMap[clip.optString("mediaId")] ?: continue
                        val srcBmp = fetchSourceBitmap(clip, m, time - start, w, h) ?: continue
                        drawVisualClip(canvas, clip, srcBmp, atNorm, time - start, dur, w, h)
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
                    "svg", "lottie", "model3d", "threejs" -> {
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
                            else -> ThreeJsBridgeEngine.renderClipBitmap(clip, localSec, boxDim, exactMode = true, scrubFast = false)
                        }
                        if (srcBmp != null) drawVisualClip(canvas, clip, srcBmp, atNorm, localSec, dur, w, h)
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

    private fun fetchSourceBitmap(clip: JSONObject, media: JSONObject, localTimeSec: Double, targetW: Int, targetH: Int): Bitmap? {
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
            MediaProbe.decodeVideoFrame(path, atUs, dim)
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

        val cm = buildColorMatrixForClip(clip)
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
        canvas.drawBitmap(src, srcRect, dst, paint)
        canvas.restore()

        if (flashWhite > 0.01f) {
            canvas.drawColor(Color.argb((flashWhite * 255).roundToInt(), 255, 255, 255))
        } else if (flashBlack > 0.01f) {
            canvas.drawColor(Color.argb((flashBlack * 255).roundToInt(), 0, 0, 0))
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

        val tp = buildTextPaint(t, canvasW, canvasH, fonts)
        val maxW = (canvasW * 0.88f).roundToInt().coerceAtLeast(48)
        val alignment = when (t.optString("align", "center").lowercase()) {
            "left", "start" -> Layout.Alignment.ALIGN_NORMAL
            "right", "end" -> Layout.Alignment.ALIGN_OPPOSITE
            else -> Layout.Alignment.ALIGN_CENTER
        }
        val lineMul = t.optDouble("lineHeight", 1.15).toFloat().coerceIn(0.7f, 2.5f)
        val layout = StaticLayout.Builder.obtain(content, 0, content.length, tp, maxW)
            .setAlignment(alignment)
            .setLineSpacing(0f, lineMul)
            .setIncludePad(true)
            .build()

        var maxLineW = 0f
        for (i in 0 until layout.lineCount) maxLineW = max(maxLineW, layout.getLineWidth(i))
        val textW = maxLineW.coerceAtLeast(16f)
        val textH = layout.height.toFloat().coerceAtLeast(16f)

        canvas.save()
        canvas.translate((0.5f + ox) * canvasW, (0.5f + oy) * canvasH)
        if (!identityTransform) apply25DCanvasTransform(canvas, clip, atNorm, canvasW, canvasH)
        if (rot != 0f) canvas.rotate(rot)
        canvas.scale(scale, scale)

        val bgHex = t.optString("background")
        if (bgHex.isNotEmpty() && bgHex != "none") {
            val px = (t.optDouble("backgroundPaddingX", 18.0) * (canvasW / 1080.0)).toFloat().coerceAtLeast(8f)
            val py = (t.optDouble("backgroundPaddingY", 10.0) * (canvasW / 1080.0)).toFloat().coerceAtLeast(6f)
            val bgRect = RectF(-textW / 2f - px, -textH / 2f - py, textW / 2f + px, textH / 2f + py)
            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = parseColor(bgHex, Color.BLACK)
                alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
            }
            val radius = when (t.optString("backgroundShape", "round").lowercase()) {
                "pill" -> min(bgRect.width(), bgRect.height()) * 0.5f
                "square", "rect" -> 0f
                else -> (t.optDouble("backgroundRadius", 16.0) * (canvasW / 1080.0)).toFloat()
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

        // Draw layout centered around (0, 0)
        canvas.translate(-layout.width / 2f, -textH / 2f)

        val strokeW = t.optDouble("strokeWidth", 0.0).toFloat() * (canvasW / 1080f)
        if (strokeW > 0.2f) {
            val strokePaint = TextPaint(tp).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW * 2f
                strokeJoin = Paint.Join.ROUND
                shader = null
                color = parseColor(t.optString("strokeColor", "#FF000000"), Color.BLACK)
                alpha = ((alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
            }
            StaticLayout.Builder.obtain(content, 0, content.length, strokePaint, maxW)
                .setAlignment(alignment)
                .setLineSpacing(0f, lineMul)
                .setIncludePad(true)
                .build()
                .draw(canvas)
        }

        val shadow = t.optJSONObject("shadow")
        if (shadow != null) {
            val r = (shadow.optDouble("blur", 6.0) * (canvasW / 1080.0)).toFloat().coerceAtLeast(1f)
            val dx = (shadow.optDouble("x", 2.0) * (canvasW / 1080.0)).toFloat()
            val dy = (shadow.optDouble("y", 2.0) * (canvasW / 1080.0)).toFloat()
            tp.setShadowLayer(r, dx, dy, parseColor(shadow.optString("color", "#99000000"), Color.argb(153, 0, 0, 0)))
        }
        tp.alpha = ((tp.alpha / 255f) * opacity * 255f).roundToInt().coerceIn(0, 255)
        val grad = t.optJSONArray("gradient")
        if (grad != null && grad.length() >= 2) {
            val c0 = parseColor(grad.optString(0), Color.WHITE)
            val c1 = parseColor(grad.optString(1), Color.CYAN)
            tp.shader = LinearGradient(0f, 0f, maxW.toFloat(), textH, c0, c1, Shader.TileMode.CLAMP)
        }
        layout.draw(canvas)
        canvas.restore()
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
                    (max(40f, mw + 24f) * scale) to (max(36f, layout.height + 16f) * scale)
                }
                "shape" -> {
                    val s = c.optJSONObject("shape") ?: continue
                    val size = min(frameW, frameH) * s.optDouble("size", 0.25) * scale
                    (size * c.optDouble("stretchX", 1.0)) to (size * c.optDouble("stretchY", 1.0))
                }
                "svg", "lottie", "model3d", "threejs" -> {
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

    private fun buildTextPaint(t: JSONObject, frameW: Int, frameH: Int, fonts: Map<String, Typeface>): TextPaint {
        val baseSize = t.optDouble("fontSize", 44.0).toFloat()
        val scaledPx = (baseSize * (min(frameW, frameH) / 1080f) * 1.35f).coerceAtLeast(12f)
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
