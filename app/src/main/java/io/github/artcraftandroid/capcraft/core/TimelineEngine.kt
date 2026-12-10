package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

internal object TimelineEngine {
    const val ALL_VIDEOS = "capcraftAllVideos"
    const val LINKAGE_EXTRA = "capcraftLinkage"
    const val STICKER_PREFIX = "sticker-"
    const val STILL_SECONDS = 5.0

    fun tier(kind: RowKind, all: Boolean): Int = when (kind) {
        RowKind.MAIN -> 0
        RowKind.EFFECT -> if (all) 3 else 1
        RowKind.OVERLAY -> 2
        RowKind.FILTER -> 3
        RowKind.TEXT -> 4
        RowKind.AUDIO -> 5
    }

    fun allVideos(tl: JSONObject): MutableList<String> {
        val arr = tl.optJSONObject("extra")?.optJSONArray(ALL_VIDEOS) ?: return mutableListOf()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotEmpty() } }.toMutableList()
    }

    fun layerKind(effectId: String?): RowKind =
        if (!effectId.isNullOrEmpty() && EngineCatalogue.isFilter(effectId)) RowKind.FILTER else RowKind.EFFECT

    fun kindOf(clip: JSONObject): RowKind {
        val k = clip.optString("kind")
        val name = clip.optString("name")
        return when (k) {
            "image" -> if (name.startsWith(STICKER_PREFIX)) RowKind.TEXT else RowKind.OVERLAY
            "video", "svg", "lottie", "model3d", "threejs", "rive" -> RowKind.OVERLAY
            "audio", "soundlayer" -> RowKind.AUDIO
            "text", "shape" -> RowKind.TEXT
            "layer" -> {
                val eff = clip.optJSONArray("videoEffects")?.optJSONObject(0)?.optString("id")
                    ?: clip.optJSONArray("filters")?.optJSONObject(0)?.optString("id")
                layerKind(eff)
            }
            else -> RowKind.OVERLAY
        }
    }

    fun role(tl: JSONObject, index: Int): RowKind? {
        if (index == 0) return RowKind.MAIN
        val tracks = tl.optJSONArray("tracks") ?: return null
        if (index < 0 || index >= tracks.length()) return null
        val trackId = tracks.getJSONObject(index).optString("id")
        val clips = tl.optJSONArray("clips") ?: return null
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == trackId) return kindOf(c)
        }
        return null
    }

    fun reachesAll(tl: JSONObject, index: Int): Boolean {
        val tracks = tl.optJSONArray("tracks") ?: return false
        if (index !in 0 until tracks.length()) return false
        if (role(tl, index) != RowKind.EFFECT) return false
        val tid = tracks.getJSONObject(index).optString("id")
        if (tid in allVideos(tl)) return true
        for (below in 1 until index) {
            if (role(tl, below) == RowKind.OVERLAY) return true
        }
        return false
    }

    fun laneTier(tl: JSONObject, index: Int): Int? = role(tl, index)?.let { tier(it, reachesAll(tl, index)) }

    fun insertIndexForTier(tl: JSONObject, targetTier: Int): Int {
        val tracks = tl.optJSONArray("tracks") ?: return 1
        var pos = 1
        for (i in 1 until tracks.length()) {
            val t = laneTier(tl, i) ?: continue
            if (t <= targetTier) pos = i + 1
        }
        return pos.coerceAtMost(tracks.length())
    }

    fun freeLane(tl: JSONObject, kind: RowKind, all: Boolean, start: Double, duration: Double): String? {
        val tracks = tl.optJSONArray("tracks") ?: return null
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        val end = start + duration
        for (i in 1 until tracks.length()) {
            val r = role(tl, i) ?: continue
            if (r != kind) continue
            if (kind == RowKind.EFFECT && reachesAll(tl, i) != all) continue
            val tid = tracks.getJSONObject(i).optString("id")
            var free = true
            for (j in 0 until clips.length()) {
                val c = clips.getJSONObject(j)
                if (c.optString("trackId") != tid) continue
                val cs = c.optDouble("start", 0.0)
                val ce = cs + c.optDouble("duration", 0.0)
                if (cs < end - 1e-4 && ce > start + 1e-4) {
                    free = false
                    break
                }
            }
            if (free) return tid
        }
        return null
    }

    fun packMain(tl: JSONObject) {
        val tracks = tl.optJSONArray("tracks") ?: return
        if (tracks.length() == 0) return
        val mainId = tracks.getJSONObject(0).optString("id")
        val clips = tl.optJSONArray("clips") ?: return
        val mainClips = ArrayList<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) mainClips.add(c)
        }
        mainClips.sortBy { it.optDouble("start", 0.0) }
        var cursor = 0.0
        for (c in mainClips) {
            c.put("start", cursor)
            cursor += c.optDouble("duration", 0.0).coerceAtLeast(0.05)
        }
    }

    fun linkageBefore(doc: JSONObject): List<Pair<String, List<Pair<String, Double>>>>? {
        if (!EngineEnv.linkage) return null
        val tl = doc.optJSONObject("timeline") ?: return null
        val tracks = tl.optJSONArray("tracks") ?: return null
        if (tracks.length() == 0) return null
        val mainId = tracks.getJSONObject(0).optString("id")
        val unlinked = tl.optJSONObject("extra")?.optJSONObject(LINKAGE_EXTRA)?.optJSONArray("unlinked")
        val skip = HashSet<String>()
        if (unlinked != null) {
            for (i in 0 until unlinked.length()) skip.add(unlinked.optString(i))
        }
        val clips = tl.optJSONArray("clips") ?: return null
        val mains = ArrayList<JSONObject>()
        val others = ArrayList<JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) mains.add(c) else others.add(c)
        }
        mains.sortBy { it.optDouble("start", 0.0) }
        val tied = ArrayList<Pair<String, List<Pair<String, Double>>>>()
        for (m in mains) {
            val mid = m.optString("id")
            if (mid in skip) continue
            val ms = m.optDouble("start", 0.0)
            val me = ms + m.optDouble("duration", 0.0)
            val followers = ArrayList<Pair<String, Double>>()
            for (o in others) {
                val os = o.optDouble("start", 0.0)
                if (os >= ms - 1e-4 && os < me - 1e-4) {
                    followers.add(o.optString("id") to (os - ms))
                }
            }
            if (followers.isNotEmpty()) tied.add(mid to followers)
        }
        return tied
    }

    fun linkageFollow(doc: JSONObject, tied: List<Pair<String, List<Pair<String, Double>>>>?) {
        if (tied == null) return
        val tl = doc.optJSONObject("timeline") ?: return
        val clips = tl.optJSONArray("clips") ?: return
        val byId = HashMap<String, JSONObject>()
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            byId[c.optString("id")] = c
        }
        for ((mainId, followers) in tied) {
            val mainClip = byId[mainId] ?: continue
            val ms = mainClip.optDouble("start", 0.0)
            for ((fid, offset) in followers) {
                val fc = byId[fid] ?: continue
                fc.put("start", max(0.0, ms + offset))
            }
        }
    }

    fun valueAt(clip: JSONObject, property: String, atNorm: Double): Double {
        val defaultVal = when (property.lowercase(Locale.US)) {
            "scale" -> clip.optDouble("scale", 1.0)
            "offsetx" -> clip.optDouble("offsetX", 0.0)
            "offsety" -> clip.optDouble("offsetY", 0.0)
            "rotation" -> clip.optDouble("rotation", 0.0)
            "rotatex" -> clip.optDouble("rotateX", 0.0)
            "rotatey" -> clip.optDouble("rotateY", 0.0)
            "zoffset", "depth" -> clip.optDouble("zOffset", 0.0)
            "opacity" -> clip.optDouble("opacity", 1.0)
            "volume" -> clip.optDouble("volume", 1.0)
            else -> 0.0
        }
        val keysArr = clip.optJSONArray("keys") ?: return defaultVal
        val matching = ArrayList<JSONObject>()
        for (i in 0 until keysArr.length()) {
            val k = keysArr.optJSONObject(i) ?: continue
            if (k.optString("property").equals(property, ignoreCase = true)) {
                matching.add(k)
            }
        }
        if (matching.isEmpty()) return defaultVal
        matching.sortBy { it.optDouble("at", 0.0) }
        val t = atNorm.coerceIn(0.0, 1.0)
        if (t <= matching.first().optDouble("at", 0.0)) return matching.first().optDouble("value", defaultVal)
        if (t >= matching.last().optDouble("at", 0.0)) return matching.last().optDouble("value", defaultVal)
        for (i in 1 until matching.size) {
            val prev = matching[i - 1]
            val next = matching[i]
            val t0 = prev.optDouble("at", 0.0)
            val t1 = next.optDouble("at", 0.0)
            if (t <= t1) {
                val span = (t1 - t0).coerceAtLeast(1e-6)
                val rawF = ((t - t0) / span).coerceIn(0.0, 1.0)
                val f = evaluateEase(next.opt("ease"), rawF)
                val v0 = prev.optDouble("value", defaultVal)
                val v1 = next.optDouble("value", defaultVal)
                return v0 + (v1 - v0) * f
            }
        }
        return defaultVal
    }

    internal fun evaluateEase(easeObj: Any?, rawF: Double): Double {
        val x = rawF.coerceIn(0.0, 1.0)
        if (easeObj is JSONArray && easeObj.length() >= 4) {
            return cubicBezierY(
                x,
                easeObj.optDouble(0, 0.0).coerceIn(0.0, 1.0),
                easeObj.optDouble(1, 0.0),
                easeObj.optDouble(2, 1.0).coerceIn(0.0, 1.0),
                easeObj.optDouble(3, 1.0),
            )
        }
        if (easeObj is String) {
            return when (easeObj.lowercase(Locale.US)) {
                "in" -> cubicBezierY(x, 0.42, 0.0, 1.0, 1.0)
                "out" -> cubicBezierY(x, 0.0, 0.0, 0.58, 1.0)
                "inout" -> cubicBezierY(x, 0.42, 0.0, 0.58, 1.0)
                "rush" -> cubicBezierY(x, 0.8, 0.0, 0.2, 1.0)
                "glide" -> cubicBezierY(x, 0.1, 0.6, 0.3, 1.0)
                "overshoot" -> cubicBezierY(x, 0.34, 1.56, 0.64, 1.0)
                "windup", "wind-up" -> cubicBezierY(x, 0.36, -0.4, 0.64, 1.0)
                "elastic" -> cubicBezierY(x, 0.5, -0.6, 0.5, 1.6)
                "spring" -> springEase(x)
                "bounce" -> bounceEase(x)
                else -> x
            }
        }
        return x
    }

    /** Critically/under-damped spring curve matching tactile UI/motion physics. */
    internal fun springEase(tIn: Double, damping: Double = 0.55, omega: Double = 14.0): Double {
        val t = tIn.coerceIn(0.0, 1.0)
        if (t <= 0.0) return 0.0
        if (t >= 1.0) return 1.0
        val decay = kotlin.math.exp(-damping * omega * t)
        val raw = 1.0 - decay * (kotlin.math.cos(omega * t) + (damping / kotlin.math.sqrt((1.0 - damping * damping).coerceAtLeast(0.05))) * kotlin.math.sin(omega * t))
        // Normalize smoothly near end so t=1 hits exactly 1.0
        val endVal = 1.0 - kotlin.math.exp(-damping * omega) * kotlin.math.cos(omega)
        return if (abs(endVal) > 1e-4) raw / (endVal + (1.0 - endVal) * (1.0 - t * t)) else raw
    }

    internal fun bounceEase(tIn: Double): Double {
        var t = tIn.coerceIn(0.0, 1.0)
        val n1 = 7.5625
        val d1 = 2.75
        return when {
            t < 1.0 / d1 -> n1 * t * t
            t < 2.0 / d1 -> {
                t -= 1.5 / d1
                n1 * t * t + 0.75
            }
            t < 2.5 / d1 -> {
                t -= 2.25 / d1
                n1 * t * t + 0.9375
            }
            else -> {
                t -= 2.625 / d1
                n1 * t * t + 0.984375
            }
        }
    }

    /** High-precision Cubic Bezier timing curve (Newton-Raphson + bisection bracket). */
    internal fun cubicBezierY(x: Double, x1: Double, y1: Double, x2: Double, y2: Double): Double {
        if (x <= 0.0) return 0.0
        if (x >= 1.0) return 1.0
        if (x1 == y1 && x2 == y2) return x
        var lo = 0.0
        var hi = 1.0
        var t = x
        for (iter in 0 until 6) {
            val u = 1.0 - t
            val bx = 3.0 * u * u * t * x1 + 3.0 * u * t * t * x2 + t * t * t
            val err = bx - x
            if (abs(err) < 1e-6) break
            if (err < 0.0) lo = t else hi = t
            val dxdt = 3.0 * u * u * x1 + 6.0 * u * t * (x2 - x1) + 3.0 * t * t * (1.0 - x2)
            if (abs(dxdt) > 1e-4) {
                val cand = t - err / dxdt
                t = if (cand in lo..hi) cand else 0.5 * (lo + hi)
            } else {
                t = 0.5 * (lo + hi)
            }
        }
        repeat(8) {
            val u = 1.0 - t
            val bx = 3.0 * u * u * t * x1 + 3.0 * u * t * t * x2 + t * t * t
            if (abs(bx - x) < 1e-6) return@repeat
            if (bx < x) lo = t else hi = t
            t = 0.5 * (lo + hi)
        }
        val u = 1.0 - t
        return 3.0 * u * u * t * y1 + 3.0 * u * t * t * y2 + t * t * t
    }

    fun speedCurveMean(curve: JSONArray?): Double {
        if (curve == null || curve.length() < 2) return 1.0
        var area = 0.0
        for (i in 1 until curve.length()) {
            val a = curve.getJSONObject(i - 1)
            val b = curve.getJSONObject(i)
            val dt = (b.optDouble("at", 0.0) - a.optDouble("at", 0.0)).coerceAtLeast(0.0)
            val s0 = a.optDouble("speed", 1.0)
            val s1 = b.optDouble("speed", 1.0)
            area += dt * (s0 + s1) * 0.5
        }
        return area.coerceAtLeast(0.05)
    }

    fun clipView(doc: JSONObject, clip: JSONObject): ClipView {
        val mediaId = clip.optString("mediaId")
        val mediaArr = doc.optJSONArray("media") ?: JSONArray()
        var mediaObj: JSONObject? = null
        for (i in 0 until mediaArr.length()) {
            val m = mediaArr.getJSONObject(i)
            if (m.optString("id") == mediaId) {
                mediaObj = m
                break
            }
        }
        val kind = clip.optString("kind")
        val durSec = clip.optDouble("duration", 0.0)
        val durUs = micros(durSec)
        val keysArr = clip.optJSONArray("keys")
        val keyUs = if (keysArr != null) {
            (0 until keysArr.length())
                .map { (keysArr.getJSONObject(it).optDouble("at", 0.0) * durUs).roundToLong().coerceIn(0L, durUs) }
                .distinct()
                .sorted()
        } else {
            emptyList()
        }
        val effId = when (kind) {
            "layer" -> clip.optJSONArray("videoEffects")?.optJSONObject(0)?.optString("id").orEmpty()
                .ifEmpty { clip.optJSONArray("filters")?.optJSONObject(0)?.optString("id").orEmpty() }
            else -> clip.optJSONArray("videoEffects")?.optJSONObject(0)?.optString("id").orEmpty()
                .ifEmpty { clip.optJSONArray("filters")?.optJSONObject(0)?.optString("id").orEmpty() }
        }
        val trans = clip.optJSONObject("transitionIn")
        val sc = clip.optJSONArray("speedCurve")
        val mediaHasAudio = mediaObj?.optBoolean("hasAudio", false) ?: false
        val audible = kind == "audio" || (kind == "video" && mediaHasAudio)
        val textContent = clip.optJSONObject("text")?.optString("content").orEmpty()
        return ClipView(
            id = clip.optString("id"),
            trackId = clip.optString("trackId"),
            kind = kind,
            mediaId = mediaId,
            name = clip.optString("name"),
            path = mediaObj?.optString("path").orEmpty(),
            startUs = micros(clip.optDouble("start", 0.0)),
            durationUs = durUs,
            sourceStartUs = micros(clip.optDouble("sourceStart", 0.0)),
            mediaDurationUs = mediaObj?.let { if (it.has("duration")) micros(it.optDouble("duration", 0.0)) else 0L } ?: 0L,
            mediaWidth = (mediaObj?.optInt("width", 0) ?: 0).coerceAtLeast(0).toUInt(),
            mediaHeight = (mediaObj?.optInt("height", 0) ?: 0).coerceAtLeast(0).toUInt(),
            speed = clip.optDouble("speed", 1.0),
            curved = sc != null && sc.length() >= 2,
            volume = clip.optDouble("volume", 1.0),
            fadeInUs = micros(clip.optDouble("fadeIn", 0.0)),
            fadeOutUs = micros(clip.optDouble("fadeOut", 0.0)),
            audible = audible,
            muted = clip.optBoolean("muted", false),
            text = textContent,
            effectId = effId,
            transitionId = trans?.optString("id").orEmpty(),
            transitionUs = trans?.let { micros(it.optDouble("duration", 0.0)) } ?: 0L,
            keysUs = keyUs,
            json = clip.toString(),
        )
    }

    fun buildView(doc: JSONObject, revision: Long, canUndo: Boolean, canRedo: Boolean, createdId: String = ""): TimelineView {
        val video = doc.optJSONObject("video") ?: JSONObject()
        val tl = doc.optJSONObject("timeline") ?: JSONObject()
        val tracks = tl.optJSONArray("tracks") ?: JSONArray()
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        var maxEnd = 0.0
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            val end = c.optDouble("start", 0.0) + c.optDouble("duration", 0.0)
            if (end > maxEnd) maxEnd = end
        }
        val rows = ArrayList<RowView>()
        for (i in 0 until tracks.length()) {
            val tr = tracks.getJSONObject(i)
            val tid = tr.optString("id")
            val rKind = role(tl, i) ?: continue
            val rowClips = ArrayList<ClipView>()
            for (j in 0 until clips.length()) {
                val c = clips.getJSONObject(j)
                if (c.optString("trackId") == tid) rowClips.add(clipView(doc, c))
            }
            rowClips.sortBy { it.startUs }
            rows.add(
                RowView(
                    trackId = tid,
                    kind = rKind,
                    muted = tr.optBoolean("muted", false),
                    visible = tr.optBoolean("visible", true),
                    allVideos = reachesAll(tl, i),
                    clips = rowClips,
                ),
            )
        }
        return TimelineView(
            revision = revision.toULong(),
            name = video.optString("name", "Untitled"),
            width = even(video.optInt("width", 1080).toUInt()),
            height = even(video.optInt("height", 1920).toUInt()),
            fpsNum = video.optLong("fpsNum", 30L).coerceAtLeast(1L),
            fpsDen = video.optLong("fpsDen", 1L).coerceAtLeast(1L),
            durationUs = micros(maxEnd),
            canUndo = canUndo,
            canRedo = canRedo,
            rows = rows,
            createdId = createdId,
        )
    }

    fun applyCommand(doc: JSONObject, cmd: JSONObject): String? {
        val tl = doc.optJSONObject("timeline") ?: return null
        val tracks = tl.optJSONArray("tracks") ?: return null
        val clips = tl.optJSONArray("clips") ?: return null
        val op = cmd.optString("op")
        var createdId: String? = null

        fun findClip(id: String): JSONObject? {
            for (i in 0 until clips.length()) {
                val c = clips.getJSONObject(i)
                if (c.optString("id") == id) return c
            }
            return null
        }

        when (op) {
            "batch" -> {
                val arr = cmd.optJSONArray("commands") ?: return null
                for (i in 0 until arr.length()) {
                    val res = applyCommand(doc, arr.getJSONObject(i))
                    if (res != null) createdId = res
                }
            }
            "updateClip" -> {
                val c = findClip(cmd.optString("clipId")) ?: throw MobileException("Clip not found")
                val patch = cmd.optJSONObject("patch") ?: return null
                patch.keys().forEach { key ->
                    val v = patch.get(key)
                    if (v == JSONObject.NULL) c.remove(key) else c.put(key, v)
                }
            }
            "setClipTransform" -> {
                val c = findClip(cmd.optString("clipId")) ?: throw MobileException("Clip not found")
                if (cmd.has("scale")) c.put("scale", cmd.getDouble("scale"))
                if (cmd.has("offsetX")) c.put("offsetX", cmd.getDouble("offsetX"))
                if (cmd.has("offsetY")) c.put("offsetY", cmd.getDouble("offsetY"))
                if (cmd.has("rotation")) c.put("rotation", cmd.getDouble("rotation"))
                if (cmd.has("rotateX")) c.put("rotateX", cmd.getDouble("rotateX"))
                if (cmd.has("rotateY")) c.put("rotateY", cmd.getDouble("rotateY"))
                if (cmd.has("zOffset")) c.put("zOffset", cmd.getDouble("zOffset"))
                if (cmd.has("stretchX")) c.put("stretchX", cmd.getDouble("stretchX"))
                if (cmd.has("stretchY")) c.put("stretchY", cmd.getDouble("stretchY"))
                if (cmd.has("opacity")) c.put("opacity", cmd.getDouble("opacity"))
            }
            "setClipSpeed" -> {
                val c = findClip(cmd.optString("clipId")) ?: throw MobileException("Clip not found")
                val newSpeed = cmd.optDouble("speed", 1.0).coerceIn(0.1, 10.0)
                val oldSpeed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
                val oldCurve = c.optJSONArray("speedCurve")
                val srcLen = if (oldCurve != null && oldCurve.length() >= 2) {
                    c.optDouble("duration", 1.0) * speedCurveMean(oldCurve)
                } else {
                    c.optDouble("duration", 1.0) * oldSpeed
                }
                c.remove("speedCurve")
                c.put("speed", newSpeed)
                c.put("duration", (srcLen / newSpeed).coerceAtLeast(0.1))
            }
            "setClipSpeedCurve" -> {
                val c = findClip(cmd.optString("clipId")) ?: throw MobileException("Clip not found")
                val curve = cmd.optJSONArray("curve")
                val oldCurve = c.optJSONArray("speedCurve")
                val oldSpeed = c.optDouble("speed", 1.0).coerceAtLeast(0.1)
                val srcLen = if (oldCurve != null && oldCurve.length() >= 2) {
                    c.optDouble("duration", 1.0) * speedCurveMean(oldCurve)
                } else {
                    c.optDouble("duration", 1.0) * oldSpeed
                }
                if (curve == null || curve.length() < 2) {
                    c.remove("speedCurve")
                    c.put("duration", (srcLen / oldSpeed).coerceAtLeast(0.1))
                } else {
                    c.put("speedCurve", curve)
                    val mean = speedCurveMean(curve)
                    c.put("duration", (srcLen / mean).coerceAtLeast(0.1))
                }
            }
            "setClipKey" -> {
                val c = findClip(cmd.optString("clipId")) ?: throw MobileException("Clip not found")
                val prop = cmd.optString("property")
                val at = cmd.optDouble("at", 0.0).coerceIn(0.0, 1.0)
                val valNum = cmd.optDouble("value", 0.0)
                val easeArr = cmd.optJSONArray("ease")
                val easeStr = if (easeArr == null && cmd.has("ease")) cmd.optString("ease", "").takeIf { it.isNotEmpty() } else null
                val keys = c.optJSONArray("keys") ?: JSONArray().also { c.put("keys", it) }
                var replaced = false
                for (i in 0 until keys.length()) {
                    val k = keys.getJSONObject(i)
                    if (k.optString("property").equals(prop, ignoreCase = true) && abs(k.optDouble("at") - at) < 0.002) {
                        k.put("at", at).put("value", valNum)
                        if (easeArr != null) k.put("ease", easeArr) else if (easeStr != null) k.put("ease", easeStr)
                        replaced = true
                        break
                    }
                }
                if (!replaced) {
                    val entry = JSONObject().put("property", prop).put("at", at).put("value", valNum)
                    if (easeArr != null) entry.put("ease", easeArr) else if (easeStr != null) entry.put("ease", easeStr)
                    keys.put(entry)
                }
            }
            "clearClipKeys" -> {
                val c = findClip(cmd.optString("clipId")) ?: throw MobileException("Clip not found")
                val prop = cmd.optString("property")
                val keys = c.optJSONArray("keys") ?: return null
                val next = JSONArray()
                for (i in 0 until keys.length()) {
                    val k = keys.getJSONObject(i)
                    if (prop.isNotEmpty() && !k.optString("property").equals(prop, ignoreCase = true)) {
                        next.put(k)
                    }
                }
                c.put("keys", next)
            }
            "addCutoutStroke" -> {
                val c = findClip(cmd.optString("clipId")) ?: throw MobileException("Clip not found")
                val stroke = cmd.optJSONObject("stroke") ?: return null
                val cutout = c.optJSONObject("cutout") ?: JSONObject().also { c.put("cutout", it) }
                val strokes = cutout.optJSONArray("strokes") ?: JSONArray().also { cutout.put("strokes", it) }
                strokes.put(stroke)
            }
            "setTrackFlag" -> {
                val tid = cmd.optString("trackId")
                val flag = cmd.optString("flag")
                val v = cmd.optBoolean("value", false)
                for (i in 0 until tracks.length()) {
                    val tr = tracks.getJSONObject(i)
                    if (tr.optString("id") == tid) {
                        tr.put(flag, v)
                        break
                    }
                }
            }
            "setTimelineExtra" -> {
                val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
                val key = cmd.optString("key")
                val v = cmd.opt("value")
                if (v == null || v == JSONObject.NULL) extra.remove(key) else extra.put(key, v)
            }
            "reattachAudio" -> {
                val clipId = cmd.optString("clipId")
                val target = findClip(clipId) ?: throw MobileException("Clip not found")
                target.put("muted", false)
                val nextClips = JSONArray()
                for (i in 0 until clips.length()) {
                    val c = clips.getJSONObject(i)
                    if (c.optString("detachedFrom") != clipId) nextClips.put(c)
                }
                tl.put("clips", nextClips)
            }
            else -> throw MobileException("Unknown command: $op")
        }
        return createdId
    }

    fun opLabel(cmd: JSONObject): String = when (cmd.optString("op")) {
        "batch" -> {
            val first = cmd.optJSONArray("commands")?.optJSONObject(0)
            if (first != null) opLabel(first) else "Edit"
        }
        "updateClip" -> {
            val patch = cmd.optJSONObject("patch")
            when {
                patch?.has("volume") == true -> "Volume"
                patch?.has("opacity") == true -> "Opacity"
                patch?.has("fadeIn") == true || patch?.has("fadeOut") == true -> "Fade"
                patch?.has("filters") == true -> "Filter"
                patch?.has("videoEffects") == true -> "Effect"
                patch?.has("text") == true -> "Text"
                patch?.has("transitionIn") == true -> "Transition"
                patch?.has("crop") == true -> "Crop"
                patch?.has("flipH") == true -> "Mirror"
                patch?.has("cutout") == true -> "Cutout"
                patch?.has("svg") == true -> "Vector"
                patch?.has("lottie") == true -> "Lottie"
                patch?.has("model3d") == true -> "3D Model"
                patch?.has("threejs") == true -> "Three.js"
                patch?.has("rive") == true -> "Rive"
                else -> "Adjust"
            }
        }
        "setClipTransform" -> "Transform"
        "setClipSpeed", "setClipSpeedCurve" -> "Speed"
        "setClipKey", "clearClipKeys" -> "Keyframe"
        "addCutoutStroke" -> "Cutout"
        "setTrackFlag" -> "Sound"
        "reattachAudio" -> "Reattach audio"
        "setTimelineExtra" -> "Edit"
        else -> "Edit"
    }
}
