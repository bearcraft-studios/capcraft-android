package io.github.artcraftandroid.capcraft.core

import java.io.File

class MobileException(message: String) : Exception(message)

enum class Motion {
    STILL,
    PLAYING,
    SCRUBBING,
}

enum class RowKind {
    MAIN,
    OVERLAY,
    EFFECT,
    FILTER,
    TEXT,
    AUDIO,
}

class Picture(
    val width: UInt,
    val height: UInt,
    val rgba: ByteArray,
)

data class ClipView(
    val id: String,
    val trackId: String,
    val kind: String,
    val mediaId: String,
    val name: String,
    val path: String,
    val startUs: Long,
    val durationUs: Long,
    val sourceStartUs: Long,
    val mediaDurationUs: Long,
    val mediaWidth: UInt,
    val mediaHeight: UInt,
    val speed: Double,
    val curved: Boolean,
    val volume: Double,
    val fadeInUs: Long,
    val fadeOutUs: Long,
    val audible: Boolean,
    val muted: Boolean,
    val text: String,
    val effectId: String,
    val transitionId: String,
    val transitionUs: Long,
    val keysUs: List<Long>,
    val json: String,
)

data class RowView(
    val trackId: String,
    val kind: RowKind,
    val muted: Boolean,
    val visible: Boolean,
    val allVideos: Boolean,
    val clips: List<ClipView>,
)

data class TimelineView(
    val revision: ULong,
    val name: String,
    val width: UInt,
    val height: UInt,
    val fpsNum: Long,
    val fpsDen: Long,
    val durationUs: Long,
    val canUndo: Boolean,
    val canRedo: Boolean,
    val rows: List<RowView>,
    val createdId: String,
)

data class ClipBox(
    val clipId: String,
    val cx: Double,
    val cy: Double,
    val width: Double,
    val height: Double,
    val rotation: Double,
    val scale: Double,
    val offsetX: Double,
    val offsetY: Double,
)

data class MediaInfo(
    val id: String,
    val kind: String,
    val durationUs: Long,
    val width: UInt,
    val height: UInt,
    val hasAudio: Boolean,
)

data class ProjectSummary(
    val path: String,
    val name: String,
    val width: UInt,
    val height: UInt,
    val durationUs: Long,
    val modifiedMs: Long,
    val sizeBytes: Long,
    val cover: String?,
)

data class ParamInfo(
    val key: String,
    val label: String,
    val min: Double,
    val max: Double,
    val default: Double,
    val step: Double,
    val unit: String,
)

data class PackageInfo(
    val id: String,
    val name: String,
    val kind: String,
    val category: String,
    val shelves: List<String>,
    val intensity: String,
    val params: List<ParamInfo>,
)

data class FontFace(
    val family: String,
    val path: String,
)

data class ExportSettings(
    val resolution: UInt,
    val fps: UInt,
    val bitrateKbps: UInt,
    val hevc: Boolean,
    val output: String,
)

data class GifSettings(
    val output: String,
    val shortSide: UInt,
    val fps: UInt,
)

data class TranscriptLine(
    val startUs: Long,
    val endUs: Long,
    val text: String,
)

data class SpeechModel(
    val id: String,
    val label: String,
    val family: String,
    val sizeBytes: ULong,
    val downloaded: Boolean,
)

data class Voice(
    val id: Int,
    val name: String,
    val family: String,
)

data class PausesRemoved(
    val view: TimelineView,
    val lines: List<TranscriptLine>,
)

interface ExportListener {
    fun onProgress(fraction: Float)
    fun onDone(path: String)
    fun onFailed(message: String, cancelled: Boolean)
}

interface PlaybackListener {
    fun onError(message: String)
}

interface SpeechListener {
    fun onProgress(fraction: Float, stage: String)
    fun onDone(result: TimelineView?)
    fun onFailed(message: String)
}

interface TranscriptListener {
    fun onProgress(fraction: Float, stage: String)
    fun onDone(lines: List<TranscriptLine>)
    fun onFailed(message: String)
}

interface TrackListener {
    fun onProgress(fraction: Float)
    fun onDone(result: TimelineView)
    fun onFailed(message: String)
}

internal object EngineEnv {
    @Volatile var initialized = false
    @Volatile var appContext: android.content.Context? = null
    lateinit var filesDir: File
    lateinit var cacheDir: File
    lateinit var projectsDir: File
    lateinit var trashDir: File
    lateinit var looksDir: File
    lateinit var exportsDir: File
    lateinit var modelsDir: File
    @Volatile var linkage: Boolean = true

    fun requireInit() {
        if (!initialized) throw MobileException("The engine has not been started")
    }
}

fun init(filesDir: String, cacheDir: String) {
    val fDir = File(filesDir).apply { mkdirs() }
    val cDir = File(cacheDir).apply { mkdirs() }
    EngineEnv.filesDir = fDir
    EngineEnv.cacheDir = cDir
    EngineEnv.projectsDir = File(fDir, "projects").apply { mkdirs() }
    EngineEnv.trashDir = File(fDir, "trash").apply { mkdirs() }
    EngineEnv.looksDir = File(fDir, "looks").apply { mkdirs() }
    EngineEnv.exportsDir = File(cDir, "exports").apply { mkdirs() }
    EngineEnv.modelsDir = File(fDir, "models").apply { mkdirs() }
    EngineEnv.initialized = true
    EngineEnv.appContext?.let { AutoAdaptiveGovernor.init(it) }
    NativeRustBridge.ensureLoaded()
    EngineCatalogue.reloadLooks()
    ProjectLibrary.purgeExpiredTrash()
}

fun engineVersion(): String =
    if (NativeRustBridge.isAvailable) "CapCraft Rust+${NativeRustBridge.cachedVersion}"
    else "CapCraft Pure-Kotlin 1.0"

fun trimMemory(level: Int = android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) {
    AutoAdaptiveGovernor.onTrimMemory(level)
    val evictAll = level >= android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN ||
        level == android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
    CutoutMasks.trimCaches(evictAll)
    PoseFaceEngine.trimCaches(evictAll)
    Media3TranscodeFallback.trimCaches(evictAll)
    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
        AgslShaderEngine.trimCaches(evictAll)
    }
    VectorAnimationEngine.trimCaches(evictAll)
    Filament3DEngine.trimCaches(evictAll)
    ThreeJsBridgeEngine.trimCaches(evictAll)
    RiveEngine.trimCaches(evictAll)
}

fun exportPath(name: String): String {
    EngineEnv.requireInit()
    val clean = name.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "export.mp4" }
    EngineEnv.exportsDir.mkdirs()
    return File(EngineEnv.exportsDir, clean).absolutePath
}

fun modelsFolder(): String {
    EngineEnv.requireInit()
    return EngineEnv.modelsDir.apply { mkdirs() }.absolutePath
}

fun setLinkage(on: Boolean) {
    EngineEnv.linkage = on
}

fun linkageOn(): Boolean = EngineEnv.linkage

internal fun even(n: UInt): UInt {
    val v = n.toInt().coerceAtLeast(2)
    return ((v / 2) * 2).toUInt()
}

internal fun micros(seconds: Double): Long = (seconds * 1_000_000.0).toLong()

internal fun seconds(us: Long): Double = us.toDouble() / 1_000_000.0
