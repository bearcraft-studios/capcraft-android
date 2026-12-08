package io.github.artcraftandroid.capcraft.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * Lightweight thread-safe ring-buffer logger for diagnosing device-specific decode,
 * OpenGL preview, and hybrid export performance on physical devices.
 */
internal object PerfLog {
    private const val MAX_LINES = 450
    private val lock = Any()
    private val lines = ArrayDeque<String>(MAX_LINES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Volatile private var glVendor: String = ""
    @Volatile private var glRenderer: String = ""
    @Volatile private var glVersion: String = ""

    // Preview FPS & render time aggregation (avoids flooding ring buffer at 60fps)
    private var pvWindowStartMs = 0L
    private var pvFrames = 0
    private var pvSumMs = 0L
    private var pvMaxMs = 0L
    private var pvSurfaceDesc = ""

    // Decode latency aggregation during playback
    private var decWindowStartMs = 0L
    private var decCount = 0
    private var decSumMs = 0L
    private var decMaxMs = 0L
    private var decTimeouts = 0
    private var decDropped = 0

    fun i(tag: String, msg: String) {
        Log.i("CapCraft/$tag", msg)
        append("I/$tag", msg)
    }

    fun w(tag: String, msg: String, err: Throwable? = null) {
        if (err != null) {
            Log.w("CapCraft/$tag", msg, err)
            append("W/$tag", "$msg (${err.javaClass.simpleName}: ${err.message})")
        } else {
            Log.w("CapCraft/$tag", msg)
            append("W/$tag", msg)
        }
    }

    fun setGlInfo(vendor: String?, renderer: String?, version: String?) {
        glVendor = vendor.orEmpty()
        glRenderer = renderer.orEmpty()
        glVersion = version.orEmpty()
        i("GL", "vendor='$glVendor' renderer='$glRenderer' version='$glVersion'")
    }

    fun recordPreviewFrame(elapsedMs: Long, motion: Motion, width: Int, height: Int) {
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            val desc = "${width}x$height"
            if (pvSurfaceDesc != desc) {
                pvSurfaceDesc = desc
            }
            if (motion == Motion.PLAYING) {
                if (pvWindowStartMs == 0L) pvWindowStartMs = now
                pvFrames++
                pvSumMs += elapsedMs
                if (elapsedMs > pvMaxMs) pvMaxMs = elapsedMs
                val span = now - pvWindowStartMs
                if (span >= 2000L && pvFrames > 0) {
                    val fps = pvFrames * 1000.0 / span.coerceAtLeast(1L)
                    val avg = pvSumMs / pvFrames
                    val msg = String.format(
                        Locale.US,
                        "preview %s: %.1f fps (%d frames/%dms), draw avg=%dms max=%dms",
                        pvSurfaceDesc, fps, pvFrames, span, avg, pvMaxMs,
                    )
                    Log.i("CapCraft/Preview", msg)
                    appendLocked("I/Preview", msg)
                    pvWindowStartMs = now
                    pvFrames = 0
                    pvSumMs = 0L
                    pvMaxMs = 0L
                }
            } else {
                if (pvFrames > 0) {
                    val span = (now - pvWindowStartMs).coerceAtLeast(1L)
                    val fps = pvFrames * 1000.0 / span
                    val avg = pvSumMs / pvFrames
                    val msg = String.format(
                        Locale.US,
                        "preview %s stopped: %.1f fps (%d frames/%dms), draw avg=%dms max=%dms",
                        pvSurfaceDesc, fps, pvFrames, span, avg, pvMaxMs,
                    )
                    Log.i("CapCraft/Preview", msg)
                    appendLocked("I/Preview", msg)
                    pvWindowStartMs = 0L
                    pvFrames = 0
                    pvSumMs = 0L
                    pvMaxMs = 0L
                }
                if (elapsedMs >= 45L) {
                    val msg = "slow ${motion.name.lowercase()} frame $desc: ${elapsedMs}ms"
                    Log.w("CapCraft/Preview", msg)
                    appendLocked("W/Preview", msg)
                }
            }
        }
    }

    fun recordDecode(
        elapsedMs: Long,
        decodedFrames: Int,
        emptyPolls: Int,
        needSeek: Boolean,
        scrubFast: Boolean,
        exactMode: Boolean,
        rendered: Boolean,
        texTimeout: Boolean,
        targetUs: Long,
        actualPtsUs: Long,
    ) {
        if (exactMode) return
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            if (decWindowStartMs == 0L) decWindowStartMs = now
            decCount++
            decSumMs += elapsedMs
            if (elapsedMs > decMaxMs) decMaxMs = elapsedMs
            if (texTimeout) decTimeouts++
            if (!rendered) decDropped++

            if (needSeek || elapsedMs >= 80L || !rendered) {
                val mode = if (scrubFast) "scrub" else if (needSeek) "seek" else "play"
                val lagMs = (targetUs - actualPtsUs) / 1000L
                val msg = "decode($mode) ${elapsedMs}ms steps=$decodedFrames empty=$emptyPolls rendered=$rendered timeout=$texTimeout ptsLag=${lagMs}ms"
                if (!rendered || elapsedMs >= 100L) {
                    Log.w("CapCraft/Decode", msg)
                    appendLocked("W/Decode", msg)
                } else {
                    Log.i("CapCraft/Decode", msg)
                    appendLocked("I/Decode", msg)
                }
            }

            val span = now - decWindowStartMs
            if (span >= 2000L && decCount > 0) {
                val avg = decSumMs / decCount
                val msg = "decode summary (${span}ms): calls=$decCount avg=${avg}ms max=${decMaxMs}ms timeouts=$decTimeouts unrendered=$decDropped"
                Log.i("CapCraft/Decode", msg)
                appendLocked("I/Decode", msg)
                decWindowStartMs = now
                decCount = 0
                decSumMs = 0L
                decMaxMs = 0L
                decTimeouts = 0
                decDropped = 0
            }
        }
    }

    fun lineCount(): Int = synchronized(lock) { lines.size }

    fun clear() {
        synchronized(lock) { lines.clear() }
    }

    fun dump(context: Context): String {
        val sb = StringBuilder(4096)
        val versionName = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
        }.getOrNull() ?: "?"
        val memInfo = ActivityManager.MemoryInfo()
        runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.getMemoryInfo(memInfo)
        }
        val totalRamMb = memInfo.totalMem / (1024L * 1024L)
        val availRamMb = memInfo.availMem / (1024L * 1024L)

        sb.appendLine("=== CapCraft Diagnostic Log ===")
        sb.appendLine("App: $versionName (${context.packageName}) [async-pump-v5]")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (device=${Build.DEVICE}, board=${Build.BOARD}, hardware=${Build.HARDWARE})")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            sb.appendLine("SoC: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        }
        sb.appendLine("Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ABIs=${Build.SUPPORTED_ABIS.joinToString()}")
        sb.appendLine("RAM: avail=${availRamMb}MB / total=${totalRamMb}MB (lowMemory=${memInfo.lowMemory})")
        if (glRenderer.isNotEmpty() || glVendor.isNotEmpty()) {
            sb.appendLine("OpenGL: $glVendor | $glRenderer | $glVersion")
        } else {
            sb.appendLine("OpenGL: (not initialized yet — open a project preview first)")
        }
        sb.appendLine(AutoAdaptiveGovernor.diagnosticSummary())
        sb.appendLine("--- Events (${lineCount()}) ---")
        synchronized(lock) {
            if (lines.isEmpty()) {
                sb.appendLine("(no events recorded yet; open a project and play/export to record)")
            } else {
                for (line in lines) sb.appendLine(line)
            }
        }
        return sb.toString()
    }

    private fun append(levelTag: String, msg: String) {
        synchronized(lock) { appendLocked(levelTag, msg) }
    }

    private fun appendLocked(levelTag: String, msg: String) {
        val ts = synchronized(timeFmt) { timeFmt.format(Date()) }
        if (lines.size >= MAX_LINES) lines.removeFirst()
        lines.addLast("$ts [$levelTag] $msg")
    }
}
