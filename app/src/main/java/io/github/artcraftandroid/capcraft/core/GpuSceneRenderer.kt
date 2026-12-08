package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.PorterDuff
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import org.json.JSONArray
import org.json.JSONObject
import java.nio.FloatBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shared OpenGL ES 2.0 scene compositor used by both [GpuPreviewRenderer] (TextureView preview)
 * and [ExportEngine] (hardware-accelerated GPU export onto MediaCodec's input Surface).
 *
 * All methods must be called on the active EGL context's thread.
 */
internal class GpuSceneRenderer(
    private val maxDecoders: Int = 3,
    private val maxImageDimCap: Int = 720,
    private val exactMode: Boolean = false,
) {
    private data class OverlayEntry(
        val key: String,
        val texId: Int,
        val width: Int,
        val height: Int,
    )

    private var prog2D: GpuShaders.Program? = null
    private var progOes: GpuShaders.Program? = null
    private lateinit var posBuf: FloatBuffer
    private lateinit var uvBuf: FloatBuffer

    private val videoDecoders = object : LinkedHashMap<String, VideoSurfaceDecoder>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VideoSurfaceDecoder>): Boolean {
            if (size > maxDecoders) {
                eldest.value.release()
                return true
            }
            return false
        }
    }

    private val imageTextures = object : LinkedHashMap<String, Pair<Int, Pair<Int, Int>>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Int, Pair<Int, Int>>>): Boolean {
            if (size > 16) {
                GLES20.glDeleteTextures(1, intArrayOf(eldest.value.first), 0)
                return true
            }
            return false
        }
    }

    private val fallbackVideoTex = object : LinkedHashMap<String, Int>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean {
            if (size > 6) {
                GLES20.glDeleteTextures(1, intArrayOf(eldest.value), 0)
                return true
            }
            return false
        }
    }

    private val overlayTextures = object : LinkedHashMap<String, OverlayEntry>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, OverlayEntry>): Boolean {
            if (size > 24) {
                GLES20.glDeleteTextures(1, intArrayOf(eldest.value.texId), 0)
                return true
            }
            return false
        }
    }

    private val lutTextures = HashMap<String, Pair<Int, Int>>()

    private var fboIds = IntArray(2)
    private var fboTexIds = IntArray(2)
    private var fboW = 0
    private var fboH = 0

    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val flipYMatrix = FloatArray(16).apply {
        Matrix.setIdentityM(this, 0)
        Matrix.translateM(this, 0, 0f, 1f, 0f)
        Matrix.scaleM(this, 0, 1f, -1f, 1f)
    }
    private val identity4x4 = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val zeroVec4 = floatArrayOf(0f, 0f, 0f, 0f)
    private val projMatrix = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    private var lastDoc: JSONObject? = null
    private var cachedMediaMap: Map<String, JSONObject> = emptyMap()
    private var cachedFonts: Map<String, android.graphics.Typeface> = emptyMap()
    private val loggedFallbacks = HashSet<String>()

    fun initGl() {
        val (p, u) = GpuShaders.createQuadBuffers()
        posBuf = p
        uvBuf = u
        prog2D = GpuShaders.Program(external = false)
        progOes = GpuShaders.Program(external = true)
    }

    fun releaseGl() {
        videoDecoders.values.forEach { it.release() }
        videoDecoders.clear()
        imageTextures.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it.first), 0) }
        imageTextures.clear()
        fallbackVideoTex.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it), 0) }
        fallbackVideoTex.clear()
        overlayTextures.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0) }
        overlayTextures.clear()
        lutTextures.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it.first), 0) }
        lutTextures.clear()
        deleteFbos()
        prog2D?.release()
        prog2D = null
        progOes?.release()
        progOes = null
        lastDoc = null
        cachedMediaMap = emptyMap()
    }

    fun renderFrame(doc: JSONObject, timeUs: Long, w: Int, h: Int, motion: Motion) {
        val tl = doc.optJSONObject("timeline")
        val video = doc.optJSONObject("video") ?: JSONObject()
        val canvasArr = video.optJSONArray("canvas")
        val baseR = (canvasArr?.optInt(0, 0) ?: 0) / 255f
        val baseG = (canvasArr?.optInt(1, 0) ?: 0) / 255f
        val baseB = (canvasArr?.optInt(2, 0) ?: 0) / 255f
        val baseA = (canvasArr?.optInt(3, 255) ?: 255) / 255f

        val tracks = tl?.optJSONArray("tracks") ?: JSONArray()
        val clips = tl?.optJSONArray("clips") ?: JSONArray()
        val time = seconds(timeUs).coerceAtLeast(0.0)

        var hasPostEffect = false
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("kind") == "layer") {
                val s = c.optDouble("start", 0.0)
                val d = c.optDouble("duration", 0.0)
                if (time >= s && time < s + d) {
                    hasPostEffect = true
                    break
                }
            }
        }

        var activeFbo = 0
        if (hasPostEffect) {
            ensureFbos(w, h)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }

        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(baseR, baseG, baseB, baseA)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        Matrix.orthoM(projMatrix, 0, 0f, w.toFloat(), h.toFloat(), 0f, -1f, 1f)
        if (tl == null) return

        if (lastDoc !== doc) {
            val map = HashMap<String, JSONObject>()
            val mediaArr = doc.optJSONArray("media") ?: JSONArray()
            for (i in 0 until mediaArr.length()) {
                val m = mediaArr.getJSONObject(i)
                map[m.optString("id")] = m
            }
            cachedMediaMap = map
            cachedFonts = FrameCompositor.buildFontMap(doc)
            lastDoc = doc
        }
        val mediaMap = cachedMediaMap

        val scrubFast = !exactMode && motion == Motion.SCRUBBING
        val isPlaying = !exactMode && motion == Motion.PLAYING
        drawBackgroundGpu(tl, tracks, clips, mediaMap, time, w, h, scrubFast, isPlaying)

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
                if (time >= start && time < start + dur) activeInTrack.add(c)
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
                        drawVisualClipGpu(clip, m, atNorm, time - start, w, h, scrubFast, isPlaying)
                    }
                    "layer" -> {
                        val effs = clip.optJSONArray("videoEffects") ?: clip.optJSONArray("filters")
                        if (effs != null && hasPostEffect) {
                            for (ei in 0 until effs.length()) {
                                val link = effs.optJSONObject(ei) ?: continue
                                val srcTex = fboTexIds[activeFbo]
                                activeFbo = 1 - activeFbo
                                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[activeFbo])
                                GLES20.glViewport(0, 0, w, h)
                                GLES20.glClearColor(0f, 0f, 0f, 1f)
                                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                                drawEffectPass(srcTex, link.optString("id"), link.optJSONObject("params"), w, h)
                            }
                        }
                    }
                    "shape", "text" -> drawOverlayClipGpu(clip, atNorm, time - start, w, h, cachedFonts)
                }
            }
        }

        if (hasPostEffect) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            GLES20.glViewport(0, 0, w, h)
            GLES20.glDisable(GLES20.GL_BLEND)
            drawQuad2D(
                texId = fboTexIds[activeFbo], texMatrix = identityMatrix,
                cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
                rotDeg = 0f, flipH = false, flipV = false, cropRect = floatArrayOf(0f, 0f, 1f, 1f),
                opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                maskShape = -1, maskSize = 1f, maskInvert = false,
                effectMode = 0, effectAmount = 0f, tintColor = zeroVec4, flashColor = zeroVec4,
                texW = w, texH = h,
            )
            GLES20.glEnable(GLES20.GL_BLEND)
        }
    }

    private fun ensureFbos(w: Int, h: Int) {
        if (fboW == w && fboH == h && fboIds[0] != 0) return
        deleteFbos()
        fboW = w
        fboH = h
        PerfLog.i("Scene", "allocating ping-pong FBO ${w}x${h}")
        GLES20.glGenFramebuffers(2, fboIds, 0)
        GLES20.glGenTextures(2, fboTexIds, 0)
        for (i in 0..1) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexIds[i])
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[i])
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexIds[i], 0)
        }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
    }

    private fun deleteFbos() {
        if (fboIds[0] != 0 || fboIds[1] != 0) {
            GLES20.glDeleteFramebuffers(2, fboIds, 0)
            fboIds[0] = 0; fboIds[1] = 0
        }
        if (fboTexIds[0] != 0 || fboTexIds[1] != 0) {
            GLES20.glDeleteTextures(2, fboTexIds, 0)
            fboTexIds[0] = 0; fboTexIds[1] = 0
        }
        fboW = 0; fboH = 0
    }

    private fun drawBackgroundGpu(
        tl: JSONObject,
        tracks: JSONArray,
        clips: JSONArray,
        mediaMap: Map<String, JSONObject>,
        time: Double,
        w: Int,
        h: Int,
        scrubFast: Boolean,
        isPlaying: Boolean,
    ) {
        val extra = tl.optJSONObject("extra") ?: return
        val mainId = if (tracks.length() > 0) tracks.getJSONObject(0).optString("id") else ""
        var activeMain: JSONObject? = null
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) {
                val s = c.optDouble("start", 0.0)
                val d = c.optDouble("duration", 0.0)
                if (time >= s && time < s + d) {
                    activeMain = c
                    break
                }
            }
        }
        val perClip = activeMain?.let { extra.optJSONObject("capcraftBackgrounds")?.optJSONObject(it.optString("id")) }
        val bg = perClip ?: extra.optJSONObject("capcraftBackground") ?: return
        val imgDim = min(max(w, h), maxImageDimCap)
        when (bg.optString("kind")) {
            "color" -> {
                val c = FrameCompositor.parseColor(bg.optString("color"), Color.BLACK)
                GLES20.glClearColor(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f, Color.alpha(c) / 255f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            }
            "image" -> {
                val path = bg.optString("path")
                if (path.isNotEmpty()) {
                    val tex = getImageTexture(path, imgDim) ?: return
                    val scale = max(w.toFloat() / tex.second.first, h.toFloat() / tex.second.second)
                    drawQuad2D(
                        texId = tex.first, texMatrix = flipYMatrix,
                        cx = w * 0.5f, cy = h * 0.5f,
                        drawW = tex.second.first * scale, drawH = tex.second.second * scale,
                        rotDeg = 0f, flipH = false, flipV = false, cropRect = floatArrayOf(0f, 0f, 1f, 1f),
                        opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                        maskShape = -1, maskSize = 1f, maskInvert = false,
                        effectMode = 0, effectAmount = 0f, tintColor = zeroVec4, flashColor = zeroVec4,
                        texW = tex.second.first, texH = tex.second.second,
                    )
                }
            }
            "blur" -> {
                val level = bg.optInt("level", 2).coerceIn(1, 4)
                val main = activeMain ?: return
                val m = mediaMap[main.optString("mediaId")] ?: return
                val path = m.optString("path")
                if (path.isEmpty()) return
                val localSec = time - main.optDouble("start", 0.0)
                if (main.optString("kind") == "image") {
                    val tex = getImageTexture(path, imgDim) ?: return
                    val scale = max(w.toFloat() / tex.second.first, h.toFloat() / tex.second.second)
                    drawQuad2D(
                        texId = tex.first, texMatrix = flipYMatrix,
                        cx = w * 0.5f, cy = h * 0.5f,
                        drawW = tex.second.first * scale, drawH = tex.second.second * scale,
                        rotDeg = 0f, flipH = false, flipV = false, cropRect = floatArrayOf(0f, 0f, 1f, 1f),
                        opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                        maskShape = -1, maskSize = 1f, maskInvert = false,
                        effectMode = 2, effectAmount = level * 3.5f,
                        tintColor = zeroVec4, flashColor = zeroVec4,
                        texW = tex.second.first, texH = tex.second.second,
                    )
                } else {
                    val atUs = videoSourceTimeUs(main, localSec)
                    val dec = decoderFor(path)
                    if (dec.updateFrame(atUs, scrubFast, exactMode, isPlaying)) {
                        maybeEnqueueProxy(path, dec)
                        val vw = dec.videoWidth.coerceAtLeast(2)
                        val vh = dec.videoHeight.coerceAtLeast(2)
                        val scale = max(w.toFloat() / vw, h.toFloat() / vh)
                        drawQuadOes(
                            texId = dec.oesTexId, texMatrix = dec.texMatrix,
                            cx = w * 0.5f, cy = h * 0.5f,
                            drawW = vw * scale, drawH = vh * scale,
                            rotDeg = 0f, flipH = false, flipV = false, cropRect = floatArrayOf(0f, 0f, 1f, 1f),
                            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                            maskShape = -1, maskSize = 1f, maskInvert = false,
                            effectMode = 2, effectAmount = level * 3.5f,
                            flashColor = zeroVec4, texW = vw, texH = vh,
                        )
                    }
                }
            }
        }
    }

    private fun videoSourceTimeUs(clip: JSONObject, localTimeSec: Double): Long {
        val srcStart = clip.optDouble("sourceStart", 0.0)
        val speed = clip.optDouble("speed", 1.0).coerceAtLeast(0.1)
        val curve = clip.optJSONArray("speedCurve")
        val mediaOffset = if (curve != null && curve.length() >= 2) {
            val dur = clip.optDouble("duration", 1.0).coerceAtLeast(1e-6)
            val frac = (localTimeSec / dur).coerceIn(0.0, 1.0)
            localTimeSec * FrameCompositor.interpolateCurveSpeed(curve, frac)
        } else {
            localTimeSec * speed
        }
        return micros((srcStart + mediaOffset).coerceAtLeast(0.0))
    }

    private fun drawVisualClipGpu(
        clip: JSONObject,
        media: JSONObject,
        atNorm: Double,
        localTimeSec: Double,
        canvasW: Int,
        canvasH: Int,
        scrubFast: Boolean,
        isPlaying: Boolean,
    ) {
        val path = media.optString("path")
        if (path.isEmpty()) return
        val kind = clip.optString("kind")

        val scale = TimelineEngine.valueAt(clip, "scale", atNorm).toFloat()
        val ox = TimelineEngine.valueAt(clip, "offsetX", atNorm).toFloat()
        val oy = TimelineEngine.valueAt(clip, "offsetY", atNorm).toFloat()
        val rot = TimelineEngine.valueAt(clip, "rotation", atNorm).toFloat()
        var opacity = TimelineEngine.valueAt(clip, "opacity", atNorm).toFloat().coerceIn(0f, 1f)
        val stretchX = clip.optDouble("stretchX", 1.0).toFloat()
        val stretchY = clip.optDouble("stretchY", 1.0).toFloat()
        val flipH = clip.optBoolean("flipH", false)
        val flipV = clip.optBoolean("flipV", false)

        val crop = clip.optJSONObject("crop")
        val cL = (crop?.optDouble("left", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val cT = (crop?.optDouble("top", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val cR = (crop?.optDouble("right", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val cB = (crop?.optDouble("bottom", 0.0) ?: 0.0).toFloat().coerceIn(0f, 0.9f)
        val cropRect = floatArrayOf(cL, 1f - cT, 1f - cR, cB)

        val trans = clip.optJSONObject("transitionIn")
        var transOffsetX = 0f
        var transScale = 1f
        var flashWhite = 0f
        var flashBlack = 0f
        var wipeProg = 1.1f
        if (trans != null) {
            val tDur = trans.optDouble("duration", 0.5).coerceAtLeast(0.05)
            if (localTimeSec < tDur) {
                val p = (localTimeSec / tDur).toFloat().coerceIn(0f, 1f)
                val tid = trans.optString("id")
                when {
                    tid.contains("fade-black") -> { opacity *= p; flashBlack = (1f - p) * 0.65f }
                    tid.contains("fade-white") -> { opacity *= p; flashWhite = (1f - p) * 0.75f }
                    tid.contains("slide") || tid.contains("push") -> transOffsetX = (1f - p) * canvasW * 0.6f
                    tid.contains("zoom") -> transScale = 0.65f + 0.35f * p
                    tid.contains("wipe") || tid.contains("iris") -> wipeProg = p
                    else -> opacity *= p
                }
            }
        }
        val flashVec = when {
            flashWhite > 0.01f -> floatArrayOf(1f, 1f, 1f, flashWhite)
            flashBlack > 0.01f -> floatArrayOf(0f, 0f, 0f, flashBlack)
            else -> zeroVec4
        }

        val cm = FrameCompositor.buildColorMatrixForClip(clip)
        val (lutId, lutMix) = findLutOnClip(clip)

        val maskParams = FrameCompositor.findEffectParams(clip, "concat.mask")
        val maskShape = maskParams?.optInt("shape", 2) ?: -1
        val maskSize = maskParams?.optDouble("size", 0.6)?.toFloat()?.coerceAtLeast(0.05f) ?: 1f
        val maskInvert = maskParams?.optBoolean("invert", false) ?: false

        GpuShaders.applyBlendMode(clip.optString("blend"))

        val cx = (0.5f + ox) * canvasW + transOffsetX
        val cy = (0.5f + oy) * canvasH
        val imgDim = min(max(canvasW, canvasH), maxImageDimCap)

        if (kind == "image") {
            val tex = getImageTexture(path, imgDim) ?: return
            val effW = (tex.second.first * (1f - cL - cR)).coerceAtLeast(1f)
            val effH = (tex.second.second * (1f - cT - cB)).coerceAtLeast(1f)
            val fit = min(canvasW / effW, canvasH / effH)
            val drawW = effW * fit * scale * stretchX * transScale
            val drawH = effH * fit * scale * stretchY * transScale
            drawQuad2D(
                texId = tex.first, texMatrix = flipYMatrix,
                cx = cx, cy = cy, drawW = drawW, drawH = drawH,
                rotDeg = rot, flipH = flipH, flipV = flipV,
                cropRect = cropRect, opacity = opacity, wipeProg = wipeProg,
                cm = cm, lutId = lutId, lutMix = lutMix,
                maskShape = maskShape, maskSize = maskSize, maskInvert = maskInvert,
                effectMode = 0, effectAmount = 0f, tintColor = zeroVec4, flashColor = flashVec,
                texW = tex.second.first, texH = tex.second.second,
            )
        } else {
            val atUs = videoSourceTimeUs(clip, localTimeSec)
            val dec = decoderFor(path)
            if (dec.updateFrame(atUs, scrubFast, exactMode, isPlaying)) {
                maybeEnqueueProxy(path, dec)
                val mw = media.optInt("width", dec.videoWidth).let { if (it > 0) it else dec.videoWidth }.coerceAtLeast(2)
                val mh = media.optInt("height", dec.videoHeight).let { if (it > 0) it else dec.videoHeight }.coerceAtLeast(2)
                val effW = (mw * (1f - cL - cR)).coerceAtLeast(1f)
                val effH = (mh * (1f - cT - cB)).coerceAtLeast(1f)
                val fit = min(canvasW / effW, canvasH / effH)
                val drawW = effW * fit * scale * stretchX * transScale
                val drawH = effH * fit * scale * stretchY * transScale
                drawQuadOes(
                    texId = dec.oesTexId, texMatrix = dec.texMatrix,
                    cx = cx, cy = cy, drawW = drawW, drawH = drawH,
                    rotDeg = rot, flipH = flipH, flipV = flipV,
                    cropRect = cropRect, opacity = opacity, wipeProg = wipeProg,
                    cm = cm, lutId = lutId, lutMix = lutMix,
                    maskShape = maskShape, maskSize = maskSize, maskInvert = maskInvert,
                    effectMode = 0, effectAmount = 0f, flashColor = flashVec,
                    texW = mw, texH = mh,
                )
            } else {
                if (loggedFallbacks.add(path)) {
                    PerfLog.w("Scene", "CPU frame fallback triggered for '${path.substringAfterLast('/')}' exact=$exactMode scrub=$scrubFast")
                }
                val bmp = MediaProbe.decodeVideoFrame(path, atUs, imgDim) ?: return
                val texId = fallbackVideoTex[path] ?: 0
                val uploaded = GpuShaders.uploadBitmapTexture(bmp, texId)
                fallbackVideoTex[path] = uploaded
                val effW = (bmp.width * (1f - cL - cR)).coerceAtLeast(1f)
                val effH = (bmp.height * (1f - cT - cB)).coerceAtLeast(1f)
                val fit = min(canvasW / effW, canvasH / effH)
                drawQuad2D(
                    texId = uploaded, texMatrix = flipYMatrix,
                    cx = cx, cy = cy,
                    drawW = effW * fit * scale * stretchX * transScale,
                    drawH = effH * fit * scale * stretchY * transScale,
                    rotDeg = rot, flipH = flipH, flipV = flipV,
                    cropRect = cropRect, opacity = opacity, wipeProg = wipeProg,
                    cm = cm, lutId = lutId, lutMix = lutMix,
                    maskShape = maskShape, maskSize = maskSize, maskInvert = maskInvert,
                    effectMode = 0, effectAmount = 0f, tintColor = zeroVec4, flashColor = flashVec,
                    texW = bmp.width, texH = bmp.height,
                )
            }
        }
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun drawOverlayClipGpu(
        clip: JSONObject,
        atNorm: Double,
        localTimeSec: Double,
        w: Int,
        h: Int,
        fontsMap: Map<String, android.graphics.Typeface>,
    ) {
        val clipId = clip.optString("id")
        val hasKeys = clip.optJSONObject("keyframes")?.let { it.length() > 0 } == true
        val bucket = if (hasKeys) (atNorm * 60.0).roundToInt() else 0
        val key = "$clipId|${clip.toString().hashCode()}|$bucket|${w}x$h"
        var entry = overlayTextures[key]
        if (entry == null) {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            if (clip.optString("kind") == "shape") {
                FrameCompositor.drawShapeClip(canvas, clip, atNorm, w, h)
            } else {
                FrameCompositor.drawTextClip(canvas, clip, atNorm, localTimeSec, w, h, fontsMap)
            }
            val texId = GpuShaders.uploadBitmapTexture(bmp)
            bmp.recycle()
            entry = OverlayEntry(key, texId, w, h)
            overlayTextures[key] = entry
        }
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        drawQuad2D(
            texId = entry.texId, texMatrix = flipYMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, flipH = false, flipV = false, cropRect = floatArrayOf(0f, 0f, 1f, 1f),
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            maskShape = -1, maskSize = 1f, maskInvert = false,
            effectMode = 0, effectAmount = 0f, tintColor = zeroVec4, flashColor = zeroVec4,
            texW = w, texH = h,
        )
    }

    private fun drawEffectPass(srcTex: Int, effectId: String, params: JSONObject?, w: Int, h: Int) {
        val lut = EngineCatalogue.lut(effectId)
        val cm = if (lut == null) FrameCompositor.presetColorMatrix(effectId, params) else null
        val lutMix = if (lut != null) ((params?.optDouble("intensity", 100.0) ?: 100.0) / 100.0).toFloat().coerceIn(0f, 1f) else 0f
        var mode = 0
        var amount = 0f
        var tint = zeroVec4
        if (lut == null && cm == null) {
            val id = effectId.lowercase()
            when {
                "vignette" in id -> {
                    mode = 1
                    amount = ((params?.optDouble("strength", 60.0) ?: 60.0) / 100.0).toFloat().coerceIn(0.1f, 1f)
                }
                "blur" in id || "soft" in id -> { mode = 2; amount = 4f }
                "glow" in id || "bloom" in id || "dream" in id -> { mode = 3; amount = 5f }
                "pixel" in id || "mosaic" in id -> { mode = 4; amount = 1f }
                else -> {
                    val hash = (id.hashCode() and 0xFF)
                    mode = 5
                    tint = floatArrayOf(
                        (100 + (hash % 120)) / 255f,
                        (110 + ((hash * 3) % 100)) / 255f,
                        (120 + ((hash * 7) % 110)) / 255f,
                        32f / 255f,
                    )
                }
            }
        }
        GLES20.glDisable(GLES20.GL_BLEND)
        drawQuad2D(
            texId = srcTex, texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, flipH = false, flipV = false, cropRect = floatArrayOf(0f, 0f, 1f, 1f),
            opacity = 1f, wipeProg = 1.1f, cm = cm,
            lutId = if (lut != null) effectId else null, lutMix = lutMix,
            maskShape = -1, maskSize = 1f, maskInvert = false,
            effectMode = mode, effectAmount = amount, tintColor = tint, flashColor = zeroVec4,
            texW = w, texH = h,
        )
        GLES20.glEnable(GLES20.GL_BLEND)
    }

    private fun findLutOnClip(clip: JSONObject): Pair<String?, Float> {
        val arrs = listOf(clip.optJSONArray("filters"), clip.optJSONArray("videoEffects"))
        for (arr in arrs) {
            if (arr == null) continue
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id")
                if (EngineCatalogue.lut(id) != null) {
                    val p = o.optJSONObject("params")
                    val mix = ((p?.optDouble("intensity", 100.0) ?: 100.0) / 100.0).toFloat().coerceIn(0f, 1f)
                    return id to mix
                }
            }
        }
        return null to 0f
    }

    private fun decoderFor(sourcePath: String): VideoSurfaceDecoder {
        val playPath = if (!exactMode) ProxyManager.resolveForPreview(sourcePath) else sourcePath
        if (playPath != sourcePath) {
            videoDecoders.remove(sourcePath)?.release()
        }
        return videoDecoders[playPath] ?: VideoSurfaceDecoder(playPath).also { videoDecoders[playPath] = it }
    }

    private fun maybeEnqueueProxy(sourcePath: String, dec: VideoSurfaceDecoder) {
        if (!exactMode && dec.path == sourcePath && dec.videoWidth > 0 && dec.videoHeight > 0) {
            ProxyManager.enqueueIfHeavy(sourcePath, dec.videoWidth, dec.videoHeight, dec.videoFps)
        }
    }

    private fun getImageTexture(path: String, maxDim: Int): Pair<Int, Pair<Int, Int>>? {
        val key = "$path#$maxDim"
        imageTextures[key]?.let { return it }
        val bmp = MediaProbe.decodeImage(path, maxDim) ?: return null
        val texId = GpuShaders.uploadBitmapTexture(bmp)
        return (texId to (bmp.width to bmp.height)).also { imageTextures[key] = it }
    }

    private fun drawQuad2D(
        texId: Int, texMatrix: FloatArray, cx: Float, cy: Float, drawW: Float, drawH: Float,
        rotDeg: Float, flipH: Boolean, flipV: Boolean, cropRect: FloatArray,
        opacity: Float, wipeProg: Float, cm: ColorMatrix?, lutId: String?, lutMix: Float,
        maskShape: Int, maskSize: Float, maskInvert: Boolean,
        effectMode: Int, effectAmount: Float, tintColor: FloatArray, flashColor: FloatArray,
        texW: Int, texH: Int,
    ) {
        val prog = prog2D ?: return
        drawQuadInternal(
            prog, GLES20.GL_TEXTURE_2D, texId, texMatrix,
            cx, cy, drawW, drawH, rotDeg, flipH, flipV, cropRect,
            opacity, wipeProg, cm, lutId, lutMix, maskShape, maskSize, maskInvert,
            effectMode, effectAmount, tintColor, flashColor, texW, texH,
        )
    }

    private fun drawQuadOes(
        texId: Int, texMatrix: FloatArray, cx: Float, cy: Float, drawW: Float, drawH: Float,
        rotDeg: Float, flipH: Boolean, flipV: Boolean, cropRect: FloatArray,
        opacity: Float, wipeProg: Float, cm: ColorMatrix?, lutId: String?, lutMix: Float,
        maskShape: Int, maskSize: Float, maskInvert: Boolean,
        effectMode: Int, effectAmount: Float, flashColor: FloatArray,
        texW: Int, texH: Int,
    ) {
        val prog = progOes ?: return
        drawQuadInternal(
            prog, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId, texMatrix,
            cx, cy, drawW, drawH, rotDeg, flipH, flipV, cropRect,
            opacity, wipeProg, cm, lutId, lutMix, maskShape, maskSize, maskInvert,
            effectMode, effectAmount, zeroVec4, flashColor, texW, texH,
        )
    }

    private fun drawQuadInternal(
        prog: GpuShaders.Program, target: Int, texId: Int, texMatrix: FloatArray,
        cx: Float, cy: Float, drawW: Float, drawH: Float,
        rotDeg: Float, flipH: Boolean, flipV: Boolean, cropRect: FloatArray,
        opacity: Float, wipeProg: Float, cm: ColorMatrix?, lutId: String?, lutMix: Float,
        maskShape: Int, maskSize: Float, maskInvert: Boolean,
        effectMode: Int, effectAmount: Float, tintColor: FloatArray, flashColor: FloatArray,
        texW: Int, texH: Int,
    ) {
        GLES20.glUseProgram(prog.id)

        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.translateM(modelMatrix, 0, cx, cy, 0f)
        if (rotDeg != 0f) Matrix.rotateM(modelMatrix, 0, rotDeg, 0f, 0f, 1f)
        Matrix.scaleM(modelMatrix, 0, drawW * if (flipH) -1f else 1f, drawH * if (flipV) -1f else 1f, 1f)
        Matrix.multiplyMM(mvpMatrix, 0, projMatrix, 0, modelMatrix, 0)

        GLES20.glUniformMatrix4fv(prog.uMvpMatrix, 1, false, mvpMatrix, 0)
        GLES20.glUniformMatrix4fv(prog.uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform4fv(prog.uCropRect, 1, cropRect, 0)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, texId)
        GLES20.glUniform1i(prog.uTexture, 0)

        GLES20.glUniform1f(prog.uOpacity, opacity)
        GLES20.glUniform1f(prog.uWipeProg, wipeProg)

        if (cm != null) {
            val (mat, off) = GpuShaders.colorMatrixToGl(cm)
            GLES20.glUniform1i(prog.uHasColorMatrix, 1)
            GLES20.glUniformMatrix4fv(prog.uColorMatrix, 1, false, mat, 0)
            GLES20.glUniform4fv(prog.uColorOffset, 1, off, 0)
        } else {
            GLES20.glUniform1i(prog.uHasColorMatrix, 0)
            GLES20.glUniformMatrix4fv(prog.uColorMatrix, 1, false, identity4x4, 0)
            GLES20.glUniform4fv(prog.uColorOffset, 1, zeroVec4, 0)
        }

        val lutPair = if (lutId != null && lutMix > 0.001f) {
            lutTextures[lutId] ?: EngineCatalogue.lut(lutId)?.let { lut ->
                (GpuShaders.uploadLutTexture(lut) to lut.size).also { lutTextures[lutId] = it }
            }
        } else null

        if (lutPair != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutPair.first)
            GLES20.glUniform1i(prog.uLutTex, 1)
            GLES20.glUniform1f(prog.uLutSize, lutPair.second.toFloat())
            GLES20.glUniform1f(prog.uLutMix, lutMix)
        } else {
            GLES20.glUniform1f(prog.uLutMix, 0f)
            GLES20.glUniform1f(prog.uLutSize, 2f)
        }

        GLES20.glUniform1i(prog.uMaskShape, maskShape)
        GLES20.glUniform1f(prog.uMaskSize, maskSize)
        GLES20.glUniform1i(prog.uMaskInvert, if (maskInvert) 1 else 0)

        GLES20.glUniform1i(prog.uEffectMode, effectMode)
        GLES20.glUniform1f(prog.uEffectAmount, effectAmount)
        GLES20.glUniform2f(prog.uTexelSize, 1f / texW.coerceAtLeast(1), 1f / texH.coerceAtLeast(1))
        GLES20.glUniform4fv(prog.uTintColor, 1, tintColor, 0)
        GLES20.glUniform4fv(prog.uFlashColor, 1, flashColor, 0)

        posBuf.position(0)
        uvBuf.position(0)
        GLES20.glEnableVertexAttribArray(prog.aPos)
        GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, 0, posBuf)
        GLES20.glEnableVertexAttribArray(prog.aTexCoord)
        GLES20.glVertexAttribPointer(prog.aTexCoord, 2, GLES20.GL_FLOAT, false, 0, uvBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(prog.aPos)
        GLES20.glDisableVertexAttribArray(prog.aTexCoord)
        GLES20.glBindTexture(target, 0)
    }
}
