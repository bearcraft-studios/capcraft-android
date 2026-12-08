package io.github.artcraftandroid.capcraft.core

import android.graphics.Typeface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.max

internal object SessionTextTools {
    const val CAPTIONS_KEY = "capcraftCaptions"

    fun importCaptions(session: MobileSession, text: String): TimelineView {
        val cues = parseCues(text)
        if (cues.isEmpty()) throw MobileException("There are no captions in that file.")
        return placeCaptions(session, cues, replace = false)
    }

    fun captionsSrt(session: MobileSession): String {
        val d = session.snapshotDoc()
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val captionIds = captionIds(tl).toSet()
        val cues = ArrayList<Triple<Double, Double, String>>()
        if (captionIds.isNotEmpty()) {
            for (i in 0 until clips.length()) {
                val c = clips.getJSONObject(i)
                if (c.optString("kind") == "text" && c.optString("id") in captionIds) {
                    val content = c.optJSONObject("text")?.optString("content")?.trim().orEmpty()
                    if (content.isNotEmpty()) {
                        val s = c.optDouble("start", 0.0)
                        cues.add(Triple(s, s + c.optDouble("duration", 1.0), content))
                    }
                }
            }
        } else {
            val counts = HashMap<String, MutableList<Triple<Double, Double, String>>>()
            for (i in 0 until clips.length()) {
                val c = clips.getJSONObject(i)
                if (c.optString("kind") == "text") {
                    val content = c.optJSONObject("text")?.optString("content")?.trim().orEmpty()
                    if (content.isNotEmpty()) {
                        val s = c.optDouble("start", 0.0)
                        counts.getOrPut(c.optString("trackId")) { ArrayList() }
                            .add(Triple(s, s + c.optDouble("duration", 1.0), content))
                    }
                }
            }
            counts.values.maxByOrNull { it.size }?.let { cues.addAll(it) }
        }
        if (cues.isEmpty()) throw MobileException("There are no captions to export.")
        cues.sortBy { it.first }
        return buildString {
            cues.forEachIndexed { idx, (start, end, words) ->
                append(idx + 1).append('\n')
                append(formatSrtTime(start)).append(" --> ").append(formatSrtTime(end)).append('\n')
                append(words).append("\n\n")
            }
        }
    }

    fun captionCount(session: MobileSession): UInt {
        val d = session.snapshotDoc()
        return captionIds(d.getJSONObject("timeline")).size.toUInt()
    }

    fun enterCaptions(session: MobileSession, text: String, atUs: Long): TimelineView {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.isEmpty()) throw MobileException("There are no words to caption.")
        var at = seconds(atUs).coerceAtLeast(0.0)
        val cues = lines.map { line ->
            val from = at
            val readSec = (0.5 * line.split(Regex("\\s+")).size).coerceIn(1.0, 6.0)
            at += readSec
            Triple(from, at, line)
        }
        return placeCaptions(session, cues, replace = false)
    }

    fun placeCaptions(
        session: MobileSession,
        cues: List<Triple<Double, Double, String>>,
        replace: Boolean,
    ): TimelineView {
        if (cues.isEmpty()) return session.view()
        return session.mutate("Captions") { d ->
            val tl = d.getJSONObject("timeline")
            val clips = tl.getJSONArray("clips")
            if (replace) {
                val existing = captionIds(tl).toSet()
                val kept = JSONArray()
                for (i in 0 until clips.length()) {
                    val c = clips.getJSONObject(i)
                    if (c.optString("id") !in existing) kept.put(c)
                }
                tl.put("clips", kept)
            }
            val clipsAfter = tl.getJSONArray("clips")
            val firstStart = cues.minOf { it.first }
            val lastEnd = cues.maxOf { it.second }
            val tid = session.ensureTrackFor(d, RowKind.TEXT, false, firstStart, max(0.1, lastEnd - firstStart))
            val nextIds = d.optJSONObject("nextIds") ?: JSONObject().also { d.put("nextIds", it) }
            var clipSeq = nextIds.optInt("clip", 1)
            val addedIds = ArrayList<String>()
            var firstId: String? = null
            for ((from, to, words) in cues) {
                val cid = "c${clipSeq++}"
                if (firstId == null) firstId = cid
                addedIds.add(cid)
                val style = JSONObject()
                    .put("content", words)
                    .put("fontFamily", "Sans Serif")
                    .put("fontSize", 44.0)
                    .put("color", "#FFFFFFFF")
                    .put("strokeWidth", 3.0)
                    .put("strokeColor", "#FF000000")
                    .put("offsetY", 0.34)
                    .put("align", "center")
                val clip = session.newClipJson(cid, tid, "text", "", words.lineSequence().first().take(24), from, max(0.2, to - from))
                    .put("offsetY", 0.34)
                    .put("text", style)
                clipsAfter.put(clip)
            }
            nextIds.put("clip", clipSeq)
            val extra = tl.optJSONObject("extra") ?: JSONObject().also { tl.put("extra", it) }
            val existingList = if (replace) mutableListOf() else captionIds(tl).toMutableList()
            existingList.addAll(addedIds)
            extra.put(CAPTIONS_KEY, JSONArray(existingList))
            firstId
        }
    }

    fun lastingText(session: MobileSession, clipId: String): TimelineView = session.mutate("Text duration") { d ->
        val tl = d.getJSONObject("timeline")
        val tracks = tl.getJSONArray("tracks")
        val clips = tl.getJSONArray("clips")
        val mainId = tracks.getJSONObject(0).optString("id")
        var mainEnd = 0.0
        for (i in 0 until clips.length()) {
            val c = clips.getJSONObject(i)
            if (c.optString("trackId") == mainId) {
                mainEnd = max(mainEnd, c.optDouble("start", 0.0) + c.optDouble("duration", 0.0))
            }
        }
        if (mainEnd <= 0.0) throw MobileException("Add a video first.")
        val target = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("That clip is gone.")
        val tid = session.ensureTrackFor(d, RowKind.TEXT, false, 0.0, mainEnd)
        target.put("trackId", tid)
        target.put("start", 0.0)
        target.put("duration", mainEnd)
        null
    }

    fun autoSplitText(session: MobileSession, clipId: String): TimelineView = session.mutate("Split text") { d ->
        val tl = d.getJSONObject("timeline")
        val clips = tl.getJSONArray("clips")
        val c = (0 until clips.length()).map { clips.getJSONObject(it) }.firstOrNull { it.optString("id") == clipId }
            ?: throw MobileException("That clip is gone.")
        val textObj = c.optJSONObject("text") ?: throw MobileException("Not a title clip.")
        val content = textObj.optString("content").trim()
        val pieces = splitPieces(content)
        if (pieces.size < 2) throw MobileException("There is too little text to split.")
        val start = c.optDouble("start", 0.0)
        val dur = c.optDouble("duration", 1.0)
        val tid = c.optString("trackId")
        val weights = pieces.map { it.length.coerceAtLeast(1).toDouble() }
        val total = weights.sum().coerceAtLeast(1.0)
        val next = JSONArray()
        for (i in 0 until clips.length()) {
            val item = clips.getJSONObject(i)
            if (item.optString("id") != clipId) next.put(item)
        }
        val nextIds = d.optJSONObject("nextIds") ?: JSONObject().also { d.put("nextIds", it) }
        var clipSeq = nextIds.optInt("clip", 1)
        var cursor = start
        pieces.forEachIndexed { idx, piece ->
            val pieceDur = dur * weights[idx] / total
            val pieceJson = JSONObject(c.toString())
            pieceJson.put("id", if (idx == 0) clipId else "c${clipSeq++}")
            pieceJson.put("trackId", tid)
            pieceJson.put("start", cursor)
            pieceJson.put("duration", pieceDur.coerceAtLeast(0.1))
            pieceJson.put("name", piece.lineSequence().first().take(24))
            val pt = JSONObject(textObj.toString()).put("content", piece)
            pieceJson.put("text", pt)
            next.put(pieceJson)
            cursor += pieceDur
        }
        nextIds.put("clip", clipSeq)
        tl.put("clips", next)
        null
    }

    fun addFont(session: MobileSession, path: String): List<FontFace> {
        val file = File(path)
        if (!file.isFile) throw MobileException("Font file not found.")
        val tf = runCatching { Typeface.createFromFile(file) }.getOrNull()
            ?: throw MobileException("That file is not a font this app can read.")
        if (tf == Typeface.DEFAULT && !file.name.contains("Roboto", ignoreCase = true)) {
            // Android still creates a fallback Typeface on invalid files; check TTF/OTF header magic bytes
            val hdr = runCatching { file.inputStream().use { s -> ByteArray(4).also { s.read(it) } } }.getOrNull()
            val ok = hdr != null && (
                (hdr[0] == 0x00.toByte() && hdr[1] == 0x01.toByte() && hdr[2] == 0x00.toByte() && hdr[3] == 0x00.toByte()) ||
                    String(hdr) == "OTTO" || String(hdr) == "ttcf"
                )
            if (!ok) throw MobileException("That file is not a font this app can read.")
        }
        val family = file.nameWithoutExtension
            .removeSuffix("-Regular")
            .replace('_', ' ')
            .trim()
            .ifBlank { "Custom Font" }
        session.mutate("Add font") { d ->
            val fonts = d.optJSONArray("fonts") ?: JSONArray().also { d.put("fonts", it) }
            var exists = false
            for (i in 0 until fonts.length()) {
                if (fonts.getJSONObject(i).optString("family") == family) exists = true
            }
            if (!exists) {
                fonts.put(JSONObject().put("family", family).put("path", path))
            }
            null
        }
        return listOf(FontFace(family, path))
    }

    fun projectFonts(session: MobileSession): List<FontFace> {
        val d = session.snapshotDoc()
        val arr = d.optJSONArray("fonts") ?: return emptyList()
        val out = ArrayList<FontFace>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val fam = o.optString("family")
            if (fam.isNotEmpty() && out.none { it.family == fam }) {
                out.add(FontFace(fam, o.optString("path")))
            }
        }
        return out
    }

    private fun captionIds(tl: JSONObject): List<String> {
        val arr = tl.optJSONObject("extra")?.optJSONArray(CAPTIONS_KEY) ?: return emptyList()
        val clips = tl.optJSONArray("clips") ?: return emptyList()
        val present = (0 until clips.length()).map { clips.getJSONObject(it).optString("id") }.toSet()
        return (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { id -> id in present } }
    }

    private fun splitPieces(text: String): List<String> {
        val byLine = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        if (byLine.size >= 2) return byLine
        val single = byLine.firstOrNull() ?: return emptyList()
        val bySentence = single.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        if (bySentence.size >= 2) return bySentence
        val words = single.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size >= 4) {
            val mid = words.size / 2
            return listOf(words.take(mid).joinToString(" "), words.drop(mid).joinToString(" "))
        }
        return emptyList()
    }

    private fun parseCues(raw: String): List<Triple<Double, Double, String>> {
        val text = raw.trimStart('\uFEFF').replace("\r\n", "\n").replace('\r', '\n')
        val lines = text.lines()
        val out = ArrayList<Triple<Double, Double, String>>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val times = parseTiming(line)
            if (times == null) {
                i++
                continue
            }
            i++
            val words = ArrayList<String>()
            while (i < lines.size && lines[i].isNotBlank()) {
                val cleaned = lines[i].replace(Regex("<[^>]*>"), "").replace(Regex("\\{[^}]*\\}"), "").trim()
                if (cleaned.isNotEmpty()) words.add(cleaned)
                i++
            }
            val joined = words.joinToString("\n").trim()
            if (joined.isNotEmpty() && times.second > times.first) {
                out.add(Triple(times.first, times.second, joined))
            }
        }
        out.sortBy { it.first }
        return out
    }

    private fun parseTiming(line: String): Pair<Double, Double>? {
        val idx = line.indexOf("-->")
        if (idx < 0) return null
        val from = parseTime(line.substring(0, idx).trim()) ?: return null
        val toToken = line.substring(idx + 3).trim().split(Regex("\\s+")).firstOrNull() ?: return null
        val to = parseTime(toToken) ?: return null
        return from to to
    }

    private fun parseTime(s: String): Double? {
        val parts = s.replace(',', '.').split(':')
        return when (parts.size) {
            3 -> {
                val h = parts[0].toDoubleOrNull() ?: return null
                val m = parts[1].toDoubleOrNull() ?: return null
                val sec = parts[2].toDoubleOrNull() ?: return null
                max(0.0, h * 3600.0 + m * 60.0 + sec)
            }
            2 -> {
                val m = parts[0].toDoubleOrNull() ?: return null
                val sec = parts[1].toDoubleOrNull() ?: return null
                max(0.0, m * 60.0 + sec)
            }
            else -> null
        }
    }

    private fun formatSrtTime(sec: Double): String {
        val msTotal = (sec.coerceAtLeast(0.0) * 1000.0).toLong()
        val h = msTotal / 3_600_000L
        val m = (msTotal / 60_000L) % 60L
        val s = (msTotal / 1_000L) % 60L
        val ms = msTotal % 1_000L
        return String.format(Locale.US, "%02d:%02d:%02d,%03d", h, m, s, ms)
    }
}
