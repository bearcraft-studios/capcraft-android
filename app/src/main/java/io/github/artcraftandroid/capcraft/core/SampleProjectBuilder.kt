package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Generates a ready-to-edit multi-track sample project using the bundled H.264/AAC MP4 clip,
 * portrait PNG, synth beat WAV, Pro Typography karaoke + curved text, interactive Rive overlay,
 * and bloom effect layer so users in preview can immediately edit, play, and export.
 */
object SampleProjectBuilder {
    private const val SEED_MARKER = ".sample_demo_v3"
    private const val SAMPLE_PROJECT_NAME = "Sample Demo"
    private const val DEMO_ASSET_MP4 = "demo/sample_neon.mp4"

    fun ensureInitialDemoProject() {
        runCatching {
            EngineEnv.requireInit()
            val marker = File(EngineEnv.filesDir, SEED_MARKER)
            val existing = listProjects().filter { it.name == SAMPLE_PROJECT_NAME }
            if (marker.exists() && existing.any { it.durationUs > 0L }) return
            existing.filter { it.durationUs <= 0L }.forEach { runCatching { deleteProject(it.path) } }
            if (existing.none { it.durationUs > 0L }) {
                createSampleProject()
            }
            marker.writeText("1")
        }.onFailure {
            PerfLog.w("SampleDemo", "Failed seeding initial demo project", it)
        }
    }

    fun openOrCreateSampleProject(): ProjectSummary {
        EngineEnv.requireInit()
        val existing = listProjects().firstOrNull { it.name == SAMPLE_PROJECT_NAME && it.durationUs > 0L }
        if (existing != null) return existing
        return createSampleProject()
    }

    fun createSampleProject(): ProjectSummary {
        EngineEnv.requireInit()
        val folder = ProjectLibrary.freshFolder(EngineEnv.projectsDir)
        val doc = ProjectLibrary.createEmptyDoc(SAMPLE_PROJECT_NAME, 720u, 1280u, 30u)
        ProjectLibrary.docFile(folder).writeText(doc.toString())
        val mediaDir = File(folder, "media").apply { mkdirs() }

        val mp4File = File(mediaDir, "demo_neon_scene.mp4")
        val copiedMp4 = copyBundledDemoMp4(mp4File)
        val mainClipFile = if (copiedMp4 && mp4File.length() > 4096L) {
            mp4File
        } else {
            runCatching { mp4File.delete() }
            File(mediaDir, "demo_neon_scene.png").also { writeSampleFramePng(it, 720, 1280, phase = 0.25) }
        }

        val portraitFile = File(mediaDir, "demo_portrait.png")
        writeSamplePortraitPng(portraitFile, 720, 1280)
        writeCoverJpg(File(folder, "cover.jpg"), 720, 1280)

        val audioFile = File(mediaDir, "demo_beat.wav")
        writeSynthBeatWav(audioFile, durationSec = 6.5, sampleRate = 22050)

        val session = MobileSession.open(folder.absolutePath)
        try {
            val mainMedia1 = session.import(mainClipFile.absolutePath)
            val mainMedia2 = session.import(portraitFile.absolutePath)
            val audioMedia = session.importSound(audioFile.absolutePath)

            session.addToMain(listOf(mainMedia1.id, mainMedia2.id), 0L)
            session.addAudio(audioMedia.id, 0L)

            val karaokeStyle = JSONObject()
                .put("content", "CapCraft Pro Demo")
                .put("fontSize", 0.085)
                .put("color", "#FFFFFF")
                .put("gradient", JSONArray().put("#00E5FF").put("#A855F7"))
                .put("outlineColor", "#101827")
                .put("outlineWidth", 0.005)
                .put("shadow", JSONObject().put("color", "#000000").put("blur", 10.0).put("distance", 6.0).put("opacity", 0.75))
                .put("alignment", 0)
            session.addText(200_000L, 3_200_000L, karaokeStyle.toString())

            val curvedStyle = JSONObject()
                .put("content", "Curved Text & Rive")
                .put("fontSize", 0.072)
                .put("color", "#FFD60A")
                .put("outlineColor", "#1F1235")
                .put("outlineWidth", 0.0045)
                .put("glowColor", "#FF3D7F")
                .put("glowRadius", 12.0)
                .put("curve", JSONObject().put("mode", "arc").put("intensity", 0.72))
                .put("alignment", 0)
            session.addText(3_600_000L, 3_100_000L, curvedStyle.toString())

            session.addRive("rive.orb_reactive", "Reactive Orb", 500_000L, 5_500_000L)
            session.addLayer("concat.bloom-glow", "Glow Bloom", 1_000_000L, 3_500_000L)

            val view = session.view()
            val textClips = view.rows.filter { it.kind == RowKind.TEXT }.flatMap { it.clips }
            textClips.getOrNull(0)?.let { c ->
                session.apply(
                    JSONObject().put("op", "updateClip").put("clipId", c.id).put(
                        "patch",
                        JSONObject().put(
                            "videoEffects",
                            JSONArray().put(
                                JSONObject().put("id", "capcraft.word-reveal")
                                    .put("params", JSONObject().put("mode", "karaoke")),
                            ),
                        ),
                    ).toString(),
                    null,
                )
            }
            textClips.getOrNull(1)?.let { c ->
                session.apply(
                    JSONObject().put("op", "updateClip").put("clipId", c.id).put(
                        "patch",
                        JSONObject().put(
                            "videoEffects",
                            JSONArray().put(
                                JSONObject().put("id", "capcraft.word-reveal")
                                    .put("params", JSONObject().put("mode", "word_pop")),
                            ),
                        ),
                    ).toString(),
                    null,
                )
            }

            session.save()
        } finally {
            runCatching { session.destroy() }
        }

        return ProjectLibrary.summary(folder)
    }

    private fun copyBundledDemoMp4(outFile: File): Boolean {
        val ctx = EngineEnv.appContext ?: return false
        return runCatching {
            ctx.assets.open(DEMO_ASSET_MP4).use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output, 16 * 1024)
                }
            }
            true
        }.getOrElse {
            PerfLog.w("SampleDemo", "Bundled demo MP4 copy failed, using PNG fallback", it)
            false
        }
    }

    private fun drawSampleScene(canvas: Canvas, width: Int, height: Int, norm: Double) {
        val w = width.toFloat()
        val h = height.toFloat()
        val phase = norm * 2.0 * PI

        val bg = Paint().apply {
            shader = LinearGradient(
                0f, 0f, w, h,
                intArrayOf(
                    Color.parseColor("#0B1026"),
                    Color.parseColor("#1B2158"),
                    Color.parseColor("#0B3954"),
                ),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w, h, bg)

        val sunX = w * (0.5f + 0.16f * cos(phase).toFloat())
        val sunY = h * 0.34f
        val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                sunX, sunY, w * 0.35f,
                intArrayOf(Color.parseColor("#FF5C8D"), Color.parseColor("#8A5CFF"), Color.TRANSPARENT),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawCircle(sunX, sunY, w * 0.35f, sunPaint)

        val wave = Path()
        wave.moveTo(0f, h * 0.72f)
        for (xStep in 0..24) {
            val fx = (xStep / 24f) * w
            val fy = h * 0.68f + sin(phase + xStep * 0.45).toFloat() * h * 0.055f
            wave.lineTo(fx, fy)
        }
        wave.lineTo(w, h)
        wave.lineTo(0f, h)
        wave.close()
        val wavePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(0f, h * 0.62f, w, h, Color.parseColor("#00CAE0"), Color.parseColor("#11162B"), Shader.TileMode.CLAMP)
        }
        canvas.drawPath(wave, wavePaint)

        val subjX = w * (0.5f + 0.12f * sin(phase).toFloat())
        val subjY = h * 0.56f
        val subjPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#F8FAFC") }
        canvas.drawCircle(subjX, subjY - h * 0.09f, w * 0.075f, subjPaint)
        canvas.drawRoundRect(
            RectF(subjX - w * 0.11f, subjY - h * 0.01f, subjX + w * 0.11f, subjY + h * 0.19f),
            w * 0.06f,
            w * 0.06f,
            subjPaint,
        )
    }

    private fun writeSampleFramePng(outFile: File, width: Int, height: Int, phase: Double) {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        drawSampleScene(Canvas(bmp), width, height, phase)
        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
        bmp.recycle()
    }

    private fun writeSamplePortraitPng(outFile: File, width: Int, height: Int) {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val w = width.toFloat()
        val h = height.toFloat()
        c.drawRect(
            0f, 0f, w, h,
            Paint().apply {
                shader = LinearGradient(0f, 0f, w, h, Color.parseColor("#1D1135"), Color.parseColor("#0A4C62"), Shader.TileMode.CLAMP)
            },
        )
        c.drawCircle(
            w * 0.5f,
            h * 0.44f,
            w * 0.42f,
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = RadialGradient(w * 0.5f, h * 0.44f, w * 0.42f, Color.parseColor("#8800E5FF"), Color.TRANSPARENT, Shader.TileMode.CLAMP)
            },
        )
        val person = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFE8D6") }
        c.drawCircle(w * 0.5f, h * 0.38f, w * 0.11f, person)
        val torso = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FF5C8D") }
        c.drawRoundRect(RectF(w * 0.30f, h * 0.51f, w * 0.70f, h * 0.85f), w * 0.14f, w * 0.14f, torso)
        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
        bmp.recycle()
    }

    private fun writeCoverJpg(outFile: File, width: Int, height: Int) {
        val bmp = Bitmap.createBitmap(width / 2, height / 2, Bitmap.Config.ARGB_8888)
        drawSampleScene(Canvas(bmp), width / 2, height / 2, 0.2)
        FileOutputStream(outFile).use { bmp.compress(Bitmap.CompressFormat.JPEG, 88, it) }
        bmp.recycle()
    }

    private fun writeSynthBeatWav(outFile: File, durationSec: Double, sampleRate: Int) {
        val totalSamples = (durationSec * sampleRate).roundToInt().coerceAtLeast(1)
        val pcmBytes = ByteArray(totalSamples * 2)
        val buf = ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN)
        val chordFreqs = doubleArrayOf(220.0, 277.18, 329.63, 440.0)
        for (i in 0 until totalSamples) {
            val t = i.toDouble() / sampleRate
            val beatPhase = t % 0.5
            val kick = exp(-beatPhase * 18.0) * sin(2.0 * PI * (65.0 + 90.0 * exp(-beatPhase * 28.0)) * beatPhase)
            var pad = 0.0
            for (f in chordFreqs) pad += sin(2.0 * PI * f * t)
            pad *= 0.12
            val env = (t / 0.3).coerceIn(0.0, 1.0) * ((durationSec - t) / 0.4).coerceIn(0.0, 1.0)
            val s = ((kick * 0.45 + pad) * env).coerceIn(-0.95, 0.95)
            buf.putShort((s * 32767.0).roundToInt().toShort())
        }
        FileOutputStream(outFile).use { out ->
            val dataLen = pcmBytes.size
            val hdr = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
                put("RIFF".toByteArray(Charsets.US_ASCII))
                putInt(36 + dataLen)
                put("WAVE".toByteArray(Charsets.US_ASCII))
                put("fmt ".toByteArray(Charsets.US_ASCII))
                putInt(16)
                putShort(1.toShort())
                putShort(1.toShort())
                putInt(sampleRate)
                putInt(sampleRate * 2)
                putShort(2.toShort())
                putShort(16.toShort())
                put("data".toByteArray(Charsets.US_ASCII))
                putInt(dataLen)
            }.array()
            out.write(hdr)
            out.write(pcmBytes)
        }
    }
}
