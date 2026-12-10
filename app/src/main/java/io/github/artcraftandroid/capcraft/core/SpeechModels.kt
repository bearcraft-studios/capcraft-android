package io.github.artcraftandroid.capcraft.core

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

internal object SpeechModels {
    private const val MIRROR_BASE = "https://github.com/jub0t/Concat/releases/download/models-v1"
    private const val WHISPER_UPSTREAM_COMMIT = "5359861c739e955e79d9a303bcbc70fb988958b1"
    private const val GTCRN_FILE = "gtcrn_simple.onnx"
    private const val GTCRN_ESTIMATE_BYTES = 540_000L
    private const val ENHANCE_FILE = "realesr-general-x4v3.onnx"
    private const val ENHANCE_SIZE_BYTES = 4_866_417L
    private const val ENHANCE_SHA256 = "1940a93ee08283a0a7286183186357b1688fe9fa8ede74604b424586aaddf112"
    private const val ENHANCE_URL = "https://huggingface.co/CoderViking/realesr-general-x4v3-onnx/resolve/main/realesr-general-x4v3.onnx?download=true"

    private data class WhisperEntry(
        val id: String,
        val label: String,
        val sizeBytes: Long,
        val sha256: String,
    )

    private data class KokoroEntry(
        val id: String,
        val label: String,
        val sizeBytes: Long,
        val sha256: String,
    )

    private val WHISPER_CATALOG = listOf(
        WhisperEntry(
            id = "tiny.en",
            label = "Tiny (English)",
            sizeBytes = 77_704_715L,
            sha256 = "921e4cf8686fdd993dcd081a5da5b6c365bfde1162e72b08d75ac75289920b1f",
        ),
        WhisperEntry(
            id = "tiny",
            label = "Tiny (Multilingual)",
            sizeBytes = 77_691_713L,
            sha256 = "be07e048e1e599ad46341c8d2a135645097a538221678b7acdd1b1919c6e1b21",
        ),
        WhisperEntry(
            id = "base.en",
            label = "Base (English)",
            sizeBytes = 147_964_211L,
            sha256 = "a03779c86df3323075f5e796cb2ce5029f00ec8869eee3fdfb897afe36c6d002",
        ),
        WhisperEntry(
            id = "base",
            label = "Base (Multilingual)",
            sizeBytes = 147_951_465L,
            sha256 = "60ed5bc3dd14eea856493d334349b405782ddcaf0028d4b5df4088345fba2efe",
        ),
        WhisperEntry(
            id = "small.en",
            label = "Small (English)",
            sizeBytes = 487_614_201L,
            sha256 = "c6138d6d58ecc8322097e0f987c32f1be8bb0a18532a3f88f734d1bbf9c41e5d",
        ),
        WhisperEntry(
            id = "small",
            label = "Small (Multilingual)",
            sizeBytes = 487_601_967L,
            sha256 = "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b",
        ),
    )

    private val KOKORO_CATALOG = listOf(
        KokoroEntry(
            id = "kokoro-int8-multi-lang-v1_0",
            label = "Kokoro (compact)",
            sizeBytes = 132_353_410L,
            sha256 = "72c347230107ef8a31098ec4d468a605244beef5f1ed00db97efa13518800653",
        ),
        KokoroEntry(
            id = "kokoro-multi-lang-v1_0",
            label = "Kokoro (full precision)",
            sizeBytes = 349_886_476L,
            sha256 = "60703707bc05ccd48d60e1eb723f38b07d6e474795a0b6a588d7220400e0f7a4",
        ),
    )

    private val KOKORO_VOICES = listOf(
        Voice(0, "af_alloy", "kokoro"),
        Voice(1, "af_aoede", "kokoro"),
        Voice(2, "af_bella", "kokoro"),
        Voice(3, "af_heart", "kokoro"),
        Voice(4, "af_jessica", "kokoro"),
        Voice(5, "af_kore", "kokoro"),
        Voice(6, "af_nicole", "kokoro"),
        Voice(7, "af_nova", "kokoro"),
        Voice(8, "af_river", "kokoro"),
        Voice(9, "af_sarah", "kokoro"),
        Voice(10, "af_sky", "kokoro"),
        Voice(11, "am_adam", "kokoro"),
        Voice(12, "am_echo", "kokoro"),
        Voice(13, "am_eric", "kokoro"),
        Voice(14, "am_fenrir", "kokoro"),
        Voice(15, "am_liam", "kokoro"),
        Voice(16, "am_michael", "kokoro"),
        Voice(17, "am_onyx", "kokoro"),
        Voice(18, "am_puck", "kokoro"),
        Voice(19, "am_santa", "kokoro"),
        Voice(20, "bf_alice", "kokoro"),
        Voice(21, "bf_emma", "kokoro"),
        Voice(22, "bf_isabella", "kokoro"),
        Voice(23, "bf_lily", "kokoro"),
        Voice(24, "bm_daniel", "kokoro"),
        Voice(25, "bm_fable", "kokoro"),
        Voice(26, "bm_george", "kokoro"),
        Voice(27, "bm_lewis", "kokoro"),
        Voice(45, "zf_xiaobei", "kokoro"),
        Voice(46, "zf_xiaoni", "kokoro"),
        Voice(47, "zf_xiaoxiao", "kokoro"),
        Voice(48, "zf_xiaoyi", "kokoro"),
        Voice(49, "zm_yunjian", "kokoro"),
        Voice(50, "zm_yunxi", "kokoro"),
        Voice(51, "zm_yunxia", "kokoro"),
        Voice(52, "zm_yunyang", "kokoro"),
    )

    private val SYSTEM_VOICES = listOf(
        Voice(0, "Default Voice", "kokoro"),
        Voice(1, "Bright", "kokoro"),
        Voice(2, "Deep", "kokoro"),
        Voice(3, "Warm", "kokoro"),
    )

    private fun whisperDir(): File = File(EngineEnv.modelsDir, "whisper-models").apply { mkdirs() }
    private fun ttsDir(): File = File(EngineEnv.modelsDir, "tts-models").apply { mkdirs() }
    private fun denoiseDir(): File = File(EngineEnv.modelsDir, "denoise-models").apply { mkdirs() }

    private fun whisperFile(id: String): File = File(whisperDir(), "ggml-$id.bin")
    private fun kokoroDir(id: String): File = File(ttsDir(), id)
    private fun gtcrnFile(): File = File(denoiseDir(), GTCRN_FILE)
    private fun enhanceDir(): File = File(EngineEnv.modelsDir, "vision").apply { mkdirs() }
    private fun enhanceFile(): File = File(enhanceDir(), ENHANCE_FILE)

    private fun isValidKokoroDir(dir: File): Boolean {
        if (!dir.isDirectory) return false
        val hasOnnx = dir.listFiles()?.any { it.isFile && it.extension.equals("onnx", ignoreCase = true) && it.length() > 1024 } == true
        if (!hasOnnx) return false
        return File(dir, "voices.bin").isFile &&
            File(dir, "tokens.txt").isFile &&
            File(dir, "lexicon-us-en.txt").isFile &&
            File(dir, "lexicon-zh.txt").isFile &&
            File(dir, "espeak-ng-data").isDirectory
    }

    fun captionModels(): List<SpeechModel> {
        if (!NativeRustBridge.hasCapability("speech.whisper.offline-captions")) {
            return listOf(SpeechModel("device-speech", "On-Device Audio Segmented", "whisper", 0uL, true))
        }
        return WHISPER_CATALOG.map { m ->
            val f = whisperFile(m.id)
            SpeechModel(
                id = m.id,
                label = m.label,
                family = "whisper",
                sizeBytes = m.sizeBytes.toULong(),
                downloaded = f.isFile && f.length() > 1_000_000L,
            )
        }
    }

    fun voiceModels(): List<SpeechModel> {
        if (!NativeRustBridge.hasCapability("speech.kokoro.tts-wav")) {
            return listOf(SpeechModel("android-tts", "Android System Voice", "kokoro", 0uL, true))
        }
        return KOKORO_CATALOG.map { m ->
            SpeechModel(
                id = m.id,
                label = m.label,
                family = "kokoro",
                sizeBytes = m.sizeBytes.toULong(),
                downloaded = isValidKokoroDir(kokoroDir(m.id)),
            )
        }
    }

    fun voices(): List<Voice> =
        if (NativeRustBridge.hasCapability("speech.kokoro.tts-wav")) KOKORO_VOICES else SYSTEM_VOICES

    fun resolveWhisperModel(modelId: String?): File? {
        if (!modelId.isNullOrBlank()) {
            val f = whisperFile(modelId)
            if (f.isFile && f.length() > 1_000_000L) return f
        }
        for (m in WHISPER_CATALOG) {
            val f = whisperFile(m.id)
            if (f.isFile && f.length() > 1_000_000L) return f
        }
        return null
    }

    fun resolveKokoroDir(modelId: String?): File? {
        if (!modelId.isNullOrBlank()) {
            val d = kokoroDir(modelId)
            if (isValidKokoroDir(d)) return d
        }
        for (m in KOKORO_CATALOG) {
            val d = kokoroDir(m.id)
            if (isValidKokoroDir(d)) return d
        }
        return null
    }

    fun resolveGtcrnModel(): File? {
        val f = gtcrnFile()
        return if (f.isFile && f.length() > 64_000L) f else null
    }

    fun resolveEnhanceModel(): File? {
        val f = enhanceFile()
        return if (f.isFile && f.length() == ENHANCE_SIZE_BYTES) f else null
    }

    fun ensureEnhanceModel(
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
    ): File {
        resolveEnhanceModel()?.let { return it }
        val target = enhanceFile()
        val partial = File(enhanceDir(), "$ENHANCE_FILE.part")
        fetchFile(
            urls = listOf(ENHANCE_URL),
            partial = partial,
            estimateBytes = ENHANCE_SIZE_BYTES,
            expectedSha256 = ENHANCE_SHA256,
            cancelFlag = cancelFlag,
        ) { rec, tot ->
            val frac = if (tot > 0L) (rec.toFloat() / tot).coerceIn(0f, 0.99f) else 0f
            onProgress(frac, "download")
        }
        if (partial.length() != ENHANCE_SIZE_BYTES) {
            partial.delete()
            throw MobileException("Downloaded Enhance model has an unexpected size.")
        }
        if (target.exists()) target.delete()
        if (!partial.renameTo(target)) {
            partial.copyTo(target, overwrite = true)
            partial.delete()
        }
        onProgress(1f, "Ready")
        return target
    }

    fun ensureGtcrnModel(
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
    ): File {
        resolveGtcrnModel()?.let { return it }
        val target = gtcrnFile()
        val partial = File(denoiseDir(), "$GTCRN_FILE.part")
        val urls = listOf(
            "$MIRROR_BASE/$GTCRN_FILE",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/$GTCRN_FILE",
        )
        fetchFile(
            urls = urls,
            partial = partial,
            estimateBytes = GTCRN_ESTIMATE_BYTES,
            expectedSha256 = "",
            cancelFlag = cancelFlag,
        ) { rec, tot ->
            val frac = if (tot > 0L) (rec.toFloat() / tot).coerceIn(0f, 1f) else 0.5f
            onProgress(frac, "download")
        }
        if (partial.length() < 64_000L) {
            partial.delete()
            throw MobileException("Downloaded GTCRN model looks incomplete.")
        }
        if (target.exists()) target.delete()
        if (!partial.renameTo(target)) {
            partial.copyTo(target, overwrite = true)
            partial.delete()
        }
        return target
    }

    fun downloadModel(
        id: String,
        family: String,
        cancelFlag: AtomicBoolean,
        onProgress: (Float, String) -> Unit,
    ) {
        EngineEnv.requireInit()
        if (id == "device-speech" || id == "android-tts") {
            onProgress(1f, "Ready")
            return
        }
        val isKokoro = family.equals("kokoro", ignoreCase = true) || KOKORO_CATALOG.any { it.id == id }
        if (isKokoro) {
            val entry = KOKORO_CATALOG.firstOrNull { it.id == id }
                ?: throw MobileException("Unknown voice model: $id")
            val dest = kokoroDir(entry.id)
            if (isValidKokoroDir(dest)) {
                onProgress(1f, "Ready")
                return
            }
            val archiveName = "${entry.id}.tar.bz2"
            val partial = File(ttsDir(), "$archiveName.part")
            val urls = listOf(
                "$MIRROR_BASE/$archiveName",
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/$archiveName",
            )
            fetchFile(
                urls = urls,
                partial = partial,
                estimateBytes = entry.sizeBytes,
                expectedSha256 = entry.sha256,
                cancelFlag = cancelFlag,
            ) { rec, tot ->
                val frac = if (tot > 0L) (rec.toFloat() / tot).coerceIn(0f, 0.99f) else 0f
                onProgress(frac, "download")
            }
            onProgress(0.15f, "unpack")
            extractTarBz2Atomically(partial, entry.id, dest, cancelFlag) { frac ->
                onProgress((0.15f + frac * 0.85f).coerceIn(0.15f, 1f), "unpack")
            }
            partial.delete()
            if (!isValidKokoroDir(dest)) {
                dest.deleteRecursively()
                throw MobileException("Unpacked Kokoro model is missing required files.")
            }
            onProgress(1f, "Ready")
        } else {
            val entry = WHISPER_CATALOG.firstOrNull { it.id == id }
                ?: throw MobileException("Unknown caption model: $id")
            val dest = whisperFile(entry.id)
            if (dest.isFile && dest.length() > 1_000_000L) {
                onProgress(1f, "Ready")
                return
            }
            val fileName = "ggml-${entry.id}.bin"
            val partial = File(whisperDir(), "$fileName.part")
            val upstream = "https://huggingface.co/ggerganov/whisper.cpp/resolve/$WHISPER_UPSTREAM_COMMIT/$fileName"
            val urls = listOf(
                "$MIRROR_BASE/$fileName",
                upstream,
                "https://hf-mirror.com/ggerganov/whisper.cpp/resolve/$WHISPER_UPSTREAM_COMMIT/$fileName",
            )
            fetchFile(
                urls = urls,
                partial = partial,
                estimateBytes = entry.sizeBytes,
                expectedSha256 = entry.sha256,
                cancelFlag = cancelFlag,
            ) { rec, tot ->
                val frac = if (tot > 0L) (rec.toFloat() / tot).coerceIn(0f, 0.99f) else 0f
                onProgress(frac, "download")
            }
            if (dest.exists()) dest.delete()
            if (!partial.renameTo(dest)) {
                partial.copyTo(dest, overwrite = true)
                partial.delete()
            }
            onProgress(1f, "Ready")
        }
    }

    private fun fetchFile(
        urls: List<String>,
        partial: File,
        estimateBytes: Long,
        expectedSha256: String,
        cancelFlag: AtomicBoolean,
        onBytes: (Long, Long) -> Unit,
    ) {
        partial.parentFile?.mkdirs()
        var lastError: Throwable? = null
        for (url in urls) {
            if (cancelFlag.get()) throw MobileException("Cancelled")
            try {
                downloadWithResume(url, partial, estimateBytes, cancelFlag, onBytes)
                if (expectedSha256.isNotEmpty()) {
                    val actual = computeSha256(partial, cancelFlag)
                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                        partial.delete()
                        throw MobileException("Model checksum mismatch ($actual).")
                    }
                }
                return
            } catch (t: Throwable) {
                if (cancelFlag.get()) throw MobileException("Cancelled")
                lastError = t
            }
        }
        throw MobileException(lastError?.message ?: "Could not download model")
    }

    private fun downloadWithResume(
        urlStr: String,
        partial: File,
        estimateBytes: Long,
        cancelFlag: AtomicBoolean,
        onBytes: (Long, Long) -> Unit,
    ) {
        val existing = if (partial.isFile) partial.length() else 0L
        var conn = openFollowingRedirects(urlStr, existing)
        try {
            val code = conn.responseCode
            if (existing > 0L && code == 416) {
                onBytes(existing, existing)
                return
            }
            if (code !in 200..299) {
                throw MobileException("HTTP $code from ${conn.url.host}")
            }
            val resumed = existing > 0L && code == HttpURLConnection.HTTP_PARTIAL
            val contentLen = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
            var received = if (resumed) existing else 0L
            val total = when {
                resumed && contentLen > 0L -> existing + contentLen
                !resumed && contentLen > 0L -> contentLen
                else -> estimateBytes.coerceAtLeast(received)
            }
            onBytes(received, total)
            val buf = ByteArray(64 * 1024)
            var lastReported = received
            conn.inputStream.use { input ->
                FileOutputStream(partial, resumed).use { output ->
                    while (true) {
                        if (cancelFlag.get()) throw MobileException("Cancelled")
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        received += n
                        if (received - lastReported >= 256 * 1024L || (total > 0L && received >= total)) {
                            lastReported = received
                            onBytes(received, total.coerceAtLeast(received))
                        }
                    }
                    output.fd.sync()
                }
            }
            if (received <= 0L) throw MobileException("Empty download from ${conn.url.host}")
        } finally {
            conn.disconnect()
        }
    }

    private fun openFollowingRedirects(initialUrl: String, rangeFrom: Long): HttpURLConnection {
        var current = initialUrl
        for (hop in 0 until 8) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                connectTimeout = 20_000
                readTimeout = 30_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "CapCraft-Android")
                if (rangeFrom > 0L) {
                    setRequestProperty("Range", "bytes=$rangeFrom-")
                }
            }
            val code = conn.responseCode
            if (code in 300..308 && code != 304) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) throw MobileException("Broken redirect ($code)")
                current = URL(URL(current), loc).toString()
                continue
            }
            return conn
        }
        throw MobileException("Too many redirects")
    }

    private fun computeSha256(file: File, cancelFlag: AtomicBoolean): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(256 * 1024)
        FileInputStream(file).use { fis ->
            while (true) {
                if (cancelFlag.get()) throw MobileException("Cancelled")
                val n = fis.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun extractTarBz2Atomically(
        archive: File,
        bundlePrefix: String,
        destDir: File,
        cancelFlag: AtomicBoolean,
        onFraction: (Float) -> Unit,
    ) {
        val staging = File(destDir.parentFile, "${destDir.name}.staging")
        staging.deleteRecursively()
        staging.mkdirs()
        val stagingCanon = staging.canonicalPath + File.separator
        val archiveSize = archive.length().coerceAtLeast(1L)
        val buf = ByteArray(64 * 1024)
        try {
            FileInputStream(archive).use { raw ->
                val counting = CountingInputStream(BufferedInputStream(raw, 64 * 1024))
                BZip2CompressorInputStream(counting).use { bz2 ->
                    TarArchiveInputStream(bz2).use { tar ->
                        var entry: TarArchiveEntry? = tar.nextEntry
                        while (entry != null) {
                            if (cancelFlag.get()) throw MobileException("Cancelled")
                            val rawName = entry.name.replace('\\', '/').trimStart('/')
                            val stripped = rawName.removePrefix("$bundlePrefix/").removePrefix("./")
                            if (stripped.isNotEmpty() && !stripped.contains("..")) {
                                val outFile = File(staging, stripped)
                                val outCanon = outFile.canonicalPath
                                if (outCanon.startsWith(stagingCanon)) {
                                    if (entry.isDirectory) {
                                        outFile.mkdirs()
                                    } else if (!entry.isSymbolicLink && !entry.isLink) {
                                        outFile.parentFile?.mkdirs()
                                        FileOutputStream(outFile).use { fos ->
                                            while (true) {
                                                if (cancelFlag.get()) throw MobileException("Cancelled")
                                                val n = tar.read(buf)
                                                if (n <= 0) break
                                                fos.write(buf, 0, n)
                                            }
                                        }
                                    }
                                }
                            }
                            onFraction((counting.bytesRead.toFloat() / archiveSize).coerceIn(0f, 1f))
                            entry = tar.nextEntry
                        }
                    }
                }
            }
            if (destDir.exists()) destDir.deleteRecursively()
            if (!staging.renameTo(destDir)) {
                staging.copyRecursively(destDir, overwrite = true)
                staging.deleteRecursively()
            }
        } catch (t: Throwable) {
            staging.deleteRecursively()
            throw t
        }
    }

    private class CountingInputStream(private val delegate: BufferedInputStream) : java.io.InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            val b = delegate.read()
            if (b >= 0) bytesRead++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = delegate.read(b, off, len)
            if (n > 0) bytesRead += n
            return n
        }

        override fun close() = delegate.close()
    }
}
