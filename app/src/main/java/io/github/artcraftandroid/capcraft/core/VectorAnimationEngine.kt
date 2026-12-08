package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.util.LruCache
import com.airbnb.lottie.LottieComposition
import com.airbnb.lottie.LottieCompositionFactory
import com.airbnb.lottie.LottieDrawable
import com.caverock.androidsvg.SVG
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

internal data class VectorPresetInfo(
    val id: String,
    val name: String,
    val category: String,
    val content: String,
)

/**
 * Vector (AndroidSVG) & Motion Graphics (Lottie) deterministic renderer with adaptive caching.
 * Works seamlessly across real-time OpenGL ES preview, CPU export, and GIF export.
 */
internal object VectorAnimationEngine {
    val SVG_PRESETS: List<VectorPresetInfo> = listOf(
        VectorPresetInfo(
            id = "svg.hud_frame",
            name = "HUD Frame",
            category = "Tech",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <defs>
                    <linearGradient id="g" x1="0" y1="0" x2="1" y2="1">
                      <stop offset="0%" stop-color="#00CAE0"/>
                      <stop offset="100%" stop-color="#6B5CFF"/>
                    </linearGradient>
                  </defs>
                  <path d="M24 68 L24 24 L68 24 M188 24 L232 24 L232 68 M232 188 L232 232 L188 232 M68 232 L24 232 L24 188" fill="none" stroke="url(#g)" stroke-width="10" stroke-linecap="round" stroke-linejoin="round"/>
                  <rect x="44" y="44" width="168" height="168" rx="18" fill="none" stroke="#00CAE0" stroke-opacity="0.35" stroke-width="3" stroke-dasharray="10 8"/>
                  <circle cx="128" cy="128" r="34" fill="none" stroke="#FFFFFF" stroke-opacity="0.6" stroke-width="3"/>
                  <path d="M128 84 L128 100 M128 156 L128 172 M84 128 L100 128 M156 128 L172 128" stroke="#00CAE0" stroke-width="4" stroke-linecap="round"/>
                </svg>
            """.trimIndent(),
        ),
        VectorPresetInfo(
            id = "svg.neon_badge",
            name = "Neon Badge",
            category = "Badge",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <defs>
                    <linearGradient id="nb" x1="0" y1="0" x2="1" y2="1">
                      <stop offset="0%" stop-color="#FF3D7F"/>
                      <stop offset="55%" stop-color="#FF9F1C"/>
                      <stop offset="100%" stop-color="#00CAE0"/>
                    </linearGradient>
                  </defs>
                  <polygon points="128,16 158,82 230,90 176,140 192,212 128,176 64,212 80,140 26,90 98,82" fill="url(#nb)" stroke="#FFFFFF" stroke-width="6" stroke-linejoin="round"/>
                </svg>
            """.trimIndent(),
        ),
        VectorPresetInfo(
            id = "svg.cyber_arrow",
            name = "Cyber Arrow",
            category = "Pointer",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <path d="M36 128 L192 128 M142 74 L204 128 L142 182" fill="none" stroke="#00CAE0" stroke-width="18" stroke-linecap="round" stroke-linejoin="round"/>
                  <path d="M64 100 L96 128 L64 156" fill="none" stroke="#FFFFFF" stroke-opacity="0.85" stroke-width="8" stroke-linecap="round" stroke-linejoin="round"/>
                </svg>
            """.trimIndent(),
        ),
        VectorPresetInfo(
            id = "svg.compass",
            name = "Compass Rose",
            category = "Badge",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <circle cx="128" cy="128" r="96" fill="none" stroke="#FFFFFF" stroke-width="6"/>
                  <circle cx="128" cy="128" r="76" fill="none" stroke="#00CAE0" stroke-width="3" stroke-dasharray="6 6"/>
                  <polygon points="128,24 148,108 232,128 148,148 128,232 108,148 24,128 108,108" fill="#00CAE0" fill-opacity="0.88" stroke="#FFFFFF" stroke-width="4"/>
                  <circle cx="128" cy="128" r="14" fill="#1A1A1A" stroke="#FFFFFF" stroke-width="4"/>
                </svg>
            """.trimIndent(),
        ),
        VectorPresetInfo(
            id = "svg.prism",
            name = "Iso Prism",
            category = "3D Vector",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <polygon points="128,24 218,76 128,128 38,76" fill="#5CE1E6"/>
                  <polygon points="38,76 128,128 128,232 38,180" fill="#0097B2"/>
                  <polygon points="218,76 218,180 128,232 128,128" fill="#004AAD"/>
                  <polygon points="128,24 218,76 218,180 128,232 38,180 38,76" fill="none" stroke="#FFFFFF" stroke-width="5" stroke-linejoin="round"/>
                </svg>
            """.trimIndent(),
        ),
        VectorPresetInfo(
            id = "svg.play_crest",
            name = "Play Crest",
            category = "Social",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <rect x="28" y="56" width="200" height="144" rx="34" fill="#FF2D55" stroke="#FFFFFF" stroke-width="6"/>
                  <polygon points="106,92 174,128 106,164" fill="#FFFFFF"/>
                </svg>
            """.trimIndent(),
        ),
        VectorPresetInfo(
            id = "svg.wave_ribbon",
            name = "Wave Ribbon",
            category = "Abstract",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <defs>
                    <linearGradient id="wg" x1="0" y1="0" x2="1" y2="0">
                      <stop offset="0%" stop-color="#00F5D4"/>
                      <stop offset="50%" stop-color="#00BBF9"/>
                      <stop offset="100%" stop-color="#9B5DE5"/>
                    </linearGradient>
                  </defs>
                  <path d="M16 144 Q72 64 128 128 T240 112" fill="none" stroke="url(#wg)" stroke-width="26" stroke-linecap="round"/>
                  <path d="M16 176 Q72 96 128 160 T240 144" fill="none" stroke="#FFFFFF" stroke-opacity="0.7" stroke-width="8" stroke-linecap="round"/>
                </svg>
            """.trimIndent(),
        ),
        VectorPresetInfo(
            id = "svg.origami",
            name = "Origami Bird",
            category = "Illustration",
            content = """
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 256 256">
                  <polygon points="32,124 120,76 154,146" fill="#FFBE0B"/>
                  <polygon points="120,76 216,44 154,146" fill="#FB5607"/>
                  <polygon points="154,146 216,44 226,184" fill="#FF006E"/>
                  <polygon points="154,146 226,184 96,214" fill="#8338EC"/>
                  <polygon points="32,124 154,146 96,214" fill="#3A86FF"/>
                </svg>
            """.trimIndent(),
        ),
    )

    val LOTTIE_PRESETS: List<VectorPresetInfo> = listOf(
        VectorPresetInfo("lottie.pulse_ring", "Pulse Ring", "Motion", buildPulseRingLottie()),
        VectorPresetInfo("lottie.orbit_dots", "Orbit Dots", "Loader", buildOrbitDotsLottie()),
        VectorPresetInfo("lottie.star_pop", "Star Burst", "Reaction", buildStarBurstLottie()),
        VectorPresetInfo("lottie.check_pop", "Check Pop", "UI", buildCheckPopLottie()),
        VectorPresetInfo("lottie.eq_bars", "Equalizer", "Audio", buildEqBarsLottie()),
        VectorPresetInfo("lottie.corner_focus", "Focus Scan", "HUD", buildFocusScanLottie()),
    )

    private val svgCache = object : LruCache<String, SVG>(24) {}
    private val lottieCache = object : LruCache<String, LottieComposition>(24) {}
    private val renderedFrameCache = object : LruCache<String, Bitmap>(36) {
        override fun sizeOf(key: String, value: Bitmap): Int = 1
    }

    fun trimCaches(all: Boolean) {
        if (all) {
            renderedFrameCache.evictAll()
            svgCache.evictAll()
            lottieCache.evictAll()
        } else {
            renderedFrameCache.trimToSize(10)
        }
    }

    fun resolveSvg(sourceKey: String): SVG? {
        if (sourceKey.isBlank()) return null
        svgCache.get(sourceKey)?.let { return it }
        val loaded = runCatching {
            val preset = SVG_PRESETS.firstOrNull { it.id == sourceKey }
            when {
                preset != null -> SVG.getFromString(preset.content)
                sourceKey.trimStart().startsWith("<") -> SVG.getFromString(sourceKey)
                File(sourceKey).isFile -> File(sourceKey).inputStream().use { SVG.getFromInputStream(it) }
                else -> null
            }
        }.getOrNull()
        if (loaded != null) svgCache.put(sourceKey, loaded)
        return loaded
    }

    fun resolveLottie(sourceKey: String): LottieComposition? {
        if (sourceKey.isBlank()) return null
        lottieCache.get(sourceKey)?.let { return it }
        val comp = runCatching {
            val preset = LOTTIE_PRESETS.firstOrNull { it.id == sourceKey }
            val json = when {
                preset != null -> preset.content
                sourceKey.trimStart().startsWith("{") -> sourceKey
                File(sourceKey).isFile -> readLottieJsonFromFile(File(sourceKey))
                else -> null
            } ?: return@runCatching null
            LottieCompositionFactory.fromJsonStringSync(json, sourceKey).value
        }.getOrNull()
        if (comp != null) lottieCache.put(sourceKey, comp)
        return comp
    }

    private fun readLottieJsonFromFile(file: File): String? {
        if (file.extension.equals("lottie", ignoreCase = true)) {
            ZipInputStream(file.inputStream().buffered()).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    if (!entry.isDirectory && entry.name.endsWith(".json", true) && !entry.name.endsWith("manifest.json", true)) {
                        return zis.readBytes().toString(Charsets.UTF_8)
                    }
                }
            }
            return null
        }
        return file.readText(Charsets.UTF_8)
    }

    fun renderSvgBitmap(
        sourceKey: String,
        targetSize: Int,
        localTimeSec: Double,
        animMode: String,
        tintColorHex: String,
        speed: Double,
    ): Bitmap? {
        val dim = targetSize.coerceIn(64, 1440)
        val bucket = if (animMode == "none" || animMode.isEmpty()) 0 else (localTimeSec * speed * 24.0).roundToInt()
        val cacheKey = "svg|$sourceKey|$dim|$animMode|$tintColorHex|$bucket"
        renderedFrameCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }

        val svg = resolveSvg(sourceKey) ?: return null
        val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        canvas.save()
        val t = (localTimeSec * speed).toFloat()
        when (animMode.lowercase()) {
            "pulse" -> {
                val s = 0.88f + 0.14f * (0.5f + 0.5f * sin(t * 2f * PI.toFloat()))
                canvas.scale(s, s, dim * 0.5f, dim * 0.5f)
            }
            "spin" -> canvas.rotate((t * 90f) % 360f, dim * 0.5f, dim * 0.5f)
            "float" -> canvas.translate(0f, sin(t * 2.5f) * dim * 0.05f)
            "draw" -> {
                val frac = (t % 2.0f).let { if (it <= 1.0f) it else 1.0f }.coerceIn(0.05f, 1.0f)
                canvas.clipRect(0f, 0f, dim * frac, dim.toFloat())
            }
        }

        val dw = dim * 0.86f
        val pad = (dim - dw) * 0.5f
        canvas.translate(pad, pad)
        svg.setDocumentWidth(dw)
        svg.setDocumentHeight(dw)
        svg.renderToCanvas(canvas)
        canvas.restore()

        if (tintColorHex.isNotBlank() && !tintColorHex.equals("none", ignoreCase = true)) {
            val col = FrameCompositor.parseColor(tintColorHex, Color.WHITE)
            val tinted = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
            val tc = Canvas(tinted)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = PorterDuffColorFilter(col, PorterDuff.Mode.SRC_IN)
            }
            tc.drawBitmap(bmp, 0f, 0f, paint)
            bmp.recycle()
            renderedFrameCache.put(cacheKey, tinted)
            return tinted
        }

        renderedFrameCache.put(cacheKey, bmp)
        return bmp
    }

    fun renderLottieBitmap(
        sourceKey: String,
        targetSize: Int,
        localTimeSec: Double,
        speed: Double,
        loop: Boolean,
        reverse: Boolean,
        tintColorHex: String,
        exactMode: Boolean,
    ): Bitmap? {
        val dim = targetSize.coerceIn(64, 1440)
        val comp = resolveLottie(sourceKey) ?: return null
        val durSec = (comp.duration / 1000f).coerceAtLeast(0.1f)
        val raw = (localTimeSec * speed.coerceAtLeast(0.1)).toFloat() / durSec
        var progress = if (loop) (raw % 1.0f).let { if (it < 0f) it + 1f else it } else raw.coerceIn(0f, 1f)
        if (reverse) progress = 1f - progress

        val steps = if (exactMode) 60 else if (AutoAdaptiveGovernor.shouldPreRenderHeavyLayers()) 20 else 30
        val bucket = (progress * steps).roundToInt()
        val cacheKey = "lot|$sourceKey|$dim|$tintColorHex|$bucket"
        renderedFrameCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }

        val drawable = LottieDrawable().apply {
            composition = comp
            setBounds(0, 0, dim, dim)
            this.progress = bucket.toFloat() / steps.toFloat()
        }
        val bmp = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        drawable.draw(canvas)

        if (tintColorHex.isNotBlank() && !tintColorHex.equals("none", ignoreCase = true)) {
            val col = FrameCompositor.parseColor(tintColorHex, Color.WHITE)
            val tinted = Bitmap.createBitmap(dim, dim, Bitmap.Config.ARGB_8888)
            val tc = Canvas(tinted)
            tc.drawBitmap(bmp, 0f, 0f, Paint(Paint.ANTI_ALIAS_FLAG).apply {
                colorFilter = PorterDuffColorFilter(col, PorterDuff.Mode.SRC_IN)
            })
            bmp.recycle()
            renderedFrameCache.put(cacheKey, tinted)
            return tinted
        }

        renderedFrameCache.put(cacheKey, bmp)
        return bmp
    }

    // ---- Built-in Valid Lottie JSON v5.7+ Compositions ----

    private fun lottieHeader(name: String, ip: Int, op: Int, fr: Int = 30, layersJson: String): String =
        """{"v":"5.7.4","fr":$fr,"ip":$ip,"op":$op,"w":256,"h":256,"nm":"$name","ddd":0,"assets":[],"layers":[$layersJson]}"""

    private fun buildPulseRingLottie(): String = lottieHeader(
        "PulseRing", 0, 60, 30,
        """
        {"ddd":0,"ind":1,"ty":4,"nm":"RingOuter","sr":1,"ks":{
          "o":{"a":1,"k":[{"t":0,"s":[100]},{"t":60,"s":[0]}]},
          "r":{"a":0,"k":0},
          "p":{"a":0,"k":[128,128,0]},
          "s":{"a":1,"k":[{"t":0,"s":[40,40,100],"e":[115,115,100],"i":{"x":[0.2,0.2,0.2],"y":[1,1,1]},"o":{"x":[0.4,0.4,0.4],"y":[0,0,0]}},{"t":60,"s":[115,115,100]}]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"el","p":{"a":0,"k":[0,0]},"s":{"a":0,"k":[160,160]}},
          {"ty":"st","c":{"a":0,"k":[0,0.79,0.88,1]},"o":{"a":0,"k":100},"w":{"a":0,"k":12}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"Ring"}], "ip":0,"op":60,"st":0},
        {"ddd":0,"ind":2,"ty":4,"nm":"Core","sr":1,"ks":{
          "o":{"a":0,"k":100},
          "p":{"a":0,"k":[128,128,0]},
          "s":{"a":1,"k":[{"t":0,"s":[85,85,100]},{"t":30,"s":[110,110,100]},{"t":60,"s":[85,85,100]}]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"el","p":{"a":0,"k":[0,0]},"s":{"a":0,"k":[54,54]}},
          {"ty":"fl","c":{"a":0,"k":[0,0.79,0.88,1]},"o":{"a":0,"k":100}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"Dot"}], "ip":0,"op":60,"st":0}
        """.trimIndent(),
    )

    private fun buildOrbitDotsLottie(): String = lottieHeader(
        "OrbitDots", 0, 60, 30,
        """
        {"ddd":0,"ind":1,"ty":4,"nm":"Spinner","sr":1,"ks":{
          "o":{"a":0,"k":100},
          "r":{"a":1,"k":[{"t":0,"s":[0]},{"t":60,"s":[360]}]},
          "p":{"a":0,"k":[128,128,0]},
          "s":{"a":0,"k":[100,100,100]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"el","p":{"a":0,"k":[0,-72]},"s":{"a":0,"k":[28,28]}},
          {"ty":"el","p":{"a":0,"k":[72,0]},"s":{"a":0,"k":[24,24]}},
          {"ty":"el","p":{"a":0,"k":[0,72]},"s":{"a":0,"k":[20,20]}},
          {"ty":"el","p":{"a":0,"k":[-72,0]},"s":{"a":0,"k":[16,16]}},
          {"ty":"fl","c":{"a":0,"k":[1,0.75,0.12,1]},"o":{"a":0,"k":100}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"Dots"}], "ip":0,"op":60,"st":0}
        """.trimIndent(),
    )

    private fun buildStarBurstLottie(): String = lottieHeader(
        "StarBurst", 0, 45, 30,
        """
        {"ddd":0,"ind":1,"ty":4,"nm":"Star","sr":1,"ks":{
          "o":{"a":1,"k":[{"t":0,"s":[100]},{"t":35,"s":[100]},{"t":45,"s":[15]}]},
          "r":{"a":1,"k":[{"t":0,"s":[0]},{"t":45,"s":[144]}]},
          "p":{"a":0,"k":[128,128,0]},
          "s":{"a":1,"k":[{"t":0,"s":[20,20,100]},{"t":22,"s":[115,115,100]},{"t":45,"s":[95,95,100]}]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"sr","sy":1,"pt":{"a":0,"k":5},"p":{"a":0,"k":[0,0]},"r":{"a":0,"k":0},"ir":{"a":0,"k":36},"is":{"a":0,"k":0},"or":{"a":0,"k":86},"os":{"a":0,"k":0}},
          {"ty":"fl","c":{"a":0,"k":[1,0.84,0.04,1]},"o":{"a":0,"k":100}},
          {"ty":"st","c":{"a":0,"k":[1,1,1,1]},"o":{"a":0,"k":100},"w":{"a":0,"k":6}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"StarShape"}], "ip":0,"op":45,"st":0}
        """.trimIndent(),
    )

    private fun buildCheckPopLottie(): String = lottieHeader(
        "CheckPop", 0, 60, 30,
        """
        {"ddd":0,"ind":1,"ty":4,"nm":"Badge","sr":1,"ks":{
          "o":{"a":0,"k":100},
          "p":{"a":0,"k":[128,128,0]},
          "s":{"a":1,"k":[{"t":0,"s":[15,15,100]},{"t":18,"s":[108,108,100]},{"t":28,"s":[100,100,100]},{"t":60,"s":[100,100,100]}]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"el","p":{"a":0,"k":[0,0]},"s":{"a":0,"k":[164,164]}},
          {"ty":"fl","c":{"a":0,"k":[0.08,0.82,0.52,1]},"o":{"a":0,"k":100}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"Bg"}], "ip":0,"op":60,"st":0},
        {"ddd":0,"ind":2,"ty":4,"nm":"Tick","sr":1,"ks":{
          "o":{"a":0,"k":100},
          "p":{"a":0,"k":[128,128,0]},
          "s":{"a":0,"k":[100,100,100]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"sh","ks":{"a":0,"k":{"c":false,"v":[[-38,2],[-10,30],[44,-26]],"i":[[0,0],[0,0],[0,0]],"o":[[0,0],[0,0],[0,0]]}}},
          {"ty":"st","c":{"a":0,"k":[1,1,1,1]},"o":{"a":0,"k":100},"w":{"a":0,"k":18},"lc":2,"lj":2},
          {"ty":"tm","s":{"a":0,"k":0},"e":{"a":1,"k":[{"t":12,"s":[0]},{"t":36,"s":[100]},{"t":60,"s":[100]}]},"o":{"a":0,"k":0}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"TickPath"}], "ip":0,"op":60,"st":0}
        """.trimIndent(),
    )

    private fun buildEqBarsLottie(): String {
        fun bar(ind: Int, x: Int, maxH: Int, phase: Int) = """
            {"ddd":0,"ind":$ind,"ty":4,"nm":"Bar$ind","sr":1,"ks":{
              "o":{"a":0,"k":100},
              "p":{"a":0,"k":[$x,180,0]},
              "s":{"a":1,"k":[{"t":0,"s":[100,30,100]},{"t":$phase,"s":[100,$maxH,100]},{"t":45,"s":[100,30,100]}]}
            },"ao":0,"shapes":[{"ty":"gr","it":[
              {"ty":"rc","p":{"a":0,"k":[0,-45]},"s":{"a":0,"k":[24,110]},"r":{"a":0,"k":12}},
              {"ty":"fl","c":{"a":0,"k":[0,0.79,0.88,1]},"o":{"a":0,"k":100}},
              {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
            ],"nm":"B"}], "ip":0,"op":45,"st":0}
        """.trimIndent()
        return lottieHeader("Equalizer", 0, 45, 30, listOf(bar(1, 68, 95, 16), bar(2, 108, 120, 24), bar(3, 148, 88, 12), bar(4, 188, 112, 28)).joinToString(","))
    }

    private fun buildFocusScanLottie(): String = lottieHeader(
        "FocusScan", 0, 60, 30,
        """
        {"ddd":0,"ind":1,"ty":4,"nm":"Box","sr":1,"ks":{
          "o":{"a":1,"k":[{"t":0,"s":[100]},{"t":30,"s":[55]},{"t":60,"s":[100]}]},
          "p":{"a":0,"k":[128,128,0]},
          "s":{"a":1,"k":[{"t":0,"s":[100,100,100]},{"t":30,"s":[86,86,100]},{"t":60,"s":[100,100,100]}]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"rc","p":{"a":0,"k":[0,0]},"s":{"a":0,"k":[172,172]},"r":{"a":0,"k":20}},
          {"ty":"st","c":{"a":0,"k":[1,0.3,0.45,1]},"o":{"a":0,"k":100},"w":{"a":0,"k":8}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"Rect"}], "ip":0,"op":60,"st":0},
        {"ddd":0,"ind":2,"ty":4,"nm":"ScanLine","sr":1,"ks":{
          "o":{"a":0,"k":90},
          "p":{"a":1,"k":[{"t":0,"s":[128,54,0]},{"t":30,"s":[128,202,0]},{"t":60,"s":[128,54,0]}]}
        },"ao":0,"shapes":[{"ty":"gr","it":[
          {"ty":"rc","p":{"a":0,"k":[0,0]},"s":{"a":0,"k":[156,6]},"r":{"a":0,"k":3}},
          {"ty":"fl","c":{"a":0,"k":[0,0.85,1,1]},"o":{"a":0,"k":100}},
          {"ty":"tr","p":{"a":0,"k":[0,0]},"a":{"a":0,"k":[0,0]},"s":{"a":0,"k":[100,100]},"r":{"a":0,"k":0},"o":{"a":0,"k":100}}
        ],"nm":"Line"}], "ip":0,"op":60,"st":0}
        """.trimIndent(),
    )
}
