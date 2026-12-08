package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal object ExportEngine {
    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)

    fun exportSize(width: UInt, height: UInt, resolution: UInt): List<UInt> {
        val w = width.toInt().coerceAtLeast(2)
        val h = height.toInt().coerceAtLeast(2)
        val targetShort = resolution.toInt().coerceAtLeast(144)
        val shortSide = min(w, h)
        val scale = targetShort.toDouble() / shortSide.toDouble()
        val ow = even((w * scale).roundToInt().coerceAtLeast(2).toUInt())
        val oh = even((h * scale).roundToInt().coerceAtLeast(2).toUInt())
        return listOf(ow, oh)
    }

    fun suggestedBitrateKbps(width: UInt, height: UInt, fps: UInt): UInt {
        val pixels = width.toDouble() * height.toDouble()
        val f = fps.toDouble().coerceIn(15.0, 120.0)
        val kbps = (pixels * f * 0.11 / 1000.0).roundToInt().coerceIn(1500, 50_000)
        return kbps.toUInt()
    }

    fun cancel() {
        cancelled.set(true)
    }

    fun isRunning(): Boolean = running.get()

    fun startVideoExport(session: MobileSession, settings: ExportSettings, listener: ExportListener) {
        if (!running.compareAndSet(false, true)) {
            throw MobileException("An export is already running.")
        }
        cancelled.set(false)
        val doc = session.snapshotDoc()
        val view = session.view()
        if (view.durationUs <= 0L) {
            running.set(false)
            throw MobileException("There is nothing to export.")
        }
        thread(start = true, name = "CapCraftExport") {
            val outFile = File(settings.output)
            outFile.parentFile?.mkdirs()
            val sizes = exportSize(view.width, view.height, settings.resolution)
            val w = sizes[0].toInt()
            val h = sizes[1].toInt()
            val fps = settings.fps.toInt().coerceIn(10, 60)
            val bitrate = settings.bitrateKbps.toInt().coerceIn(500, 80_000) * 1000
            val totalUs = view.durationUs
            val frameStepUs = 1_000_000L / fps
            val frameCount = ((totalUs + frameStepUs - 1) / frameStepUs).coerceAtLeast(1L)
            val sampleRate = PlaybackEngine.SAMPLE_RATE
            val hasAudio = PlaybackEngine.openStereoExportMixer(doc, totalUs, sampleRate)?.also { it.close() } != null

            val tExport0 = android.os.SystemClock.uptimeMillis()
            PerfLog.i("Export", "start ${w}x${h}@${fps}fps hevc=${settings.hevc} br=${bitrate / 1000}kbps dur=${totalUs / 1000}ms stereo48k=$hasAudio")
            try {
                val gpuSucceeded = try {
                    runVideoExportPass(
                        useGpu = true,
                        doc = doc,
                        outFile = outFile,
                        w = w,
                        h = h,
                        fps = fps,
                        bitrate = bitrate,
                        hevc = settings.hevc,
                        totalUs = totalUs,
                        frameStepUs = frameStepUs,
                        frameCount = frameCount,
                        sampleRate = sampleRate,
                        hasAudioSource = hasAudio,
                        listener = listener,
                    )
                } catch (gpuErr: Throwable) {
                    if (cancelled.get()) throw gpuErr
                    PerfLog.w("Export", "GPU export fell back to CPU", gpuErr)
                    outFile.delete()
                    false
                }

                if (gpuSucceeded) {
                    PerfLog.i("Export", "GPU export finished in ${android.os.SystemClock.uptimeMillis() - tExport0}ms")
                }

                if (!gpuSucceeded && !cancelled.get()) {
                    val tCpu0 = android.os.SystemClock.uptimeMillis()
                    PerfLog.i("Export", "running CPU fallback pass")
                    val cpuOk = runVideoExportPass(
                        useGpu = false,
                        doc = doc,
                        outFile = outFile,
                        w = w,
                        h = h,
                        fps = fps,
                        bitrate = bitrate,
                        hevc = settings.hevc,
                        totalUs = totalUs,
                        frameStepUs = frameStepUs,
                        frameCount = frameCount,
                        sampleRate = sampleRate,
                        hasAudioSource = hasAudio,
                        listener = listener,
                    )
                    if (cpuOk) {
                        PerfLog.i("Export", "CPU export finished in ${android.os.SystemClock.uptimeMillis() - tCpu0}ms")
                    }
                }

                if (cancelled.get()) {
                    outFile.delete()
                    PerfLog.i("Export", "cancelled")
                    listener.onFailed("Export cancelled.", true)
                    return@thread
                }
                listener.onProgress(1f)
                listener.onDone(outFile.absolutePath)
            } catch (t: Throwable) {
                PerfLog.w("Export", "failed", t)
                outFile.delete()
                listener.onFailed(t.message ?: "Export failed.", cancelled.get())
            } finally {
                running.set(false)
            }
        }
    }

    private fun runVideoExportPass(
        useGpu: Boolean,
        doc: JSONObject,
        outFile: File,
        w: Int,
        h: Int,
        fps: Int,
        bitrate: Int,
        hevc: Boolean,
        totalUs: Long,
        frameStepUs: Long,
        frameCount: Long,
        sampleRate: Int,
        hasAudioSource: Boolean,
        listener: ExportListener,
    ): Boolean {
        var muxer: MediaMuxer? = null
        var vCodec: MediaCodec? = null
        var aCodec: MediaCodec? = null
        var gpuSurface: GpuExportSurface? = null
        var audioMixer: PlaybackEngine.StereoExportMixer? = null
        try {
            val mime = if (hevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
            val vFmt = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            vCodec = try {
                MediaCodec.createEncoderByType(mime).also { it.configure(vFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) }
            } catch (_: Throwable) {
                val avcFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                    it.configure(avcFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            }
            val surface = vCodec.createInputSurface()
            vCodec.start()

            if (useGpu) {
                gpuSurface = GpuExportSurface(surface, max(w, h)).apply { init() }
            }

            audioMixer = if (hasAudioSource) PlaybackEngine.openStereoExportMixer(doc, totalUs, sampleRate) else null
            var hasAudioTrack = audioMixer != null
            if (hasAudioTrack) {
                runCatching {
                    val aFmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 2).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, 192_000)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
                    }
                    aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                        configure(aFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                        start()
                    }
                }.onFailure {
                    aCodec = null
                    hasAudioTrack = false
                    audioMixer?.close()
                    audioMixer = null
                }
            }

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var vTrack = -1
            var aTrack = -1
            var muxerStarted = false

            fun maybeStartMuxer() {
                if (!muxerStarted && vTrack >= 0 && (!hasAudioTrack || aTrack >= 0)) {
                    muxer.start()
                    muxerStarted = true
                }
            }

            val vInfo = MediaCodec.BufferInfo()
            fun drainVideo(eos: Boolean) {
                if (eos) vCodec.signalEndOfInputStream()
                while (true) {
                    val idx = vCodec.dequeueOutputBuffer(vInfo, if (eos) 10_000L else 0L)
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (vTrack < 0) {
                            vTrack = muxer.addTrack(vCodec.outputFormat)
                            maybeStartMuxer()
                        }
                    } else if (idx >= 0) {
                        val buf = vCodec.getOutputBuffer(idx)
                        if (buf != null && vInfo.size > 0 && (vInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                            buf.position(vInfo.offset)
                            buf.limit(vInfo.offset + vInfo.size)
                            muxer.writeSampleData(vTrack, buf, vInfo)
                        }
                        vCodec.releaseOutputBuffer(idx, false)
                        if ((vInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    } else {
                        if (!eos) break
                    }
                }
            }

            val paint = android.graphics.Paint()
            var fIdx = 0L
            while (fIdx < frameCount) {
                if (cancelled.get()) {
                    return false
                }
                val tUs = (fIdx * frameStepUs).coerceAtMost(totalUs)
                if (gpuSurface != null) {
                    gpuSurface.renderFrame(doc, tUs, w, h)
                } else {
                    val frameBmp = FrameCompositor.renderBitmap(doc, tUs, w, h, null)
                    val canvas = surface.lockCanvas(null)
                    canvas.drawBitmap(frameBmp, 0f, 0f, paint)
                    surface.unlockCanvasAndPost(canvas)
                    frameBmp.recycle()
                }
                drainVideo(false)
                fIdx++
                val frac = if (hasAudioTrack) (fIdx.toFloat() / frameCount) * 0.85f else (fIdx.toFloat() / frameCount)
                listener.onProgress(frac.coerceIn(0f, 0.99f))
            }
            drainVideo(true)

            if (hasAudioTrack && aCodec != null && audioMixer != null) {
                val ac = aCodec!!
                val mixer = audioMixer!!
                val aInfo = MediaCodec.BufferInfo()
                var inputDone = false
                var outputDone = false
                val maxFramesPerBuf = 1024
                val chunkShorts = ShortArray(maxFramesPerBuf * 2)
                while (!outputDone && !cancelled.get()) {
                    if (!inputDone) {
                        val inIdx = ac.dequeueInputBuffer(10_000L)
                        if (inIdx >= 0) {
                            val ib = ac.getInputBuffer(inIdx)!!
                            ib.clear()
                            val capFrames = min(maxFramesPerBuf, ib.remaining() / 4).coerceAtLeast(1)
                            val ptsUs = mixer.currentPtsUs()
                            val readFrames = mixer.readNextStereoChunk(chunkShorts, capFrames)
                            if (readFrames <= 0) {
                                ac.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                val sb = ib.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                                sb.put(chunkShorts, 0, readFrames * 2)
                                ac.queueInputBuffer(inIdx, 0, readFrames * 4, ptsUs, 0)
                            }
                        }
                    }
                    val outIdx = ac.dequeueOutputBuffer(aInfo, 10_000L)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (aTrack < 0) {
                            aTrack = muxer.addTrack(ac.outputFormat)
                            maybeStartMuxer()
                        }
                    } else if (outIdx >= 0) {
                        val ob = ac.getOutputBuffer(outIdx)
                        if (ob != null && aInfo.size > 0 && (aInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
                            ob.position(aInfo.offset)
                            ob.limit(aInfo.offset + aInfo.size)
                            muxer.writeSampleData(aTrack, ob, aInfo)
                        }
                        ac.releaseOutputBuffer(outIdx, false)
                        if ((aInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
                listener.onProgress(0.99f)
            }

            if (cancelled.get()) return false
            if (muxerStarted) muxer.stop()
            return true
        } finally {
            runCatching { audioMixer?.close() }
            runCatching { gpuSurface?.release() }
            runCatching { vCodec?.stop(); vCodec?.release() }
            runCatching { aCodec?.stop(); aCodec?.release() }
            runCatching { muxer?.release() }
        }
    }

    fun startGifExport(session: MobileSession, settings: GifSettings, listener: ExportListener) {
        if (!running.compareAndSet(false, true)) {
            throw MobileException("An export is already running.")
        }
        cancelled.set(false)
        val doc = session.snapshotDoc()
        val view = session.view()
        if (view.durationUs <= 0L) {
            running.set(false)
            throw MobileException("There is nothing to export.")
        }
        thread(start = true, name = "CapCraftGifExport") {
            val outFile = File(settings.output)
            outFile.parentFile?.mkdirs()
            try {
                val sizes = exportSize(view.width, view.height, settings.shortSide)
                val w = sizes[0].toInt()
                val h = sizes[1].toInt()
                val fps = settings.fps.toInt().coerceIn(1, 30)
                val delayCs = (100 / fps).coerceAtLeast(2)
                val stepUs = 1_000_000L / fps
                val count = ((view.durationUs + stepUs - 1) / stepUs).coerceIn(1L, 300L)

                FileOutputStream(outFile).buffered().use { fos ->
                    GifWriter.writeHeader(fos, w, h)
                    val palette = GifWriter.uniform685Palette()
                    GifWriter.writeGlobalColorTable(fos, palette)
                    GifWriter.writeNetscapeLoop(fos)
                    val pixels = IntArray(w * h)
                    val indexed = ByteArray(w * h)
                    for (i in 0 until count) {
                        if (cancelled.get()) {
                            outFile.delete()
                            listener.onFailed("Export cancelled.", true)
                            return@thread
                        }
                        val tUs = (i * stepUs).coerceAtMost(view.durationUs)
                        val bmp = FrameCompositor.renderBitmap(doc, tUs, w, h, null)
                        bmp.getPixels(pixels, 0, w, 0, 0, w, h)
                        bmp.recycle()
                        for (p in pixels.indices) {
                            val c = pixels[p]
                            val r = ((c ushr 16) and 0xFF) * 5 / 255
                            val g = ((c ushr 8) and 0xFF) * 7 / 255
                            val b = (c and 0xFF) * 4 / 255
                            indexed[p] = (r * 40 + g * 5 + b).coerceIn(0, 239).toByte()
                        }
                        GifWriter.writeFrame(fos, w, h, delayCs, indexed)
                        listener.onProgress(((i + 1).toFloat() / count).coerceIn(0f, 0.99f))
                    }
                    fos.write(0x3B) // GIF Trailer
                }
                listener.onProgress(1f)
                listener.onDone(outFile.absolutePath)
            } catch (t: Throwable) {
                outFile.delete()
                listener.onFailed(t.message ?: "GIF export failed.", cancelled.get())
            } finally {
                running.set(false)
            }
        }
    }
}

private object GifWriter {
    fun writeHeader(out: OutputStream, w: Int, h: Int) {
        out.write("GIF89a".toByteArray(Charsets.US_ASCII))
        writeShortLE(out, w)
        writeShortLE(out, h)
        // Global color table present (1), color res 7 (111), sort 0, size 7 -> 256 colors
        out.write(0xF7)
        out.write(0) // background index
        out.write(0) // pixel aspect ratio
    }

    fun uniform685Palette(): ByteArray {
        val table = ByteArray(256 * 3)
        var idx = 0
        for (r in 0..5) {
            for (g in 0..7) {
                for (b in 0..4) {
                    table[idx++] = (r * 255 / 5).toByte()
                    table[idx++] = (g * 255 / 7).toByte()
                    table[idx++] = (b * 255 / 4).toByte()
                }
            }
        }
        return table
    }

    fun writeGlobalColorTable(out: OutputStream, table: ByteArray) {
        out.write(table)
    }

    fun writeNetscapeLoop(out: OutputStream) {
        out.write(byteArrayOf(0x21, 0xFF.toByte(), 0x0B))
        out.write("NETSCAPE2.0".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00))
    }

    fun writeFrame(out: OutputStream, w: Int, h: Int, delayCs: Int, indexed: ByteArray) {
        // Graphic Control Extension
        out.write(byteArrayOf(0x21, 0xF9.toByte(), 0x04, 0x04))
        writeShortLE(out, delayCs)
        out.write(0x00)
        out.write(0x00)

        // Image Descriptor
        out.write(0x2C)
        writeShortLE(out, 0)
        writeShortLE(out, 0)
        writeShortLE(out, w)
        writeShortLE(out, h)
        out.write(0x00)

        // LZW Minimum Code Size = 8
        out.write(8)
        val compressed = lzwEncode(indexed, 8)
        var pos = 0
        while (pos < compressed.size) {
            val len = min(255, compressed.size - pos)
            out.write(len)
            out.write(compressed, pos, len)
            pos += len
        }
        out.write(0)
    }

    private fun writeShortLE(out: OutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
    }

    /** Clean uncompressed-chunk LZW encoding using Clear codes every 124 pixels so every GIF decoder reads it identically. */
    private fun lzwEncode(pixels: ByteArray, minCodeSize: Int): ByteArray {
        val clearCode = 1 shl minCodeSize
        val eofCode = clearCode + 1
        val bitsOut = ByteArrayOutputStream(pixels.size + 1024)
        var bitBuf = 0
        var bitCount = 0
        val codeBits = minCodeSize + 1 // 9 bits

        fun emit(code: Int) {
            bitBuf = bitBuf or (code shl bitCount)
            bitCount += codeBits
            while (bitCount >= 8) {
                bitsOut.write(bitBuf and 0xFF)
                bitBuf = bitBuf ushr 8
                bitCount -= 8
            }
        }

        emit(clearCode)
        var sinceClear = 0
        for (p in pixels) {
            emit(p.toInt() and 0xFF)
            sinceClear++
            if (sinceClear >= 250) {
                emit(clearCode)
                sinceClear = 0
            }
        }
        emit(eofCode)
        if (bitCount > 0) bitsOut.write(bitBuf and 0xFF)
        return bitsOut.toByteArray()
    }
}

fun exportSize(width: UInt, height: UInt, resolution: UInt): List<UInt> =
    ExportEngine.exportSize(width, height, resolution)

fun suggestedBitrateKbps(width: UInt, height: UInt, fps: UInt): UInt =
    ExportEngine.suggestedBitrateKbps(width, height, fps)

fun startExport(session: MobileSession, settings: ExportSettings, listener: ExportListener) {
    ExportEngine.startVideoExport(session, settings, listener)
}

fun cancelExport() {
    ExportEngine.cancel()
}

fun startGifExport(session: MobileSession, settings: GifSettings, listener: ExportListener) {
    ExportEngine.startGifExport(session, settings, listener)
}
