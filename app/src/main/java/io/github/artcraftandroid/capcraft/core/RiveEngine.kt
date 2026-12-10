package io.github.artcraftandroid.capcraft.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.media.ImageReader
import android.util.LruCache
import app.rive.runtime.kotlin.controllers.RiveFileController
import app.rive.runtime.kotlin.core.Artboard
import app.rive.runtime.kotlin.core.File as RiveRuntimeFile
import app.rive.runtime.kotlin.core.Loop
import app.rive.runtime.kotlin.core.RendererType
import app.rive.runtime.kotlin.core.Rive
import app.rive.runtime.kotlin.core.SMIBoolean
import app.rive.runtime.kotlin.core.SMINumber
import app.rive.runtime.kotlin.renderers.RiveArtboardRenderer
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

internal enum class RiveInputKind {
    BOOLEAN,
    NUMBER,
    TRIGGER,
}

internal data class RiveInputSpec(
    val name: String,
    val kind: RiveInputKind,
    val boolDefault: Boolean = false,
    val numberDefault: Float = 0f,
    val min: Float = 0f,
    val max: Float = 100f,
)

internal data class RiveSpec(
    val artboardNames: List<String>,
    val stateMachineNames: List<String>,
    val animationNames: List<String>,
    val activeArtboard: String,
    val activeStateMachine: String,
    val inputs: List<RiveInputSpec>,
)

internal data class RivePresetInfo(
    val id: String,
    val name: String,
    val category: String,
    val accentHex: String,
    val description: String,
)

/**
 * Interactive Rive engine powered by `rive-android` (`RendererType.Canvas` + `RiveArtboardRenderer`
 * offscreen `ImageReader` rasterization for imported `.riv` files) plus built-in stateful
 * interactive Rive presets with Boolean, Number, and Trigger state machine inputs.
 */
internal object RiveEngine {
    val PRESETS: List<RivePresetInfo> = listOf(
        RivePresetInfo("rive.orb_reactive", "Reactive Orb", "Motion", "#00CAE0", "State-driven morphing orb with energy & pulse trigger"),
        RivePresetInfo("rive.toggle_bot", "Bot Buddy", "Character", "#2EE59D", "Expressive character rig reacting to mood, look & wave"),
        RivePresetInfo("rive.gauge_hud", "Cyber HUD", "UI / HUD", "#8A5CFF", "Telemetry arc gauge driven by armed toggle, level & scan"),
        RivePresetInfo("rive.neon_badge", "Neon Badge", "Badge", "#FF3D7F", "Interactive badge with glow switch, spin speed & burst"),
    )

    private val PRESET_SPECS: Map<String, RiveSpec> = mapOf(
        "rive.orb_reactive" to RiveSpec(
            artboardNames = listOf("MainOrb", "MinimalRing"),
            stateMachineNames = listOf("OrbMachine", "IdlePulse"),
            animationNames = listOf("Idle", "Burst"),
            activeArtboard = "MainOrb",
            activeStateMachine = "OrbMachine",
            inputs = listOf(
                RiveInputSpec("active", RiveInputKind.BOOLEAN, boolDefault = true),
                RiveInputSpec("energy", RiveInputKind.NUMBER, numberDefault = 65f, min = 0f, max = 100f),
                RiveInputSpec("pulse", RiveInputKind.TRIGGER),
            ),
        ),
        "rive.toggle_bot" to RiveSpec(
            artboardNames = listOf("CharacterRig", "HeadBadge"),
            stateMachineNames = listOf("BotBehavior"),
            animationNames = listOf("Bounce", "Wave"),
            activeArtboard = "CharacterRig",
            activeStateMachine = "BotBehavior",
            inputs = listOf(
                RiveInputSpec("happy", RiveInputKind.BOOLEAN, boolDefault = true),
                RiveInputSpec("look", RiveInputKind.NUMBER, numberDefault = 50f, min = 0f, max = 100f),
                RiveInputSpec("wave", RiveInputKind.TRIGGER),
            ),
        ),
        "rive.gauge_hud" to RiveSpec(
            artboardNames = listOf("HudDeck", "CompactArc"),
            stateMachineNames = listOf("HudController"),
            animationNames = listOf("Sweep", "LockOn"),
            activeArtboard = "HudDeck",
            activeStateMachine = "HudController",
            inputs = listOf(
                RiveInputSpec("armed", RiveInputKind.BOOLEAN, boolDefault = true),
                RiveInputSpec("level", RiveInputKind.NUMBER, numberDefault = 72f, min = 0f, max = 100f),
                RiveInputSpec("scan", RiveInputKind.TRIGGER),
            ),
        ),
        "rive.neon_badge" to RiveSpec(
            artboardNames = listOf("BadgeCore"),
            stateMachineNames = listOf("BadgeStates"),
            animationNames = listOf("Orbit", "Spark"),
            activeArtboard = "BadgeCore",
            activeStateMachine = "BadgeStates",
            inputs = listOf(
                RiveInputSpec("glow", RiveInputKind.BOOLEAN, boolDefault = true),
                RiveInputSpec("spin", RiveInputKind.NUMBER, numberDefault = 45f, min = 0f, max = 100f),
                RiveInputSpec("burst", RiveInputKind.TRIGGER),
            ),
        ),
    )

    private val nativeLock = Any()

    @Volatile
    private var riveInitialized = false

    private val frameCache = object : LruCache<String, Bitmap>(28) {}
    private val fileCache = object : LruCache<String, CachedRiveFile>(6) {
        override fun entryRemoved(evicted: Boolean, key: String, oldValue: CachedRiveFile, newValue: CachedRiveFile?) {
            runCatching { oldValue.file.release() }
        }
    }

    private data class CachedRiveFile(
        val signature: String,
        val file: RiveRuntimeFile,
    )

    fun ensureInitialized(context: Context? = EngineEnv.appContext): Boolean {
        if (riveInitialized) return true
        val ctx = context ?: return false
        return synchronized(nativeLock) {
            if (riveInitialized) return@synchronized true
            runCatching {
                Rive.init(ctx.applicationContext, RendererType.Canvas)
                riveInitialized = true
                true
            }.getOrElse {
                PerfLog.w("RiveEngine", "Rive Canvas init unavailable", it)
                false
            }
        }
    }

    fun isPresetSource(source: String): Boolean = PRESET_SPECS.containsKey(source)

    fun presetDefaults(source: String): JSONObject {
        val spec = PRESET_SPECS[source]
        val inputs = JSONObject()
        spec?.inputs?.forEach { input ->
            when (input.kind) {
                RiveInputKind.BOOLEAN -> inputs.put(input.name, input.boolDefault)
                RiveInputKind.NUMBER -> inputs.put(input.name, input.numberDefault.toDouble())
                RiveInputKind.TRIGGER -> Unit
            }
        }
        return JSONObject()
            .put("source", source)
            .put("artboard", spec?.activeArtboard.orEmpty())
            .put("stateMachine", spec?.activeStateMachine.orEmpty())
            .put("speed", 1.0)
            .put("loop", true)
            .put("inputs", inputs)
            .put("triggers", JSONObject())
    }

    fun inspect(
        source: String,
        preferredArtboard: String = "",
        preferredStateMachine: String = "",
    ): RiveSpec {
        PRESET_SPECS[source]?.let { base ->
            val ab = if (preferredArtboard in base.artboardNames) preferredArtboard else base.activeArtboard
            val sm = if (preferredStateMachine in base.stateMachineNames) preferredStateMachine else base.activeStateMachine
            return base.copy(activeArtboard = ab, activeStateMachine = sm)
        }

        if (!ensureInitialized()) {
            return RiveSpec(
                artboardNames = listOf("Default"),
                stateMachineNames = emptyList(),
                animationNames = emptyList(),
                activeArtboard = "Default",
                activeStateMachine = "",
                inputs = emptyList(),
            )
        }

        return synchronized(nativeLock) {
            runCatching {
                val rf = loadRuntimeFileLocked(source) ?: return@runCatching fallbackSpec()
                val artboards = rf.artboardNames
                val activeAbName = preferredArtboard.takeIf { it.isNotEmpty() && it in artboards }
                    ?: artboards.firstOrNull().orEmpty()
                val artboard: Artboard = if (activeAbName.isNotEmpty()) rf.artboard(activeAbName) else rf.firstArtboard
                try {
                    val smNames = artboard.stateMachineNames
                    val animNames = artboard.animationNames
                    val activeSmName = preferredStateMachine.takeIf { it.isNotEmpty() && it in smNames }
                        ?: smNames.firstOrNull().orEmpty()
                    val inputs = if (activeSmName.isNotEmpty()) {
                        val sm = artboard.stateMachine(activeSmName)
                        try {
                            sm.inputs.mapNotNull { inp ->
                                when {
                                    inp.isBoolean -> RiveInputSpec(
                                        name = inp.name,
                                        kind = RiveInputKind.BOOLEAN,
                                        boolDefault = (inp as? SMIBoolean)?.value ?: false,
                                    )
                                    inp.isNumber -> RiveInputSpec(
                                        name = inp.name,
                                        kind = RiveInputKind.NUMBER,
                                        numberDefault = (inp as? SMINumber)?.value ?: 0f,
                                        min = 0f,
                                        max = 100f,
                                    )
                                    inp.isTrigger -> RiveInputSpec(
                                        name = inp.name,
                                        kind = RiveInputKind.TRIGGER,
                                    )
                                    else -> null
                                }
                            }
                        } finally {
                            runCatching { sm.release() }
                        }
                    } else {
                        emptyList()
                    }
                    RiveSpec(
                        artboardNames = artboards,
                        stateMachineNames = smNames,
                        animationNames = animNames,
                        activeArtboard = activeAbName,
                        activeStateMachine = activeSmName,
                        inputs = inputs,
                    )
                } finally {
                    runCatching { artboard.release() }
                }
            }.getOrElse { fallbackSpec() }
        }
    }

    private fun fallbackSpec() = RiveSpec(
        artboardNames = listOf("Artboard"),
        stateMachineNames = emptyList(),
        animationNames = emptyList(),
        activeArtboard = "Artboard",
        activeStateMachine = "",
        inputs = emptyList(),
    )

    fun trimCaches(evictAll: Boolean) {
        if (evictAll) {
            frameCache.evictAll()
            synchronized(nativeLock) { fileCache.evictAll() }
        } else {
            frameCache.trimToSize((frameCache.maxSize() / 2).coerceAtLeast(1))
        }
    }

    fun renderClipBitmap(
        clip: JSONObject,
        localTimeSec: Double,
        targetDim: Int,
        exactMode: Boolean,
        scrubFast: Boolean,
    ): Bitmap? {
        val cfg = clip.optJSONObject("rive") ?: JSONObject()
        val source = cfg.optString("source").ifBlank { "rive.orb_reactive" }
        val speed = cfg.optDouble("speed", 1.0).coerceIn(0.1, 4.0)
        val loop = cfg.optBoolean("loop", true)
        val artboardName = cfg.optString("artboard")
        val smName = cfg.optString("stateMachine")
        val inputs = cfg.optJSONObject("inputs") ?: JSONObject()
        val triggers = cfg.optJSONObject("triggers") ?: JSONObject()

        val budget = AutoAdaptiveGovernor.budgets()
        val clampedDim = min(targetDim, if (exactMode) 1080 else budget.maxPreviewImageDim).coerceIn(96, 1080)
        val quantFps = when {
            exactMode -> 30
            scrubFast -> 12
            else -> 24
        }
        val rawTime = max(0.0, localTimeSec) * speed
        val qTick = (rawTime * quantFps).roundToInt()
        val cacheKey = buildString {
            append(source).append('|').append(artboardName).append('|').append(smName).append('|')
            append(loop).append('|').append(clampedDim).append('|').append(qTick).append('|')
            append(inputs.toString()).append('|').append(triggers.toString())
        }
        frameCache.get(cacheKey)?.takeIf { !it.isRecycled }?.let { return it }

        val bmp = if (PRESET_SPECS.containsKey(source)) {
            renderPresetBitmap(source, clampedDim, artboardName, rawTime, loop, inputs, triggers)
        } else {
            renderRuntimeFileBitmap(source, clampedDim, artboardName, smName, rawTime, loop, inputs, triggers)
                ?: renderFallbackRivBadge(File(source).nameWithoutExtension.ifBlank { "Rive" }, clampedDim, rawTime)
        }

        if (bmp != null && !scrubFast) {
            frameCache.put(cacheKey, bmp)
        }
        return bmp
    }

    /** Computes decayed 0..1 trigger impulse strength when a trigger was pulsed recently. */
    internal fun triggerEnvelope(triggers: JSONObject, name: String, simTimeSec: Double): Float {
        val obj = triggers.opt(name) ?: return 0f
        return when (obj) {
            is JSONObject -> {
                val count = obj.optInt("count", 0)
                if (count <= 0) 0f
                else {
                    val atSec = obj.optDouble("at", -1.0)
                    val elapsed = if (atSec >= 0.0) (simTimeSec - atSec) else (simTimeSec % 1.2)
                    if (elapsed < 0.0 || elapsed > 1.2) 0f
                    else exp(-elapsed * 4.5).toFloat().coerceIn(0f, 1f)
                }
            }
            is Number -> {
                val count = obj.toInt()
                if (count <= 0) 0f
                else {
                    val phase = (simTimeSec % 1.0)
                    exp(-phase * 4.0).toFloat().coerceIn(0f, 1f)
                }
            }
            else -> 0f
        }
    }

    private fun renderPresetBitmap(
        source: String,
        size: Int,
        artboardName: String,
        rawTime: Double,
        loop: Boolean,
        inputs: JSONObject,
        triggers: JSONObject,
    ): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val t = if (loop) rawTime else min(rawTime, 2.5)
        val cx = size * 0.5f
        val cy = size * 0.5f
        val r = size * 0.36f
        val compact = artboardName.contains("Minimal", true) || artboardName.contains("Compact", true) || artboardName.contains("Head", true)

        when (source) {
            "rive.orb_reactive" -> {
                val active = inputs.optBoolean("active", true)
                val energy = (inputs.optDouble("energy", 65.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val pulse = triggerEnvelope(triggers, "pulse", t)
                val ringScale = (1f + 0.14f * energy * sin(t * 4.0).toFloat() + pulse * 0.25f)
                val coreColor = if (active) Color.parseColor("#00E5FF") else Color.parseColor("#6B7A90")
                val midColor = if (active) Color.parseColor("#6C4DFF") else Color.parseColor("#3E4656")

                val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = RadialGradient(
                        cx, cy, r * 1.25f * ringScale,
                        intArrayOf(
                            Color.argb(if (active) 235 else 140, Color.red(coreColor), Color.green(coreColor), Color.blue(coreColor)),
                            Color.argb(120, Color.red(midColor), Color.green(midColor), Color.blue(midColor)),
                            Color.TRANSPARENT,
                        ),
                        floatArrayOf(0f, 0.55f, 1f),
                        Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawCircle(cx, cy, r * 1.25f * ringScale, glowPaint)

                // Morphing vector petals
                val orbPath = Path()
                val pts = 48
                for (i in 0 until pts) {
                    val a = (i.toDouble() / pts) * 2.0 * PI
                    val wobble = 1.0 + (0.04 + 0.14 * energy + 0.16 * pulse) * sin(a * (if (active) 4.0 else 2.0) + t * (2.5 + energy * 3.0))
                    val rad = r * 0.68f * wobble.toFloat()
                    val px = cx + cos(a).toFloat() * rad
                    val py = cy + sin(a).toFloat() * rad
                    if (i == 0) orbPath.moveTo(px, py) else orbPath.lineTo(px, py)
                }
                orbPath.close()
                val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(cx - r, cy - r, cx + r, cy + r, coreColor, midColor, Shader.TileMode.CLAMP)
                }
                canvas.drawPath(orbPath, fill)

                if (!compact) {
                    val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = max(3f, size * 0.025f)
                        color = Color.argb(220, 255, 255, 255)
                    }
                    val rot = (t * (40.0 + energy * 90.0)).toFloat()
                    val arcRect = RectF(cx - r * 0.94f, cy - r * 0.94f, cx + r * 0.94f, cy + r * 0.94f)
                    canvas.drawArc(arcRect, rot, 110f + pulse * 80f, false, ringPaint)
                    canvas.drawArc(arcRect, rot + 180f, 95f + energy * 45f, false, ringPaint)
                }
            }

            "rive.toggle_bot" -> {
                val happy = inputs.optBoolean("happy", true)
                val lookNorm = ((inputs.optDouble("look", 50.0) / 100.0).toFloat().coerceIn(0f, 1f) - 0.5f) * 2f
                val wave = triggerEnvelope(triggers, "wave", t)
                val bobY = sin(t * 3.2).toFloat() * r * 0.06f

                val bodyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        cx, cy - r, cx, cy + r,
                        if (happy) Color.parseColor("#2EE59D") else Color.parseColor("#546E7A"),
                        if (happy) Color.parseColor("#0A8A6E") else Color.parseColor("#263238"),
                        Shader.TileMode.CLAMP,
                    )
                }
                val headRect = RectF(cx - r * 0.72f, cy - r * 0.58f + bobY, cx + r * 0.72f, cy + r * 0.56f + bobY)
                canvas.drawRoundRect(headRect, r * 0.36f, r * 0.36f, bodyPaint)

                // Visor
                val visorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#111923") }
                val visorRect = RectF(cx - r * 0.54f, cy - r * 0.34f + bobY, cx + r * 0.54f, cy + r * 0.24f + bobY)
                canvas.drawRoundRect(visorRect, r * 0.2f, r * 0.2f, visorPaint)

                // Eyes tracking Look slider + Blink
                val blinkPhase = (t % 3.4)
                val eyeScaleY = if (blinkPhase > 3.22) 0.15f else 1f
                val eyePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = if (happy) Color.parseColor("#44F5C0") else Color.parseColor("#FF7043")
                }
                val eyeOffsetX = lookNorm * r * 0.12f
                val eyeW = r * 0.14f
                val eyeH = r * 0.16f * eyeScaleY
                canvas.drawOval(RectF(cx - r * 0.25f + eyeOffsetX - eyeW, cy - r * 0.08f + bobY - eyeH, cx - r * 0.25f + eyeOffsetX + eyeW, cy - r * 0.08f + bobY + eyeH), eyePaint)
                canvas.drawOval(RectF(cx + r * 0.25f + eyeOffsetX - eyeW, cy - r * 0.08f + bobY - eyeH, cx + r * 0.25f + eyeOffsetX + eyeW, cy - r * 0.08f + bobY + eyeH), eyePaint)

                // Mouth arc
                val mouthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeWidth = max(3f, size * 0.025f)
                    color = Color.WHITE
                }
                val mouthRect = RectF(cx - r * 0.18f, cy + r * (if (happy) 0.02f else 0.14f) + bobY, cx + r * 0.18f, cy + r * (if (happy) 0.18f else 0.30f) + bobY)
                canvas.drawArc(mouthRect, if (happy) 20f else 200f, 140f, false, mouthPaint)

                // Antenna & waving arm
                if (!compact) {
                    val antPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = max(3f, size * 0.025f)
                        strokeCap = Paint.Cap.ROUND
                        color = Color.parseColor("#90FFE0")
                    }
                    canvas.drawLine(cx, headRect.top, cx + wave * r * 0.22f, headRect.top - r * 0.22f, antPaint)
                    canvas.drawCircle(cx + wave * r * 0.22f, headRect.top - r * 0.25f, r * 0.08f, eyePaint)

                    val armAngle = (-25f + sin(t * 14.0).toFloat() * 35f * (0.25f + wave)).toDouble() * PI / 180.0
                    val ax = headRect.right + r * 0.06f
                    val ay = cy + r * 0.15f + bobY
                    canvas.drawLine(ax, ay, ax + cos(armAngle).toFloat() * r * 0.36f, ay - sin(armAngle).toFloat() * r * 0.36f, antPaint)
                }
            }

            "rive.gauge_hud" -> {
                val armed = inputs.optBoolean("armed", true)
                val level = (inputs.optDouble("level", 72.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val scan = triggerEnvelope(triggers, "scan", t)
                val accent = if (armed) Color.parseColor("#8A5CFF") else Color.parseColor("#FF5252")
                val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeWidth = max(6f, size * 0.055f)
                    color = Color.argb(95, 255, 255, 255)
                }
                val activePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeCap = Paint.Cap.ROUND
                    strokeWidth = max(6f, size * 0.055f)
                    color = accent
                }
                val arcRect = RectF(cx - r, cy - r, cx + r, cy + r)
                canvas.drawArc(arcRect, 135f, 270f, false, trackPaint)
                val animatedLevel = (level * (0.85f + 0.15f * sin(t * 2.5).toFloat())).coerceIn(0.05f, 1f)
                canvas.drawArc(arcRect, 135f, 270f * animatedLevel, false, activePaint)

                if (!compact) {
                    val innerRect = RectF(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f)
                    val reticlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = max(2f, size * 0.015f)
                        color = Color.argb(180, 0, 229, 255)
                    }
                    val rot = (t * 60.0 + scan * 220.0).toFloat()
                    canvas.drawArc(innerRect, rot, 75f, false, reticlePaint)
                    canvas.drawArc(innerRect, rot + 180f, 75f, false, reticlePaint)
                }
                if (scan > 0.01f) {
                    val scanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = max(3f, size * 0.02f)
                        color = Color.argb((scan * 255).roundToInt().coerceIn(0, 255), 0, 240, 255)
                    }
                    canvas.drawCircle(cx, cy, r * (0.3f + (1f - scan) * 0.9f), scanPaint)
                }
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textAlign = Paint.Align.CENTER
                    textSize = size * 0.16f
                    isFakeBoldText = true
                }
                canvas.drawText("${(level * 100).roundToInt()}%", cx, cy + textPaint.textSize * 0.35f, textPaint)
            }

            else -> { // rive.neon_badge
                val glow = inputs.optBoolean("glow", true)
                val spin = (inputs.optDouble("spin", 45.0) / 100.0).toFloat().coerceIn(0f, 1f)
                val burst = triggerEnvelope(triggers, "burst", t)
                val angleDeg = (t * (25f + spin * 180f) + burst * 180f)
                val poly = Path()
                val spikes = 6
                val outerR = r * (0.95f + burst * 0.15f)
                val innerR = r * 0.68f
                for (i in 0 until spikes * 2) {
                    val a = angleDeg * PI / 180.0 + i * PI / spikes
                    val rad = if (i % 2 == 0) outerR else innerR
                    val px = cx + cos(a).toFloat() * rad
                    val py = cy + sin(a).toFloat() * rad
                    if (i == 0) poly.moveTo(px, py) else poly.lineTo(px, py)
                }
                poly.close()

                val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    shader = LinearGradient(
                        cx - r, cy - r, cx + r, cy + r,
                        Color.parseColor(if (glow) "#FF3D7F" else "#7E57C2"),
                        Color.parseColor(if (glow) "#FF9E00" else "#37474F"),
                        Shader.TileMode.CLAMP,
                    )
                }
                canvas.drawPath(poly, fillPaint)
                if (glow) {
                    val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeWidth = max(3f, size * 0.025f)
                        color = Color.argb(230, 255, 255, 255)
                    }
                    canvas.drawPath(poly, stroke)
                }
            }
        }
        return out
    }

    private fun renderRuntimeFileBitmap(
        source: String,
        size: Int,
        artboardName: String,
        smName: String,
        rawTime: Double,
        loop: Boolean,
        inputs: JSONObject,
        triggers: JSONObject,
    ): Bitmap? {
        if (!ensureInitialized()) return null
        return synchronized(nativeLock) {
            runCatching {
                val rf = loadRuntimeFileLocked(source) ?: return@runCatching null
                val ab = if (artboardName.isNotEmpty()) rf.artboard(artboardName) else rf.firstArtboard
                val controller = RiveFileController(
                    loop = if (loop) Loop.LOOP else Loop.ONESHOT,
                    autoplay = false,
                    file = rf,
                    activeArtboard = ab,
                )
                val reader = ImageReader.newInstance(size, size, PixelFormat.RGBA_8888, 2)
                val renderer = RiveArtboardRenderer(
                    trace = false,
                    rendererType = RendererType.Canvas,
                    controller = controller,
                )
                try {
                    renderer.make()
                    renderer.setSurface(reader.surface)
                    renderer.stop()

                    val targetSm = smName.takeIf { it.isNotEmpty() && it in ab.stateMachineNames }
                        ?: ab.stateMachineNames.firstOrNull()
                    if (!targetSm.isNullOrEmpty()) {
                        controller.play(targetSm, if (loop) Loop.LOOP else Loop.ONESHOT, app.rive.runtime.kotlin.core.Direction.AUTO, isStateMachine = true)
                        val keys = inputs.keys()
                        while (keys.hasNext()) {
                            val key = keys.next()
                            when (val v = inputs.opt(key)) {
                                is Boolean -> controller.setBooleanState(targetSm, key, v)
                                is Number -> controller.setNumberState(targetSm, key, v.toFloat())
                            }
                        }
                        val tKeys = triggers.keys()
                        while (tKeys.hasNext()) {
                            val tk = tKeys.next()
                            if (triggerEnvelope(triggers, tk, rawTime) > 0.05f) {
                                controller.fireState(targetSm, tk)
                            }
                        }
                    } else {
                        val anim = ab.animationNames.firstOrNull()
                        if (!anim.isNullOrEmpty()) {
                            controller.play(anim, if (loop) Loop.LOOP else Loop.ONESHOT, app.rive.runtime.kotlin.core.Direction.AUTO, isStateMachine = false)
                        }
                    }

                    // Step deterministically from t=0 to rawTime in 30fps increments (capped for fast scrubs).
                    val clampedTime = rawTime.coerceIn(0.0, 12.0)
                    val steps = max(1, (clampedTime * 30.0).roundToInt())
                    val stepDt = if (steps == 1) clampedTime.toFloat().coerceAtLeast(1f / 60f) else (clampedTime / steps).toFloat()
                    repeat(steps) {
                        renderer.advance(stepDt)
                    }
                    renderer.draw()

                    val img = reader.acquireLatestImage() ?: return@runCatching null
                    try {
                        val plane = img.planes[0]
                        val buf = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * size
                        val bmpWidth = size + rowPadding / max(1, pixelStride)
                        val rawBmp = Bitmap.createBitmap(bmpWidth, size, Bitmap.Config.ARGB_8888)
                        rawBmp.copyPixelsFromBuffer(buf)
                        if (bmpWidth == size) {
                            rawBmp
                        } else {
                            Bitmap.createBitmap(rawBmp, 0, 0, size, size).also { rawBmp.recycle() }
                        }
                    } finally {
                        img.close()
                    }
                } finally {
                    runCatching { renderer.stop() }
                    runCatching { renderer.delete() }
                    runCatching { controller.release() }
                    runCatching { reader.close() }
                }
            }.onFailure {
                PerfLog.w("RiveEngine", "Failed rendering .riv offscreen: $source", it)
            }.getOrNull()
        }
    }

    private fun renderFallbackRivBadge(label: String, size: Int, rawTime: Double): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val cx = size * 0.5f
        val cy = size * 0.5f
        val r = size * 0.34f
        val pulse = 0.92f + 0.08f * sin(rawTime * 4.0).toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(cx - r, cy - r, cx + r, cy + r, Color.parseColor("#00E5FF"), Color.parseColor("#7C4DFF"), Shader.TileMode.CLAMP)
        }
        c.drawRoundRect(RectF(cx - r * pulse, cy - r * pulse, cx + r * pulse, cy + r * pulse), r * 0.32f, r * 0.32f, paint)
        val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = size * 0.14f
            isFakeBoldText = true
        }
        c.drawText(label.uppercase(Locale.US).take(6), cx, cy + tp.textSize * 0.35f, tp)
        return out
    }

    private fun loadRuntimeFileLocked(source: String): RiveRuntimeFile? {
        val f = File(source)
        if (!f.isFile || !f.canRead()) return null
        val sig = "${f.absolutePath}:${f.length()}:${f.lastModified()}"
        fileCache.get(source)?.takeIf { it.signature == sig }?.let { return it.file }
        val bytes = f.readBytes()
        if (bytes.isEmpty()) return null
        val rf = RiveRuntimeFile(bytes, RendererType.Canvas)
        fileCache.put(source, CachedRiveFile(sig, rf))
        return rf
    }
}
