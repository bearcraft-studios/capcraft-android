package io.github.artcraftandroid.capcraft.core

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.LruCache
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class ThreeJsPresetInfo(
    val id: String,
    val name: String,
    val category: String,
    val template: String,
    val hue: Float,
    val description: String,
)

/**
 * Offscreen Three.js / WebGL2 bridge executing procedural 3D scenes & custom JS shaders in `assets/threejs/three_bridge.html`,
 * with automatic `AutoAdaptiveGovernor` frame-bucket pre-render caching on constrained GPUs (like Redmi A3)
 * and a zero-stall procedural 3D software fallback if headless WebGL initialization is still warming up.
 */
internal object ThreeJsBridgeEngine {
    val PRESETS: List<ThreeJsPresetInfo> = listOf(
        ThreeJsPresetInfo("three.hologram_torus", "Holo Torus", "3D FX", "hologram_torus", 0.53f, "Spinning holographic torus + particles"),
        ThreeJsPresetInfo("three.particle_galaxy", "Galaxy 3D", "Particles", "particle_galaxy", 0.72f, "Volumetric spiral 3D particle galaxy"),
        ThreeJsPresetInfo("three.cyber_grid", "Cyber Grid", "Synthwave", "cyber_grid", 0.86f, "Infinite perspective synthwave horizon"),
        ThreeJsPresetInfo("three.neon_cubes", "Orbit Cubes", "Motion", "neon_cubes", 0.45f, "Orbiting metallic/neon cube wave"),
        ThreeJsPresetInfo("three.pulse_sphere", "Pulse Orb", "Audio/FX", "pulse_sphere", 0.08f, "Pulsing displaced plasma sphere"),
        ThreeJsPresetInfo("three.custom_js", "Custom JS", "Script", "custom_js", 0.52f, "Run custom Three.js/WebGL scene script"),
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val frameCache = object : LruCache<String, Bitmap>(32) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    @Volatile private var webView: WebView? = null
    @Volatile private var pageLoaded = false
    @Volatile private var webViewFailed = false
    @Volatile private var initializing = false

    fun trimCaches(all: Boolean) {
        if (all) frameCache.evictAll() else frameCache.trimToSize(10)
    }

    private fun ensureWebViewOnMain() {
        if (webView != null || webViewFailed || initializing) return
        val ctx = EngineEnv.appContext ?: return
        initializing = true
        mainHandler.post {
            runCatching {
                @SuppressLint("SetJavaScriptEnabled")
                val wv = WebView(ctx).apply {
                    setBackgroundColor(Color.TRANSPARENT)
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.allowFileAccess = true
                    settings.cacheMode = WebSettings.LOAD_NO_CACHE
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            pageLoaded = true
                        }
                    }
                    measure(
                        android.view.View.MeasureSpec.makeMeasureSpec(512, android.view.View.MeasureSpec.EXACTLY),
                        android.view.View.MeasureSpec.makeMeasureSpec(512, android.view.View.MeasureSpec.EXACTLY),
                    )
                    layout(0, 0, 512, 512)
                    loadUrl("file:///android_asset/threejs/three_bridge.html")
                }
                webView = wv
            }.onFailure {
                PerfLog.w("ThreeJsBridge", "WebView init unavailable, using procedural fallback", it)
                webViewFailed = true
            }
            initializing = false
        }
    }

    fun renderClipBitmap(
        clip: JSONObject,
        localTimeSec: Double,
        targetSize: Int,
        exactMode: Boolean,
        scrubFast: Boolean,
    ): Bitmap? {
        val cfg = clip.optJSONObject("threejs") ?: JSONObject()
        val template = cfg.optString("template").ifBlank { "hologram_torus" }
        val speed = cfg.optDouble("speed", 1.0).coerceIn(0.1, 4.0)
        val density = cfg.optDouble("density", 1.0).coerceIn(0.2, 2.5)
        val hue = cfg.optDouble("hue", 0.53).coerceIn(0.0, 1.0)
        val glow = cfg.optDouble("glow", 0.75).coerceIn(0.0, 2.0)
        val zoom = cfg.optDouble("zoom", 1.0).coerceIn(0.4, 2.5)
        val customCode = cfg.optString("customCode")

        val heavyMode = AutoAdaptiveGovernor.shouldPreRenderHeavyLayers()
        val dim = when {
            exactMode -> targetSize.coerceIn(256, 768)
            scrubFast -> 240
            heavyMode -> 320
            else -> 448
        }.let { (it / 2) * 2 }

        val fpsQuant = when {
            exactMode -> 30.0
            scrubFast -> 10.0
            heavyMode -> 15.0
            else -> 24.0
        }
        val bucket = (localTimeSec * fpsQuant).roundToInt()
        val codeHash = customCode.hashCode()
        val cacheKey = "3js|$template|$dim|$bucket|${(speed * 100).roundToInt()}|${(density * 100).roundToInt()}|${(hue * 100).roundToInt()}|${(glow * 100).roundToInt()}|${(zoom * 100).roundToInt()}|$codeHash"
        frameCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }

        ensureWebViewOnMain()
        val wv = webView
        if (wv != null && pageLoaded && !webViewFailed) {
            val paramsObj = JSONObject()
                .put("template", template)
                .put("speed", speed)
                .put("density", density)
                .put("hue", hue)
                .put("glow", glow)
                .put("zoom", zoom)
                .put("customCode", customCode)
            val escaped = JSONObject.quote(paramsObj.toString())
            val js = "window.__capcraftRenderFrame && window.__capcraftRenderFrame($localTimeSec, $dim, $dim, $escaped);"

            var resultStr: String? = null
            val latch = CountDownLatch(1)
            mainHandler.post {
                runCatching {
                    wv.evaluateJavascript(js) { raw ->
                        resultStr = raw
                        latch.countDown()
                    }
                }.onFailure { latch.countDown() }
            }
            val waited = latch.await(if (exactMode) 1500L else 120L, TimeUnit.MILLISECONDS)
            if (waited && !resultStr.isNullOrBlank() && resultStr != "null" && resultStr != "\"\"") {
                val bmp = decodeDataUrlBitmap(resultStr!!)
                if (bmp != null) {
                    frameCache.put(cacheKey, bmp)
                    return bmp
                }
            }
        }

        // Instant deterministic fallback so preview & export never blank out while WebView finishes warming
        return renderProceduralFallback(template, dim, localTimeSec * speed, density, hue.toFloat(), glow.toFloat(), zoom.toFloat()).also {
            frameCache.put(cacheKey, it)
        }
    }

    private fun decodeDataUrlBitmap(jsQuoted: String): Bitmap? {
        return runCatching {
            val clean = if (jsQuoted.startsWith("\"") && jsQuoted.endsWith("\"") && jsQuoted.length >= 2) {
                jsQuoted.substring(1, jsQuoted.length - 1).replace("\\/", "/")
            } else {
                jsQuoted
            }
            val comma = clean.indexOf(',')
            if (comma < 0) return null
            val b64 = clean.substring(comma + 1)
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }.getOrNull()
    }

    private fun renderProceduralFallback(
        template: String,
        dim: Int,
        t: Double,
        density: Double,
        hue: Float,
        glow: Float,
        zoom: Float,
    ): Bitmap {
        val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val cx = dim * 0.5f
        val cy = dim * 0.5f
        val scale = dim * 0.34f * zoom
        val colA = Color.HSVToColor(floatArrayOf((hue * 360f) % 360f, 0.85f, 0.95f))
        val colB = Color.HSVToColor(floatArrayOf(((hue + 0.16f) * 360f) % 360f, 0.9f, 1.0f))

        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colA
            strokeWidth = max(2f, dim * 0.012f)
            style = Paint.Style.STROKE
        }
        val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = colB
            style = Paint.Style.FILL
            alpha = (160 + glow * 45).roundToInt().coerceIn(80, 255)
        }

        when (template) {
            "particle_galaxy" -> {
                val count = (180 * density).roundToInt().coerceIn(40, 400)
                for (i in 0 until count) {
                    val f = i.toDouble() / count
                    val arm = (i % 3) * (PI * 2.0 / 3.0)
                    val ang = arm + f * 5.0 + t * 0.9
                    val r = (0.1 + f * 0.95) * scale
                    val x = cx + (cos(ang) * r).toFloat()
                    val y = cy + (sin(ang) * r * 0.62).toFloat()
                    dotPaint.alpha = (255 * (1.0 - f * 0.5)).roundToInt().coerceIn(60, 255)
                    canvas.drawCircle(x, y, max(1.5f, dim * 0.01f * (1.3f - f.toFloat() * 0.5f)), dotPaint)
                }
            }
            "cyber_grid" -> {
                val lines = (8 * density).roundToInt().coerceIn(4, 16)
                for (i in -lines..lines) {
                    val topX = cx + i * (scale * 0.14f)
                    val botX = cx + i * (scale * 0.58f)
                    canvas.drawLine(topX, cy - scale * 0.1f, botX, cy + scale * 0.95f, strokePaint)
                }
                for (r in 0..5) {
                    val f = ((r / 6.0 + (t * 0.45) % (1.0 / 6.0))).coerceIn(0.0, 1.0)
                    val y = (cy - scale * 0.1f + (f * f) * scale * 1.05f).toFloat()
                    val halfW = (scale * (0.35 + f * 0.85)).toFloat()
                    canvas.drawLine(cx - halfW, y, cx + halfW, y, strokePaint)
                }
            }
            else -> {
                val segs = (26 * density).roundToInt().coerceIn(12, 48)
                val rx = t * 0.9
                val ry = t * 1.15
                for (i in 0 until segs) {
                    val u = (i.toDouble() / segs) * PI * 2.0
                    val px = cos(u)
                    val py = sin(u)
                    val pz = sin(u * 2.0 + t) * 0.35
                    val x1 = px * cos(ry) - pz * sin(ry)
                    val z1 = px * sin(ry) + pz * cos(ry)
                    val y2 = py * cos(rx) - z1 * sin(rx)
                    val sx = cx + (x1 * scale).toFloat()
                    val sy = cy + (y2 * scale).toFloat()
                    canvas.drawCircle(sx, sy, max(3f, dim * 0.022f), dotPaint)
                }
                canvas.drawCircle(cx, cy, scale * 0.42f, strokePaint)
            }
        }
        return bmp
    }
}
