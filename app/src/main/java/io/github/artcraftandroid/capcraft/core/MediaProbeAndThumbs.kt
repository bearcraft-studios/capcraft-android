package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class ProbedMedia(
    val kind: String,
    val durationUs: Long,
    val width: Int,
    val height: Int,
    val hasAudio: Boolean,
)

internal object MediaCaches {
    private val frames = object : LruCache<String, Bitmap>(40 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val images = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val peaksCache = LruCache<String, FloatArray>(32)
    private val retrievers = object : LruCache<String, android.media.MediaMetadataRetriever>(6) {
        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: android.media.MediaMetadataRetriever,
            newValue: android.media.MediaMetadataRetriever?,
        ) {
            if (oldValue !== newValue) {
                synchronized(oldValue) {
                    runCatching { oldValue.release() }
                }
            }
        }
    }

    fun getFrame(key: String): Bitmap? = frames.get(key)?.takeIf { !it.isRecycled }
    fun putFrame(key: String, bmp: Bitmap) { frames.put(key, bmp) }

    fun getImage(path: String): Bitmap? = images.get(path)?.takeIf { !it.isRecycled }
    fun putImage(path: String, bmp: Bitmap) { images.put(path, bmp) }

    fun getPeaks(path: String): FloatArray? = peaksCache.get(path)
    fun putPeaks(path: String, peaks: FloatArray) { peaksCache.put(path, peaks) }

    fun retrieverFor(path: String): android.media.MediaMetadataRetriever? {
        retrievers.get(path)?.let { return it }
        val mmr = android.media.MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            retrievers.put(path, mmr)
            mmr
        } catch (_: Throwable) {
            runCatching { mmr.release() }
            null
        }
    }

    fun invalidateRetriever(path: String) {
        retrievers.remove(path)
    }

    fun applyBudgets(budgets: GovernorBudgets) {
        runCatching {
            frames.resize(budgets.frameCacheBytes.coerceAtLeast(8 * 1024 * 1024))
            images.resize(budgets.imageCacheBytes.coerceAtLeast(8 * 1024 * 1024))
            retrievers.resize(budgets.retrieverCacheCount.coerceIn(2, 12))
        }
    }

    fun trimToHalf() {
        runCatching {
            frames.trimToSize((frames.size() / 2).coerceAtLeast(0))
            images.trimToSize((images.size() / 2).coerceAtLeast(0))
        }
    }

    fun trimAll() {
        frames.evictAll()
        images.evictAll()
        peaksCache.evictAll()
        retrievers.evictAll()
    }
}

internal object MediaProbe {
    private val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "bmp", "gif", "heic", "heif")
    private val AUDIO_EXT = setOf("mp3", "m4a", "aac", "wav", "ogg", "opus", "flac")

    fun probe(path: String): ProbedMedia {
        val file = File(path)
        if (!file.exists()) throw MobileException("File not found: $path")
        val ext = file.extension.lowercase()
        if (ext in IMAGE_EXT || isDecodableImage(path)) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) {
                val rot = exifRotation(path)
                val swap = rot == 90 || rot == 270
                return ProbedMedia(
                    kind = "image",
                    durationUs = 0L,
                    width = if (swap) opts.outHeight else opts.outWidth,
                    height = if (swap) opts.outWidth else opts.outHeight,
                    hasAudio = false,
                )
            }
        }
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(path)
            val durMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val hasVideo = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)?.equals("yes", true) == true
            val hasAudio = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)?.equals("yes", true) == true || ext in AUDIO_EXT
            val rawW = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val rawH = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            val swap = rot == 90 || rot == 270
            var w = if (swap) rawH else rawW
            var h = if (swap) rawW else rawH
            var kind = when {
                hasVideo || (w > 0 && h > 0) -> "video"
                hasAudio || ext in AUDIO_EXT -> "audio"
                else -> ""
            }
            var durUs = (durMs * 1000L).coerceAtLeast(if (kind == "audio") 100_000L else 0L)
            var audioPresent = hasAudio || kind == "audio"
            if (kind.isEmpty() || (kind == "video" && (w <= 0 || h <= 0)) || durUs <= 0L) {
                NativeRustBridge.probeMediaFfmpeg(path)?.let { ff ->
                    if (kind.isEmpty()) kind = ff.kind
                    if (w <= 0 || h <= 0) {
                        w = ff.width
                        h = ff.height
                    }
                    if (durUs <= 0L && ff.durationUs > 0L) durUs = ff.durationUs
                    audioPresent = audioPresent || ff.hasAudio
                }
            }
            if (kind.isEmpty() || (kind == "video" && (w <= 0 || h <= 0))) {
                Media3TranscodeFallback.normalizeToMp4(path)?.let { m3Path ->
                    if (m3Path != path) return probe(m3Path)
                }
            }
            if (kind.isEmpty()) throw MobileException("Unsupported media file.")
            ProbedMedia(
                kind = kind,
                durationUs = durUs,
                width = w.coerceAtLeast(0),
                height = h.coerceAtLeast(0),
                hasAudio = audioPresent,
            )
        } catch (e: MobileException) {
            throw e
        } catch (_: Throwable) {
            NativeRustBridge.probeMediaFfmpeg(path)?.let { return it }
            Media3TranscodeFallback.normalizeToMp4(path)?.let { m3Path ->
                if (m3Path != path) return probe(m3Path)
            }
            if (ext in AUDIO_EXT) ProbedMedia("audio", 5_000_000L, 0, 0, true)
            else throw MobileException("Could not open that file.")
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun isDecodableImage(path: String): Boolean {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        return opts.outWidth > 0 && opts.outHeight > 0
    }

    fun exifRotation(path: String): Int = runCatching {
        when (ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    }.getOrDefault(0)

    fun decodeImage(path: String, maxDim: Int = 1920): Bitmap? {
        val cacheKey = "$path#$maxDim"
        MediaCaches.getImage(cacheKey)?.let { return it }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (max(opts.outWidth / sample, opts.outHeight / sample) > maxDim * 2) sample *= 2
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(path, decodeOpts) ?: return null
        val rot = exifRotation(path)
        val oriented = if (rot != 0) {
            val m = Matrix().apply { postRotate(rot.toFloat()) }
            Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true).also {
                if (it !== raw) raw.recycle()
            }
        } else {
            raw
        }
        val maxSide = max(oriented.width, oriented.height)
        val finalBmp = if (maxSide > maxDim) {
            val s = maxDim.toFloat() / maxSide
            val sw = (oriented.width * s).roundToInt().coerceAtLeast(2)
            val sh = (oriented.height * s).roundToInt().coerceAtLeast(2)
            Bitmap.createScaledBitmap(oriented, sw, sh, true).also {
                if (it !== oriented) oriented.recycle()
            }
        } else {
            oriented
        }
        MediaCaches.putImage(cacheKey, finalBmp)
        return finalBmp
    }

    fun decodeVideoFrame(path: String, atUs: Long, targetWidth: Int): Bitmap? {
        val bucketUs = (atUs.coerceAtLeast(0L) / 33_000L) * 33_000L
        val key = "$path#$bucketUs#$targetWidth"
        MediaCaches.getFrame(key)?.let { return it }
        val mmr = MediaCaches.retrieverFor(path)
        var rawFrame: Bitmap? = null
        if (mmr != null) {
            rawFrame = try {
                synchronized(mmr) {
                    mmr.getFrameAtTime(atUs.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?: mmr.getFrameAtTime(atUs.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_PREVIOUS_SYNC)
                        ?: mmr.getFrameAtTime(0L)
                }
            } catch (_: Throwable) {
                MediaCaches.invalidateRetriever(path)
                null
            }
        }
        if (rawFrame == null) {
            rawFrame = NativeRustBridge.decodeMediaFrameFfmpeg(path, atUs.coerceAtLeast(0L))
        }
        if (rawFrame == null) {
            val m3Path = Media3TranscodeFallback.cachedNormalizedPath(path) ?: Media3TranscodeFallback.normalizeToMp4(path)
            if (m3Path != null && m3Path != path) {
                return decodeVideoFrame(m3Path, atUs, targetWidth)
            }
        }
        val frame = rawFrame ?: return null
        val out = if (frame.width > targetWidth && targetWidth > 0) {
            val h = (frame.height.toFloat() * targetWidth / frame.width).roundToInt().coerceAtLeast(2)
            Bitmap.createScaledBitmap(frame, targetWidth, h, true).also {
                if (it !== frame) frame.recycle()
            }
        } else {
            frame
        }
        MediaCaches.putFrame(key, out)
        return out
    }

    fun still(path: String, atUs: Long, width: UInt): Picture {
        val w = even(width).toInt().coerceAtLeast(2)
        val src = decodeImage(path, w) ?: decodeVideoFrame(path, atUs, w)
        if (src == null) {
            val blank = Bitmap.createBitmap(w, (w * 9 / 16).coerceAtLeast(2), Bitmap.Config.ARGB_8888)
            return bitmapToPicture(blank).also { blank.recycle() }
        }
        val h = ((src.height.toFloat() * w / src.width.coerceAtLeast(1)).roundToInt() / 2 * 2).coerceAtLeast(2)
        val scaled = if (src.width != w || src.height != h) {
            Bitmap.createScaledBitmap(src, w, h, true)
        } else {
            src
        }
        return bitmapToPicture(scaled).also { if (scaled !== src) scaled.recycle() }
    }

    fun saveStillJpeg(picture: Picture, out: File) {
        val w = picture.width.toInt()
        val h = picture.height.toInt()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(picture.rgba))
        out.parentFile?.mkdirs()
        FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) }
        bmp.recycle()
    }

    fun filmstrip(path: String, fromUs: Long, toUs: Long, count: UInt, height: UInt): Picture {
        val n = count.toInt().coerceIn(1, 32)
        val tileH = height.toInt().coerceAtLeast(16)
        val probe = runCatching { probe(path) }.getOrNull()
        val aspect = if (probe != null && probe.width > 0 && probe.height > 0) {
            probe.width.toFloat() / probe.height.toFloat()
        } else {
            16f / 9f
        }
        val tileW = (tileH * aspect).roundToInt().coerceIn(16, tileH * 3)
        val strip = Bitmap.createBitmap(tileW * n, tileH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(strip)
        canvas.drawColor(Color.BLACK)
        if (probe?.kind == "image") {
            val img = decodeImage(path, tileW * 2)
            if (img != null) {
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                for (i in 0 until n) {
                    val dst = android.graphics.Rect(i * tileW, 0, (i + 1) * tileW, tileH)
                    canvas.drawBitmap(img, null, dst, paint)
                }
            }
        } else {
            val start = fromUs.coerceAtLeast(0L)
            val end = if (toUs > start) toUs else (probe?.durationUs ?: 5_000_000L).coerceAtLeast(start + 1_000_000L)
            val step = (end - start).toDouble() / n.coerceAtLeast(1)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG)
            val mmr = MediaMetadataRetriever()
            val mmrReady = runCatching { mmr.setDataSource(path); true }.getOrDefault(false)
            try {
                for (i in 0 until n) {
                    val t = start + ((i + 0.5) * step).toLong()
                    val bmp = (if (mmrReady) {
                        runCatching {
                            mmr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                ?: mmr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC)
                        }.getOrNull()
                    } else null) ?: NativeRustBridge.decodeMediaFrameFfmpeg(
                        path = path,
                        atUs = t,
                        knownWidth = probe?.width ?: 0,
                        knownHeight = probe?.height ?: 0,
                    )
                    if (bmp != null) {
                        val dst = android.graphics.Rect(i * tileW, 0, (i + 1) * tileW, tileH)
                        canvas.drawBitmap(bmp, null, dst, paint)
                        bmp.recycle()
                    }
                }
            } catch (_: Throwable) {
            } finally {
                runCatching { mmr.release() }
            }
        }
        return bitmapToPicture(strip).also { strip.recycle() }
    }

    /** Decodes audio to 100Hz amplitude envelope peaks cached by path. */
    fun waveform(path: String, project: String, fromUs: Long, toUs: Long, buckets: UInt): List<Float> {
        val count = buckets.toInt().coerceIn(1, 4096)
        val envelope = getOrBuildEnvelope(path, project)
        if (envelope.isEmpty()) return List(count) { 0f }
        val startIdx = ((fromUs.coerceAtLeast(0L) / 10_000L).toInt()).coerceIn(0, envelope.size - 1)
        val endIdx = if (toUs > fromUs) ((toUs / 10_000L).toInt()).coerceIn(startIdx + 1, envelope.size) else envelope.size
        val span = (endIdx - startIdx).coerceAtLeast(1)
        return List(count) { b ->
            val a = startIdx + (b * span) / count
            val z = (startIdx + ((b + 1) * span) / count).coerceAtLeast(a + 1).coerceAtMost(envelope.size)
            var peak = 0f
            for (k in a until z) if (envelope[k] > peak) peak = envelope[k]
            peak.coerceIn(0f, 1f)
        }
    }

    private fun getOrBuildEnvelope(path: String, project: String): FloatArray {
        MediaCaches.getPeaks(path)?.let { return it }
        val cacheFile = if (project.isNotEmpty()) {
            File(File(project, ".peaks").apply { mkdirs() }, path.hashCode().toUInt().toString(16) + ".bin")
        } else null
        if (cacheFile != null && cacheFile.isFile) {
            val loaded = runCatching {
                val bytes = cacheFile.readBytes()
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                FloatArray(buf.remaining()).also { buf.get(it) }
            }.getOrNull()
            if (loaded != null && loaded.isNotEmpty()) {
                MediaCaches.putPeaks(path, loaded)
                return loaded
            }
        }
        val computed = computeEnvelope10ms(path)
        MediaCaches.putPeaks(path, computed)
        if (cacheFile != null && computed.isNotEmpty()) {
            runCatching {
                val buf = ByteBuffer.allocate(computed.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                buf.asFloatBuffer().put(computed)
                cacheFile.writeBytes(buf.array())
            }
        }
        return computed
    }

    private fun computeEnvelope10ms(path: String): FloatArray {
        val (samples, rate) = decodeMonoPcm(path, 8000, maxSeconds = 600)
        if (samples.isEmpty() || rate <= 0) return FloatArray(0)
        val step = (rate / 100).coerceAtLeast(1)
        val len = (samples.size + step - 1) / step
        val out = FloatArray(len)
        for (i in 0 until len) {
            val from = i * step
            val to = min(samples.size, from + step)
            var peak = 0f
            for (j in from until to) {
                val a = abs(samples[j])
                if (a > peak) peak = a
            }
            out[i] = peak.coerceIn(0f, 1f)
        }
        return out
    }

    /**
     * Decodes a file's audio track into mono float PCM [-1, 1] resampled cleanly to [targetRate].
     */
    fun decodeMonoPcm(path: String, targetRate: Int = 22050, maxSeconds: Int = 300): Pair<FloatArray, Int> =
        decodeMonoPcmRange(path, targetRate, startSeconds = 0.0, maxSeconds = maxSeconds.toDouble())

    /**
     * Decodes [maxSeconds] of mono float PCM [-1, 1] starting near [startSeconds], resampled to [targetRate].
     */
    fun decodeMonoPcmRange(
        path: String,
        targetRate: Int = 16000,
        startSeconds: Double = 0.0,
        maxSeconds: Double = 1800.0,
    ): Pair<FloatArray, Int> {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        return try {
            extractor.setDataSource(path)
            var trackIdx = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    trackIdx = i
                    format = f
                    break
                }
            }
            if (trackIdx < 0 || format == null) return FloatArray(0) to targetRate
            extractor.selectTrack(trackIdx)
            val startUs = (startSeconds.coerceAtLeast(0.0) * 1_000_000.0).toLong()
            if (startUs > 0L) {
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            }
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            val srcRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = if (format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1) else 1
            var pcmEncoding = android.media.AudioFormat.ENCODING_PCM_16BIT
            if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                pcmEncoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING)
            }
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            val maxOutSamples = (targetRate.toDouble() * maxSeconds.coerceAtLeast(0.1)).toInt().coerceAtLeast(1)
            var buf = FloatArray(min(maxOutSamples, max(targetRate * 8, 16384)))
            var bufSize = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var actualSrcRate = srcRate
            var ratio = actualSrcRate.toDouble() / targetRate.toDouble()
            val maxSrcSamples = (actualSrcRate.toDouble() * maxSeconds.coerceAtLeast(0.1)).toLong().coerceAtLeast(1L)
            var srcCount = 0L
            var prevSample = 0f
            var hasPrev = false
            var nextTargetSrcPos = 0.0

            fun pushMonoSample(sample: Float) {
                if (!hasPrev) {
                    prevSample = sample
                    hasPrev = true
                }
                while (nextTargetSrcPos <= srcCount.toDouble() && bufSize < maxOutSamples) {
                    val frac = (nextTargetSrcPos - (srcCount - 1L).toDouble()).coerceIn(0.0, 1.0).toFloat()
                    val interp = if (srcCount == 0L) sample else prevSample + (sample - prevSample) * frac
                    if (bufSize == buf.size) {
                        val nextCap = min(maxOutSamples, buf.size * 2)
                        if (nextCap <= buf.size) break
                        buf = buf.copyOf(nextCap)
                    }
                    buf[bufSize++] = interp
                    nextTargetSrcPos += ratio
                }
                prevSample = sample
                srcCount++
            }

            while (!outputDone && bufSize < maxOutSamples) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val ib = codec.getInputBuffer(inIdx)!!
                        val sz = extractor.readSampleData(ib, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val nf = codec.outputFormat
                    if (nf.containsKey(MediaFormat.KEY_SAMPLE_RATE)) actualSrcRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (nf.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceAtLeast(1)
                    if (nf.containsKey(MediaFormat.KEY_PCM_ENCODING)) pcmEncoding = nf.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    ratio = actualSrcRate.toDouble() / targetRate.toDouble()
                } else if (outIdx >= 0) {
                    val ob = codec.getOutputBuffer(outIdx)
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset)
                        ob.limit(info.offset + info.size)
                        val ptsUs = info.presentationTimeUs
                        val skipSamples = if (startUs > 0L && ptsUs < startUs && srcCount == 0L) {
                            ((startUs - ptsUs) * actualSrcRate / 1_000_000L).toInt().coerceAtLeast(0)
                        } else 0
                        val slice = ob.slice().order(ByteOrder.LITTLE_ENDIAN)
                        if (pcmEncoding == android.media.AudioFormat.ENCODING_PCM_FLOAT) {
                            val fb = slice.asFloatBuffer()
                            val frames = fb.remaining() / channels
                            for (f in 0 until frames) {
                                var sum = 0f
                                for (c in 0 until channels) sum += fb.get()
                                if (f >= skipSamples) pushMonoSample(sum / channels)
                            }
                        } else {
                            val sb = slice.asShortBuffer()
                            val frames = sb.remaining() / channels
                            for (f in 0 until frames) {
                                var sum = 0f
                                for (c in 0 until channels) sum += sb.get() / 32768f
                                if (f >= skipSamples) pushMonoSample(sum / channels)
                            }
                        }
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || srcCount >= maxSrcSamples) {
                        outputDone = true
                    }
                }
            }
            (if (bufSize == buf.size) buf else buf.copyOf(bufSize)) to targetRate
        } catch (_: Throwable) {
            FloatArray(0) to targetRate
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { extractor.release() }
        }
    }

    fun bitmapToPicture(bmp: Bitmap): Picture {
        val w = bmp.width
        val h = bmp.height
        val rgba = ByteArray(w * h * 4)
        val argb = if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
        argb.copyPixelsToBuffer(ByteBuffer.wrap(rgba))
        if (argb !== bmp) argb.recycle()
        return Picture(w.toUInt(), h.toUInt(), rgba)
    }
}

fun filmstrip(path: String, fromUs: Long, toUs: Long, count: UInt, height: UInt): Picture =
    MediaProbe.filmstrip(path, fromUs, toUs, count, height)

fun still(path: String, atUs: Long, width: UInt): Picture =
    MediaProbe.still(path, atUs, width)

fun waveform(path: String, project: String, fromUs: Long, toUs: Long, buckets: UInt): List<Float> =
    MediaProbe.waveform(path, project, fromUs, toUs, buckets)
