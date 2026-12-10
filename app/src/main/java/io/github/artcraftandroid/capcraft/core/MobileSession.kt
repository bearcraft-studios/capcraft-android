package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class MobileSession private constructor(
    private val projectPath: String,
    internal var doc: JSONObject,
) {
    private val lock = Any()
    private val undoStack = ArrayDeque<Pair<String, JSONObject>>()
    private val redoStack = ArrayDeque<Pair<String, JSONObject>>()
    private var activeGesture: String? = null
    private var revision = 1L
    private val counter = AtomicInteger(1)

    companion object {
        fun open(path: String): MobileSession {
            EngineEnv.requireInit()
            val dir = File(path).apply { mkdirs() }
            val file = ProjectLibrary.docFile(dir)
            val doc = if (file.isFile) {
                runCatching { JSONObject(file.readText()) }.getOrElse {
                    ProjectLibrary.createEmptyDoc(dir.name, 1080u, 1920u, 30u)
                }
            } else {
                ProjectLibrary.createEmptyDoc(dir.name, 1080u, 1920u, 30u).also {
                    file.writeText(it.toString())
                }
            }
            return MobileSession(dir.absolutePath, doc)
        }
    }

    fun destroy() {
        runCatching { save() }
    }

    fun path(): String = projectPath

    internal fun snapshotDoc(): JSONObject = synchronized(lock) { JSONObject(doc.toString()) }

    internal fun mutate(label: String, gesture: String? = null, block: (JSONObject) -> String?): TimelineView {
        synchronized(lock) {
            val before = JSONObject(doc.toString())
            val working = JSONObject(doc.toString())
            val tied = TimelineEngine.linkageBefore(working)
            val createdId = block(working)
            val tl = working.optJSONObject("timeline")
            if (tl != null) {
                TimelineEngine.packMain(tl)
                TimelineEngine.linkageFollow(working, tied)
            }
            if (gesture == null || gesture != activeGesture || undoStack.isEmpty()) {
                undoStack.addLast(label to before)
                if (undoStack.size > 60) undoStack.removeFirst()
                activeGesture = gesture
            }
            redoStack.clear()
            doc = working
            revision++
            PlaybackEngine.syncSession(this)
            return TimelineEngine.buildView(doc, revision, undoStack.isNotEmpty(), redoStack.isNotEmpty(), createdId.orEmpty())
        }
    }

    internal fun refreshWithoutUndo(): TimelineView = synchronized(lock) {
        revision++
        TimelineEngine.buildView(doc, revision, undoStack.isNotEmpty(), redoStack.isNotEmpty())
    }

    fun view(): TimelineView = synchronized(lock) {
        TimelineEngine.buildView(doc, revision, undoStack.isNotEmpty(), redoStack.isNotEmpty())
    }

    private fun bakeCutoutIfNeeded(d: JSONObject, cmd: JSONObject) {
        if (cmd.optString("op") != "addCutoutStroke") return
        val clipId = cmd.optString("clipId")
        if (clipId.isEmpty()) return
        val clips = d.optJSONObject("timeline")?.optJSONArray("clips") ?: return
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId } ?: return
        val media = findMedia(d, c.optString("mediaId"))
        CutoutMasks.bakeStrokesOnClip(projectPath, c, media)
    }

    fun apply(command: String, gesture: String?): TimelineView {
        val json = runCatching { JSONObject(command) }
            .getOrElse { throw MobileException("Invalid command") }
        val label = TimelineEngine.opLabel(json)
        return mutate(label, gesture) { d ->
            val res = TimelineEngine.applyCommand(d, json)
            bakeCutoutIfNeeded(d, json)
            res
        }
    }

    fun applyBatch(commands: String): TimelineView {
        val arr = runCatching { JSONArray(commands) }
            .getOrElse { throw MobileException("Invalid batch") }
        if (arr.length() == 0) return view()
        val firstLabel = TimelineEngine.opLabel(arr.optJSONObject(0) ?: JSONObject())
        return mutate(firstLabel, null) { d ->
            var last: String? = null
            for (i in 0 until arr.length()) {
                val cmd = arr.getJSONObject(i)
                val res = TimelineEngine.applyCommand(d, cmd)
                bakeCutoutIfNeeded(d, cmd)
                if (res != null) last = res
            }
            last
        }
    }

    fun endGesture() {
        synchronized(lock) { activeGesture = null }
    }

    fun undo(): TimelineView = synchronized(lock) {
        activeGesture = null
        val prev = undoStack.removeLastOrNull() ?: return view()
        redoStack.addLast(prev.first to JSONObject(doc.toString()))
        doc = prev.second
        revision++
        PlaybackEngine.syncSession(this)
        TimelineEngine.buildView(doc, revision, undoStack.isNotEmpty(), redoStack.isNotEmpty())
    }

    fun redo(): TimelineView = synchronized(lock) {
        activeGesture = null
        val next = redoStack.removeLastOrNull() ?: return view()
        undoStack.addLast(next.first to JSONObject(doc.toString()))
        doc = next.second
        revision++
        PlaybackEngine.syncSession(this)
        TimelineEngine.buildView(doc, revision, undoStack.isNotEmpty(), redoStack.isNotEmpty())
    }

    fun undoName(): String = synchronized(lock) { undoStack.lastOrNull()?.first.orEmpty() }

    fun redoName(): String = synchronized(lock) { redoStack.lastOrNull()?.first.orEmpty() }

    fun save() {
        val text = synchronized(lock) { doc.toString() }
        val dir = File(projectPath).apply { mkdirs() }
        val target = ProjectLibrary.docFile(dir)
        val tmp = File(dir, ProjectLibrary.DOC_NAME + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) target.writeText(text)
    }

    fun rename(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) throw MobileException("Name cannot be empty")
        synchronized(lock) {
            (doc.optJSONObject("video") ?: JSONObject().also { doc.put("video", it) }).put("name", clean)
            revision++
        }
        save()
    }

    private fun nextId(d: JSONObject, kind: String): String {
        val nextIds = d.optJSONObject("nextIds") ?: JSONObject().also { d.put("nextIds", it) }
        val num = nextIds.optInt(kind, 1)
        nextIds.put(kind, num + 1)
        val prefix = when (kind) {
            "track" -> "t"
            "clip" -> "c"
            "media" -> "m"
            else -> "x"
        }
        return "$prefix$num"
    }

    internal fun findMedia(d: JSONObject, mediaId: String): JSONObject? {
        val arr = d.optJSONArray("media") ?: return null
        for (i in 0 until arr.length()) {
            val m = arr.getJSONObject(i)
            if (m.optString("id") == mediaId) return m
        }
        return null
    }

    private fun importInternal(path: String, forceAudio: Boolean): MediaInfo {
        val probed = MediaProbe.probe(path)
        if (forceAudio && !probed.hasAudio) throw MobileException("That file has no sound")
        val targetKind = if (forceAudio) "audio" else probed.kind
        synchronized(lock) {
            val mediaArr = doc.optJSONArray("media") ?: JSONArray().also { doc.put("media", it) }
            for (i in 0 until mediaArr.length()) {
                val m = mediaArr.getJSONObject(i)
                if (m.optString("path") == path && m.optString("kind") == targetKind) {
                    return MediaInfo(
                        id = m.optString("id"),
                        kind = targetKind,
                        durationUs = if (targetKind == "image") 0L else micros(m.optDouble("duration", 0.0)),
                        width = if (targetKind == "audio") 0u else m.optInt("width", 0).coerceAtLeast(0).toUInt(),
                        height = if (targetKind == "audio") 0u else m.optInt("height", 0).coerceAtLeast(0).toUInt(),
                        hasAudio = m.optBoolean("hasAudio", false),
                    )
                }
            }
            val id = nextId(doc, "media")
            val entry = JSONObject()
                .put("id", id)
                .put("kind", targetKind)
                .put("path", path)
                .put("duration", seconds(probed.durationUs))
                .put("width", if (targetKind == "audio") 0 else probed.width)
                .put("height", if (targetKind == "audio") 0 else probed.height)
                .put("hasAudio", probed.hasAudio || targetKind == "audio")
            mediaArr.put(entry)
            revision++
            return MediaInfo(
                id = id,
                kind = targetKind,
                durationUs = if (targetKind == "image") 0L else probed.durationUs,
                width = if (targetKind == "audio") 0u else probed.width.toUInt(),
                height = if (targetKind == "audio") 0u else probed.height.toUInt(),
                hasAudio = probed.hasAudio || targetKind == "audio",
            )
        }
    }

    fun import(path: String): MediaInfo = importInternal(path, forceAudio = false)

    fun importSound(path: String): MediaInfo = importInternal(path, forceAudio = true)

    internal fun newClipJson(
        id: String,
        trackId: String,
        kind: String,
        mediaId: String,
        name: String,
        start: Double,
        duration: Double,
        sourceStart: Double = 0.0,
    ): JSONObject = JSONObject()
        .put("id", id)
        .put("trackId", trackId)
        .put("kind", kind)
        .put("mediaId", mediaId)
        .put("name", name)
        .put("start", start)
        .put("duration", duration.coerceAtLeast(0.05))
        .put("sourceStart", sourceStart)
        .put("speed", 1.0)
        .put("volume", 1.0)
        .put("fadeIn", 0.0)
        .put("fadeOut", 0.0)
        .put("muted", false)
        .put("preservePitch", false)
        .put("opacity", 1.0)
        .put("flipH", false)
        .put("flipV", false)
        .put("blend", "normal")
        .put("scale", 1.0)
        .put("offsetX", 0.0)
        .put("offsetY", 0.0)
        .put("rotation", 0.0)
        .put("stretchX", 1.0)
        .put("stretchY", 1.0)
        .put("filters", JSONArray())
        .put("videoEffects", JSONArray())
        .put("keys", JSONArray())

    fun addToMain(mediaIds: List<String>, atUs: Long): TimelineView {
        if (mediaIds.isEmpty()) return view()
        return mutate("Add clip") { d ->
            val tl = d.getJSONObject("timeline")
            val tracks = tl.getJSONArray("tracks")
            val clips = tl.getJSONArray("clips")
            val mainTrackId = tracks.getJSONObject(0).optString("id")
            var cursor = seconds(atUs).coerceAtLeast(0.0)
            var wasEmpty = true
            for (i in 0 until clips.length()) {
                if (clips.getJSONObject(i).optString("trackId") == mainTrackId) {
                    wasEmpty = false
                    break
                }
            }
            var firstId: String? = null
            for (mid in mediaIds) {
                val m = findMedia(d, mid) ?: throw MobileException("Media not found")
                val k = if (m.optString("kind") == "image") "image" else "video"
                val dur = if (k == "image") TimelineEngine.STILL_SECONDS else m.optDouble("duration", TimelineEngine.STILL_SECONDS).coerceAtLeast(0.1)
                val cid = nextId(d, "clip")
                val title = File(m.optString("path")).nameWithoutExtension.ifBlank { "Clip" }
                clips.put(newClipJson(cid, mainTrackId, k, mid, title, cursor, dur))
                if (firstId == null) firstId = cid
                if (wasEmpty) {
                    val mw = m.optInt("width", 0)
                    val mh = m.optInt("height", 0)
                    if (mw > 0 && mh > 0) {
                        val video = d.getJSONObject("video")
                        val shortSide = min(mw, mh)
                        val s = if (shortSide > 1080) 1080.0 / shortSide else 1.0
                        video.put("width", even((mw * s).toInt().coerceAtLeast(2).toUInt()).toInt())
                        video.put("height", even((mh * s).toInt().coerceAtLeast(2).toUInt()).toInt())
                    }
                    wasEmpty = false
                }
                cursor += dur
            }
            firstId
        }
    }

    internal fun ensureTrackFor(d: JSONObject, kind: RowKind, all: Boolean, start: Double, dur: Double): String {
        val tl = d.getJSONObject("timeline")
        TimelineEngine.freeLane(tl, kind, all, start, dur)?.let { return it }
        val tracks = tl.getJSONArray("tracks")
        val tid = nextId(d, "track")
        val insertAt = TimelineEngine.insertIndexForTier(tl, TimelineEngine.tier(kind, all))
        val newTrack = JSONObject().put("id", tid).put("muted", false).put("visible", true)
        val nextTracks = JSONArray()
        for (i in 0 until tracks.length()) {
            if (i == insertAt) nextTracks.put(newTrack)
            nextTracks.put(tracks.getJSONObject(i))
        }
        if (insertAt >= tracks.length()) nextTracks.put(newTrack)
        tl.put("tracks", nextTracks)
        if (kind == RowKind.EFFECT && all) {
            val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
            val arr = extra.optJSONArray(TimelineEngine.ALL_VIDEOS) ?: JSONArray().also { extra.put(TimelineEngine.ALL_VIDEOS, it) }
            arr.put(tid)
        }
        return tid
    }

    fun addOverlay(mediaId: String, atUs: Long): TimelineView = mutate("Add overlay") { d ->
        val m = findMedia(d, mediaId) ?: throw MobileException("Media not found")
        val k = if (m.optString("kind") == "image") "image" else "video"
        val dur = if (k == "image") TimelineEngine.STILL_SECONDS else m.optDouble("duration", TimelineEngine.STILL_SECONDS).coerceAtLeast(0.1)
        val start = seconds(atUs).coerceAtLeast(0.0)
        val tid = ensureTrackFor(d, RowKind.OVERLAY, false, start, dur)
        val cid = nextId(d, "clip")
        val title = File(m.optString("path")).nameWithoutExtension.ifBlank { "Overlay" }
        d.getJSONObject("timeline").getJSONArray("clips").put(newClipJson(cid, tid, k, mediaId, title, start, dur))
        cid
    }

    fun addAudio(mediaId: String, atUs: Long): TimelineView = mutate("Add sound") { d ->
        val m = findMedia(d, mediaId) ?: throw MobileException("Audio not found")
        val dur = m.optDouble("duration", TimelineEngine.STILL_SECONDS).coerceAtLeast(0.1)
        val start = seconds(atUs).coerceAtLeast(0.0)
        val tid = ensureTrackFor(d, RowKind.AUDIO, false, start, dur)
        val cid = nextId(d, "clip")
        val title = File(m.optString("path")).nameWithoutExtension.ifBlank { "Audio" }
        d.getJSONObject("timeline").getJSONArray("clips").put(newClipJson(cid, tid, "audio", mediaId, title, start, dur))
        cid
    }

    fun addSticker(mediaId: String, atUs: Long, durationUs: Long): TimelineView = mutate("Add sticker") { d ->
        val m = findMedia(d, mediaId) ?: throw MobileException("Sticker not found")
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.TEXT, false, start, dur)
        val cid = nextId(d, "clip")
        val rawName = File(m.optString("path")).nameWithoutExtension.ifBlank { "sticker" }
        val name = if (rawName.startsWith(TimelineEngine.STICKER_PREFIX)) rawName else TimelineEngine.STICKER_PREFIX + rawName
        val clip = newClipJson(cid, tid, "image", mediaId, name, start, dur).put("scale", 0.35)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addText(atUs: Long, durationUs: Long, style: String): TimelineView = mutate("Add text") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.TEXT, false, start, dur)
        val cid = nextId(d, "clip")
        val textObj = runCatching { JSONObject(style) }.getOrElse { JSONObject().put("content", "Text") }
        val label = textObj.optString("content").lineSequence().firstOrNull()?.take(24)?.ifBlank { "Text" } ?: "Text"
        val clip = newClipJson(cid, tid, "text", "", label, start, dur).put("text", textObj)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addShape(atUs: Long, durationUs: Long, style: String, name: String): TimelineView = mutate("Add shape") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.TEXT, false, start, dur)
        val cid = nextId(d, "clip")
        val shapeObj = runCatching { JSONObject(style) }.getOrElse { JSONObject().put("kind", "rect") }
        val clip = newClipJson(cid, tid, "shape", "", name.ifBlank { "Shape" }, start, dur).put("shape", shapeObj)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addLayer(effectId: String, name: String, atUs: Long, durationUs: Long): TimelineView = mutate("Add layer") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val rowKind = TimelineEngine.layerKind(effectId)
        val tid = ensureTrackFor(d, rowKind, false, start, dur)
        val cid = nextId(d, "clip")
        val clip = newClipJson(cid, tid, "layer", "", name.ifBlank { effectId }, start, dur)
            .put("videoEffects", JSONArray().put(JSONObject().put("id", effectId).put("params", JSONObject())))
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addSvg(source: String, name: String, atUs: Long, durationUs: Long = 4_000_000L): TimelineView = mutate("Add SVG") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.OVERLAY, false, start, dur)
        val cid = nextId(d, "clip")
        val cfg = JSONObject().put("source", source).put("anim", "none").put("tint", "").put("speed", 1.0)
        val clip = newClipJson(cid, tid, "svg", "", name.ifBlank { "SVG Vector" }, start, dur)
            .put("scale", 0.55)
            .put("svg", cfg)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addLottie(source: String, name: String, atUs: Long, durationUs: Long = 4_000_000L): TimelineView = mutate("Add Lottie") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.OVERLAY, false, start, dur)
        val cid = nextId(d, "clip")
        val cfg = JSONObject().put("source", source).put("speed", 1.0).put("loop", true).put("reverse", false).put("tint", "")
        val clip = newClipJson(cid, tid, "lottie", "", name.ifBlank { "Lottie" }, start, dur)
            .put("scale", 0.52)
            .put("lottie", cfg)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addModel3D(source: String, name: String, atUs: Long, durationUs: Long = 5_000_000L): TimelineView = mutate("Add 3D Model") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.OVERLAY, false, start, dur)
        val cid = nextId(d, "clip")
        val cfg = JSONObject()
            .put("source", source)
            .put("yaw", 25.0)
            .put("pitch", -14.0)
            .put("roll", 0.0)
            .put("spinSpeed", 35.0)
            .put("zoom", 1.0)
            .put("animSpeed", 1.0)
            .put("light", 1.0)
        val clip = newClipJson(cid, tid, "model3d", "", name.ifBlank { "3D Object" }, start, dur)
            .put("scale", 0.65)
            .put("model3d", cfg)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addThreeJs(template: String, name: String, hue: Float, atUs: Long, durationUs: Long = 5_000_000L): TimelineView = mutate("Add Three.js") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.OVERLAY, false, start, dur)
        val cid = nextId(d, "clip")
        val cfg = JSONObject()
            .put("template", template)
            .put("speed", 1.0)
            .put("density", 1.0)
            .put("hue", hue.toDouble())
            .put("glow", 0.8)
            .put("zoom", 1.0)
            .put("customCode", "")
        val clip = newClipJson(cid, tid, "threejs", "", name.ifBlank { "Three.js Scene" }, start, dur)
            .put("scale", 0.7)
            .put("threejs", cfg)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun addRive(source: String, name: String, atUs: Long, durationUs: Long = 4_000_000L): TimelineView = mutate("Add Rive") { d ->
        val start = seconds(atUs).coerceAtLeast(0.0)
        val dur = seconds(durationUs).coerceAtLeast(0.1)
        val tid = ensureTrackFor(d, RowKind.OVERLAY, false, start, dur)
        val cid = nextId(d, "clip")
        val cfg = if (RiveEngine.isPresetSource(source)) {
            RiveEngine.presetDefaults(source)
        } else {
            val spec = RiveEngine.inspect(source)
            val inputs = JSONObject()
            spec.inputs.forEach { inp ->
                when (inp.kind) {
                    RiveInputKind.BOOLEAN -> inputs.put(inp.name, inp.boolDefault)
                    RiveInputKind.NUMBER -> inputs.put(inp.name, inp.numberDefault.toDouble())
                    RiveInputKind.TRIGGER -> Unit
                }
            }
            JSONObject()
                .put("source", source)
                .put("artboard", spec.activeArtboard)
                .put("stateMachine", spec.activeStateMachine)
                .put("speed", 1.0)
                .put("loop", true)
                .put("inputs", inputs)
                .put("triggers", JSONObject())
        }
        val clip = newClipJson(cid, tid, "rive", "", name.ifBlank { "Rive Motion" }, start, dur)
            .put("scale", 0.62)
            .put("rive", cfg)
        d.getJSONObject("timeline").getJSONArray("clips").put(clip)
        cid
    }

    fun delete(clipIds: List<String>): TimelineView = mutate("Delete") { d ->
        val gone = clipIds.toSet()
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val next = JSONArray()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("id") !in gone) next.put(c)
        }
        tl.put("clips", next)
        null
    }

    fun split(clipIds: List<String>, atUs: Long): TimelineView = mutate("Split") { d ->
        val targets = clipIds.toSet()
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val atSec = seconds(atUs)
        var rightId: String? = null
        val next = JSONArray()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val cid = c.optString("id")
            if (cid in targets) {
                val start = c.optDouble("start", 0.0)
                val dur = c.optDouble("duration", 0.0)
                if (atSec > start + 0.05 && atSec < start + dur - 0.05) {
                    val leftDur = atSec - start
                    val rightDur = dur - leftDur
                    val speed = c.optDouble("speed", 1.0)
                    val srcStart = c.optDouble("sourceStart", 0.0)
                    c.put("duration", leftDur)
                    val right = JSONObject(c.toString())
                    val rid = nextId(d, "clip")
                    right.put("id", rid)
                    right.put("start", atSec)
                    right.put("duration", rightDur)
                    if (c.optString("kind") == "video" || c.optString("kind") == "audio") {
                        right.put("sourceStart", srcStart + leftDur * speed)
                    }
                    right.remove("transitionIn")
                    next.put(c)
                    next.put(right)
                    rightId = rid
                    continue
                }
            }
            next.put(c)
        }
        tl.put("clips", next)
        rightId
    }

    fun cutRange(startUs: Long, endUs: Long): TimelineView = mutate("Cut range") { d ->
        val a = seconds(startUs)
        val b = seconds(endUs)
        if (b <= a) return@mutate null
        val len = b - a
        val tl = d.getJSONObject("timeline")
        val mainId = tl.getJSONArray("tracks").getJSONObject(0).optString("id")
        val clips = tl.getJSONArray("clips")
        val next = JSONArray()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val cs = c.optDouble("start", 0.0)
            val cd = c.optDouble("duration", 0.0)
            val ce = cs + cd
            if (ce <= a || cs >= b) {
                if (cs >= b && c.optString("trackId") != mainId) {
                    c.put("start", max(0.0, cs - len))
                }
                next.put(c)
            } else if (cs >= a && ce <= b) {
                // completely inside cut range -> removed
            } else if (cs < a && ce > b) {
                val leftDur = a - cs
                val rightDur = ce - b
                val speed = c.optDouble("speed", 1.0)
                val src = c.optDouble("sourceStart", 0.0)
                c.put("duration", leftDur)
                val right = JSONObject(c.toString())
                right.put("id", nextId(d, "clip"))
                right.put("start", a)
                right.put("duration", rightDur)
                if (c.optString("kind") in listOf("video", "audio")) {
                    right.put("sourceStart", src + (b - cs) * speed)
                }
                right.remove("transitionIn")
                next.put(c)
                next.put(right)
            } else if (cs < a) {
                c.put("duration", max(0.05, a - cs))
                next.put(c)
            } else {
                val trimHead = b - cs
                val speed = c.optDouble("speed", 1.0)
                c.put("start", a)
                c.put("duration", max(0.05, ce - b))
                if (c.optString("kind") in listOf("video", "audio")) {
                    c.put("sourceStart", c.optDouble("sourceStart", 0.0) + trimHead * speed)
                }
                next.put(c)
            }
        }
        tl.put("clips", next)
        null
    }

    fun trim(clipId: String, head: Boolean, deltaUs: Long): TimelineView = mutate("Trim", "trim-$clipId-$head") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val mainId = tl.getJSONArray("tracks").getJSONObject(0).optString("id")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val delta = seconds(deltaUs)
        val dur = c.optDouble("duration", 0.0)
        val start = c.optDouble("start", 0.0)
        val srcStart = c.optDouble("sourceStart", 0.0)
        val speed = c.optDouble("speed", 1.0)
        val kind = c.optString("kind")
        val media = findMedia(d, c.optString("mediaId"))
        val mediaDur = media?.optDouble("duration", 0.0) ?: 0.0
        if (head) {
            var dSec = delta.coerceAtMost(dur - 0.1)
            if (c.optString("trackId") != mainId) dSec = max(dSec, -start)
            if (kind == "video" || kind == "audio") {
                dSec = max(dSec, -srcStart / speed)
            }
            c.put("start", max(0.0, start + dSec))
            c.put("duration", (dur - dSec).coerceAtLeast(0.1))
            if (kind == "video" || kind == "audio") {
                c.put("sourceStart", max(0.0, srcStart + dSec * speed))
            }
        } else {
            var nextDur = (dur + delta).coerceAtLeast(0.1)
            if ((kind == "video" || kind == "audio") && mediaDur > 0.0) {
                val maxTimelineDur = (mediaDur - srcStart) / speed
                nextDur = min(nextDur, max(0.1, maxTimelineDur))
            }
            c.put("duration", nextDur)
        }
        null
    }

    fun moveClip(clipId: String, trackId: String, startUs: Long): TimelineView = mutate("Move", "move-$clipId") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        if (trackId.isNotEmpty()) c.put("trackId", trackId)
        c.put("start", seconds(startUs).coerceAtLeast(0.0))
        null
    }

    fun reorderMain(clipId: String, index: UInt): TimelineView = mutate("Reorder") { d ->
        val tl = d.getJSONObject("timeline")
        val mainId = tl.getJSONArray("tracks").getJSONObject(0).optString("id")
        val clips = tl.getJSONArray("clips")
        val mains = ArrayList<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) mains.add(c)
        }
        mains.sortBy { it.optDouble("start", 0.0) }
        val from = mains.indexOfFirst { it.optString("id") == clipId }
        if (from < 0) throw MobileException("Clip is not on main track")
        val moving = mains.removeAt(from)
        val to = index.toInt().coerceIn(0, mains.size)
        mains.add(to, moving)
        var cursor = 0.0
        for (m in mains) {
            m.put("start", cursor)
            cursor += m.optDouble("duration", 0.0)
        }
        null
    }

    fun duplicate(clipId: String): TimelineView = mutate("Duplicate") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val src = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val mainId = tl.getJSONArray("tracks").getJSONObject(0).optString("id")
        val cid = nextId(d, "clip")
        val copy = JSONObject(src.toString()).put("id", cid)
        val start = src.optDouble("start", 0.0) + src.optDouble("duration", 0.0)
        copy.put("start", start)
        if (src.optString("trackId") != mainId) {
            val tid = ensureTrackFor(d, TimelineEngine.kindOf(src), false, start, copy.optDouble("duration", 1.0))
            copy.put("trackId", tid)
        }
        d.getJSONObject("timeline").getJSONArray("clips").put(copy)
        cid
    }

    fun setCanvas(width: UInt, height: UInt): TimelineView = mutate("Ratio") { d ->
        val v = d.getJSONObject("video")
        v.put("width", even(width).toInt())
        v.put("height", even(height).toInt())
        null
    }

    fun setFps(fps: UInt): TimelineView = mutate("Frame rate") { d ->
        val v = d.getJSONObject("video")
        v.put("fpsNum", fps.toInt().coerceIn(1, 120))
        v.put("fpsDen", 1)
        null
    }

    fun toggleKeyframe(clipId: String, timeUs: Long): TimelineView = mutate("Keyframe") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("That clip is gone")
        val start = c.optDouble("start", 0.0)
        val dur = c.optDouble("duration", 0.0).coerceAtLeast(1e-6)
        val at = ((seconds(timeUs) - start) / dur).coerceIn(0.0, 1.0)
        val near = 1.0 / 30.0 / dur
        val keys = c.optJSONArray("keys") ?: JSONArray().also { c.put("keys", it) }
        var hasHere = false
        for (i in 0 until keys.length()) {
            if (abs(keys.getJSONObject(i).optDouble("at", -99.0) - at) <= near) {
                hasHere = true
                break
            }
        }
        if (hasHere) {
            val next = JSONArray()
            for (i in 0 until keys.length()) {
                val k = keys.getJSONObject(i)
                if (abs(k.optDouble("at", -99.0) - at) > near) next.put(k)
            }
            c.put("keys", next)
        } else {
            val kind = c.optString("kind")
            val props = when (kind) {
                "audio" -> listOf("volume")
                "video" -> listOf("scale", "offsetX", "offsetY", "rotation", "opacity", "volume")
                else -> listOf("scale", "offsetX", "offsetY", "rotation", "opacity")
            }
            for (p in props) {
                keys.put(
                    JSONObject()
                        .put("property", p)
                        .put("at", at)
                        .put("value", TimelineEngine.valueAt(c, p, at))
                        .put("ease", JSONArray().put(0.0).put(0.0).put(1.0).put(1.0)),
                )
            }
        }
        null
    }

    fun extra(key: String): String = synchronized(lock) {
        val v = doc.optJSONObject("timeline")?.optJSONObject("extra")?.opt(key) ?: return ""
        if (v == JSONObject.NULL) "" else v.toString()
    }

    fun document(): String = synchronized(lock) { doc.toString() }

    fun restack(clipId: String, step: Int): TimelineView = mutate("Layer order") { d ->
        val tl = d.getJSONObject("timeline")
        val tracks = tl.getJSONArray("tracks")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val curTid = c.optString("trackId")
        val curIdx = (0 until tracks.length()).indexOfFirst { tracks.getJSONObject(it).optString("id") == curTid }
        if (curIdx <= 0) return@mutate null
        val targetIdx = (curIdx + step).coerceIn(1, tracks.length() - 1)
        if (targetIdx != curIdx) {
            val curTier = TimelineEngine.laneTier(tl, curIdx)
            val dstTier = TimelineEngine.laneTier(tl, targetIdx)
            if (curTier == dstTier) {
                val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }.toMutableList()
                val moving = list.removeAt(curIdx)
                list.add(targetIdx, moving)
                tl.put("tracks", JSONArray(list))
            }
        }
        null
    }

    fun setReach(clipId: String, all: Boolean): TimelineView = mutate("Effect object") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val tid = ensureTrackFor(d, RowKind.EFFECT, all, c.optDouble("start", 0.0), c.optDouble("duration", 1.0))
        c.put("trackId", tid)
        null
    }

    fun arrange(clipId: String, targetId: String, above: Boolean): TimelineView = mutate("Arrange") { d ->
        val tl = d.getJSONObject("timeline")
        val tracks = tl.getJSONArray("tracks")
        val clips = tl.getJSONArray("clips")
        val src = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val dst = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == targetId }
            ?: throw MobileException("Target not found")
        val srcTid = src.optString("trackId")
        val dstTid = dst.optString("trackId")
        val list = (0 until tracks.length()).map { tracks.getJSONObject(it) }.toMutableList()
        val si = list.indexOfFirst { it.optString("id") == srcTid }
        val di = list.indexOfFirst { it.optString("id") == dstTid }
        if (si > 0 && di > 0 && si != di) {
            val moved = list.removeAt(si)
            val newDi = list.indexOfFirst { it.optString("id") == dstTid }
            val place = if (above) newDi + 1 else newDi
            list.add(place.coerceIn(1, list.size), moved)
            tl.put("tracks", JSONArray(list))
        }
        null
    }

    fun toOverlay(clipId: String): TimelineView = mutate("Overlay") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val tid = ensureTrackFor(d, RowKind.OVERLAY, false, c.optDouble("start", 0.0), c.optDouble("duration", 1.0))
        c.put("trackId", tid)
        null
    }

    fun toMain(clipId: String): TimelineView = mutate("Main track") { d ->
        val tl = d.getJSONObject("timeline")
        val mainId = tl.getJSONArray("tracks").getJSONObject(0).optString("id")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        c.put("trackId", mainId)
        null
    }

    fun replaceMedia(clipId: String, path: String): TimelineView {
        val info = importInternal(path, forceAudio = false)
        return mutate("Replace") { d ->
            val clips = d.getJSONObject("timeline").getJSONArray("clips")
            val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
                ?: throw MobileException("Clip not found")
            val oldKind = c.optString("kind")
            val newKind = if (oldKind == "audio") "audio" else info.kind
            c.put("mediaId", info.id)
            c.put("kind", newKind)
            c.put("name", File(path).nameWithoutExtension.ifBlank { "Clip" })
            c.put("sourceStart", 0.0)
            if (info.durationUs > 0) {
                val maxDur = seconds(info.durationUs) / c.optDouble("speed", 1.0)
                c.put("duration", min(c.optDouble("duration", maxDur), maxDur).coerceAtLeast(0.1))
            }
            null
        }
    }

    fun freeze(clipId: String, atUs: Long): TimelineView = mutate("Freeze") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val clipStart = c.optDouble("start", 0.0)
        val clipDur = c.optDouble("duration", 0.0)
        val at = seconds(atUs).coerceIn(clipStart, clipStart + clipDur)
        val srcTimeUs = micros(c.optDouble("sourceStart", 0.0) + (at - clipStart) * c.optDouble("speed", 1.0))
        val media = findMedia(d, c.optString("mediaId"))
        val mediaPath = media?.optString("path").orEmpty()
        val pic = MediaProbe.still(mediaPath, srcTimeUs, 1080u)
        val outFile = File(File(projectPath, "media").apply { mkdirs() }, "freeze-${counter.getAndIncrement()}.jpg")
        MediaProbe.saveStillJpeg(pic, outFile)
        val freezeInfo = importInternal(outFile.absolutePath, forceAudio = false)
        val mainId = tl.getJSONArray("tracks").getJSONObject(0).optString("id")
        val freezeDur = 3.0
        val cid = nextId(d, "clip")
        val frozen = newClipJson(cid, c.optString("trackId"), "image", freezeInfo.id, "Freeze", at, freezeDur)
        if (c.optString("trackId") == mainId && at > clipStart + 0.05 && at < clipStart + clipDur - 0.05) {
            val leftDur = at - clipStart
            val rightDur = clipDur - leftDur
            c.put("duration", leftDur)
            val right = JSONObject(c.toString()).put("id", nextId(d, "clip"))
                .put("start", at + freezeDur)
                .put("duration", rightDur)
                .put("sourceStart", c.optDouble("sourceStart", 0.0) + leftDur * c.optDouble("speed", 1.0))
            clips.put(frozen)
            clips.put(right)
        } else {
            clips.put(frozen)
        }
        cid
    }

    fun extractAudio(clipId: String): TimelineView = mutate("Extract audio") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("Clip not found")
        val media = findMedia(d, c.optString("mediaId")) ?: throw MobileException("Clip has no audio")
        if (!media.optBoolean("hasAudio", false)) throw MobileException("That video has no audio")
        val start = c.optDouble("start", 0.0)
        val dur = c.optDouble("duration", 1.0)
        val tid = ensureTrackFor(d, RowKind.AUDIO, false, start, dur)
        val cid = nextId(d, "clip")
        val audioClip = newClipJson(cid, tid, "audio", media.optString("id"), c.optString("name"), start, dur, c.optDouble("sourceStart", 0.0))
            .put("speed", c.optDouble("speed", 1.0))
            .put("volume", c.optDouble("volume", 1.0))
            .put("detachedFrom", clipId)
        c.put("muted", true)
        clips.put(audioClip)
        cid
    }

    fun frame(timeUs: Long, width: UInt, height: UInt, motion: Motion): Picture =
        FrameCompositor.render(snapshotDoc(), timeUs, even(width), even(height), null)

    fun frameWith(timeUs: Long, effectId: String, width: UInt, height: UInt): Picture =
        FrameCompositor.render(snapshotDoc(), timeUs, even(width), even(height), effectId)

    fun clipBoxes(timeUs: Long): List<ClipBox> =
        FrameCompositor.clipBoxes(snapshotDoc(), timeUs)

    fun setBackground(json: String): TimelineView = mutate("Background") { d ->
        val tl = d.getJSONObject("timeline")
        val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
        if (json.isBlank()) extra.remove("capcraftBackground") else extra.put("capcraftBackground", JSONObject(json))
        extra.remove("capcraftBackgrounds")
        null
    }

    fun setClipBackground(clipId: String, json: String): TimelineView = mutate("Background") { d ->
        val tl = d.getJSONObject("timeline")
        val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
        val map = extra.optJSONObject("capcraftBackgrounds") ?: JSONObject().also { extra.put("capcraftBackgrounds", it) }
        if (json.isBlank()) map.remove(clipId) else map.put(clipId, JSONObject(json))
        null
    }

    fun clipBackground(clipId: String): String = synchronized(lock) {
        val extra = doc.optJSONObject("timeline")?.optJSONObject("extra") ?: return ""
        val per = extra.optJSONObject("capcraftBackgrounds")?.optJSONObject(clipId)
        if (per != null) {
            return if (per.optString("kind") == "none") "" else per.toString()
        }
        val global = extra.optJSONObject("capcraftBackground") ?: return ""
        if (global.optString("kind") == "none") "" else global.toString()
    }

    fun background(): String = synchronized(lock) {
        val global = doc.optJSONObject("timeline")?.optJSONObject("extra")?.optJSONObject("capcraftBackground") ?: return ""
        if (global.optString("kind") == "none") "" else global.toString()
    }

    // ---- Captions, Fonts, Text & Speech / Enhancement delegates ----
    fun reverse(clipId: String): TimelineView = MediaTools.reverse(this, clipId)
    fun importCaptions(text: String): TimelineView = SessionTextTools.importCaptions(this, text)
    fun captionsSrt(): String = SessionTextTools.captionsSrt(this)
    fun captionCount(): UInt = SessionTextTools.captionCount(this)
    fun enterCaptions(text: String, atUs: Long): TimelineView = SessionTextTools.enterCaptions(this, text, atUs)
    fun enterCaptionsSpoken(text: String, atUs: Long, modelId: String, voice: Int, listener: SpeechListener) =
        MediaTools.enterCaptionsSpoken(this, text, atUs, modelId, voice, listener)
    fun lastingText(clipId: String): TimelineView = SessionTextTools.lastingText(this, clipId)
    fun autoSplitText(clipId: String): TimelineView = SessionTextTools.autoSplitText(this, clipId)
    fun addFont(path: String): List<FontFace> = SessionTextTools.addFont(this, path)
    fun projectFonts(): List<FontFace> = SessionTextTools.projectFonts(this)
    fun matchLoudness(clipId: String, on: Boolean): TimelineView = MediaTools.matchLoudness(this, clipId, on)
    fun removePauses(shortestUs: Long, lines: List<TranscriptLine>): PausesRemoved = MediaTools.removePauses(this, shortestUs, lines)
    fun removeBackground(clipId: String, on: Boolean, listener: SpeechListener) = MediaTools.removeBackground(this, clipId, on, listener)
    fun cancelBackground() = MediaTools.cancelBackground()
    fun readSmartStrokes(clipId: String, listener: SpeechListener) = MediaTools.readSmartStrokes(this, clipId, listener)
    fun cancelSmartStrokes() = MediaTools.cancelSmartStrokes()
    fun bodyEffect(clipId: String, kind: String, listener: SpeechListener) = MediaTools.bodyEffect(this, clipId, kind, listener)
    fun enhance(clipId: String, on: Boolean, listener: SpeechListener) = MediaTools.enhance(this, clipId, on, listener)
    fun stabilize(clipId: String, level: UInt, listener: SpeechListener) = MediaTools.stabilize(this, clipId, level, listener)
    fun motionBlur(clipId: String, blur: UInt, blend: UInt, direction: UInt, times: UInt, listener: SpeechListener) =
        MediaTools.motionBlur(this, clipId, blur, blend, direction, times, listener)
    fun removeFlicker(clipId: String, on: Boolean, listener: SpeechListener) = MediaTools.removeFlicker(this, clipId, on, listener)
    fun smoothSlowMotion(clipId: String, on: Boolean, listener: SpeechListener) = MediaTools.smoothSlowMotion(this, clipId, on, listener)
    fun autoReframe(clipId: String, listener: SpeechListener) = MediaTools.autoReframe(this, clipId, listener)
    fun isolateVoice(clipId: String, on: Boolean, listener: SpeechListener) = MediaTools.isolateVoice(this, clipId, on, listener)
    fun track(followerId: String, x: Double, y: Double, listener: TrackListener) = MediaTools.track(this, followerId, x, y, listener)
    fun cameraTrack(clipId: String, x: Double, y: Double, zoom: Double, listener: TrackListener) = MediaTools.cameraTrack(this, clipId, x, y, zoom, listener)
    fun autoCaptions(modelId: String, replace: Boolean, listener: SpeechListener) = MediaTools.autoCaptions(this, modelId, replace, listener)
    fun autoLyrics(modelId: String, replace: Boolean, listener: SpeechListener) = MediaTools.autoLyrics(this, modelId, replace, listener)
    fun transcript(modelId: String, listener: TranscriptListener) = MediaTools.transcript(this, modelId, listener)
    fun textToSpeech(clipId: String, modelId: String, voice: Int, listener: SpeechListener) = MediaTools.textToSpeech(this, clipId, modelId, voice, listener)
    fun speakText(text: String, atUs: Long, modelId: String, voice: Int, listener: SpeechListener) = MediaTools.speakText(this, text, atUs, modelId, voice, listener)
}
