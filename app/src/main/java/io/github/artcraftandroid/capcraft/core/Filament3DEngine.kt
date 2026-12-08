package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.media.ImageReader
import android.opengl.Matrix
import android.os.Handler
import android.os.HandlerThread
import android.util.LruCache
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Filament
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.SwapChainFlags
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.Gltfio
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.Callable
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Offscreen Google Filament PBR 3D engine running on a dedicated single EGL/Engine thread.
 * Supports built-in procedural `.glb` presets (via [GlbBuilder]) and user-imported `.glb`/`.gltf` files,
 * skeletal/node animations, 3-band SH studio lighting, camera orbit, and adaptive resolution scaling.
 */
internal object Filament3DEngine {
    private val lock = Any()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var initFailed = false

    // Owned exclusively by the Filament thread
    private var engine: Engine? = null
    private var renderer: Renderer? = null
    private var scene: Scene? = null
    private var view: View? = null
    private var camera: Camera? = null
    private var camEntity: Int = 0
    private var keyLightEntity: Int = 0
    private var indirectLight: IndirectLight? = null
    private var assetLoader: AssetLoader? = null
    private var resourceLoader: ResourceLoader? = null
    private var swapChain: SwapChain? = null
    private var imageReader: ImageReader? = null
    private var surfaceDim: Int = 0

    private var activeAssetKey: String? = null
    private var activeAsset: FilamentAsset? = null
    private var baseScale: Float = 1f
    private var centerX: Float = 0f
    private var centerY: Float = 0f
    private var centerZ: Float = 0f

    private val frameCache = object : LruCache<String, Bitmap>(28) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    private fun ensureHandler(): Handler? {
        if (initFailed) return null
        synchronized(lock) {
            if (handler != null) return handler
            val ht = HandlerThread("CapCraftFilament").apply { start() }
            thread = ht
            handler = Handler(ht.looper)
            return handler
        }
    }

    fun trimCaches(all: Boolean) {
        if (all) {
            frameCache.evictAll()
            handler?.post { releaseResourcesOnThread() }
        } else {
            frameCache.trimToSize(8)
        }
    }

    fun renderClipBitmap(
        clip: JSONObject,
        localTimeSec: Double,
        targetSize: Int,
        exactMode: Boolean,
        scrubFast: Boolean,
    ): Bitmap? {
        val modelCfg = clip.optJSONObject("model3d") ?: JSONObject()
        val source = modelCfg.optString("source").ifBlank { clip.optString("path") }.ifBlank { "filament.chrome_cube" }
        val spinSpeed = modelCfg.optDouble("spinSpeed", 35.0)
        val yawDeg = modelCfg.optDouble("yaw", 25.0) + localTimeSec * spinSpeed
        val pitchDeg = modelCfg.optDouble("pitch", -14.0)
        val rollDeg = modelCfg.optDouble("roll", 0.0)
        val modelZoom = modelCfg.optDouble("zoom", 1.0).coerceIn(0.35, 3.0)
        val animSpeed = modelCfg.optDouble("animSpeed", 1.0).coerceIn(0.1, 4.0)
        val lightIntensity = modelCfg.optDouble("light", 1.0).coerceIn(0.2, 2.5)
        val tintHex = modelCfg.optString("tint")

        val tier = AutoAdaptiveGovernor.budgets().tier
        val dim = when {
            exactMode -> targetSize.coerceIn(256, 896)
            scrubFast -> if (tier == DeviceTier.CONSTRAINED) 256 else 320
            AutoAdaptiveGovernor.shouldPreRenderHeavyLayers() -> 360
            tier == DeviceTier.HIGH -> 512
            else -> 420
        }.let { (it / 2) * 2 }

        val fpsQuant = when {
            exactMode -> 60.0
            scrubFast -> 12.0
            AutoAdaptiveGovernor.shouldPreRenderHeavyLayers() -> 18.0
            else -> 30.0
        }
        val bucket = (localTimeSec * fpsQuant).roundToInt()
        val cacheKey = "fil|$source|$dim|$bucket|${yawDeg.roundToInt()}|${pitchDeg.roundToInt()}|${rollDeg.roundToInt()}|${(modelZoom * 100).roundToInt()}|$tintHex"
        frameCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }

        val h = ensureHandler()
        if (h != null) {
            val task = FutureTask(
                Callable {
                    renderOnFilamentThread(
                        source = source,
                        dim = dim,
                        localTimeSec = localTimeSec,
                        yawDeg = yawDeg.toFloat(),
                        pitchDeg = pitchDeg.toFloat(),
                        rollDeg = rollDeg.toFloat(),
                        modelZoom = modelZoom.toFloat(),
                        animSpeed = animSpeed.toFloat(),
                        lightIntensity = lightIntensity.toFloat(),
                    )
                },
            )
            h.post(task)
            val bmp = runCatching {
                task.get(if (exactMode) 2500L else 180L, TimeUnit.MILLISECONDS)
            }.getOrNull()
            if (bmp != null) {
                frameCache.put(cacheKey, bmp)
                return bmp
            }
        }

        // Safe fallback software badge if Filament init is unavailable on headless environment
        return renderSoftwareFallback(source, dim, yawDeg.toFloat(), pitchDeg.toFloat()).also {
            frameCache.put(cacheKey, it)
        }
    }

    private fun initOnThread(): Boolean {
        if (engine != null) return true
        return runCatching {
            Filament.init()
            Gltfio.init()
            val eng = Engine.create()
            val rend = eng.createRenderer().apply {
                val co = Renderer.ClearOptions()
                co.clear = true
                co.clearColor = floatArrayOf(0f, 0f, 0f, 0f)
                clearOptions = co
            }
            val scn = eng.createScene()
            val vw = eng.createView().apply {
                scene = scn
                blendMode = View.BlendMode.TRANSLUCENT
                isPostProcessingEnabled = true
                setShadowingEnabled(false)
            }
            val em = eng.entityManager
            val ce = em.create()
            val cam = eng.createCamera(ce).apply {
                setExposure(16f, 1f / 125f, 100f)
                lookAt(0.0, 0.25, 3.2, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0)
            }
            vw.camera = cam

            val keyLight = em.create()
            LightManager.Builder(LightManager.Type.DIRECTIONAL)
                .color(1.0f, 0.98f, 0.95f)
                .intensity(105_000f)
                .direction(-0.55f, -0.70f, -0.45f)
                .build(eng, keyLight)
            scn.addEntity(keyLight)

            // 3-band spherical harmonics environment lighting for crisp studio reflections offline
            val sh = floatArrayOf(
                0.78f, 0.84f, 0.92f,
                0.15f, 0.22f, 0.30f,
                0.28f, 0.30f, 0.35f,
                -0.12f, -0.05f, 0.08f,
                0.08f, 0.12f, 0.16f,
                -0.10f, 0.04f, 0.12f,
                0.14f, 0.14f, 0.16f,
                -0.06f, 0.05f, 0.09f,
                0.10f, 0.08f, 0.05f,
            )
            val ibl = IndirectLight.Builder()
                .irradiance(3, sh)
                .intensity(34_000f)
                .build(eng)
            scn.indirectLight = ibl

            val provider = UbershaderProvider(eng)
            val loader = AssetLoader(eng, provider, em)
            val resLoader = ResourceLoader(eng)

            engine = eng
            renderer = rend
            scene = scn
            view = vw
            camera = cam
            camEntity = ce
            keyLightEntity = keyLight
            indirectLight = ibl
            assetLoader = loader
            resourceLoader = resLoader
            true
        }.getOrElse {
            PerfLog.w("Filament3D", "Filament init failed, software 3D fallback active", it)
            initFailed = true
            false
        }
    }

    private fun ensureSwapChain(dim: Int): Boolean {
        val eng = engine ?: return false
        val vw = view ?: return false
        if (swapChain != null && imageReader != null && surfaceDim == dim) return true
        swapChain?.let { eng.destroySwapChain(it) }
        imageReader?.close()
        val reader = ImageReader.newInstance(dim, dim, PixelFormat.RGBA_8888, 2)
        val sc = eng.createSwapChain(reader.surface, SwapChainFlags.CONFIG_TRANSPARENT)
        swapChain = sc
        imageReader = reader
        surfaceDim = dim
        vw.viewport = Viewport(0, 0, dim, dim)
        camera?.setProjection(40.0, 1.0, 0.1, 100.0, Camera.Fov.VERTICAL)
        return true
    }

    private fun loadAssetIfNeeded(source: String): FilamentAsset? {
        if (activeAssetKey == source && activeAsset != null) return activeAsset
        val eng = engine ?: return null
        val scn = scene ?: return null
        val loader = assetLoader ?: return null
        val resLoader = resourceLoader ?: return null

        activeAsset?.let { prev ->
            scn.removeEntities(prev.entities)
            loader.destroyAsset(prev)
        }
        activeAsset = null
        activeAssetKey = null

        val buf: ByteBuffer? = when {
            source.startsWith("filament.") -> GlbBuilder.buildPresetGlb(source)
            File(source).isFile -> {
                val file = File(source)
                val bytes = file.readBytes()
                ByteBuffer.allocateDirect(bytes.size).apply {
                    put(bytes)
                    flip()
                }
            }
            else -> GlbBuilder.buildPresetGlb("filament.chrome_cube")
        }
        if (buf == null) return null

        val asset = loader.createAsset(buf) ?: return null
        // Load sibling external resources if importing a .gltf file
        val srcFile = File(source)
        if (srcFile.isFile && srcFile.extension.equals("gltf", ignoreCase = true)) {
            val baseDir = srcFile.parentFile
            if (baseDir != null) {
                for (uri in asset.resourceUris) {
                    val resFile = File(baseDir, uri)
                    if (resFile.isFile) {
                        val rb = resFile.readBytes()
                        resLoader.addResourceData(uri, ByteBuffer.allocateDirect(rb.size).apply { put(rb); flip() })
                    }
                }
            }
        }
        resLoader.loadResources(asset)
        asset.releaseSourceData()
        scn.addEntities(asset.entities)

        val box = asset.boundingBox
        val halfExtent = box.halfExtent
        val center = box.center
        val maxSpan = max(halfExtent[0], max(halfExtent[1], halfExtent[2])).coerceAtLeast(0.001f)
        baseScale = 0.88f / maxSpan
        centerX = center[0]
        centerY = center[1]
        centerZ = center[2]

        activeAsset = asset
        activeAssetKey = source
        return asset
    }

    private fun renderOnFilamentThread(
        source: String,
        dim: Int,
        localTimeSec: Double,
        yawDeg: Float,
        pitchDeg: Float,
        rollDeg: Float,
        modelZoom: Float,
        animSpeed: Float,
        lightIntensity: Float,
    ): Bitmap? {
        if (!initOnThread()) return null
        if (!ensureSwapChain(dim)) return null
        val eng = engine ?: return null
        val rend = renderer ?: return null
        val vw = view ?: return null
        val sc = swapChain ?: return null
        val reader = imageReader ?: return null
        val asset = loadAssetIfNeeded(source) ?: return null

        // Update light intensity
        val lm = eng.lightManager
        val li = lm.getInstance(keyLightEntity)
        if (li != 0) lm.setIntensity(li, 105_000f * lightIntensity)
        indirectLight?.intensity = 34_000f * lightIntensity

        // Update glTF animations if the imported model contains tracks
        val animator = asset.instance.animator
        if (animator.animationCount > 0) {
            val animDur = animator.getAnimationDuration(0).coerceAtLeast(0.05f)
            val animT = ((localTimeSec.toFloat() * animSpeed) % animDur)
            animator.applyAnimation(0, animT)
            animator.updateBoneMatrices()
        }

        // Update normalized 3D orbit transform
        val tm = eng.transformManager
        val rootInst = tm.getInstance(asset.root)
        if (rootInst != 0) {
            val mat = FloatArray(16)
            Matrix.setIdentityM(mat, 0)
            Matrix.rotateM(mat, 0, rollDeg, 0f, 0f, 1f)
            Matrix.rotateM(mat, 0, pitchDeg, 1f, 0f, 0f)
            Matrix.rotateM(mat, 0, yawDeg, 0f, 1f, 0f)
            val s = baseScale * modelZoom
            Matrix.scaleM(mat, 0, s, s, s)
            Matrix.translateM(mat, 0, -centerX, -centerY, -centerZ)
            tm.setTransform(rootInst, mat)
        }

        val frameTimeNanos = System.nanoTime()
        if (!rend.beginFrame(sc, frameTimeNanos)) {
            eng.flushAndWait()
            if (!rend.beginFrame(sc, System.nanoTime())) return null
        }
        rend.render(vw)
        rend.endFrame()
        eng.flushAndWait()

        val img = reader.acquireLatestImage() ?: return null
        return try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixelStride = plane.pixelStride
            val rowPad = rowStride - pixelStride * dim
            val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
            if (rowPad == 0) {
                buf.rewind()
                bmp.copyPixelsFromBuffer(buf)
            } else {
                val tight = ByteBuffer.allocateDirect(dim * dim * 4)
                val rowBytes = ByteArray(dim * 4)
                for (y in 0 until dim) {
                    buf.position(y * rowStride)
                    buf.get(rowBytes, 0, dim * 4)
                    tight.put(rowBytes)
                }
                tight.flip()
                bmp.copyPixelsFromBuffer(tight)
            }
            bmp
        } finally {
            img.close()
        }
    }

    private fun releaseResourcesOnThread() {
        val eng = engine ?: return
        val scn = scene
        activeAsset?.let { prev ->
            scn?.removeEntities(prev.entities)
            assetLoader?.destroyAsset(prev)
        }
        activeAsset = null
        activeAssetKey = null
        swapChain?.let { eng.destroySwapChain(it) }
        swapChain = null
        imageReader?.close()
        imageReader = null
        surfaceDim = 0
        resourceLoader?.destroy()
        resourceLoader = null
        assetLoader?.destroy()
        assetLoader = null
        indirectLight?.let { eng.destroyIndirectLight(it) }
        indirectLight = null
        if (keyLightEntity != 0) {
            scn?.removeEntity(keyLightEntity)
            eng.destroyEntity(keyLightEntity)
            EntityManager.get().destroy(keyLightEntity)
            keyLightEntity = 0
        }
        if (camEntity != 0) {
            eng.destroyCameraComponent(camEntity)
            EntityManager.get().destroy(camEntity)
            camEntity = 0
        }
        view?.let { eng.destroyView(it) }
        view = null
        scn?.let { eng.destroyScene(it) }
        scene = null
        renderer?.let { eng.destroyRenderer(it) }
        renderer = null
        eng.destroy()
        engine = null
        camera = null
    }

    private fun renderSoftwareFallback(source: String, dim: Int, yawDeg: Float, pitchDeg: Float): Bitmap {
        val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = dim * 0.5f
        val cy = dim * 0.5f
        val r = dim * 0.28f
        val yaw = Math.toRadians(yawDeg.toDouble())
        val pitch = Math.toRadians(pitchDeg.toDouble())
        val verts = arrayOf(
            floatArrayOf(-1f, -1f, -1f), floatArrayOf(1f, -1f, -1f),
            floatArrayOf(1f, 1f, -1f), floatArrayOf(-1f, 1f, -1f),
            floatArrayOf(-1f, -1f, 1f), floatArrayOf(1f, -1f, 1f),
            floatArrayOf(1f, 1f, 1f), floatArrayOf(-1f, 1f, 1f),
        )
        val proj = verts.map { v ->
            val x1 = v[0] * cos(yaw) - v[2] * sin(yaw)
            val z1 = v[0] * sin(yaw) + v[2] * cos(yaw)
            val y2 = v[1] * cos(pitch) - z1 * sin(pitch)
            val z2 = v[1] * sin(pitch) + z1 * cos(pitch) + 3.2
            val s = r / z2.coerceAtLeast(0.5) * 2.1
            (cx + (x1 * s).toFloat()) to (cy + (y2 * s).toFloat())
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if ("gold" in source) Color.rgb(255, 200, 60) else Color.rgb(0, 202, 224)
            strokeWidth = max(3f, dim * 0.018f)
            style = Paint.Style.STROKE
        }
        val edges = arrayOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 0,
            4 to 5, 5 to 6, 6 to 7, 7 to 4,
            0 to 4, 1 to 5, 2 to 6, 3 to 7,
        )
        for ((a, b) in edges) {
            canvas.drawLine(proj[a].first, proj[a].second, proj[b].first, proj[b].second, paint)
        }
        return bmp
    }
}
