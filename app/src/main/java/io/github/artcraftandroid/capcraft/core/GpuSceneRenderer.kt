package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.PorterDuff
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.Matrix
import org.json.JSONArray
import org.json.JSONObject
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Shared OpenGL ES 3.0 / 2.0 multi-pass scene compositor used by both [GpuPreviewRenderer] (TextureView preview)
 * and [ExportEngine] (hardware-accelerated GPU export onto MediaCodec's input Surface).
 *
 * Features:
 * - Native `GL_TEXTURE_3D` trilinear LUT grading on ES 3.0 (with 2D atlas fallback on ES 2.0).
 * - 3-FBO ping-pong multi-pass pipeline (separable 2-pass Gaussian blur, multi-pass Bloom/Halation/Corona,
 *   and shader-evaluated blend modes against live backdrop FBO).
 * - 2.5D perspective transform (`rotateX`, `rotateY`, `rotation`, `zOffset`) + optional 2D camera rig.
 * - Real-time GPU Chroma/Luma key and full geometric SDF masks.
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

    private data class MaskSpec(
        val shape: Int = -1,
        val rect: FloatArray = floatArrayOf(0.5f, 0.5f, 0.5f, 0.5f),
        val extra: FloatArray = floatArrayOf(0f, 0f, 0f, 0f),
    )

    private data class KeySpec(
        val mode: Int = 0,
        val color: FloatArray = floatArrayOf(0f, 1f, 0f, 1f),
        val params: FloatArray = floatArrayOf(0f, 0f, 0f, 0f),
    )

    private data class ClipShaderFx(
        val mode: Int = GpuShaders.EFFECT_NONE,
        val amount: Float = 0f,
        val dirX: Float = 1f,
        val dirY: Float = 0f,
        val params: FloatArray = floatArrayOf(0f, 0f, 0f, 0f),
        val tint: FloatArray = floatArrayOf(0f, 0f, 0f, 0f),
    )

    private var prog2D: GpuShaders.Program? = null
    private var progOes: GpuShaders.Program? = null
    private lateinit var posBuf: FloatBuffer
    private lateinit var uvBuf: FloatBuffer

    @Volatile var lastActiveLayerCount: Int = 0
        private set

    private fun effectiveMaxDecoders(): Int =
        if (exactMode) maxDecoders else AutoAdaptiveGovernor.budgets().maxPreviewDecoders

    private fun effectiveMaxImageDim(): Int =
        if (exactMode) maxImageDimCap else AutoAdaptiveGovernor.budgets().maxPreviewImageDim

    private val videoDecoders = object : LinkedHashMap<String, VideoSurfaceDecoder>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VideoSurfaceDecoder>): Boolean {
            if (size > effectiveMaxDecoders()) {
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

    private data class DynamicTexSlot(
        var texId: Int = 0,
        var lastBmpHash: Int = 0,
        var width: Int = 0,
        var height: Int = 0,
    )

    private val dynamicLayerTextures = HashMap<String, DynamicTexSlot>()
    private val cutoutTextures = object : LinkedHashMap<String, Int>(24, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>): Boolean {
            if (size > 24) {
                GLES20.glDeleteTextures(1, intArrayOf(eldest.value), 0)
                return true
            }
            return false
        }
    }

    private val lutTextures3D = HashMap<String, Pair<Int, Int>>()
    private val lutTextures2D = HashMap<String, Pair<Int, Int>>()

    private var fboIds = IntArray(3)
    private var fboTexIds = IntArray(3)
    private var fboW = 0
    private var fboH = 0
    private var activeFbo = 0
    private var curVpW = 1
    private var curVpH = 1

    private val identityMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val flipYMatrix = FloatArray(16).apply {
        Matrix.setIdentityM(this, 0)
        Matrix.translateM(this, 0, 0f, 1f, 0f)
        Matrix.scaleM(this, 0, 1f, -1f, 1f)
    }
    private val identity4x4 = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
    private val zeroVec4 = floatArrayOf(0f, 0f, 0f, 0f)
    private val unitCropRect = floatArrayOf(0f, 0f, 1f, 1f)
    private val projOrtho = FloatArray(16)
    private val projPersp = FloatArray(16)
    private val modelMatrix = FloatArray(16)
    private val mvpMatrix = FloatArray(16)

    // Scene-level 2D camera state for the active frame
    private var camPanX = 0f
    private var camPanY = 0f
    private var camZoom = 1f
    private var camRot = 0f

    private var lastDoc: JSONObject? = null
    private var cachedMediaMap: Map<String, JSONObject> = emptyMap()
    private var cachedFonts: Map<String, android.graphics.Typeface> = emptyMap()
    private val loggedFallbacks = HashSet<String>()

    fun initGl(es3Supported: Boolean = false) {
        val (p, u) = GpuShaders.createQuadBuffers()
        posBuf = p
        uvBuf = u
        prog2D = GpuShaders.Program(external = false, es3Requested = es3Supported)
        progOes = GpuShaders.Program(external = true, es3Requested = es3Supported)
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
        dynamicLayerTextures.values.forEach { if (it.texId != 0) GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0) }
        dynamicLayerTextures.clear()
        cutoutTextures.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it), 0) }
        cutoutTextures.clear()
        lutTextures3D.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it.first), 0) }
        lutTextures3D.clear()
        lutTextures2D.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it.first), 0) }
        lutTextures2D.clear()
        deleteFbos()
        prog2D?.release()
        prog2D = null
        progOes?.release()
        progOes = null
        lastDoc = null
        cachedMediaMap = emptyMap()
    }

    fun renderFrame(doc: JSONObject, timeUs: Long, w: Int, h: Int, motion: Motion) {
        if (!exactMode && AutoAdaptiveGovernor.consumePendingGlTrim()) {
            fallbackVideoTex.values.forEach { GLES20.glDeleteTextures(1, intArrayOf(it), 0) }
            fallbackVideoTex.clear()
            while (imageTextures.size > 4) {
                val eldest = imageTextures.entries.firstOrNull() ?: break
                imageTextures.remove(eldest.key)?.let { GLES20.glDeleteTextures(1, intArrayOf(it.first), 0) }
            }
            while (overlayTextures.size > 6) {
                val eldest = overlayTextures.entries.firstOrNull() ?: break
                overlayTextures.remove(eldest.key)?.let { GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0) }
            }
            dynamicLayerTextures.values.forEach { if (it.texId != 0) GLES20.glDeleteTextures(1, intArrayOf(it.texId), 0) }
            dynamicLayerTextures.clear()
            while (cutoutTextures.size > 6) {
                val eldest = cutoutTextures.entries.firstOrNull() ?: break
                cutoutTextures.remove(eldest.key)?.let { GLES20.glDeleteTextures(1, intArrayOf(it), 0) }
            }
        }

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

        val deferSecondary = !exactMode && AutoAdaptiveGovernor.shouldDeferSecondaryShaders(motion)
        var hasPostEffect = false
        var hasBlendLayer = false
        var hasMultiPassBg = false
        var activeLayers = 0
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val s = c.optDouble("start", 0.0)
            val d = c.optDouble("duration", 0.0)
            if (time >= s && time < s + d) {
                activeLayers++
                val kind = c.optString("kind")
                if (kind == "layer" && !deferSecondary) {
                    hasPostEffect = true
                }
                if (GpuShaders.blendModeIndex(c.optString("blend")) != GpuShaders.BLEND_NORMAL) {
                    hasBlendLayer = true
                }
            }
        }
        val extraBg = tl?.optJSONObject("extra")?.optJSONObject("capcraftBackground")
        if (extraBg?.optString("kind") == "blur" && !deferSecondary && motion != Motion.SCRUBBING) {
            hasMultiPassBg = true
        }
        lastActiveLayerCount = activeLayers

        val renderScale = if (exactMode) 1.0f else AutoAdaptiveGovernor.effectivePreviewRenderScale(motion)
        val rw = if (renderScale < 0.98f) {
            even((w * renderScale).roundToInt().coerceAtLeast(160).coerceAtMost(w).toUInt()).toInt()
        } else {
            w
        }
        val rh = if (renderScale < 0.98f) {
            even((h * renderScale).roundToInt().coerceAtLeast(160).coerceAtMost(h).toUInt()).toInt()
        } else {
            h
        }
        val useOffscreen = hasPostEffect || hasBlendLayer || hasMultiPassBg || rw != w || rh != h

        activeFbo = 0
        if (useOffscreen) {
            ensureFbos(rw, rh)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
        } else {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        }

        curVpW = rw
        curVpH = rh
        updateCameraRig(tl, time)

        GLES20.glViewport(0, 0, rw, rh)
        GLES20.glDisable(GLES20.GL_CULL_FACE)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glClearColor(baseR, baseG, baseB, baseA)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)

        setProjectionMatrices(rw, rh)
        if (tl == null) {
            if (useOffscreen) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            }
            return
        }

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
        drawBackgroundGpu(tl, tracks, clips, mediaMap, time, rw, rh, scrubFast, isPlaying, useOffscreen && !deferSecondary)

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

            val tlExtra = tl.optJSONObject("extra")
            for (clip in activeInTrack) {
                val kind = clip.optString("kind")
                val start = clip.optDouble("start", 0.0)
                val dur = clip.optDouble("duration", 0.0).coerceAtLeast(1e-6)
                val atNorm = ((time - start) / dur).coerceIn(0.0, 1.0)
                when (kind) {
                    "video", "image" -> {
                        val m = mediaMap[clip.optString("mediaId")] ?: continue
                        drawVisualClipGpu(clip, m, tlExtra, atNorm, time - start, time.toFloat(), rw, rh, scrubFast, isPlaying, useOffscreen)
                    }
                    "layer" -> {
                        val effs = clip.optJSONArray("videoEffects") ?: clip.optJSONArray("filters")
                        if (effs != null && hasPostEffect) {
                            for (ei in 0 until effs.length()) {
                                val link = effs.optJSONObject(ei) ?: continue
                                runPostEffectPass(
                                    effectId = link.optString("id"),
                                    params = link.optJSONObject("params"),
                                    timeSec = time.toFloat(),
                                    w = rw,
                                    h = rh,
                                    deferMultiPass = deferSecondary,
                                )
                            }
                        }
                    }
                    "shape", "text" -> drawOverlayClipGpu(clip, atNorm, time - start, time.toFloat(), rw, rh, cachedFonts, useOffscreen)
                    "svg", "lottie", "model3d", "threejs", "rive" -> drawDynamicLayerGpu(clip, kind, atNorm, time - start, time.toFloat(), rw, rh, scrubFast, useOffscreen)
                }
            }
        }

        if (useOffscreen) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            curVpW = w
            curVpH = h
            GLES20.glViewport(0, 0, w, h)
            setProjectionMatrices(w, h)
            GLES20.glDisable(GLES20.GL_BLEND)
            drawQuad2D(
                texId = fboTexIds[activeFbo], texMatrix = identityMatrix,
                cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
                rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
                flipH = false, flipV = false, cropRect = unitCropRect,
                opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                mask = MaskSpec(), key = KeySpec(), fx = ClipShaderFx(), timeSec = time.toFloat(),
                blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
                texW = rw, texH = rh,
            )
            GLES20.glEnable(GLES20.GL_BLEND)
        }
    }

    private fun updateCameraRig(tl: JSONObject?, timeSec: Double) {
        val cam = tl?.optJSONObject("extra")?.optJSONObject("camera")
        if (cam == null) {
            camPanX = 0f; camPanY = 0f; camZoom = 1f; camRot = 0f
            return
        }
        val hasKeys = cam.optJSONArray("keys")?.let { it.length() > 0 } == true
        if (hasKeys) {
            val dur = cam.optDouble("duration", 10.0).coerceAtLeast(0.1)
            val at = (timeSec / dur).coerceIn(0.0, 1.0)
            camPanX = TimelineEngine.valueAt(cam, "offsetX", at).toFloat()
            camPanY = TimelineEngine.valueAt(cam, "offsetY", at).toFloat()
            camZoom = TimelineEngine.valueAt(cam, "scale", at).toFloat().coerceIn(0.25f, 4f)
            camRot = TimelineEngine.valueAt(cam, "rotation", at).toFloat()
        } else {
            camPanX = cam.optDouble("panX", cam.optDouble("offsetX", 0.0)).toFloat()
            camPanY = cam.optDouble("panY", cam.optDouble("offsetY", 0.0)).toFloat()
            camZoom = cam.optDouble("zoom", cam.optDouble("scale", 1.0)).toFloat().coerceIn(0.25f, 4f)
            camRot = cam.optDouble("rotation", 0.0).toFloat()
        }
        val shake = cam.optDouble("shake", 0.0).toFloat()
        if (shake > 0.001f) {
            val t = timeSec.toFloat() * 11f
            camPanX += sin(t * 1.7f) * shake * 0.02f
            camPanY += cos(t * 2.3f) * shake * 0.02f
        }
    }

    private fun setProjectionMatrices(w: Int, h: Int) {
        Matrix.orthoM(projOrtho, 0, 0f, w.toFloat(), h.toFloat(), 0f, -1f, 1f)
        val camDist = max(w, h).coerceAtLeast(2).toFloat() * 1.45f
        val near = camDist * 0.1f
        val far = camDist * 6.0f
        val halfW = (w * 0.5f) * (near / camDist)
        val halfH = (h * 0.5f) * (near / camDist)
        Matrix.frustumM(projPersp, 0, -halfW, halfW, halfH, -halfH, near, far)
    }

    private fun ensureFbos(w: Int, h: Int) {
        if (fboW == w && fboH == h && fboIds[0] != 0) return
        deleteFbos()
        fboW = w
        fboH = h
        PerfLog.i("Scene", "allocating 3 ping-pong FBOs ${w}x${h}")
        GLES20.glGenFramebuffers(3, fboIds, 0)
        GLES20.glGenTextures(3, fboTexIds, 0)
        for (i in 0..2) {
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
        if (fboIds.any { it != 0 }) {
            GLES20.glDeleteFramebuffers(3, fboIds, 0)
            fboIds.fill(0)
        }
        if (fboTexIds.any { it != 0 }) {
            GLES20.glDeleteTextures(3, fboTexIds, 0)
            fboTexIds.fill(0)
        }
        fboW = 0
        fboH = 0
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
        canMultiPassBlur: Boolean,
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
        val imgDim = min(max(w, h), effectiveMaxImageDim())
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
                        rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
                        flipH = false, flipV = false, cropRect = unitCropRect,
                        opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                        mask = MaskSpec(), key = KeySpec(), fx = ClipShaderFx(), timeSec = time.toFloat(),
                        blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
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
                val inlineBlur = if (canMultiPassBlur) ClipShaderFx() else ClipShaderFx(mode = GpuShaders.EFFECT_BLUR_FAST, amount = level * 3.5f)
                var drewSource = false
                if (main.optString("kind") == "image") {
                    val tex = getImageTexture(path, imgDim) ?: return
                    val scale = max(w.toFloat() / tex.second.first, h.toFloat() / tex.second.second)
                    drawQuad2D(
                        texId = tex.first, texMatrix = flipYMatrix,
                        cx = w * 0.5f, cy = h * 0.5f,
                        drawW = tex.second.first * scale, drawH = tex.second.second * scale,
                        rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
                        flipH = false, flipV = false, cropRect = unitCropRect,
                        opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                        mask = MaskSpec(), key = KeySpec(), fx = inlineBlur, timeSec = time.toFloat(),
                        blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
                        texW = tex.second.first, texH = tex.second.second,
                    )
                    drewSource = true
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
                            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
                            flipH = false, flipV = false, cropRect = unitCropRect,
                            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
                            mask = MaskSpec(), key = KeySpec(), fx = inlineBlur, timeSec = time.toFloat(),
                            blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
                            texW = vw, texH = vh,
                        )
                        drewSource = true
                    }
                }
                if (drewSource && canMultiPassBlur) {
                    runSeparableBlurPasses(radiusPx = level * 4.5f, w = w, h = h)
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
        tlExtra: JSONObject?,
        atNorm: Double,
        localTimeSec: Double,
        timelineTimeSec: Float,
        canvasW: Int,
        canvasH: Int,
        scrubFast: Boolean,
        isPlaying: Boolean,
        offscreenActive: Boolean,
    ) {
        val path = media.optString("path")
        if (path.isEmpty()) return
        val kind = clip.optString("kind")

        var scale = TimelineEngine.valueAt(clip, "scale", atNorm).toFloat()
        var ox = TimelineEngine.valueAt(clip, "offsetX", atNorm).toFloat()
        var oy = TimelineEngine.valueAt(clip, "offsetY", atNorm).toFloat()
        var rot = TimelineEngine.valueAt(clip, "rotation", atNorm).toFloat()
        val rotX = TimelineEngine.valueAt(clip, "rotateX", atNorm).toFloat()
        val rotY = TimelineEngine.valueAt(clip, "rotateY", atNorm).toFloat()
        val zOffset = TimelineEngine.valueAt(clip, "zOffset", atNorm).toFloat()
        var opacity = TimelineEngine.valueAt(clip, "opacity", atNorm).toFloat().coerceIn(0f, 1f)
        val stretchX = clip.optDouble("stretchX", 1.0).toFloat()
        val stretchY = clip.optDouble("stretchY", 1.0).toFloat()
        val flipH = clip.optBoolean("flipH", false)
        val flipV = clip.optBoolean("flipV", false)

        // Apply dynamic clip-level motion FX (`capcraft.shake`, `capcraft.pulse`, `capcraft.swing`, `capcraft.zoom-in`)
        val tSec = localTimeSec.toFloat()
        FrameCompositor.findEffectParams(clip, "capcraft.shake")?.let { p ->
            val amt = (p.optDouble("amount", 20.0).toFloat() / 1080f)
            val spd = p.optDouble("speed", 5.0).toFloat() * 6f
            ox += sin(tSec * spd * 1.3f) * amt
            oy += cos(tSec * spd * 1.7f) * amt
        }
        FrameCompositor.findEffectParams(clip, "capcraft.pulse")?.let { p ->
            val amt = (p.optDouble("amount", 15.0).toFloat() / 100f)
            val spd = p.optDouble("speed", 1.0).toFloat() * 2f * PI.toFloat()
            scale *= (1f + amt * 0.5f * (1f + sin(tSec * spd)))
        }
        FrameCompositor.findEffectParams(clip, "capcraft.swing")?.let { p ->
            val ang = p.optDouble("angle", 8.0).toFloat()
            val spd = p.optDouble("speed", 1.0).toFloat() * 2f * PI.toFloat()
            rot += sin(tSec * spd) * ang
        }
        FrameCompositor.findEffectParams(clip, "capcraft.zoom-in")?.let { p ->
            val rate = (p.optDouble("rate", 6.0).toFloat() / 100f)
            scale *= (1f + rate * tSec)
        }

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
                val rawP = (localTimeSec / tDur).coerceIn(0.0, 1.0)
                val p = TimelineEngine.cubicBezierY(rawP, 0.25, 0.1, 0.25, 1.0).toFloat()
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

        val cm = buildClipColorMatrixWithDeflicker(clip, path, localTimeSec, tlExtra)
        val (lutId, lutMix) = findLutOnClip(clip)
        val mask = resolveMaskSpec(clip)
        val keySpec = resolveKeySpec(clip)
        val srcTimeUs = if (kind == "image") 0L else videoSourceTimeUs(clip, localTimeSec)
        val inlineFx = resolveClipInlineFx(clip, path, localTimeSec, srcTimeUs, tlExtra)
        val cutoutTexId = if (inlineFx.mode == GpuShaders.EFFECT_BODY) {
            val bodyEntry = tlExtra?.optJSONObject("capcraftBody")?.optJSONObject(clip.optString("id"))
            val bodyMaskPath = PoseFaceEngine.resolveBodyMaskPath(bodyEntry, localTimeSec)
            if (bodyMaskPath != null) uploadMaskTexturePath(bodyMaskPath) else resolveCutoutTexId(clip, localTimeSec)
        } else {
            resolveCutoutTexId(clip, localTimeSec)
        }

        val rawBlend = GpuShaders.blendModeIndex(clip.optString("blend"))
        val useShaderBlend = offscreenActive && rawBlend != GpuShaders.BLEND_NORMAL
        val blendBackdrop = if (useShaderBlend) prepareBlendBackdrop(canvasW, canvasH, timelineTimeSec) else 0
        if (useShaderBlend) GLES20.glDisable(GLES20.GL_BLEND) else applyGlBlendFallback(rawBlend)

        val cx = (0.5f + ox) * canvasW + transOffsetX
        val cy = (0.5f + oy) * canvasH
        val imgDim = min(max(canvasW, canvasH), effectiveMaxImageDim())

        if (kind == "image") {
            val tex = getImageTexture(path, imgDim)
            if (tex != null) {
                val effW = (tex.second.first * (1f - cL - cR)).coerceAtLeast(1f)
                val effH = (tex.second.second * (1f - cT - cB)).coerceAtLeast(1f)
                val fit = min(canvasW / effW, canvasH / effH)
                val drawW = effW * fit * scale * stretchX * transScale
                val drawH = effH * fit * scale * stretchY * transScale
                drawQuad2D(
                    texId = tex.first, texMatrix = flipYMatrix,
                    cx = cx, cy = cy, drawW = drawW, drawH = drawH,
                    rotDeg = rot, rotX = rotX, rotY = rotY, zOffset = zOffset, use25D = true,
                    flipH = flipH, flipV = flipV, cropRect = cropRect,
                    opacity = opacity, wipeProg = wipeProg, cm = cm, lutId = lutId, lutMix = lutMix,
                    mask = mask, key = keySpec, fx = inlineFx, timeSec = timelineTimeSec,
                    blendMode = if (useShaderBlend) rawBlend else GpuShaders.BLEND_NORMAL,
                    backdropTexId = blendBackdrop, flashColor = flashVec,
                    texW = tex.second.first, texH = tex.second.second,
                    cutoutTexId = cutoutTexId,
                )
            }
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
                    rotDeg = rot, rotX = rotX, rotY = rotY, zOffset = zOffset, use25D = true,
                    flipH = flipH, flipV = flipV, cropRect = cropRect,
                    opacity = opacity, wipeProg = wipeProg, cm = cm, lutId = lutId, lutMix = lutMix,
                    mask = mask, key = keySpec, fx = inlineFx, timeSec = timelineTimeSec,
                    blendMode = if (useShaderBlend) rawBlend else GpuShaders.BLEND_NORMAL,
                    backdropTexId = blendBackdrop, flashColor = flashVec,
                    texW = mw, texH = mh,
                    cutoutTexId = cutoutTexId,
                )
                maybeBlendSlowMoNeighborGpu(
                    clip = clip, path = path, tlExtra = tlExtra,
                    atUs = atUs, scrubFast = scrubFast, imgDim = imgDim,
                    cx = cx, cy = cy, drawW = drawW, drawH = drawH,
                    rotDeg = rot, rotX = rotX, rotY = rotY, zOffset = zOffset,
                    flipH = flipH, flipV = flipV, cropRect = cropRect,
                    opacity = opacity, wipeProg = wipeProg, cm = cm, lutId = lutId, lutMix = lutMix,
                    mask = mask, key = keySpec, fx = inlineFx, timeSec = timelineTimeSec,
                    cutoutTexId = cutoutTexId,
                )
            } else {
                if (loggedFallbacks.add(path)) {
                    PerfLog.w("Scene", "CPU frame fallback triggered for '${path.substringAfterLast('/')}' exact=$exactMode scrub=$scrubFast")
                }
                val bmp = MediaProbe.decodeVideoFrame(path, atUs, imgDim)
                if (bmp != null) {
                    val texId = fallbackVideoTex[path] ?: 0
                    val uploaded = GpuShaders.uploadBitmapTexture(bmp, texId)
                    fallbackVideoTex[path] = uploaded
                    val effW = (bmp.width * (1f - cL - cR)).coerceAtLeast(1f)
                    val effH = (bmp.height * (1f - cT - cB)).coerceAtLeast(1f)
                    val fit = min(canvasW / effW, canvasH / effH)
                    val drawW = effW * fit * scale * stretchX * transScale
                    val drawH = effH * fit * scale * stretchY * transScale
                    drawQuad2D(
                        texId = uploaded, texMatrix = flipYMatrix,
                        cx = cx, cy = cy,
                        drawW = drawW,
                        drawH = drawH,
                        rotDeg = rot, rotX = rotX, rotY = rotY, zOffset = zOffset, use25D = true,
                        flipH = flipH, flipV = flipV, cropRect = cropRect,
                        opacity = opacity, wipeProg = wipeProg, cm = cm, lutId = lutId, lutMix = lutMix,
                        mask = mask, key = keySpec, fx = inlineFx, timeSec = timelineTimeSec,
                        blendMode = if (useShaderBlend) rawBlend else GpuShaders.BLEND_NORMAL,
                        backdropTexId = blendBackdrop, flashColor = flashVec,
                        texW = bmp.width, texH = bmp.height,
                        cutoutTexId = cutoutTexId,
                    )
                    maybeBlendSlowMoNeighborGpu(
                        clip = clip, path = path, tlExtra = tlExtra,
                        atUs = atUs, scrubFast = scrubFast, imgDim = imgDim,
                        cx = cx, cy = cy, drawW = drawW, drawH = drawH,
                        rotDeg = rot, rotX = rotX, rotY = rotY, zOffset = zOffset,
                        flipH = flipH, flipV = flipV, cropRect = cropRect,
                        opacity = opacity, wipeProg = wipeProg, cm = cm, lutId = lutId, lutMix = lutMix,
                        mask = mask, key = keySpec, fx = inlineFx, timeSec = timelineTimeSec,
                        cutoutTexId = cutoutTexId,
                    )
                }
            }
        }
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun drawOverlayClipGpu(
        clip: JSONObject,
        atNorm: Double,
        localTimeSec: Double,
        timelineTimeSec: Float,
        w: Int,
        h: Int,
        fontsMap: Map<String, android.graphics.Typeface>,
        offscreenActive: Boolean,
    ) {
        val clipId = clip.optString("id")
        val kind = clip.optString("kind")
        val hasWordReveal = FrameCompositor.findEffectParams(clip, "capcraft.word-reveal") != null
        val revealBucket = if (hasWordReveal) (localTimeSec * 24.0).roundToInt() else 0
        val fxHash = clip.optJSONArray("videoEffects")?.toString()?.hashCode() ?: 0
        val styleHash = if (kind == "shape") {
            (clip.optJSONObject("shape")?.toString()?.hashCode() ?: 0) * 31 + fxHash
        } else {
            ((clip.optJSONObject("text")?.toString()?.hashCode() ?: 0) * 31 + fxHash) * 31 + fontsMap.size
        }
        val key = "$clipId|$styleHash|$revealBucket|${w}x$h"
        var entry = overlayTextures[key]
        if (entry == null) {
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            if (kind == "shape") {
                FrameCompositor.drawShapeClip(canvas, clip, atNorm, w, h, identityTransform = true)
            } else {
                FrameCompositor.drawTextClip(canvas, clip, atNorm, localTimeSec, w, h, fontsMap, identityTransform = true)
            }
            val texId = GpuShaders.uploadBitmapTexture(bmp)
            bmp.recycle()
            entry = OverlayEntry(key, texId, w, h)
            overlayTextures[key] = entry
        }

        val scale = TimelineEngine.valueAt(clip, "scale", atNorm).toFloat()
        val ox = TimelineEngine.valueAt(clip, "offsetX", atNorm).toFloat()
        val oy = TimelineEngine.valueAt(clip, "offsetY", atNorm).toFloat()
        val rot = TimelineEngine.valueAt(clip, "rotation", atNorm).toFloat()
        val rotX = TimelineEngine.valueAt(clip, "rotateX", atNorm).toFloat()
        val rotY = TimelineEngine.valueAt(clip, "rotateY", atNorm).toFloat()
        val zOffset = TimelineEngine.valueAt(clip, "zOffset", atNorm).toFloat()
        val opacity = TimelineEngine.valueAt(clip, "opacity", atNorm).toFloat().coerceIn(0f, 1f)
        val stretchX = if (kind == "shape") clip.optDouble("stretchX", 1.0).toFloat() else 1f
        val stretchY = if (kind == "shape") clip.optDouble("stretchY", 1.0).toFloat() else 1f

        val rawBlend = GpuShaders.blendModeIndex(clip.optString("blend"))
        val useShaderBlend = offscreenActive && rawBlend != GpuShaders.BLEND_NORMAL
        val blendBackdrop = if (useShaderBlend) prepareBlendBackdrop(w, h, timelineTimeSec) else 0
        if (useShaderBlend) GLES20.glDisable(GLES20.GL_BLEND) else applyGlBlendFallback(rawBlend)

        drawQuad2D(
            texId = entry.texId, texMatrix = flipYMatrix,
            cx = (0.5f + ox) * w, cy = (0.5f + oy) * h,
            drawW = w * scale * stretchX, drawH = h * scale * stretchY,
            rotDeg = rot, rotX = rotX, rotY = rotY, zOffset = zOffset, use25D = true,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = opacity, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(), fx = ClipShaderFx(), timeSec = timelineTimeSec,
            blendMode = if (useShaderBlend) rawBlend else GpuShaders.BLEND_NORMAL,
            backdropTexId = blendBackdrop, flashColor = zeroVec4,
            texW = w, texH = h,
        )
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    private fun drawDynamicLayerGpu(
        clip: JSONObject,
        kind: String,
        atNorm: Double,
        localTimeSec: Double,
        timelineTimeSec: Float,
        canvasW: Int,
        canvasH: Int,
        scrubFast: Boolean,
        offscreenActive: Boolean,
    ) {
        val clipId = clip.optString("id")
        val targetDim = min(max(canvasW, canvasH), effectiveMaxImageDim()).coerceIn(128, 1080)
        val bmp = when (kind) {
            "svg" -> {
                val c = clip.optJSONObject("svg") ?: JSONObject()
                VectorAnimationEngine.renderSvgBitmap(
                    sourceKey = c.optString("source").ifBlank { "svg.hud_frame" },
                    targetSize = targetDim,
                    localTimeSec = localTimeSec,
                    animMode = c.optString("anim", "none"),
                    tintColorHex = c.optString("tint"),
                    speed = c.optDouble("speed", 1.0),
                )
            }
            "lottie" -> {
                val c = clip.optJSONObject("lottie") ?: JSONObject()
                VectorAnimationEngine.renderLottieBitmap(
                    sourceKey = c.optString("source").ifBlank { "lottie.pulse_ring" },
                    targetSize = targetDim,
                    localTimeSec = localTimeSec,
                    speed = c.optDouble("speed", 1.0),
                    loop = c.optBoolean("loop", true),
                    reverse = c.optBoolean("reverse", false),
                    tintColorHex = c.optString("tint"),
                    exactMode = exactMode,
                )
            }
            "model3d" -> Filament3DEngine.renderClipBitmap(clip, localTimeSec, targetDim, exactMode = exactMode, scrubFast = scrubFast)
            "rive" -> RiveEngine.renderClipBitmap(clip, localTimeSec, targetDim, exactMode = exactMode, scrubFast = scrubFast)
            else -> ThreeJsBridgeEngine.renderClipBitmap(clip, localTimeSec, targetDim, exactMode = exactMode, scrubFast = scrubFast)
        } ?: return
        if (bmp.isRecycled) return

        val slot = dynamicLayerTextures.getOrPut(clipId) { DynamicTexSlot() }
        val bmpHash = System.identityHashCode(bmp)
        if (slot.texId == 0 || slot.lastBmpHash != bmpHash || slot.width != bmp.width || slot.height != bmp.height) {
            slot.texId = GpuShaders.uploadBitmapTexture(bmp, slot.texId)
            slot.lastBmpHash = bmpHash
            slot.width = bmp.width
            slot.height = bmp.height
        }

        val scale = TimelineEngine.valueAt(clip, "scale", atNorm).toFloat()
        val ox = TimelineEngine.valueAt(clip, "offsetX", atNorm).toFloat()
        val oy = TimelineEngine.valueAt(clip, "offsetY", atNorm).toFloat()
        val rot = TimelineEngine.valueAt(clip, "rotation", atNorm).toFloat()
        val rotX = TimelineEngine.valueAt(clip, "rotateX", atNorm).toFloat()
        val rotY = TimelineEngine.valueAt(clip, "rotateY", atNorm).toFloat()
        val zOffset = TimelineEngine.valueAt(clip, "zOffset", atNorm).toFloat()
        val opacity = TimelineEngine.valueAt(clip, "opacity", atNorm).toFloat().coerceIn(0f, 1f)
        val stretchX = clip.optDouble("stretchX", 1.0).toFloat()
        val stretchY = clip.optDouble("stretchY", 1.0).toFloat()
        val flipH = clip.optBoolean("flipH", false)
        val flipV = clip.optBoolean("flipV", false)

        val fit = min(canvasW.toFloat() / slot.width.coerceAtLeast(1), canvasH.toFloat() / slot.height.coerceAtLeast(1))
        val drawW = slot.width * fit * scale * stretchX
        val drawH = slot.height * fit * scale * stretchY

        val cm = FrameCompositor.buildColorMatrixForClip(clip)
        val (lutId, lutMix) = findLutOnClip(clip)
        val mask = resolveMaskSpec(clip)
        val keySpec = resolveKeySpec(clip)
        val inlineFx = resolveInlineShaderFx(clip)

        val rawBlend = GpuShaders.blendModeIndex(clip.optString("blend"))
        val useShaderBlend = offscreenActive && rawBlend != GpuShaders.BLEND_NORMAL
        val blendBackdrop = if (useShaderBlend) prepareBlendBackdrop(canvasW, canvasH, timelineTimeSec) else 0
        if (useShaderBlend) GLES20.glDisable(GLES20.GL_BLEND) else applyGlBlendFallback(rawBlend)

        drawQuad2D(
            texId = slot.texId, texMatrix = flipYMatrix,
            cx = (0.5f + ox) * canvasW, cy = (0.5f + oy) * canvasH,
            drawW = drawW, drawH = drawH,
            rotDeg = rot, rotX = rotX, rotY = rotY, zOffset = zOffset, use25D = true,
            flipH = flipH, flipV = flipV, cropRect = unitCropRect,
            opacity = opacity, wipeProg = 1.1f, cm = cm, lutId = lutId, lutMix = lutMix,
            mask = mask, key = keySpec, fx = inlineFx, timeSec = timelineTimeSec,
            blendMode = if (useShaderBlend) rawBlend else GpuShaders.BLEND_NORMAL,
            backdropTexId = blendBackdrop, flashColor = zeroVec4,
            texW = slot.width, texH = slot.height,
        )
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
    }

    /**
     * Prepares `dstFbo` as an exact copy of the current scene FBO (`activeFbo`) so a shader-blended
     * overlay only overwrites pixels inside its quad while reading unmodified backdrop pixels.
     */
    private fun prepareBlendBackdrop(w: Int, h: Int, timeSec: Float): Int {
        val backdropTex = fboTexIds[activeFbo]
        val dstFbo = (activeFbo + 1) % 3
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[dstFbo])
        GLES20.glViewport(0, 0, w, h)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawQuad2D(
            texId = backdropTex, texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(), fx = ClipShaderFx(), timeSec = timeSec,
            blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = w, texH = h,
        )
        activeFbo = dstFbo
        return backdropTex
    }

    private fun runSeparableBlurPasses(radiusPx: Float, w: Int, h: Int) {
        val stepScale = (radiusPx / 4.0f).coerceIn(0.6f, 12.0f)
        val tmp = (activeFbo + 1) % 3
        val dst = (activeFbo + 2) % 3
        GLES20.glDisable(GLES20.GL_BLEND)

        // Horizontal pass
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[tmp])
        GLES20.glViewport(0, 0, w, h)
        drawQuad2D(
            texId = fboTexIds[activeFbo], texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(),
            fx = ClipShaderFx(mode = GpuShaders.EFFECT_BLUR_SEPARABLE, amount = stepScale, dirX = 1f, dirY = 0f),
            timeSec = 0f, blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = w, texH = h,
        )

        // Vertical pass
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[dst])
        GLES20.glViewport(0, 0, w, h)
        drawQuad2D(
            texId = fboTexIds[tmp], texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(),
            fx = ClipShaderFx(mode = GpuShaders.EFFECT_BLUR_SEPARABLE, amount = stepScale, dirX = 0f, dirY = 1f),
            timeSec = 0f, blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = w, texH = h,
        )

        activeFbo = dst
        GLES20.glEnable(GLES20.GL_BLEND)
    }

    private fun runBloomPasses(
        threshold: Float,
        radiusPx: Float,
        amount: Float,
        tint: FloatArray,
        w: Int,
        h: Int,
    ) {
        val origTex = fboTexIds[activeFbo]
        val t1 = (activeFbo + 1) % 3
        val t2 = (activeFbo + 2) % 3
        val stepScale = (radiusPx / 4.0f).coerceIn(0.8f, 10.0f)
        GLES20.glDisable(GLES20.GL_BLEND)

        // Pass 1: Bright-pass threshold extract -> t1
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[t1])
        GLES20.glViewport(0, 0, w, h)
        drawQuad2D(
            texId = origTex, texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(),
            fx = ClipShaderFx(
                mode = GpuShaders.EFFECT_BRIGHT_EXTRACT,
                amount = 1.25f,
                params = floatArrayOf(threshold, 0f, 0f, 0f),
                tint = tint,
            ),
            timeSec = 0f, blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = w, texH = h,
        )

        // Pass 2: Blur H -> t2
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[t2])
        drawQuad2D(
            texId = fboTexIds[t1], texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(),
            fx = ClipShaderFx(mode = GpuShaders.EFFECT_BLUR_SEPARABLE, amount = stepScale, dirX = 1f, dirY = 0f),
            timeSec = 0f, blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = w, texH = h,
        )

        // Pass 3: Blur V -> t1
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[t1])
        drawQuad2D(
            texId = fboTexIds[t2], texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(),
            fx = ClipShaderFx(mode = GpuShaders.EFFECT_BLUR_SEPARABLE, amount = stepScale, dirX = 0f, dirY = 1f),
            timeSec = 0f, blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = w, texH = h,
        )

        // Pass 4: Composite blurred glow + crisp original -> t2
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[t2])
        drawQuad2D(
            texId = fboTexIds[t1], texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = null, lutId = null, lutMix = 0f,
            mask = MaskSpec(), key = KeySpec(),
            fx = ClipShaderFx(mode = GpuShaders.EFFECT_BLOOM_COMPOSITE, amount = amount),
            timeSec = 0f, blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = origTex, flashColor = zeroVec4,
            texW = w, texH = h,
        )

        activeFbo = t2
        GLES20.glEnable(GLES20.GL_BLEND)
    }

    private fun runPostEffectPass(
        effectId: String,
        params: JSONObject?,
        timeSec: Float,
        w: Int,
        h: Int,
        deferMultiPass: Boolean,
    ) {
        val lut = EngineCatalogue.lut(effectId)
        val cm = if (lut == null) FrameCompositor.presetColorMatrix(effectId, params) else null
        val lutMix = if (lut != null) ((params?.optDouble("intensity", 100.0) ?: 100.0) / 100.0).toFloat().coerceIn(0f, 1f) else 0f

        val id = effectId.lowercase()
        if (!deferMultiPass && lut == null && cm == null) {
            when {
                "gaussian-blur" in id || "blur" in id || "soft" in id -> {
                    val r = (params?.optDouble("radius", 14.0) ?: 14.0).toFloat().coerceIn(2f, 50f)
                    runSeparableBlurPasses(r, w, h)
                    return
                }
                "glow" in id || "bloom" in id || "dream" in id -> {
                    val amt = ((params?.optDouble("amount", 50.0) ?: 50.0) / 100.0).toFloat().coerceIn(0.1f, 1.5f)
                    val speed = (params?.optDouble("speed", 0.0) ?: 0.0).toFloat()
                    val pulse = if ("pulse" in id && speed > 0f) (0.75f + 0.25f * sin(timeSec * speed * 2f * PI.toFloat())) else 1f
                    runBloomPasses(threshold = 0.52f, radiusPx = 18f, amount = amt * pulse, tint = zeroVec4, w = w, h = h)
                    return
                }
                "halation" in id -> {
                    val thr = ((params?.optDouble("threshold", 55.0) ?: 55.0) / 100.0).toFloat().coerceIn(0.2f, 0.95f)
                    val rad = (params?.optDouble("radius", 22.0) ?: 22.0).toFloat().coerceIn(4f, 60f)
                    val amt = ((params?.optDouble("amount", 45.0) ?: 45.0) / 100.0).toFloat().coerceIn(0.05f, 1.2f)
                    runBloomPasses(threshold = thr, radiusPx = rad, amount = amt, tint = floatArrayOf(1.0f, 0.36f, 0.16f, 0.85f), w = w, h = h)
                    return
                }
                "corona" in id -> {
                    val thr = ((params?.optDouble("threshold", 60.0) ?: 60.0) / 100.0).toFloat().coerceIn(0.2f, 0.95f)
                    val rad = (params?.optDouble("radius", 18.0) ?: 18.0).toFloat().coerceIn(4f, 60f)
                    val amt = ((params?.optDouble("amount", 55.0) ?: 55.0) / 100.0).toFloat().coerceIn(0.05f, 1.2f)
                    runBloomPasses(threshold = thr, radiusPx = rad, amount = amt, tint = floatArrayOf(0.55f, 0.82f, 1.0f, 0.78f), w = w, h = h)
                    return
                }
            }
        }

        val fx = if (lut == null && cm == null) mapEffectIdToShader(id, params) else ClipShaderFx()
        val srcTex = fboTexIds[activeFbo]
        val nextFbo = (activeFbo + 1) % 3
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[nextFbo])
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_BLEND)
        drawQuad2D(
            texId = srcTex, texMatrix = identityMatrix,
            cx = w * 0.5f, cy = h * 0.5f, drawW = w.toFloat(), drawH = h.toFloat(),
            rotDeg = 0f, rotX = 0f, rotY = 0f, zOffset = 0f, use25D = false,
            flipH = false, flipV = false, cropRect = unitCropRect,
            opacity = 1f, wipeProg = 1.1f, cm = cm,
            lutId = if (lut != null) effectId else null, lutMix = lutMix,
            mask = MaskSpec(), key = KeySpec(), fx = fx, timeSec = timeSec,
            blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = w, texH = h,
        )
        GLES20.glEnable(GLES20.GL_BLEND)
        activeFbo = nextFbo
    }

    private fun mapEffectIdToShader(idLower: String, params: JSONObject?): ClipShaderFx = when {
        "vignette" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_VIGNETTE,
            amount = ((params?.optDouble("strength", 60.0) ?: 60.0) / 100.0).toFloat().coerceIn(0.1f, 1f),
        )
        "sharpen" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_SHARPEN,
            amount = (params?.optDouble("amount", 1.0) ?: 1.0).toFloat().coerceIn(0.1f, 3.0f),
        )
        "chromatic" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_CHROMATIC,
            amount = (params?.optDouble("shift", 6.0) ?: 6.0).toFloat().coerceIn(1f, 28f),
        )
        "motion-blur" in idLower -> {
            val angRad = Math.toRadians(params?.optDouble("angle", 0.0) ?: 0.0)
            ClipShaderFx(
                mode = GpuShaders.EFFECT_MOTION_BLUR,
                amount = (params?.optDouble("length", 18.0) ?: 18.0).toFloat().coerceIn(2f, 60f),
                dirX = cos(angRad).toFloat(),
                dirY = sin(angRad).toFloat(),
            )
        }
        "glitch" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_GLITCH,
            amount = ((params?.optDouble("amount", 50.0) ?: 50.0) / 100.0).toFloat().coerceIn(0.05f, 1f),
        )
        "vhs" in idLower || "crt" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_VHS_CRT,
            amount = ((params?.optDouble("amount", params.optDouble("bleed", 60.0)) ?: 60.0) / 100.0).toFloat().coerceIn(0.1f, 1f),
        )
        "grain" in idLower || "old-film" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_GRAIN,
            amount = ((params?.optDouble("grain", params.optDouble("amount", 22.0)) ?: 22.0) / 100.0).toFloat().coerceIn(0.03f, 0.6f),
        )
        "fisheye" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_FISHEYE,
            amount = ((params?.optDouble("strength", 50.0) ?: 50.0) / 100.0).toFloat().coerceIn(0.05f, 1f),
        )
        "wave" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_WAVE,
            amount = (params?.optDouble("amount", 16.0) ?: 16.0).toFloat().coerceIn(1f, 60f),
        )
        "kaleidoscope" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_KALEIDOSCOPE,
            amount = (params?.optDouble("segments", 6.0) ?: 6.0).toFloat().coerceIn(3f, 12f),
        )
        "posterize" in idLower || "comic" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_POSTERIZE,
            amount = (params?.optDouble("levels", 4.0) ?: 4.0).toFloat().coerceIn(2f, 8f),
        )
        "invert" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_INVERT,
            amount = ((params?.optDouble("amount", 100.0) ?: 100.0) / 100.0).toFloat().coerceIn(0f, 1f),
        )
        "halftone" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_HALFTONE,
            amount = (params?.optDouble("size", 8.0) ?: 8.0).toFloat().coerceIn(4f, 40f),
        )
        "rainbow" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_RAINBOW,
            amount = ((params?.optDouble("amount", 60.0) ?: 60.0) / 100.0).toFloat().coerceIn(0.1f, 1f),
        )
        "mirror" in idLower -> ClipShaderFx(mode = GpuShaders.EFFECT_MIRROR_SPLIT, amount = 1f)
        "split-screen" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_MIRROR_SPLIT,
            amount = (params?.optDouble("panels", 3.0) ?: 3.0).toFloat().coerceIn(2f, 6f),
        )
        "blur" in idLower || "soft" in idLower -> ClipShaderFx(mode = GpuShaders.EFFECT_BLUR_FAST, amount = 4f)
        "glow" in idLower || "bloom" in idLower || "dream" in idLower -> ClipShaderFx(mode = GpuShaders.EFFECT_GLOW_FAST, amount = 5f)
        "pixel" in idLower || "mosaic" in idLower -> ClipShaderFx(
            mode = GpuShaders.EFFECT_PIXELATE,
            amount = (64f - (params?.optDouble("size", 16.0) ?: 16.0).toFloat() * 0.7f).coerceIn(10f, 48f),
        )
        else -> {
            val hash = (idLower.hashCode() and 0xFF)
            ClipShaderFx(
                mode = GpuShaders.EFFECT_TINT,
                tint = floatArrayOf(
                    (100 + (hash % 120)) / 255f,
                    (110 + ((hash * 3) % 100)) / 255f,
                    (120 + ((hash * 7) % 110)) / 255f,
                    32f / 255f,
                ),
            )
        }
    }

    private fun buildClipColorMatrixWithDeflicker(
        clip: JSONObject,
        path: String,
        localTimeSec: Double,
        tlExtra: JSONObject?,
    ): ColorMatrix? {
        val baseCm = FrameCompositor.buildColorMatrixForClip(clip)
        val gain = resolveDeflickerGain(tlExtra, path, localTimeSec)
        if (abs(gain - 1f) < 0.005f) return baseCm
        val gainCm = ColorMatrix(
            floatArrayOf(
                gain, 0f, 0f, 0f, 0f,
                0f, gain, 0f, 0f, 0f,
                0f, 0f, gain, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        return if (baseCm != null) ColorMatrix(baseCm).apply { postConcat(gainCm) } else gainCm
    }

    private fun resolveDeflickerGain(tlExtra: JSONObject?, path: String, localTimeSec: Double): Float {
        val dfMap = tlExtra?.optJSONObject("capcraftDeflickered") ?: return 1f
        if (!dfMap.has(path)) return 1f
        val obj = dfMap.optJSONObject(path) ?: return 1f
        val samples = obj.optJSONArray("samples") ?: return 1f
        if (samples.length() == 0) return 1f
        var prevAt = samples.getJSONObject(0).optDouble("at", 0.0)
        var prevGain = samples.getJSONObject(0).optDouble("gain", 1.0)
        if (localTimeSec <= prevAt || samples.length() == 1) return prevGain.toFloat().coerceIn(0.75f, 1.35f)
        for (i in 1 until samples.length()) {
            val s = samples.getJSONObject(i)
            val at = s.optDouble("at", prevAt)
            val gain = s.optDouble("gain", 1.0)
            if (localTimeSec <= at) {
                val f = ((localTimeSec - prevAt) / (at - prevAt).coerceAtLeast(1e-5)).coerceIn(0.0, 1.0)
                return (prevGain + (gain - prevGain) * f).toFloat().coerceIn(0.75f, 1.35f)
            }
            prevAt = at
            prevGain = gain
        }
        return prevGain.toFloat().coerceIn(0.75f, 1.35f)
    }

    private fun resolveClipInlineFx(
        clip: JSONObject,
        path: String,
        localTimeSec: Double,
        srcTimeUs: Long,
        tlExtra: JSONObject?,
    ): ClipShaderFx {
        // 1. Body effect (`capcraftBody[clipId]`) takes precedence when active on foreground+background
        val bodyEntry = tlExtra?.optJSONObject("capcraftBody")?.optJSONObject(clip.optString("id"))
        val bodyKind = bodyEntry?.optString("kind").orEmpty()
        if (bodyKind.isNotEmpty() && bodyKind != "none") {
            val code = bodyKindCode(bodyKind)
            if (code > 0) {
                return ClipShaderFx(
                    mode = GpuShaders.EFFECT_BODY,
                    amount = 1f,
                    params = floatArrayOf(code.toFloat(), 0f, 0f, 0f),
                )
            }
        }

        // 2. Retouch (`capcraft.retouch`) constrained by ML Kit face oval
        FrameCompositor.findEffectParams(clip, "capcraft.retouch")?.let { rp ->
            val soften = (rp.optDouble("soften", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            val brighten = (rp.optDouble("brighten", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            if (soften > 0.01f || brighten > 0.01f) {
                val subj = PoseFaceEngine.getOrDetect(path, srcTimeUs, bmp = null, blocking = exactMode)
                val face = subj?.faceBounds?.firstOrNull()
                val fCx = face?.centerX() ?: 0f
                val fCy = face?.centerY() ?: 0f
                val fR = face?.let { max(it.width(), it.height()) * 0.65f } ?: 0f
                return ClipShaderFx(
                    mode = GpuShaders.EFFECT_RETOUCH,
                    amount = soften,
                    params = floatArrayOf(brighten, fCx, fCy, fR),
                )
            }
        }

        // 3. Per-clip Motion Blur (`capcraftBlurred[path]`)
        val mb = tlExtra?.optJSONObject("capcraftBlurred")?.optJSONObject(path)
        if (mb != null) {
            val blur = (mb.optDouble("blur", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            val blend = (mb.optDouble("blend", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
            if (blur > 0.01f && blend > 0.01f) {
                val times = mb.optInt("times", 1).coerceIn(1, 2)
                val dirMode = mb.optInt("direction", 0)
                val dirFlag = when (dirMode) {
                    1 -> 1f
                    2 -> -1f
                    else -> 0f
                }
                val angleDeg = mb.optDouble("angleDeg", 0.0)
                val mag = mb.optDouble("magnitude", 0.9).toFloat().coerceIn(0.3f, 2.2f)
                val rad = Math.toRadians(angleDeg)
                val pxAmount = (blur * blend * times * (12f + 22f * mag)).coerceIn(2f, 64f)
                return ClipShaderFx(
                    mode = GpuShaders.EFFECT_MOTION_BLUR,
                    amount = pxAmount,
                    dirX = cos(rad).toFloat(),
                    dirY = sin(rad).toFloat(),
                    params = floatArrayOf(dirFlag, 0f, 0f, 0f),
                )
            }
        }

        return resolveInlineShaderFx(clip)
    }

    private fun maybeBlendSlowMoNeighborGpu(
        clip: JSONObject,
        path: String,
        tlExtra: JSONObject?,
        atUs: Long,
        scrubFast: Boolean,
        imgDim: Int,
        cx: Float,
        cy: Float,
        drawW: Float,
        drawH: Float,
        rotDeg: Float,
        rotX: Float,
        rotY: Float,
        zOffset: Float,
        flipH: Boolean,
        flipV: Boolean,
        cropRect: FloatArray,
        opacity: Float,
        wipeProg: Float,
        cm: ColorMatrix?,
        lutId: String?,
        lutMix: Float,
        mask: MaskSpec,
        key: KeySpec,
        fx: ClipShaderFx,
        timeSec: Float,
        cutoutTexId: Int,
    ) {
        if (scrubFast) return
        val sm = tlExtra?.optJSONObject("capcraftSmoothed") ?: return
        if (!sm.has(path)) return
        val speed = clip.optDouble("speed", 1.0)
        if (speed >= 0.95) return
        val stepUs = (sm.optJSONObject(path)?.optLong("stepUs", 33_333L) ?: 33_333L).coerceIn(16_000L, 66_667L)
        val rem = (atUs % stepUs).toFloat() / stepUs
        if (rem < 0.08f || rem > 0.92f) return
        if (!exactMode && opacity < 0.05f) return
        val neighborUs = ((atUs / stepUs) + 1L) * stepUs
        val neighborBmp = MediaProbe.decodeVideoFrame(path, neighborUs, min(imgDim, 720)) ?: return
        val slowKey = "$path#slowmo"
        val uploaded = GpuShaders.uploadBitmapTexture(neighborBmp, fallbackVideoTex[slowKey] ?: 0)
        fallbackVideoTex[slowKey] = uploaded
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        drawQuad2D(
            texId = uploaded, texMatrix = flipYMatrix,
            cx = cx, cy = cy, drawW = drawW, drawH = drawH,
            rotDeg = rotDeg, rotX = rotX, rotY = rotY, zOffset = zOffset, use25D = true,
            flipH = flipH, flipV = flipV, cropRect = cropRect,
            opacity = (opacity * rem).coerceIn(0f, 1f),
            wipeProg = wipeProg, cm = cm, lutId = lutId, lutMix = lutMix,
            mask = mask, key = key, fx = fx, timeSec = timeSec,
            blendMode = GpuShaders.BLEND_NORMAL, backdropTexId = 0, flashColor = zeroVec4,
            texW = neighborBmp.width, texH = neighborBmp.height, cutoutTexId = cutoutTexId,
        )
    }

    private fun bodyKindCode(kind: String): Int = when (kind.lowercase()) {
        "blur" -> 1
        "pop" -> 2
        "spot" -> 3
        "neon" -> 4
        "aura" -> 5
        "lines" -> 6
        "dream" -> 7
        "trippy" -> 8
        "glitch" -> 9
        "comic" -> 10
        else -> 0
    }

    private fun resolveInlineShaderFx(clip: JSONObject): ClipShaderFx {
        val ve = clip.optJSONArray("videoEffects") ?: return ClipShaderFx()
        for (i in 0 until ve.length()) {
            val o = ve.optJSONObject(i) ?: continue
            val id = o.optString("id").lowercase()
            if (id in INLINE_SKIP_IDS) continue
            val p = o.optJSONObject("params")
            if (EngineCatalogue.lut(o.optString("id")) != null) continue
            if (FrameCompositor.presetColorMatrix(o.optString("id"), p) != null) continue
            return mapEffectIdToShader(id, p)
        }
        return ClipShaderFx()
    }

    private fun resolveMaskSpec(clip: JSONObject): MaskSpec {
        val p = FrameCompositor.findEffectParams(clip, "concat.mask") ?: return MaskSpec()
        val shape = p.optInt("shape", 2)
        val cx = (p.optDouble("x", 50.0).toFloat() / 100f).coerceIn(0f, 1f)
        val cy = (p.optDouble("y", 50.0).toFloat() / 100f).coerceIn(0f, 1f)
        val legacySize = p.optDouble("size", 0.6).toFloat() * 100f
        val hw = ((p.optDouble("width", legacySize.toDouble()).toFloat() / 100f) * 0.5f).coerceAtLeast(0.02f)
        val hh = ((p.optDouble("height", legacySize.toDouble()).toFloat() / 100f) * 0.5f).coerceAtLeast(0.02f)
        val rotRad = Math.toRadians(p.optDouble("rotation", 0.0)).toFloat()
        val feather = (p.optDouble("feather", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
        val round = (p.optDouble("round", 0.0).toFloat() / 100f).coerceIn(0f, 1f)
        val invert = if (p.optBoolean("invert", false) || p.optDouble("invert", 0.0) >= 0.5) 1f else 0f
        return MaskSpec(
            shape = shape,
            rect = floatArrayOf(cx, cy, hw, hh),
            extra = floatArrayOf(rotRad, feather, round, invert),
        )
    }

    private fun resolveKeySpec(clip: JSONObject): KeySpec {
        FrameCompositor.findEffectParams(clip, "concat.chroma-key")?.let { p ->
            val rawCol = p.optDouble("color", 11616511.0).toLong().toInt()
            val r = Color.red(rawCol) / 255f
            val g = Color.green(rawCol) / 255f
            val b = Color.blue(rawCol) / 255f
            val sim = (p.optDouble("similarity", 30.0).toFloat() / 100f).coerceIn(0.02f, 0.95f)
            val soft = (p.optDouble("softness", 10.0).toFloat() / 100f).coerceIn(0.01f, 0.65f)
            val spill = (p.optDouble("spill", 50.0).toFloat() / 100f).coerceIn(0f, 1f)
            return KeySpec(mode = 1, color = floatArrayOf(r, g, b, 1f), params = floatArrayOf(sim, soft, spill, 0f))
        }
        FrameCompositor.findEffectParams(clip, "concat.luma-key")?.let { p ->
            val thr = (p.optDouble("threshold", 10.0).toFloat() / 100f).coerceIn(0.01f, 0.98f)
            val soft = (p.optDouble("softness", 10.0).toFloat() / 100f).coerceIn(0.01f, 0.5f)
            val inv = if (p.optDouble("invert", 0.0) >= 0.5 || p.optBoolean("invert", false)) 1f else 0f
            return KeySpec(mode = 2, params = floatArrayOf(thr, soft, inv, 0f))
        }
        return KeySpec()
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

    private fun applyGlBlendFallback(mode: Int) {
        when (mode) {
            GpuShaders.BLEND_MULTIPLY -> GLES20.glBlendFunc(GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            GpuShaders.BLEND_SCREEN -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_COLOR)
            GpuShaders.BLEND_ADD -> GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE)
            else -> GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        }
    }

    private fun resolveCutoutTexId(clip: JSONObject, localTimeSec: Double): Int {
        val maskPath = CutoutMasks.resolveMaskPath(clip, localTimeSec) ?: return 0
        return uploadMaskTexturePath(maskPath)
    }

    private fun uploadMaskTexturePath(maskPath: String): Int {
        val file = java.io.File(maskPath)
        if (!file.isFile) return 0
        val key = "$maskPath#${file.lastModified()}#${file.length()}"
        cutoutTextures[key]?.let { return it }
        val bmp = android.graphics.BitmapFactory.decodeFile(maskPath) ?: return 0
        val texId = GpuShaders.uploadBitmapTexture(bmp)
        bmp.recycle()
        cutoutTextures[key] = texId
        return texId
    }

    private fun drawQuad2D(
        texId: Int, texMatrix: FloatArray, cx: Float, cy: Float, drawW: Float, drawH: Float,
        rotDeg: Float, rotX: Float, rotY: Float, zOffset: Float, use25D: Boolean,
        flipH: Boolean, flipV: Boolean, cropRect: FloatArray,
        opacity: Float, wipeProg: Float, cm: ColorMatrix?, lutId: String?, lutMix: Float,
        mask: MaskSpec, key: KeySpec, fx: ClipShaderFx, timeSec: Float,
        blendMode: Int, backdropTexId: Int, flashColor: FloatArray,
        texW: Int, texH: Int, cutoutTexId: Int = 0,
    ) {
        val prog = prog2D ?: return
        drawQuadInternal(
            prog, GLES20.GL_TEXTURE_2D, texId, texMatrix,
            cx, cy, drawW, drawH, rotDeg, rotX, rotY, zOffset, use25D, flipH, flipV, cropRect,
            opacity, wipeProg, cm, lutId, lutMix, mask, key, fx, timeSec,
            blendMode, backdropTexId, flashColor, texW, texH, cutoutTexId,
        )
    }

    private fun drawQuadOes(
        texId: Int, texMatrix: FloatArray, cx: Float, cy: Float, drawW: Float, drawH: Float,
        rotDeg: Float, rotX: Float, rotY: Float, zOffset: Float, use25D: Boolean,
        flipH: Boolean, flipV: Boolean, cropRect: FloatArray,
        opacity: Float, wipeProg: Float, cm: ColorMatrix?, lutId: String?, lutMix: Float,
        mask: MaskSpec, key: KeySpec, fx: ClipShaderFx, timeSec: Float,
        blendMode: Int, backdropTexId: Int, flashColor: FloatArray,
        texW: Int, texH: Int, cutoutTexId: Int = 0,
    ) {
        val prog = progOes ?: return
        drawQuadInternal(
            prog, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId, texMatrix,
            cx, cy, drawW, drawH, rotDeg, rotX, rotY, zOffset, use25D, flipH, flipV, cropRect,
            opacity, wipeProg, cm, lutId, lutMix, mask, key, fx, timeSec,
            blendMode, backdropTexId, flashColor, texW, texH, cutoutTexId,
        )
    }

    private fun drawQuadInternal(
        prog: GpuShaders.Program, target: Int, texId: Int, texMatrix: FloatArray,
        cx: Float, cy: Float, drawW: Float, drawH: Float,
        rotDeg: Float, rotX: Float, rotY: Float, zOffset: Float, use25D: Boolean,
        flipH: Boolean, flipV: Boolean, cropRect: FloatArray,
        opacity: Float, wipeProg: Float, cm: ColorMatrix?, lutId: String?, lutMix: Float,
        mask: MaskSpec, key: KeySpec, fx: ClipShaderFx, timeSec: Float,
        blendMode: Int, backdropTexId: Int, flashColor: FloatArray,
        texW: Int, texH: Int, cutoutTexId: Int = 0,
    ) {
        GLES20.glUseProgram(prog.id)

        Matrix.setIdentityM(modelMatrix, 0)
        if (use25D) {
            val vw = curVpW.coerceAtLeast(2).toFloat()
            val vh = curVpH.coerceAtLeast(2).toFloat()
            val camDist = max(vw, vh) * 1.45f
            val localX = (cx - vw * 0.5f - camPanX * vw) * camZoom
            val localY = (cy - vh * 0.5f - camPanY * vh) * camZoom
            val zShift = zOffset * min(vw, vh) * 0.4f
            if (camRot != 0f) Matrix.rotateM(modelMatrix, 0, camRot, 0f, 0f, 1f)
            Matrix.translateM(modelMatrix, 0, localX, localY, -camDist + zShift)
            if (rotX != 0f) Matrix.rotateM(modelMatrix, 0, rotX, 1f, 0f, 0f)
            if (rotY != 0f) Matrix.rotateM(modelMatrix, 0, rotY, 0f, 1f, 0f)
            if (rotDeg != 0f) Matrix.rotateM(modelMatrix, 0, rotDeg, 0f, 0f, 1f)
            Matrix.scaleM(
                modelMatrix, 0,
                drawW * camZoom * if (flipH) -1f else 1f,
                drawH * camZoom * if (flipV) -1f else 1f,
                1f,
            )
            Matrix.multiplyMM(mvpMatrix, 0, projPersp, 0, modelMatrix, 0)
        } else {
            Matrix.translateM(modelMatrix, 0, cx, cy, 0f)
            if (rotDeg != 0f) Matrix.rotateM(modelMatrix, 0, rotDeg, 0f, 0f, 1f)
            Matrix.scaleM(modelMatrix, 0, drawW * if (flipH) -1f else 1f, drawH * if (flipV) -1f else 1f, 1f)
            Matrix.multiplyMM(mvpMatrix, 0, projOrtho, 0, modelMatrix, 0)
        }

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
            if (prog.usesEs3) {
                lutTextures3D[lutId] ?: EngineCatalogue.lut(lutId)?.let { lut ->
                    (GpuShaders.uploadLutTexture3D(lut) to lut.size).also { lutTextures3D[lutId] = it }
                }
            } else {
                lutTextures2D[lutId] ?: EngineCatalogue.lut(lutId)?.let { lut ->
                    (GpuShaders.uploadLutTexture2D(lut) to lut.size).also { lutTextures2D[lutId] = it }
                }
            }
        } else null

        GLES20.glUniform1i(prog.uLutTex, 1)
        if (lutPair != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            if (prog.usesEs3) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutPair.first)
            } else {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutPair.first)
            }
            GLES20.glUniform1f(prog.uLutSize, lutPair.second.toFloat())
            GLES20.glUniform1f(prog.uLutMix, lutMix)
        } else {
            GLES20.glUniform1f(prog.uLutMix, 0f)
            GLES20.glUniform1f(prog.uLutSize, 2f)
        }

        GLES20.glUniform1i(prog.uBackdropTex, 2)
        if (backdropTexId != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, backdropTexId)
        }

        GLES20.glUniform1i(prog.uMaskShape, mask.shape)
        GLES20.glUniform4fv(prog.uMaskRect, 1, mask.rect, 0)
        GLES20.glUniform4fv(prog.uMaskExtra, 1, mask.extra, 0)

        GLES20.glUniform1i(prog.uKeyMode, key.mode)
        GLES20.glUniform4fv(prog.uKeyColor, 1, key.color, 0)
        GLES20.glUniform4fv(prog.uKeyParams, 1, key.params, 0)

        GLES20.glUniform1i(prog.uEffectMode, fx.mode)
        GLES20.glUniform1f(prog.uEffectAmount, fx.amount)
        GLES20.glUniform2f(prog.uEffectDir, fx.dirX, fx.dirY)
        GLES20.glUniform4fv(prog.uEffectParams, 1, fx.params, 0)
        GLES20.glUniform1f(prog.uTimeSec, timeSec)
        GLES20.glUniform1i(prog.uBlendMode, blendMode)
        GLES20.glUniform2f(prog.uTexelSize, 1f / texW.coerceAtLeast(1), 1f / texH.coerceAtLeast(1))
        GLES20.glUniform4fv(prog.uTintColor, 1, fx.tint, 0)
        GLES20.glUniform4fv(prog.uFlashColor, 1, flashColor, 0)

        GLES20.glUniform1i(prog.uCutoutTex, 3)
        if (cutoutTexId != 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, cutoutTexId)
            GLES20.glUniform1i(prog.uHasCutout, 1)
        } else {
            GLES20.glUniform1i(prog.uHasCutout, 0)
        }

        posBuf.position(0)
        uvBuf.position(0)
        GLES20.glEnableVertexAttribArray(prog.aPos)
        GLES20.glVertexAttribPointer(prog.aPos, 2, GLES20.GL_FLOAT, false, 0, posBuf)
        GLES20.glEnableVertexAttribArray(prog.aTexCoord)
        GLES20.glVertexAttribPointer(prog.aTexCoord, 2, GLES20.GL_FLOAT, false, 0, uvBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(prog.aPos)
        GLES20.glDisableVertexAttribArray(prog.aTexCoord)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, 0)
    }

    private companion object {
        val INLINE_SKIP_IDS = setOf(
            "concat.adjust",
            "capcraft.adjust-plus",
            "concat.mask",
            "concat.chroma-key",
            "concat.luma-key",
            "capcraft.shake",
            "capcraft.pulse",
            "capcraft.swing",
            "capcraft.zoom-in",
        )
    }
}
