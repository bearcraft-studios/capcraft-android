package io.github.artcraftandroid.capcraft.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal object ProjectLibrary {
    const val DOC_NAME = "concat.json"
    private const val TRASH_MARKER = ".trashed_ms"
    private const val TRASH_TTL_MS = 30L * 24 * 60 * 60 * 1000L

    fun docFile(folder: File): File = File(folder, DOC_NAME)

    fun freshFolder(root: File): File {
        root.mkdirs()
        var folder: File
        do {
            val id = "proj-" + UUID.randomUUID().toString().take(8)
            folder = File(root, id)
        } while (folder.exists())
        folder.mkdirs()
        return folder
    }

    fun folderSize(dir: File): Long {
        if (!dir.exists()) return 0L
        var total = 0L
        dir.walkTopDown().forEach { if (it.isFile) total += it.length() }
        return total
    }

    fun summary(folder: File): ProjectSummary {
        val f = docFile(folder)
        if (!f.exists()) throw MobileException("Project file missing")
        val doc = runCatching { JSONObject(f.readText()) }
            .getOrElse { throw MobileException("Could not read project") }
        val video = doc.optJSONObject("video") ?: JSONObject()
        val tl = doc.optJSONObject("timeline") ?: JSONObject()
        val clips = tl.optJSONArray("clips") ?: JSONArray()
        var maxSec = 0.0
        for (i in 0 until clips.length()) {
            val c = clips.optJSONObject(i) ?: continue
            val end = c.optDouble("start", 0.0) + c.optDouble("duration", 0.0)
            if (end > maxSec) maxSec = end
        }
        val coverFile = File(folder, "cover.jpg")
        val trashedFile = File(folder, TRASH_MARKER)
        val modified = if (trashedFile.exists()) {
            trashedFile.readText().trim().toLongOrNull() ?: f.lastModified()
        } else {
            f.lastModified()
        }
        return ProjectSummary(
            path = folder.absolutePath,
            name = video.optString("name", folder.name).ifBlank { "Untitled" },
            width = even(video.optInt("width", 1080).toUInt()),
            height = even(video.optInt("height", 1920).toUInt()),
            durationUs = micros(maxSec),
            modifiedMs = modified,
            sizeBytes = folderSize(folder),
            cover = if (coverFile.isFile) coverFile.absolutePath else null,
        )
    }

    fun listIn(root: File): List<ProjectSummary> {
        if (!root.isDirectory) return emptyList()
        return root.listFiles()
            ?.filter { it.isDirectory && docFile(it).isFile }
            ?.mapNotNull { runCatching { summary(it) }.getOrNull() }
            ?.sortedByDescending { it.modifiedMs }
            .orEmpty()
    }

    fun purgeExpiredTrash() {
        val trash = EngineEnv.trashDir
        if (!trash.isDirectory) return
        val cutoff = System.currentTimeMillis() - TRASH_TTL_MS
        trash.listFiles()?.forEach { dir ->
            if (dir.isDirectory) {
                val at = File(dir, TRASH_MARKER).takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()
                    ?: dir.lastModified()
                if (at < cutoff) dir.deleteRecursively()
            }
        }
    }

    fun createEmptyDoc(name: String, width: UInt, height: UInt, fps: UInt): JSONObject {
        val w = even(width).toInt()
        val h = even(height).toInt()
        val f = fps.toInt().coerceAtLeast(1)
        val video = JSONObject()
            .put("name", name.trim().ifBlank { "Untitled" })
            .put("width", w)
            .put("height", h)
            .put("fpsNum", f)
            .put("fpsDen", 1)
            .put("canvas", JSONArray().put(0).put(0).put(0).put(255))
        val tracks = JSONArray().put(
            JSONObject()
                .put("id", "t1")
                .put("muted", false)
                .put("visible", true),
        )
        val timeline = JSONObject()
            .put("tracks", tracks)
            .put("clips", JSONArray())
            .put("extra", JSONObject())
        return JSONObject()
            .put("version", 1)
            .put("nextIds", JSONObject().put("track", 2).put("clip", 1).put("media", 1))
            .put("video", video)
            .put("media", JSONArray())
            .put("fonts", JSONArray())
            .put("timeline", timeline)
    }

    fun repointPaths(doc: JSONObject, oldDir: String, newDir: String) {
        val oldPrefix = oldDir.trimEnd('/') + "/"
        val newPrefix = newDir.trimEnd('/') + "/"
        val media = doc.optJSONArray("media") ?: JSONArray()
        for (i in 0 until media.length()) {
            val m = media.optJSONObject(i) ?: continue
            val p = m.optString("path")
            if (p.startsWith(oldPrefix)) m.put("path", newPrefix + p.removePrefix(oldPrefix))
        }
        val fonts = doc.optJSONArray("fonts") ?: JSONArray()
        for (i in 0 until fonts.length()) {
            val f = fonts.optJSONObject(i) ?: continue
            val p = f.optString("path")
            if (p.startsWith(oldPrefix)) f.put("path", newPrefix + p.removePrefix(oldPrefix))
        }
        val tl = doc.optJSONObject("timeline")
        val extra = tl?.optJSONObject("extra")
        if (extra != null) {
            val bg = extra.optJSONObject("capcraftBackground")
            if (bg != null) {
                val p = bg.optString("path")
                if (p.startsWith(oldPrefix)) bg.put("path", newPrefix + p.removePrefix(oldPrefix))
            }
            val bgs = extra.optJSONObject("capcraftBackgrounds")
            if (bgs != null) {
                bgs.keys().forEach { k ->
                    val o = bgs.optJSONObject(k)
                    val p = o?.optString("path") ?: ""
                    if (p.startsWith(oldPrefix)) o?.put("path", newPrefix + p.removePrefix(oldPrefix))
                }
            }
        }
    }
}

fun listProjects(): List<ProjectSummary> {
    EngineEnv.requireInit()
    return ProjectLibrary.listIn(EngineEnv.projectsDir)
}

fun projectSummary(path: String): ProjectSummary {
    EngineEnv.requireInit()
    return ProjectLibrary.summary(File(path))
}

fun createProject(name: String, width: UInt, height: UInt, fps: UInt): ProjectSummary {
    EngineEnv.requireInit()
    val folder = ProjectLibrary.freshFolder(EngineEnv.projectsDir)
    val doc = ProjectLibrary.createEmptyDoc(name, width, height, fps)
    ProjectLibrary.docFile(folder).writeText(doc.toString())
    File(folder, "media").mkdirs()
    return ProjectLibrary.summary(folder)
}

fun renameProject(path: String, name: String): ProjectSummary {
    EngineEnv.requireInit()
    val clean = name.trim()
    if (clean.isEmpty()) throw MobileException("Name cannot be empty")
    val folder = File(path)
    val file = ProjectLibrary.docFile(folder)
    if (!file.isFile) throw MobileException("Project not found")
    val doc = JSONObject(file.readText())
    val video = doc.optJSONObject("video") ?: JSONObject().also { doc.put("video", it) }
    video.put("name", clean)
    file.writeText(doc.toString())
    return ProjectLibrary.summary(folder)
}

fun duplicateProject(path: String, name: String): ProjectSummary {
    EngineEnv.requireInit()
    val src = File(path)
    if (!src.isDirectory) throw MobileException("Project not found")
    val dst = ProjectLibrary.freshFolder(EngineEnv.projectsDir)
    src.copyRecursively(dst, overwrite = true)
    val file = ProjectLibrary.docFile(dst)
    val doc = JSONObject(file.readText())
    ProjectLibrary.repointPaths(doc, src.absolutePath, dst.absolutePath)
    val clean = name.trim()
    if (clean.isNotEmpty()) {
        (doc.optJSONObject("video") ?: JSONObject().also { doc.put("video", it) }).put("name", clean)
    }
    file.writeText(doc.toString())
    return ProjectLibrary.summary(dst)
}

fun deleteProject(path: String) {
    EngineEnv.requireInit()
    val dir = File(path)
    if (dir.exists() && !dir.deleteRecursively()) {
        throw MobileException("Could not delete project")
    }
}

fun trashProject(path: String) {
    EngineEnv.requireInit()
    val src = File(path)
    if (!src.isDirectory) throw MobileException("Project not found")
    val dst = ProjectLibrary.freshFolder(EngineEnv.trashDir)
    dst.deleteRecursively()
    if (!src.renameTo(dst)) {
        src.copyRecursively(dst, overwrite = true)
        src.deleteRecursively()
    }
    File(dst, ".trashed_ms").writeText(System.currentTimeMillis().toString())
}

fun listTrash(): List<ProjectSummary> {
    EngineEnv.requireInit()
    ProjectLibrary.purgeExpiredTrash()
    return ProjectLibrary.listIn(EngineEnv.trashDir)
}

fun restoreProject(path: String): ProjectSummary {
    EngineEnv.requireInit()
    val src = File(path)
    if (!src.isDirectory) throw MobileException("Trashed project not found")
    val dst = ProjectLibrary.freshFolder(EngineEnv.projectsDir)
    dst.deleteRecursively()
    if (!src.renameTo(dst)) {
        src.copyRecursively(dst, overwrite = true)
        src.deleteRecursively()
    }
    File(dst, ".trashed_ms").delete()
    val file = ProjectLibrary.docFile(dst)
    if (file.isFile) {
        val doc = JSONObject(file.readText())
        ProjectLibrary.repointPaths(doc, src.absolutePath, dst.absolutePath)
        file.writeText(doc.toString())
    }
    return ProjectLibrary.summary(dst)
}

fun mediaFolder(path: String): String {
    EngineEnv.requireInit()
    return File(path, "media").apply { mkdirs() }.absolutePath
}
