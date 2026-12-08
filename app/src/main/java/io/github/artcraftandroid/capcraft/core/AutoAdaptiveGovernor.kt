package io.github.artcraftandroid.capcraft.core

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.min

internal enum class DeviceTier {
    CONSTRAINED,
    BALANCED,
    HIGH,
}

internal data class ProxyProfile(
    val targetShortSide: Int,
    val targetLongSide: Int,
    val targetFps: Int,
    val bitrateBps: Int,
    val heavyFpsThreshold: Int,
)

internal data class DeviceFingerprint(
    val is64Bit: Boolean = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty(),
    val cpuCores: Int = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
    val totalRamMb: Long = 0L,
    val availRamMb: Long = 0L,
    val isLowRamDevice: Boolean = false,
    val mediaPerformanceClass: Int = 0,
    val hasVulkan: Boolean = false,
    val glVendor: String = "",
    val glRenderer: String = "",
    val glVersion: String = "",
    val glMajorVersion: Int = 2,
    val glMaxTextureSize: Int = 2048,
    val avcHwDecoderName: String = "",
    val avcMaxInstances: Int = 4,
    val supportsHevcHwDecode: Boolean = false,
    val supportsHevcHwEncode: Boolean = false,
    val supports10BitVideo: Boolean = false,
    val probeElapsedMs: Long = 0L,
)

internal data class GovernorBudgets(
    val tier: DeviceTier,
    val frameCacheBytes: Int,
    val imageCacheBytes: Int,
    val retrieverCacheCount: Int,
    val maxPreviewDecoders: Int,
    val maxPreviewImageDim: Int,
    val previewFpsCap: Int,
    val proxy: ProxyProfile,
    val preferPreRenderHeavyLayers: Boolean,
)

/**
 * Automatic hardware capability detector and real-time frame-time / thermal / memory governor.
 * Dynamically adapts cache sizes, preview scaling, decoder concurrency, proxy resolution, and
 * heavy-layer fallback without exposing manual Lite/Pro toggles to the user.
 */
internal object AutoAdaptiveGovernor {
    private val lock = Any()

    @Volatile private var initialized = false
    @Volatile private var fingerprint = DeviceFingerprint()
    @Volatile private var currentBudgets = computeBudgets(DeviceFingerprint())

    // Dynamic frame-time governor state
    @Volatile private var dynamicRenderScale = 1.0f
    @Volatile private var thermalScaleCap = 1.0f
    @Volatile private var deferSecondaryShaders = false
    @Volatile private var runtimePreRenderFallback = false
    @Volatile private var thermalPauseWorkers = false
    @Volatile private var criticalMemoryPressure = false
    @Volatile private var pendingGlTrim = false
    @Volatile private var currentThermalStatus = PowerManager.THERMAL_STATUS_NONE

    private var consecutiveSlowFrames = 0
    private var consecutiveFastFrames = 0
    private var warmupFramesRemaining = 4
    private var lastScaleLogMs = 0L
    private var lastFrameSamples = 0
    private var lastAvgFrameMs = 0L

    private var powerManager: PowerManager? = null
    private var thermalListenerRegistered = false

    fun init(context: Context) {
        if (initialized) return
        val t0 = SystemClock.elapsedRealtimeNanos()
        val appCtx = context.applicationContext ?: context

        val memInfo = ActivityManager.MemoryInfo()
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        runCatching { am?.getMemoryInfo(memInfo) }
        val totalRamMb = (memInfo.totalMem / (1024L * 1024L)).coerceAtLeast(0L)
        val availRamMb = (memInfo.availMem / (1024L * 1024L)).coerceAtLeast(0L)
        val isLowRam = runCatching { am?.isLowRamDevice ?: false }.getOrDefault(false)

        val perfClass = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Build.VERSION.MEDIA_PERFORMANCE_CLASS
        } else {
            0
        }

        val hasVulkan = runCatching {
            appCtx.packageManager.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL)
        }.getOrDefault(false)

        val codecProbe = probeHardwareCodecs()

        val elapsedMs = ((SystemClock.elapsedRealtimeNanos() - t0) / 1_000_000L).coerceAtLeast(0L)
        val fp = synchronized(lock) {
            fingerprint.copy(
                is64Bit = Build.SUPPORTED_64_BIT_ABIS.isNotEmpty(),
                cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
                totalRamMb = totalRamMb,
                availRamMb = availRamMb,
                isLowRamDevice = isLowRam,
                mediaPerformanceClass = perfClass,
                hasVulkan = hasVulkan,
                avcHwDecoderName = codecProbe.avcHwDecoderName,
                avcMaxInstances = codecProbe.avcMaxInstances,
                supportsHevcHwDecode = codecProbe.supportsHevcHwDecode,
                supportsHevcHwEncode = codecProbe.supportsHevcHwEncode,
                supports10BitVideo = codecProbe.supports10BitVideo,
                probeElapsedMs = elapsedMs,
            )
        }
        val budgets = computeBudgets(fp)
        synchronized(lock) {
            fingerprint = fp
            currentBudgets = budgets
            initialized = true
        }

        registerThermalListener(appCtx)
        MediaCaches.applyBudgets(budgets)
        PerfLog.i(
            "Governor",
            "startup tier=${budgets.tier} 64bit=${fp.is64Bit} ram=${fp.totalRamMb}MB " +
                "avcDec=${fp.avcHwDecoderName.ifEmpty { "default" }}(max=${fp.avcMaxInstances}) " +
                "hevc(dec=${fp.supportsHevcHwDecode},enc=${fp.supportsHevcHwEncode},10bit=${fp.supports10BitVideo}) " +
                "proxy=${budgets.proxy.targetShortSide}p maxDec=${budgets.maxPreviewDecoders} " +
                "cache=${budgets.frameCacheBytes / (1024 * 1024)}MB+${budgets.imageCacheBytes / (1024 * 1024)}MB (${elapsedMs}ms)",
        )
    }

    fun updateGpuInfo(vendor: String?, renderer: String?, version: String?, maxTextureSize: Int) {
        val cleanVendor = vendor.orEmpty().trim()
        val cleanRenderer = renderer.orEmpty().trim()
        val cleanVersion = version.orEmpty().trim()
        val major = parseGlMajorVersion(cleanVersion)

        val previousTier: DeviceTier
        val updatedBudgets: GovernorBudgets
        val updatedFp: DeviceFingerprint
        synchronized(lock) {
            previousTier = currentBudgets.tier
            updatedFp = fingerprint.copy(
                glVendor = cleanVendor,
                glRenderer = cleanRenderer,
                glVersion = cleanVersion,
                glMajorVersion = major,
                glMaxTextureSize = maxTextureSize.coerceAtLeast(1024),
            )
            updatedBudgets = computeBudgets(updatedFp)
            fingerprint = updatedFp
            currentBudgets = updatedBudgets
            warmupFramesRemaining = 4
        }

        if (previousTier != updatedBudgets.tier) {
            MediaCaches.applyBudgets(updatedBudgets)
            PerfLog.i(
                "Governor",
                "GPU refined tier $previousTier -> ${updatedBudgets.tier} " +
                    "(renderer='$cleanRenderer' gl=$major maxTex=${updatedFp.glMaxTextureSize} " +
                    "proxy=${updatedBudgets.proxy.targetShortSide}p maxDec=${updatedBudgets.maxPreviewDecoders})",
            )
        } else {
            PerfLog.i(
                "Governor",
                "GPU verified tier=${updatedBudgets.tier} (renderer='$cleanRenderer' gl=$major maxTex=${updatedFp.glMaxTextureSize})",
            )
        }
    }

    fun budgets(): GovernorBudgets = currentBudgets

    fun fingerprint(): DeviceFingerprint = fingerprint

    fun effectivePreviewRenderScale(motion: Motion): Float {
        if (motion == Motion.STILL) {
            // Keep resting still frames sharp while honoring severe thermal limits
            return if (currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) 0.75f else 1.0f
        }
        return min(dynamicRenderScale, thermalScaleCap).coerceIn(0.65f, 1.0f)
    }

    fun shouldDeferSecondaryShaders(motion: Motion): Boolean {
        if (motion != Motion.SCRUBBING) return false
        return deferSecondaryShaders || currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
    }

    fun shouldPauseBackgroundWorkers(): Boolean =
        thermalPauseWorkers || criticalMemoryPressure

    fun shouldPreRenderHeavyLayers(): Boolean =
        currentBudgets.preferPreRenderHeavyLayers ||
            runtimePreRenderFallback ||
            currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE

    fun consumePendingGlTrim(): Boolean {
        if (!pendingGlTrim) return false
        synchronized(lock) {
            if (!pendingGlTrim) return false
            pendingGlTrim = false
            return true
        }
    }

    fun recordFrameTime(elapsedMs: Long, motion: Motion, activeLayerCount: Int) {
        if (motion == Motion.STILL) {
            consecutiveSlowFrames = 0
            return
        }
        val now = SystemClock.uptimeMillis()
        synchronized(lock) {
            if (warmupFramesRemaining > 0) {
                warmupFramesRemaining--
                return
            }
            lastFrameSamples++
            lastAvgFrameMs = if (lastFrameSamples == 1) elapsedMs else (lastAvgFrameMs * 3 + elapsedMs) / 4

            val congested = activeLayerCount >= 5 && currentBudgets.tier == DeviceTier.CONSTRAINED
            if (elapsedMs > 38L || congested) {
                consecutiveSlowFrames++
                consecutiveFastFrames = 0
                if (consecutiveSlowFrames >= 4) {
                    val prevScale = dynamicRenderScale
                    val nextScale = when {
                        dynamicRenderScale > 0.90f -> 0.80f
                        dynamicRenderScale > 0.70f -> 0.67f
                        else -> 0.67f
                    }
                    dynamicRenderScale = nextScale
                    deferSecondaryShaders = true
                    runtimePreRenderFallback = true
                    consecutiveSlowFrames = 0
                    if (nextScale != prevScale && now - lastScaleLogMs > 3000L) {
                        lastScaleLogMs = now
                        PerfLog.i(
                            "Governor",
                            "frame time ${elapsedMs}ms (>38ms) layers=$activeLayerCount -> previewScale=$nextScale deferScrubShaders=true",
                        )
                    }
                }
            } else if (elapsedMs < 22L) {
                consecutiveSlowFrames = 0
                consecutiveFastFrames++
                if (consecutiveFastFrames >= 18 && currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE) {
                    val prevScale = dynamicRenderScale
                    val nextScale = when {
                        dynamicRenderScale < 0.75f -> 0.80f
                        dynamicRenderScale < 0.98f -> 1.0f
                        else -> 1.0f
                    }
                    dynamicRenderScale = nextScale
                    if (nextScale >= 0.99f) {
                        deferSecondaryShaders = false
                        if (currentBudgets.tier != DeviceTier.CONSTRAINED) {
                            runtimePreRenderFallback = false
                        }
                    }
                    consecutiveFastFrames = 0
                    if (nextScale != prevScale && now - lastScaleLogMs > 3000L) {
                        lastScaleLogMs = now
                        PerfLog.i(
                            "Governor",
                            "frame time steady <22ms -> restored previewScale=$nextScale",
                        )
                    }
                }
            } else {
                consecutiveSlowFrames = (consecutiveSlowFrames - 1).coerceAtLeast(0)
            }
        }
    }

    fun onTrimMemory(level: Int) {
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> {
                criticalMemoryPressure = level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
                pendingGlTrim = true
                MediaCaches.trimAll()
                PerfLog.i("Governor", "onTrimMemory($level) -> evicted caches")
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> {
                criticalMemoryPressure = true
                pendingGlTrim = true
                MediaCaches.trimAll()
                PerfLog.w("Governor", "onTrimMemory(RUNNING_CRITICAL) -> full cache eviction")
            }
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
                level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> {
                criticalMemoryPressure = false
                pendingGlTrim = level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
                MediaCaches.trimToHalf()
                PerfLog.i("Governor", "onTrimMemory($level) -> trimmed caches 50%")
            }
        }
    }

    fun refreshThermalStatus() {
        val pm = powerManager ?: return
        val status = runCatching { pm.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        if (status != currentThermalStatus) {
            applyThermalStatus(status)
        }
    }

    fun diagnosticSummary(): String {
        val fp = fingerprint
        val b = currentBudgets
        return buildString {
            append("Governor: tier=${b.tier} 64bit=${fp.is64Bit} cores=${fp.cpuCores} perfClass=${fp.mediaPerformanceClass} vulkan=${fp.hasVulkan}\n")
            append("GovernorBudgets: proxy=${b.proxy.targetShortSide}p@${b.proxy.targetFps}fps maxDec=${b.maxPreviewDecoders} imgDim=${b.maxPreviewImageDim} fpsCap=${b.previewFpsCap} cache=${b.frameCacheBytes / (1024 * 1024)}MB/${b.imageCacheBytes / (1024 * 1024)}MB\n")
            append("GovernorRuntime: scale=${String.format(java.util.Locale.US, "%.2f", min(dynamicRenderScale, thermalScaleCap))} thermal=${thermalLabel(currentThermalStatus)} deferScrub=$deferSecondaryShaders preRenderHeavy=${shouldPreRenderHeavyLayers()} pauseBg=${shouldPauseBackgroundWorkers()} avgFrame=${lastAvgFrameMs}ms")
        }
    }

    private fun registerThermalListener(context: Context) {
        if (thermalListenerRegistered) return
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        powerManager = pm
        val initial = runCatching { pm.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        applyThermalStatus(initial)
        runCatching {
            pm.addThermalStatusListener { status ->
                applyThermalStatus(status)
            }
            thermalListenerRegistered = true
        }
    }

    private fun applyThermalStatus(status: Int) {
        val prev = currentThermalStatus
        currentThermalStatus = status
        when {
            status >= PowerManager.THERMAL_STATUS_SEVERE -> {
                thermalPauseWorkers = true
                thermalScaleCap = 0.67f
                deferSecondaryShaders = true
                runtimePreRenderFallback = true
                pendingGlTrim = true
                MediaCaches.trimToHalf()
                if (prev != status) {
                    PerfLog.w("Governor", "thermal=${thermalLabel(status)} -> paused background workers, capped previewScale=0.67")
                }
            }
            status == PowerManager.THERMAL_STATUS_MODERATE -> {
                thermalPauseWorkers = false
                thermalScaleCap = 0.85f
                if (prev != status) {
                    MediaCaches.trimToHalf()
                    PerfLog.i("Governor", "thermal=MODERATE -> capped previewScale=0.85, trimmed 50% caches")
                }
            }
            else -> {
                thermalPauseWorkers = false
                thermalScaleCap = 1.0f
                criticalMemoryPressure = false
                if (prev >= PowerManager.THERMAL_STATUS_MODERATE) {
                    PerfLog.i("Governor", "thermal cooled (${thermalLabel(status)}) -> restored full limits")
                }
            }
        }
    }

    private fun thermalLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "NONE"
        PowerManager.THERMAL_STATUS_LIGHT -> "LIGHT"
        PowerManager.THERMAL_STATUS_MODERATE -> "MODERATE"
        PowerManager.THERMAL_STATUS_SEVERE -> "SEVERE"
        PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
        else -> "STATUS($status)"
    }

    private fun computeBudgets(fp: DeviceFingerprint): GovernorBudgets {
        val gpuLower = fp.glRenderer.lowercase()
        val isEntryGpu = gpuLower.contains("ge8320") ||
            gpuLower.contains("ge8300") ||
            gpuLower.contains("ge8100") ||
            gpuLower.contains("mali-4") ||
            gpuLower.contains("mali-t7") ||
            gpuLower.contains("mali-t8") ||
            gpuLower.contains("mali-g51") ||
            gpuLower.contains("mali-g52") ||
            gpuLower.contains("adreno (tm) 3") ||
            gpuLower.contains("adreno (tm) 4") ||
            gpuLower.contains("adreno (tm) 50")

        val isHighGpu = gpuLower.contains("adreno (tm) 6") ||
            gpuLower.contains("adreno (tm) 7") ||
            gpuLower.contains("adreno (tm) 8") ||
            gpuLower.contains("immortalis") ||
            gpuLower.contains("mali-g7") ||
            gpuLower.contains("mali-g61") ||
            gpuLower.contains("mali-g71") ||
            gpuLower.contains("xclipse")

        val tier = when {
            fp.isLowRamDevice -> DeviceTier.CONSTRAINED
            !fp.is64Bit -> DeviceTier.CONSTRAINED
            fp.totalRamMb in 1L..3200L -> DeviceTier.CONSTRAINED
            isEntryGpu -> DeviceTier.CONSTRAINED
            fp.avcMaxInstances <= 3 -> DeviceTier.CONSTRAINED
            fp.is64Bit &&
                (fp.totalRamMb >= 6000L || fp.mediaPerformanceClass >= 31) &&
                (isHighGpu || fp.glMajorVersion >= 3 && fp.hasVulkan && fp.avcMaxInstances >= 8) -> DeviceTier.HIGH
            else -> DeviceTier.BALANCED
        }

        return when (tier) {
            DeviceTier.CONSTRAINED -> GovernorBudgets(
                tier = DeviceTier.CONSTRAINED,
                frameCacheBytes = 24 * 1024 * 1024,
                imageCacheBytes = 16 * 1024 * 1024,
                retrieverCacheCount = 4,
                maxPreviewDecoders = fp.avcMaxInstances.coerceIn(2, 3),
                maxPreviewImageDim = 720.coerceAtMost(fp.glMaxTextureSize),
                previewFpsCap = 30,
                proxy = ProxyProfile(
                    targetShortSide = 480,
                    targetLongSide = 854,
                    targetFps = 30,
                    bitrateBps = 2_000_000,
                    heavyFpsThreshold = 45,
                ),
                preferPreRenderHeavyLayers = true,
            )
            DeviceTier.BALANCED -> GovernorBudgets(
                tier = DeviceTier.BALANCED,
                frameCacheBytes = 48 * 1024 * 1024,
                imageCacheBytes = 32 * 1024 * 1024,
                retrieverCacheCount = 6,
                maxPreviewDecoders = fp.avcMaxInstances.coerceIn(3, 4),
                maxPreviewImageDim = 1080.coerceAtMost(fp.glMaxTextureSize),
                previewFpsCap = if (fp.mediaPerformanceClass >= 31) 60 else 30,
                proxy = ProxyProfile(
                    targetShortSide = 540,
                    targetLongSide = 960,
                    targetFps = 30,
                    bitrateBps = 2_800_000,
                    heavyFpsThreshold = 50,
                ),
                preferPreRenderHeavyLayers = false,
            )
            DeviceTier.HIGH -> GovernorBudgets(
                tier = DeviceTier.HIGH,
                frameCacheBytes = 80 * 1024 * 1024,
                imageCacheBytes = 48 * 1024 * 1024,
                retrieverCacheCount = 8,
                maxPreviewDecoders = fp.avcMaxInstances.coerceIn(4, 5),
                maxPreviewImageDim = 1440.coerceAtMost(fp.glMaxTextureSize),
                previewFpsCap = 60,
                proxy = ProxyProfile(
                    targetShortSide = 720,
                    targetLongSide = 1280,
                    targetFps = 30,
                    bitrateBps = 4_500_000,
                    heavyFpsThreshold = 55,
                ),
                preferPreRenderHeavyLayers = false,
            )
        }
    }

    private fun parseGlMajorVersion(version: String): Int {
        val m = Regex("OpenGL\\s+ES\\s+(\\d+)").find(version)
        return m?.groupValues?.getOrNull(1)?.toIntOrNull()?.coerceIn(2, 4) ?: 2
    }

    private data class CodecProbeResult(
        val avcHwDecoderName: String,
        val avcMaxInstances: Int,
        val supportsHevcHwDecode: Boolean,
        val supportsHevcHwEncode: Boolean,
        val supports10BitVideo: Boolean,
    )

    private fun probeHardwareCodecs(): CodecProbeResult {
        var avcName = ""
        var avcMax = 4
        var hevcDec = false
        var hevcEnc = false
        var tenBit = false

        runCatching {
            val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            for (info in list) {
                val isSw = info.isSoftwareOnly ||
                    info.name.startsWith("OMX.google.", ignoreCase = true) ||
                    info.name.startsWith("c2.android.", ignoreCase = true)
                if (isSw) continue

                for (type in info.supportedTypes) {
                    when {
                        !info.isEncoder && type.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true) -> {
                            if (avcName.isEmpty()) {
                                avcName = info.name
                                val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull()
                                val maxInst = caps?.maxSupportedInstances ?: 4
                                avcMax = maxInst.coerceIn(2, 16)
                            }
                        }
                        type.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true) -> {
                            if (info.isEncoder) {
                                hevcEnc = true
                            } else {
                                hevcDec = true
                                val caps = runCatching { info.getCapabilitiesForType(type) }.getOrNull()
                                val profiles = caps?.profileLevels
                                if (profiles != null) {
                                    for (pl in profiles) {
                                        if (pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10 ||
                                            pl.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10HDR10Plus
                                        ) {
                                            tenBit = true
                                            break
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return CodecProbeResult(
            avcHwDecoderName = avcName,
            avcMaxInstances = avcMax,
            supportsHevcHwDecode = hevcDec,
            supportsHevcHwEncode = hevcEnc,
            supports10BitVideo = tenBit,
        )
    }
}
