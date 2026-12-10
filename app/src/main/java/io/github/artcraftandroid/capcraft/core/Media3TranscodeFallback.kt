package io.github.artcraftandroid.capcraft.core

import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Container/codec transcode fallback backed by Jetpack Media3 [Transformer].
 * When [android.media.MediaExtractor], [android.media.MediaMetadataRetriever], or hardware
 * [android.media.MediaCodec] encounter unseekable containers, exotic pixel profiles, or extreme
 * VFR timestamps, this remuxes/transcodes the asset into a clean H.264 + AAC `.mp4` copy inside
 * `cacheDir/transcode_fallback`.
 */
@OptIn(UnstableApi::class)
internal object Media3TranscodeFallback {
    private const val TAG = "Media3Fallback"
    private const val MAX_CACHE_FILES = 8
    private const val TIMEOUT_SEC = 45L

    private val workerThread by lazy {
        HandlerThread("CapCraftMedia3").apply { start() }
    }
    private val workerHandler by lazy {
        Handler(workerThread.looper)
    }

    private val resolvedPaths = ConcurrentHashMap<String, String>()
    private val failedPaths = ConcurrentHashMap.newKeySet<String>()
    private val inFlightLocks = ConcurrentHashMap<String, Any>()

    fun cachedNormalizedPath(srcPath: String): String? {
        val cached = resolvedPaths[srcPath] ?: return null
        val f = File(cached)
        return if (f.isFile && f.length() > 1024L) cached else {
            resolvedPaths.remove(srcPath)
            null
        }
    }

    fun normalizeToMp4(srcPath: String): String? {
        if (srcPath.isBlank()) return null
        val srcFile = File(srcPath)
        if (!srcFile.isFile || srcFile.length() <= 0L) return null
        if (srcPath in failedPaths) return null

        // Avoid blocking the main UI thread or Media3 worker thread on itself
        val curLooper = Looper.myLooper()
        if (curLooper == Looper.getMainLooper() || curLooper == workerThread.looper) {
            return cachedNormalizedPath(srcPath)
        }

        val cacheKey = "${srcFile.absolutePath}#${srcFile.length()}#${srcFile.lastModified()}"
        cachedNormalizedPath(srcPath)?.let { return it }

        val lock = inFlightLocks.getOrPut(cacheKey) { Any() }
        synchronized(lock) {
            cachedNormalizedPath(srcPath)?.let { return it }
            if (srcPath in failedPaths) return null

            val ctx = EngineEnv.appContext ?: return null
            val outDir = File(
                if (EngineEnv.initialized) EngineEnv.cacheDir else ctx.cacheDir,
                "transcode_fallback",
            ).apply { mkdirs() }

            // Avoid re-transcoding files we already generated
            if (srcFile.parentFile?.absolutePath == outDir.absolutePath) {
                return null
            }

            pruneCacheDirIfNeeded(outDir)
            val hashHex = cacheKey.hashCode().toUInt().toString(16)
            val outFile = File(outDir, "m3_$hashHex.mp4")
            if (outFile.isFile && outFile.length() > 1024L) {
                resolvedPaths[srcPath] = outFile.absolutePath
                return outFile.absolutePath
            }

            val tmpFile = File(outDir, "m3_${hashHex}.tmp.mp4")
            runCatching { tmpFile.delete() }

            val latch = CountDownLatch(1)
            val errorRef = AtomicReference<Throwable?>(null)
            val okRef = AtomicReference(false)

            workerHandler.post {
                try {
                    val mediaItem = MediaItem.fromUri(Uri.fromFile(srcFile))
                    val editedItem = EditedMediaItem.Builder(mediaItem).build()
                    val transformer = Transformer.Builder(ctx)
                        .setLooper(workerThread.looper)
                        .setVideoMimeType(MimeTypes.VIDEO_H264)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .addListener(
                            object : Transformer.Listener {
                                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                    okRef.set(true)
                                    latch.countDown()
                                }

                                override fun onError(
                                    composition: Composition,
                                    exportResult: ExportResult,
                                    exportException: ExportException,
                                ) {
                                    errorRef.set(exportException)
                                    latch.countDown()
                                }
                            },
                        )
                        .build()
                    transformer.start(editedItem, tmpFile.absolutePath)
                } catch (t: Throwable) {
                    errorRef.set(t)
                    latch.countDown()
                }
            }

            val completed = runCatching { latch.await(TIMEOUT_SEC, TimeUnit.SECONDS) }.getOrDefault(false)
            if (completed && okRef.get() && tmpFile.isFile && tmpFile.length() > 1024L) {
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                resolvedPaths[srcPath] = outFile.absolutePath
                PerfLog.i(TAG, "transcoded '${srcFile.name}' -> '${outFile.name}' (${outFile.length() / 1024}KB)")
                return outFile.absolutePath
            }

            runCatching { tmpFile.delete() }
            failedPaths.add(srcPath)
            val errMsg = errorRef.get()?.message ?: if (!completed) "timeout" else "unknown error"
            PerfLog.w(TAG, "fallback transcode failed for '${srcFile.name}': $errMsg")
            return null
        }
    }

    fun trimCaches(evictAll: Boolean) {
        if (!evictAll) return
        resolvedPaths.clear()
        failedPaths.clear()
        val ctx = EngineEnv.appContext
        val dir = when {
            EngineEnv.initialized -> File(EngineEnv.cacheDir, "transcode_fallback")
            ctx != null -> File(ctx.cacheDir, "transcode_fallback")
            else -> null
        }
        if (dir != null && dir.isDirectory) {
            dir.listFiles()?.forEach { f ->
                if (f.name.endsWith(".tmp.mp4")) runCatching { f.delete() }
            }
        }
    }

    private fun pruneCacheDirIfNeeded(dir: File) {
        val files = dir.listFiles()?.filter { it.isFile }?.sortedByDescending { it.lastModified() } ?: return
        if (files.size <= MAX_CACHE_FILES) return
        for (i in MAX_CACHE_FILES until files.size) {
            runCatching { files[i].delete() }
        }
    }
}
