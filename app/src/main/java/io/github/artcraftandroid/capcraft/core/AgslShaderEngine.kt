package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.annotation.RequiresApi
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Android 13+ (API 33+) AGSL RuntimeShader engine for high-precision 2D effects
 * in software/export Canvas compositing (halation/bloom, chromatic aberration,
 * wave/ripple distortion, glitch/VHS, kaleidoscope/mirror, halftone dots, optical vignette).
 * Callers on API 29-32 cleanly fall back to Bitmap/Canvas and GLES2 shaders.
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal object AgslShaderEngine {
    private val shaderCache = ConcurrentHashMap<String, RuntimeShader>()

    fun trimCaches(evictAll: Boolean) {
        if (evictAll) {
            shaderCache.clear()
        }
    }

    fun supportsEffect(effectId: String): Boolean = resolveKernel(effectId.lowercase()) != null

    fun applyEffect(
        bmp: Bitmap,
        canvas: Canvas,
        effectId: String,
        params: JSONObject?,
        timeSec: Double,
    ): Boolean {
        val id = effectId.lowercase()
        val kernel = resolveKernel(id) ?: return false
        if (bmp.width < 2 || bmp.height < 2) return false
        val src = bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return false
        return try {
            val shader = shaderCache.getOrPut(kernel.first) { RuntimeShader(kernel.second) }
            shader.setInputShader(
                "uTex",
                BitmapShader(src, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP),
            )
            shader.setFloatUniform("uRes", bmp.width.toFloat(), bmp.height.toFloat())
            shader.setFloatUniform("uAmount", extractAmount(params, kernel.first))
            shader.setFloatUniform("uTime", timeSec.toFloat())
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                this.shader = shader
            }
            canvas.drawRect(0f, 0f, bmp.width.toFloat(), bmp.height.toFloat(), paint)
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (!src.isRecycled) src.recycle()
        }
    }

    private fun extractAmount(params: JSONObject?, kernelName: String): Float {
        if (params == null) return 0.7f
        val raw = when {
            params.has("strength") -> params.optDouble("strength", 70.0)
            params.has("intensity") -> params.optDouble("intensity", 70.0)
            params.has("amount") -> params.optDouble("amount", 70.0)
            params.has("mix") -> params.optDouble("mix", 70.0)
            params.has("radius") -> params.optDouble("radius", 50.0)
            else -> 70.0
        }
        val norm = (raw / 100.0).toFloat().coerceIn(0f, 1.5f)
        return if (kernelName == "vignette" && norm < 0.05f) 0.55f else norm
    }

    private fun resolveKernel(id: String): Pair<String, String>? = when {
        "glow" in id || "bloom" in id || "dream" in id || "halation" in id || "corona" in id || "soft" in id ->
            "bloom" to AGSL_BLOOM
        "chromatic" in id || "rgb" in id || "glitch" in id || "vhs" in id || "crt" in id || "analog" in id ->
            "glitch_chroma" to AGSL_GLITCH_CHROMA
        "wave" in id || "ripple" in id || "water" in id || "fisheye" in id || "lens" in id ->
            "wave_ripple" to AGSL_WAVE_RIPPLE
        "kaleid" in id || "mirror" in id ->
            "kaleidoscope" to AGSL_KALEIDOSCOPE
        "halftone" in id || "dot" in id ->
            "halftone" to AGSL_HALFTONE
        "vignette" in id ->
            "vignette" to AGSL_VIGNETTE
        else -> null
    }

    private const val AGSL_BLOOM = """
        uniform shader uTex;
        uniform float2 uRes;
        uniform float uAmount;
        uniform float uTime;

        half4 main(float2 coord) {
            half4 base = uTex.eval(coord);
            float rad = max(3.0, min(uRes.x, uRes.y) * 0.018 * clamp(uAmount, 0.1, 1.5));
            half3 glow = half3(0.0);
            glow += uTex.eval(coord + float2(-rad, 0.0)).rgb;
            glow += uTex.eval(coord + float2(rad, 0.0)).rgb;
            glow += uTex.eval(coord + float2(0.0, -rad)).rgb;
            glow += uTex.eval(coord + float2(0.0, rad)).rgb;
            glow += uTex.eval(coord + float2(-rad * 0.7, -rad * 0.7)).rgb;
            glow += uTex.eval(coord + float2(rad * 0.7, -rad * 0.7)).rgb;
            glow += uTex.eval(coord + float2(-rad * 0.7, rad * 0.7)).rgb;
            glow += uTex.eval(coord + float2(rad * 0.7, rad * 0.7)).rgb;
            glow *= 0.125;
            half luma = dot(glow, half3(0.299, 0.587, 0.114));
            half3 bloom = glow * smoothstep(half(0.28), half(0.95), luma);
            half3 mixed = 1.0 - (1.0 - base.rgb) * (1.0 - bloom * half(clamp(uAmount, 0.0, 1.4) * 0.72));
            return half4(clamp(mixed, half3(0.0), half3(1.0)), base.a);
        }
    """

    private const val AGSL_GLITCH_CHROMA = """
        uniform shader uTex;
        uniform float2 uRes;
        uniform float uAmount;
        uniform float uTime;

        half4 main(float2 coord) {
            float amt = clamp(uAmount, 0.0, 1.5);
            float band = floor(coord.y / max(6.0, uRes.y * 0.045));
            float hash = fract(sin(band * 91.37 + floor(uTime * 14.0) * 17.13) * 43758.5453);
            float jitter = (hash > 0.78) ? (hash - 0.89) * uRes.x * 0.04 * amt : 0.0;
            float shift = max(1.5, uRes.x * 0.012 * amt);
            float2 cShift = float2(coord.x + jitter, coord.y);
            half r = uTex.eval(cShift + float2(shift, 0.0)).r;
            half4 g = uTex.eval(cShift);
            half b = uTex.eval(cShift - float2(shift, 0.0)).b;
            float scan = 0.94 + 0.06 * sin(coord.y * 1.35 + uTime * 8.0);
            return half4(half3(r, g.g, b) * half(scan), g.a);
        }
    """

    private const val AGSL_WAVE_RIPPLE = """
        uniform shader uTex;
        uniform float2 uRes;
        uniform float uAmount;
        uniform float uTime;

        half4 main(float2 coord) {
            float amt = clamp(uAmount, 0.0, 1.5);
            float2 center = uRes * 0.5;
            float2 d = coord - center;
            float dist = length(d) / max(1.0, min(uRes.x, uRes.y));
            float wave = sin(dist * 26.0 - uTime * 6.5) * exp(-dist * 1.4);
            float2 dir = (length(d) > 0.001) ? (d / length(d)) : float2(0.0);
            float2 samplePos = coord + dir * wave * min(uRes.x, uRes.y) * 0.032 * amt;
            return uTex.eval(clamp(samplePos, float2(0.0), uRes - float2(1.0)));
        }
    """

    private const val AGSL_KALEIDOSCOPE = """
        uniform shader uTex;
        uniform float2 uRes;
        uniform float uAmount;
        uniform float uTime;

        half4 main(float2 coord) {
            float2 uv = (coord / uRes) - 0.5;
            float r = length(uv);
            float a = atan(uv.y, uv.x) + uTime * 0.35;
            float segs = max(4.0, floor(4.0 + clamp(uAmount, 0.0, 1.2) * 6.0));
            float sector = 6.2831853 / segs;
            float ma = mod(a, sector);
            if (ma > sector * 0.5) ma = sector - ma;
            float2 sym = float2(cos(ma), sin(ma)) * r + 0.5;
            return uTex.eval(clamp(sym * uRes, float2(0.0), uRes - float2(1.0)));
        }
    """

    private const val AGSL_HALFTONE = """
        uniform shader uTex;
        uniform float2 uRes;
        uniform float uAmount;
        uniform float uTime;

        half4 main(float2 coord) {
            half4 col = uTex.eval(coord);
            float cell = max(6.0, min(uRes.x, uRes.y) * 0.016);
            float2 center = (floor(coord / cell) + 0.5) * cell;
            half4 sampleCol = uTex.eval(center);
            float luma = float(dot(sampleCol.rgb, half3(0.299, 0.587, 0.114)));
            float dist = length(coord - center) / (cell * 0.5);
            float dotMask = 1.0 - smoothstep(luma * 0.92, luma * 0.92 + 0.14, dist);
            half3 dotted = sampleCol.rgb * half(0.35 + 0.65 * dotMask);
            half3 finalRgb = mix(col.rgb, dotted, half(clamp(uAmount, 0.0, 1.0)));
            return half4(finalRgb, col.a);
        }
    """

    private const val AGSL_VIGNETTE = """
        uniform shader uTex;
        uniform float2 uRes;
        uniform float uAmount;
        uniform float uTime;

        half4 main(float2 coord) {
            half4 col = uTex.eval(coord);
            float2 uv = (coord / uRes) - 0.5;
            float dist = length(uv) * 1.42;
            float falloff = smoothstep(0.42, 1.08, dist) * clamp(uAmount, 0.1, 1.2) * 0.85;
            return half4(col.rgb * half(max(0.05, 1.0 - falloff)), col.a);
        }
    """
}
