package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.LruCache
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.pose.Pose
import com.google.mlkit.vision.pose.PoseDetection
import com.google.mlkit.vision.pose.PoseDetector
import com.google.mlkit.vision.pose.PoseLandmark
import com.google.mlkit.vision.pose.defaults.PoseDetectorOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class PoseBoneSegment(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
)

internal data class DetectedSubject(
    val bbox: RectF?,
    val poseBones: List<PoseBoneSegment>,
    val faceBounds: List<RectF>,
) {
    fun toJson(atSec: Double): JSONObject {
        val obj = JSONObject().put("at", atSec)
        if (bbox != null) {
            obj.put(
                "bbox",
                JSONArray()
                    .put(bbox.left.toDouble())
                    .put(bbox.top.toDouble())
                    .put(bbox.right.toDouble())
                    .put(bbox.bottom.toDouble()),
            )
        }
        if (poseBones.isNotEmpty()) {
            val bonesArr = JSONArray()
            poseBones.forEach { b ->
                bonesArr.put(
                    JSONArray()
                        .put(b.x1.toDouble())
                        .put(b.y1.toDouble())
                        .put(b.x2.toDouble())
                        .put(b.y2.toDouble()),
                )
            }
            obj.put("bones", bonesArr)
        }
        if (faceBounds.isNotEmpty()) {
            val facesArr = JSONArray()
            faceBounds.forEach { f ->
                facesArr.put(
                    JSONArray()
                        .put(f.left.toDouble())
                        .put(f.top.toDouble())
                        .put(f.right.toDouble())
                        .put(f.bottom.toDouble()),
                )
            }
            obj.put("faces", facesArr)
        }
        return obj
    }

    companion object {
        fun fromJson(obj: JSONObject?): DetectedSubject? {
            if (obj == null) return null
            val bArr = obj.optJSONArray("bbox")
            val bbox = if (bArr != null && bArr.length() >= 4) {
                RectF(
                    bArr.optDouble(0, 0.25).toFloat(),
                    bArr.optDouble(1, 0.12).toFloat(),
                    bArr.optDouble(2, 0.75).toFloat(),
                    bArr.optDouble(3, 0.92).toFloat(),
                )
            } else null
            val bones = ArrayList<PoseBoneSegment>()
            val bonesArr = obj.optJSONArray("bones")
            if (bonesArr != null) {
                for (i in 0 until bonesArr.length()) {
                    val b = bonesArr.optJSONArray(i) ?: continue
                    if (b.length() >= 4) {
                        bones.add(
                            PoseBoneSegment(
                                b.optDouble(0).toFloat(),
                                b.optDouble(1).toFloat(),
                                b.optDouble(2).toFloat(),
                                b.optDouble(3).toFloat(),
                            ),
                        )
                    }
                }
            }
            val faces = ArrayList<RectF>()
            val facesArr = obj.optJSONArray("faces")
            if (facesArr != null) {
                for (i in 0 until facesArr.length()) {
                    val f = facesArr.optJSONArray(i) ?: continue
                    if (f.length() >= 4) {
                        faces.add(
                            RectF(
                                f.optDouble(0).toFloat(),
                                f.optDouble(1).toFloat(),
                                f.optDouble(2).toFloat(),
                                f.optDouble(3).toFloat(),
                            ),
                        )
                    }
                }
            }
            return DetectedSubject(bbox, bones, faces)
        }
    }
}

/**
 * On-device ML Kit Pose & Face detection coordinator plus fast motion-vector fallback for
 * Retouch, Body Effects, and Motion Blur when native Rust vision exports are absent.
 */
internal object PoseFaceEngine {
    private const val TAG = "PoseFace"

    private val subjectCache = LruCache<String, DetectedSubject>(28)
    private val pendingKeys = HashSet<String>()
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "CapCraftMlKit").apply { isDaemon = true }
    }

    private val poseDetector: PoseDetector by lazy {
        val opts = PoseDetectorOptions.Builder()
            .setDetectorMode(PoseDetectorOptions.SINGLE_IMAGE_MODE)
            .build()
        PoseDetection.getClient(opts)
    }

    private val faceDetector: FaceDetector by lazy {
        val opts = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_NONE)
            .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_NONE)
            .build()
        FaceDetection.getClient(opts)
    }

    fun trimCaches(evictAll: Boolean) {
        if (evictAll) {
            subjectCache.evictAll()
        } else {
            subjectCache.trimToSize(8)
        }
    }

    fun cacheKey(path: String, atUs: Long): String {
        val bucketMs = (atUs.coerceAtLeast(0L) / 250_000L) * 250L
        return "$path#$bucketMs"
    }

    fun detectBlocking(bitmap: Bitmap, cacheKey: String? = null, timeoutMs: Long = 1800L): DetectedSubject {
        cacheKey?.let { key ->
            subjectCache.get(key)?.let { return it }
        }
        val maxEdge = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 288
            DeviceTier.BALANCED -> 384
            DeviceTier.HIGH -> 480
        }
        val side = max(bitmap.width, bitmap.height).coerceAtLeast(1)
        val scaled = if (side > maxEdge) {
            val scale = maxEdge.toFloat() / side
            Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).roundToInt().coerceAtLeast(32),
                (bitmap.height * scale).roundToInt().coerceAtLeast(32),
                true,
            )
        } else {
            bitmap
        }
        return try {
            val input = InputImage.fromBitmap(scaled, 0)
            val w = scaled.width.toFloat().coerceAtLeast(1f)
            val h = scaled.height.toFloat().coerceAtLeast(1f)

            val poseTask = poseDetector.process(input)
            val faceTask = faceDetector.process(input)
            val pose = runCatching { Tasks.await(poseTask, timeoutMs, TimeUnit.MILLISECONDS) }.getOrNull()
            val faces = runCatching { Tasks.await(faceTask, timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(emptyList())

            val faceRects = faces.mapNotNull { face ->
                val b = face.boundingBox
                val r = RectF(
                    (b.left / w).coerceIn(0f, 1f),
                    (b.top / h).coerceIn(0f, 1f),
                    (b.right / w).coerceIn(0f, 1f),
                    (b.bottom / h).coerceIn(0f, 1f),
                )
                if (r.width() > 0.02f && r.height() > 0.02f) r else null
            }
            val (poseBox, bones) = extractPoseGeometry(pose, w, h)
            val mergedBox = mergeBoxes(poseBox, faceRects.firstOrNull())
            val result = DetectedSubject(mergedBox, bones, faceRects)
            if (cacheKey != null) subjectCache.put(cacheKey, result)
            result
        } catch (t: Throwable) {
            PerfLog.w(TAG, "ML Kit detect failed: ${t.message}")
            DetectedSubject(null, emptyList(), emptyList())
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    /**
     * Returns cached ML Kit subject info immediately, or triggers asynchronous detection for future
     * preview frames; runs synchronously when [blocking] is true (export / offline pass).
     */
    fun getOrDetect(
        sourcePath: String,
        atUs: Long,
        bmp: Bitmap?,
        blocking: Boolean,
    ): DetectedSubject? {
        if (sourcePath.isEmpty()) return null
        val key = cacheKey(sourcePath, atUs)
        subjectCache.get(key)?.let { return it }
        if (blocking) {
            val frame = bmp ?: MediaProbe.decodeVideoFrame(sourcePath, atUs, 384) ?: return null
            val res = detectBlocking(frame, key)
            if (bmp == null && !frame.isRecycled) frame.recycle()
            return res
        }
        val shouldDispatch = synchronized(pendingKeys) {
            if (pendingKeys.size > 6 || !pendingKeys.add(key)) false else true
        }
        if (shouldDispatch) {
            val copy = bmp?.let {
                runCatching {
                    val s = min(1f, 320f / max(it.width, it.height).coerceAtLeast(1))
                    Bitmap.createScaledBitmap(
                        it,
                        (it.width * s).roundToInt().coerceAtLeast(32),
                        (it.height * s).roundToInt().coerceAtLeast(32),
                        true,
                    )
                }.getOrNull()
            }
            bgExecutor.execute {
                try {
                    val frame = copy ?: MediaProbe.decodeVideoFrame(sourcePath, atUs, 320)
                    if (frame != null) {
                        detectBlocking(frame, key, timeoutMs = 1500L)
                        if (!frame.isRecycled) frame.recycle()
                    }
                } finally {
                    synchronized(pendingKeys) { pendingKeys.remove(key) }
                }
            }
        }
        return null
    }

    private val BONE_PAIRS = listOf(
        PoseLandmark.LEFT_SHOULDER to PoseLandmark.RIGHT_SHOULDER,
        PoseLandmark.LEFT_SHOULDER to PoseLandmark.LEFT_ELBOW,
        PoseLandmark.LEFT_ELBOW to PoseLandmark.LEFT_WRIST,
        PoseLandmark.RIGHT_SHOULDER to PoseLandmark.RIGHT_ELBOW,
        PoseLandmark.RIGHT_ELBOW to PoseLandmark.RIGHT_WRIST,
        PoseLandmark.LEFT_SHOULDER to PoseLandmark.LEFT_HIP,
        PoseLandmark.RIGHT_SHOULDER to PoseLandmark.RIGHT_HIP,
        PoseLandmark.LEFT_HIP to PoseLandmark.RIGHT_HIP,
        PoseLandmark.LEFT_HIP to PoseLandmark.LEFT_KNEE,
        PoseLandmark.LEFT_KNEE to PoseLandmark.LEFT_ANKLE,
        PoseLandmark.RIGHT_HIP to PoseLandmark.RIGHT_KNEE,
        PoseLandmark.RIGHT_KNEE to PoseLandmark.RIGHT_ANKLE,
        PoseLandmark.NOSE to PoseLandmark.LEFT_EYE_INNER,
        PoseLandmark.NOSE to PoseLandmark.RIGHT_EYE_INNER,
    )

    private fun extractPoseGeometry(pose: Pose?, w: Float, h: Float): Pair<RectF?, List<PoseBoneSegment>> {
        if (pose == null) return null to emptyList()
        val lms = pose.allPoseLandmarks
        if (lms.isEmpty()) return null to emptyList()
        var minX = 1f
        var minY = 1f
        var maxX = 0f
        var maxY = 0f
        var confident = 0
        for (lm in lms) {
            if (lm.inFrameLikelihood < 0.35f) continue
            val nx = (lm.position.x / w).coerceIn(0f, 1f)
            val ny = (lm.position.y / h).coerceIn(0f, 1f)
            minX = min(minX, nx)
            minY = min(minY, ny)
            maxX = max(maxX, nx)
            maxY = max(maxY, ny)
            confident++
        }
        val box = if (confident >= 3 && maxX > minX && maxY > minY) {
            RectF(
                (minX - 0.08f).coerceIn(0f, 1f),
                (minY - 0.08f).coerceIn(0f, 1f),
                (maxX + 0.08f).coerceIn(0f, 1f),
                (maxY + 0.06f).coerceIn(0f, 1f),
            )
        } else null

        val bones = ArrayList<PoseBoneSegment>()
        for ((aType, bType) in BONE_PAIRS) {
            val a = pose.getPoseLandmark(aType) ?: continue
            val b = pose.getPoseLandmark(bType) ?: continue
            if (a.inFrameLikelihood < 0.45f || b.inFrameLikelihood < 0.45f) continue
            bones.add(
                PoseBoneSegment(
                    (a.position.x / w).coerceIn(0f, 1f),
                    (a.position.y / h).coerceIn(0f, 1f),
                    (b.position.x / w).coerceIn(0f, 1f),
                    (b.position.y / h).coerceIn(0f, 1f),
                ),
            )
        }
        return box to bones
    }

    private fun mergeBoxes(poseBox: RectF?, faceBox: RectF?): RectF? {
        if (poseBox == null && faceBox == null) return null
        if (poseBox != null && faceBox == null) return poseBox
        if (poseBox == null && faceBox != null) {
            return RectF(
                (faceBox.left - faceBox.width() * 0.7f).coerceIn(0f, 1f),
                (faceBox.top - faceBox.height() * 0.25f).coerceIn(0f, 1f),
                (faceBox.right + faceBox.width() * 0.7f).coerceIn(0f, 1f),
                min(1f, faceBox.bottom + faceBox.height() * 2.4f),
            )
        }
        return RectF(
            min(poseBox!!.left, faceBox!!.left),
            min(poseBox.top, faceBox.top),
            max(poseBox.right, faceBox.right),
            max(poseBox.bottom, faceBox.bottom),
        )
    }

    /**
     * Synthesizes a grayscale subject mask PNG from ML Kit pose bones & face bounds (used when
     * `vision.cutout.selfie` is absent on x86_64/fallback devices, or blended alongside Rust cutout).
     */
    fun synthesizeSubjectMaskPng(subject: DetectedSubject, width: Int = 256, height: Int = 256): ByteArray? {
        val box = subject.bbox
        if (box == null && subject.poseBones.isEmpty() && subject.faceBounds.isEmpty()) return null
        val w = width.coerceIn(64, 512)
        val h = height.coerceIn(64, 512)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.BLACK)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL_AND_STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        if (subject.poseBones.isNotEmpty()) {
            paint.strokeWidth = max(w, h) * 0.095f
            val path = Path()
            for (b in subject.poseBones) {
                path.moveTo(b.x1 * w, b.y1 * h)
                path.lineTo(b.x2 * w, b.y2 * h)
            }
            canvas.drawPath(path, paint)
            // Torso fill if shoulder & hip coordinates exist
            if (box != null) {
                paint.style = Paint.Style.FILL
                val torso = RectF(
                    (box.left + box.width() * 0.18f) * w,
                    (box.top + box.height() * 0.16f) * h,
                    (box.right - box.width() * 0.18f) * w,
                    (box.top + box.height() * 0.78f) * h,
                )
                canvas.drawRoundRect(torso, torso.width() * 0.35f, torso.width() * 0.35f, paint)
            }
        }
        paint.style = Paint.Style.FILL
        subject.faceBounds.forEach { f ->
            val oval = RectF(
                (f.left - f.width() * 0.12f) * w,
                (f.top - f.height() * 0.18f) * h,
                (f.right + f.width() * 0.12f) * w,
                (f.bottom + f.height() * 0.10f) * h,
            )
            canvas.drawOval(oval, paint)
        }
        if (subject.poseBones.isEmpty() && subject.faceBounds.isEmpty() && box != null) {
            canvas.drawRoundRect(
                RectF(box.left * w, box.top * h, box.right * w, box.bottom * h),
                w * 0.12f,
                h * 0.12f,
                paint,
            )
        }
        return ByteArrayOutputStream().use { out ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
            bmp.recycle()
            out.toByteArray()
        }
    }

    /**
     * Generates per-frame body masks & pose skeletons into [projectPath]/body_masks for a clip
     * so Body Effects separate foreground subject from background in both preview & export.
     */
    fun generateBodyAnalysis(
        projectPath: String,
        clip: JSONObject,
        media: JSONObject,
        onProgress: (Float) -> Unit,
        isCancelled: () -> Boolean,
    ): JSONObject? {
        val clipId = clip.optString("id").ifEmpty { return null }
        val mediaPath = media.optString("path").ifEmpty { return null }
        val kind = clip.optString("kind")
        val dur = clip.optDouble("duration", 1.0).coerceAtLeast(0.05)
        val srcStart = clip.optDouble("sourceStart", 0.0).coerceAtLeast(0.0)
        val speed = clip.optDouble("speed", 1.0).coerceAtLeast(0.1)

        val dir = File(projectPath, "body_masks").apply { mkdirs() }
        val hasRustCutout = NativeRustBridge.hasCapability("vision.cutout.selfie")
        val dim = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 288
            DeviceTier.BALANCED -> 384
            DeviceTier.HIGH -> 480
        }

        if (kind == "image") {
            onProgress(0.25f)
            val bmp = MediaProbe.decodeImage(mediaPath, dim) ?: return null
            if (isCancelled()) return null
            val subject = detectBlocking(bmp, cacheKey(mediaPath, 0L))
            val png = if (hasRustCutout) {
                NativeRustBridge.computeSelfieCutoutPng(bmp) ?: synthesizeSubjectMaskPng(subject)
            } else {
                synthesizeSubjectMaskPng(subject)
            }
            if (!bmp.isRecycled) bmp.recycle()
            val maskFile = if (png != null) {
                File(dir, "${clipId}_body.png").apply { writeBytes(png) }
            } else null
            onProgress(0.95f)
            return JSONObject().apply {
                maskFile?.let { put("maskPath", it.absolutePath) }
                put("poseFrames", JSONArray().put(subject.toJson(0.0)))
            }
        }

        val sampleCount = when (AutoAdaptiveGovernor.budgets().tier) {
            DeviceTier.CONSTRAINED -> 4
            DeviceTier.BALANCED -> 6
            DeviceTier.HIGH -> 8
        }
        val maskFrames = JSONArray()
        val poseFrames = JSONArray()
        var firstMaskPath = ""

        for (i in 0 until sampleCount) {
            if (isCancelled()) return null
            val frac = if (sampleCount == 1) 0.5 else i.toDouble() / (sampleCount - 1)
            val localSec = dur * frac
            val atUs = micros((srcStart + localSec * speed).coerceAtLeast(0.0))
            val bmp = MediaProbe.decodeVideoFrame(mediaPath, atUs, dim) ?: continue
            val subject = detectBlocking(bmp, cacheKey(mediaPath, atUs))
            poseFrames.put(subject.toJson(localSec))

            val png = if (hasRustCutout) {
                NativeRustBridge.computeSelfieCutoutPng(bmp) ?: synthesizeSubjectMaskPng(subject)
            } else {
                synthesizeSubjectMaskPng(subject)
            }
            if (!bmp.isRecycled) bmp.recycle()
            if (png != null) {
                val maskFile = File(dir, "${clipId}_body_$i.png")
                maskFile.writeBytes(png)
                if (firstMaskPath.isEmpty()) firstMaskPath = maskFile.absolutePath
                maskFrames.put(
                    JSONObject()
                        .put("at", localSec)
                        .put("maskPath", maskFile.absolutePath),
                )
            }
            onProgress(0.15f + 0.8f * ((i + 1).toFloat() / sampleCount))
        }

        return JSONObject().apply {
            if (firstMaskPath.isNotEmpty()) put("maskPath", firstMaskPath)
            if (maskFrames.length() > 0) put("maskFrames", maskFrames)
            if (poseFrames.length() > 0) put("poseFrames", poseFrames)
        }
    }

    /**
     * Pure-Kotlin global translational motion estimator (block-matching SAD on downsampled luma)
     * used as fallback when `vision.camera.motion` is unavailable. Returns normalized `(dx, dy)`.
     */
    fun estimateBlockMotion(prev: Bitmap, next: Bitmap): Pair<Double, Double> {
        val gw = 48
        val gh = 48
        val a = Bitmap.createScaledBitmap(prev, gw, gh, true)
        val b = Bitmap.createScaledBitmap(next, gw, gh, true)
        try {
            val pxA = IntArray(gw * gh)
            val pxB = IntArray(gw * gh)
            a.getPixels(pxA, 0, gw, 0, 0, gw, gh)
            b.getPixels(pxB, 0, gw, 0, 0, gw, gh)
            val lumA = IntArray(gw * gh)
            val lumB = IntArray(gw * gh)
            for (i in pxA.indices) {
                val ca = pxA[i]
                lumA[i] = (((ca ushr 16) and 0xFF) * 77 + ((ca ushr 8) and 0xFF) * 150 + (ca and 0xFF) * 29) ushr 8
                val cb = pxB[i]
                lumB[i] = (((cb ushr 16) and 0xFF) * 77 + ((cb ushr 8) and 0xFF) * 150 + (cb and 0xFF) * 29) ushr 8
            }
            val margin = 8
            var bestDx = 0
            var bestDy = 0
            var bestSad = Long.MAX_VALUE
            for (dy in -margin..margin step 2) {
                for (dx in -margin..margin step 2) {
                    var sad = 0L
                    for (y in margin until gh - margin) {
                        val rowA = y * gw
                        val rowB = (y + dy) * gw
                        for (x in margin until gw - margin) {
                            sad += abs(lumA[rowA + x] - lumB[rowB + x + dx])
                        }
                    }
                    if (sad < bestSad) {
                        bestSad = sad
                        bestDx = dx
                        bestDy = dy
                    }
                }
            }
            return (bestDx.toDouble() / gw) to (bestDy.toDouble() / gh)
        } finally {
            if (!a.isRecycled) a.recycle()
            if (!b.isRecycled) b.recycle()
        }
    }

    /** Measures mean perceived brightness `[0..1]` of a frame, sampling a central 64x64 grid. */
    fun measureMeanLuma(bitmap: Bitmap): Double {
        val sw = 48
        val sh = 48
        val scaled = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        return try {
            val px = IntArray(sw * sh)
            scaled.getPixels(px, 0, sw, 0, 0, sw, sh)
            var sum = 0.0
            for (c in px) {
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                sum += (0.2126 * r + 0.7152 * g + 0.0722 * b) / 255.0
            }
            (sum / px.size.coerceAtLeast(1)).coerceIn(0.02, 0.99)
        } finally {
            if (scaled !== bitmap && !scaled.isRecycled) scaled.recycle()
        }
    }

    /** Computes temporally smoothed exposure gains (`target / raw`) to cancel brightness flicker. */
    fun computeDeflickerGains(lumas: DoubleArray): DoubleArray {
        val n = lumas.size
        if (n == 0) return DoubleArray(0)
        val radius = 2
        val sigma = 1.4
        val gains = DoubleArray(n)
        for (i in 0 until n) {
            var smooth = 0.0
            var wSum = 0.0
            for (k in (i - radius)..(i + radius)) {
                val idx = k.coerceIn(0, n - 1)
                val d = (k - i).toDouble()
                val w = kotlin.math.exp(-(d * d) / (2.0 * sigma * sigma))
                smooth += lumas[idx] * w
                wSum += w
            }
            val avg = if (wSum > 0.0) smooth / wSum else lumas[i]
            gains[i] = (avg / lumas[i].coerceAtLeast(0.04)).coerceIn(0.76, 1.32)
        }
        return gains
    }

    fun resolveBodyMaskPath(bodyEntry: JSONObject?, localTimeSec: Double): String? {
        if (bodyEntry == null) return null
        val frames = bodyEntry.optJSONArray("maskFrames")
        if (frames != null && frames.length() > 0) {
            var bestPath: String? = null
            var bestDist = Double.MAX_VALUE
            for (i in 0 until frames.length()) {
                val f = frames.optJSONObject(i) ?: continue
                val p = f.optString("maskPath")
                if (p.isEmpty()) continue
                val d = abs(f.optDouble("at", 0.0) - localTimeSec)
                if (d < bestDist) {
                    bestDist = d
                    bestPath = p
                }
            }
            if (bestPath != null && File(bestPath).isFile) return bestPath
        }
        val single = bodyEntry.optString("maskPath")
        return single.takeIf { it.isNotEmpty() && File(it).isFile }
    }

    fun resolvePoseSubject(bodyEntry: JSONObject?, localTimeSec: Double): DetectedSubject? {
        val frames = bodyEntry?.optJSONArray("poseFrames") ?: return null
        if (frames.length() == 0) return null
        var best: JSONObject? = null
        var bestDist = Double.MAX_VALUE
        for (i in 0 until frames.length()) {
            val f = frames.optJSONObject(i) ?: continue
            val d = abs(f.optDouble("at", 0.0) - localTimeSec)
            if (d < bestDist) {
                bestDist = d
                best = f
            }
        }
        return DetectedSubject.fromJson(best)
    }

    fun angleAndMagnitude(dx: Double, dy: Double): Pair<Double, Double> {
        val mag = hypot(dx, dy)
        val deg = if (mag > 1e-5) Math.toDegrees(kotlin.math.atan2(dy, dx)) else 0.0
        return deg to mag
    }
}
