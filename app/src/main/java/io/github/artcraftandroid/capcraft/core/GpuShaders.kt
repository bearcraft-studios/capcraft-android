package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * OpenGL ES 3.0 / 2.0 shader programs, 3D LUT texture uploads, and multi-pass effect uniforms
 * for real-time GPU preview compositing and zero-copy hardware video export.
 */
internal object GpuShaders {
    const val EFFECT_NONE = 0
    const val EFFECT_VIGNETTE = 1
    const val EFFECT_BLUR_FAST = 2
    const val EFFECT_GLOW_FAST = 3
    const val EFFECT_PIXELATE = 4
    const val EFFECT_TINT = 5
    const val EFFECT_BLUR_SEPARABLE = 6
    const val EFFECT_BRIGHT_EXTRACT = 7
    const val EFFECT_BLOOM_COMPOSITE = 8
    const val EFFECT_SHARPEN = 9
    const val EFFECT_CHROMATIC = 10
    const val EFFECT_MOTION_BLUR = 11
    const val EFFECT_GLITCH = 12
    const val EFFECT_VHS_CRT = 13
    const val EFFECT_GRAIN = 14
    const val EFFECT_FISHEYE = 15
    const val EFFECT_WAVE = 16
    const val EFFECT_KALEIDOSCOPE = 17
    const val EFFECT_POSTERIZE = 18
    const val EFFECT_INVERT = 19
    const val EFFECT_HALFTONE = 20
    const val EFFECT_RAINBOW = 21
    const val EFFECT_MIRROR_SPLIT = 22
    const val EFFECT_RETOUCH = 23
    const val EFFECT_BODY = 24

    const val BLEND_NORMAL = 0
    const val BLEND_MULTIPLY = 1
    const val BLEND_SCREEN = 2
    const val BLEND_OVERLAY = 3
    const val BLEND_DARKEN = 4
    const val BLEND_LIGHTEN = 5
    const val BLEND_HARD_LIGHT = 6
    const val BLEND_SOFT_LIGHT = 7
    const val BLEND_COLOR_DODGE = 8
    const val BLEND_COLOR_BURN = 9
    const val BLEND_LINEAR_BURN = 10
    const val BLEND_ADD = 11
    const val BLEND_DIFFERENCE = 12
    const val BLEND_EXCLUSION = 13

    fun blendModeIndex(name: String): Int = when (name.trim().lowercase()) {
        "multiply" -> BLEND_MULTIPLY
        "screen" -> BLEND_SCREEN
        "overlay" -> BLEND_OVERLAY
        "darken" -> BLEND_DARKEN
        "lighten" -> BLEND_LIGHTEN
        "hardlight", "hard_light", "hard" -> BLEND_HARD_LIGHT
        "softlight", "soft_light", "soft" -> BLEND_SOFT_LIGHT
        "colordodge", "color_dodge", "dodge" -> BLEND_COLOR_DODGE
        "colorburn", "color_burn" -> BLEND_COLOR_BURN
        "linearburn", "linear_burn", "burn" -> BLEND_LINEAR_BURN
        "add", "plus" -> BLEND_ADD
        "difference" -> BLEND_DIFFERENCE
        "exclusion" -> BLEND_EXCLUSION
        else -> BLEND_NORMAL
    }

    private fun vertexShader(es3: Boolean): String = if (es3) {
        """
        #version 300 es
        in vec2 aPos;
        in vec2 aTexCoord;
        uniform mat4 uMvpMatrix;
        uniform mat4 uTexMatrix;
        uniform vec4 uCropRect;
        out vec2 vTexCoord;
        out vec2 vLocalCoord;
        out vec2 vScreenUv;
        out vec2 vCutoutCoord;
        void main() {
            vec4 pos = uMvpMatrix * vec4(aPos, 0.0, 1.0);
            gl_Position = pos;
            float invW = 1.0 / max(abs(pos.w), 0.0001);
            vScreenUv = (pos.xy * sign(pos.w) * invW) * 0.5 + 0.5;
            vLocalCoord = aTexCoord;
            float cx = mix(uCropRect.x, uCropRect.z, aTexCoord.x);
            float cy = mix(uCropRect.w, uCropRect.y, aTexCoord.y);
            vCutoutCoord = vec2(cx, 1.0 - cy);
            vTexCoord = (uTexMatrix * vec4(cx, cy, 0.0, 1.0)).xy;
        }
        """.trimIndent()
    } else {
        """
        attribute vec2 aPos;
        attribute vec2 aTexCoord;
        uniform mat4 uMvpMatrix;
        uniform mat4 uTexMatrix;
        uniform vec4 uCropRect;
        varying vec2 vTexCoord;
        varying vec2 vLocalCoord;
        varying vec2 vScreenUv;
        varying vec2 vCutoutCoord;
        void main() {
            vec4 pos = uMvpMatrix * vec4(aPos, 0.0, 1.0);
            gl_Position = pos;
            float invW = 1.0 / max(abs(pos.w), 0.0001);
            vScreenUv = (pos.xy * sign(pos.w) * invW) * 0.5 + 0.5;
            vLocalCoord = aTexCoord;
            float cx = mix(uCropRect.x, uCropRect.z, aTexCoord.x);
            float cy = mix(uCropRect.w, uCropRect.y, aTexCoord.y);
            vCutoutCoord = vec2(cx, 1.0 - cy);
            vTexCoord = (uTexMatrix * vec4(cx, cy, 0.0, 1.0)).xy;
        }
        """.trimIndent()
    }

    private fun fragmentShader(external: Boolean, es3: Boolean): String {
        val header = buildString {
            if (es3) {
                appendLine("#version 300 es")
                if (external) appendLine("#extension GL_OES_EGL_image_external_essl3 : require")
                appendLine("precision highp float;")
                if (!external) appendLine("precision highp sampler3D;")
                else appendLine("precision highp sampler3D;")
            } else {
                if (external) appendLine("#extension GL_OES_EGL_image_external : require")
                appendLine("precision mediump float;")
            }
        }
        val samplerType = if (external) "samplerExternalOES" else "sampler2D"
        val inKw = if (es3) "in" else "varying"
        val outDecl = if (es3) "out vec4 outFragColor;\n" else ""
        val fragOut = if (es3) "outFragColor" else "gl_FragColor"
        val texFn = if (es3) "texture" else "texture2D"
        val lutUniform = if (es3) "uniform sampler3D uLutTex3D;" else "uniform sampler2D uLutTex2D;"
        val lutBody = if (es3) {
            """
            vec3 applyLut(vec3 c) {
                float n = max(uLutSize, 2.0);
                vec3 uvw = clamp(c, 0.0, 1.0) * ((n - 1.0) / n) + (0.5 / n);
                return texture(uLutTex3D, uvw).rgb;
            }
            """.trimIndent()
        } else {
            """
            vec3 applyLut(vec3 c) {
                float n = max(uLutSize, 2.0);
                float maxI = n - 1.0;
                float bSlice = clamp(c.b, 0.0, 1.0) * maxI;
                float b0 = floor(bSlice);
                float b1 = min(b0 + 1.0, maxI);
                float fb = bSlice - b0;
                float rx = clamp(c.r, 0.0, 1.0) * maxI;
                float gy = clamp(c.g, 0.0, 1.0) * maxI;
                float v = (gy + 0.5) / n;
                float u0 = (b0 * n + rx + 0.5) / (n * n);
                float u1 = (b1 * n + rx + 0.5) / (n * n);
                vec3 s0 = texture2D(uLutTex2D, vec2(u0, v)).rgb;
                vec3 s1 = texture2D(uLutTex2D, vec2(u1, v)).rgb;
                return mix(s0, s1, fb);
            }
            """.trimIndent()
        }

        return """
            $header
            uniform $samplerType uTexture;
            uniform sampler2D uBackdropTex;
            uniform float uOpacity;
            uniform float uWipeProg;
            uniform mat4 uColorMatrix;
            uniform vec4 uColorOffset;
            uniform int uHasColorMatrix;
            $lutUniform
            uniform float uLutSize;
            uniform float uLutMix;
            uniform int uMaskShape;
            uniform vec4 uMaskRect;
            uniform vec4 uMaskExtra;
            uniform int uKeyMode;
            uniform vec4 uKeyColor;
            uniform vec4 uKeyParams;
            uniform int uEffectMode;
            uniform float uEffectAmount;
            uniform vec2 uEffectDir;
            uniform vec4 uEffectParams;
            uniform float uTimeSec;
            uniform int uBlendMode;
            uniform vec2 uTexelSize;
            uniform sampler2D uCutoutTex;
            uniform int uHasCutout;
            uniform vec4 uTintColor;
            uniform vec4 uFlashColor;
            $inKw vec2 vTexCoord;
            $inKw vec2 vLocalCoord;
            $inKw vec2 vScreenUv;
            $inKw vec2 vCutoutCoord;
            ${outDecl}
            $lutBody

            float hash12(vec2 p) {
                vec3 p3 = fract(vec3(p.xyx) * 0.1031);
                p3 += dot(p3, p3.yzx + 33.33);
                return fract((p3.x + p3.y) * p3.z);
            }

            vec3 hsv2rgb(vec3 c) {
                vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
                vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
                return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
            }

            float sdRoundedBox(vec2 p, vec2 b, float r) {
                vec2 q = abs(p) - b + vec2(r);
                return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
            }

            float sdStar5(vec2 p, float r, float rf) {
                const vec2 k1 = vec2(0.80901699, -0.58778525);
                const vec2 k2 = vec2(-k1.x, k1.y);
                p.x = abs(p.x);
                p -= 2.0 * max(dot(k1, p), 0.0) * k1;
                p -= 2.0 * max(dot(k2, p), 0.0) * k2;
                p.x = abs(p.x);
                p.y -= r;
                vec2 ba = rf * vec2(-k1.y, k1.x) - vec2(0.0, 1.0);
                float h = clamp(dot(p, ba) / dot(ba, ba), 0.0, r);
                return length(p - ba * h) * sign(p.y * ba.x - p.x * ba.y);
            }

            float maskAlpha() {
                if (uMaskShape < 0) return 1.0;
                vec2 p = vLocalCoord - uMaskRect.xy;
                float ang = uMaskExtra.x;
                if (abs(ang) > 0.001) {
                    float c = cos(ang);
                    float s = sin(ang);
                    p = vec2(c * p.x + s * p.y, -s * p.x + c * p.y);
                }
                float hw = max(uMaskRect.z, 0.015);
                float hh = max(uMaskRect.w, 0.015);
                float feather = max(uMaskExtra.y * 0.22, 0.008);
                float inside = 1.0;
                if (uMaskShape == 0) {
                    inside = smoothstep(-feather, feather, -p.y);
                } else if (uMaskShape == 1) {
                    float d = abs(p.x) - hw;
                    inside = 1.0 - smoothstep(-feather, feather, d);
                } else if (uMaskShape == 2) {
                    float d = length(vec2(p.x / hw, p.y / hh)) - 1.0;
                    inside = 1.0 - smoothstep(-feather * 2.0, feather * 2.0, d);
                } else if (uMaskShape == 4) {
                    float s = min(hw, hh);
                    vec2 hp = vec2(p.x, -p.y + s * 0.35) / max(s * 1.15, 0.02);
                    hp.y -= sqrt(abs(hp.x)) * 0.55;
                    float d = length(hp) - 0.84;
                    inside = 1.0 - smoothstep(-feather * 2.0, feather * 2.0, d);
                } else if (uMaskShape == 5) {
                    float d = sdStar5(vec2(p.x, -p.y), min(hw, hh), 0.45);
                    inside = 1.0 - smoothstep(-feather, feather, d);
                } else {
                    float corner = uMaskExtra.z * min(hw, hh);
                    float d = sdRoundedBox(p, vec2(hw, hh), corner);
                    inside = 1.0 - smoothstep(-feather, feather, d);
                }
                return (uMaskExtra.w > 0.5) ? (1.0 - inside) : inside;
            }

            vec4 applyChromaLumaKey(vec4 col) {
                if (uKeyMode == 1) {
                    float sim = clamp(uKeyParams.x, 0.02, 0.95);
                    float soft = clamp(uKeyParams.y, 0.01, 0.65);
                    float spill = clamp(uKeyParams.z, 0.0, 1.0);
                    float y1 = dot(col.rgb, vec3(0.299, 0.587, 0.114));
                    float cb1 = (col.b - y1) * 0.564;
                    float cr1 = (col.r - y1) * 0.713;
                    float y2 = dot(uKeyColor.rgb, vec3(0.299, 0.587, 0.114));
                    float cb2 = (uKeyColor.b - y2) * 0.564;
                    float cr2 = (uKeyColor.r - y2) * 0.713;
                    float dist = length(vec2(cb1 - cb2, cr1 - cr2)) * 1.85;
                    float alpha = smoothstep(sim * 0.55, sim * 0.55 + soft * 0.75 + 0.02, dist);
                    if (spill > 0.01 && alpha > 0.01 && alpha < 0.99) {
                        float desat = dot(col.rgb, vec3(0.299, 0.587, 0.114));
                        col.rgb = mix(col.rgb, vec3(desat), (1.0 - alpha) * spill * 0.8);
                    }
                    col.a *= alpha;
                } else if (uKeyMode == 2) {
                    float thresh = clamp(uKeyParams.x, 0.01, 0.98);
                    float soft = clamp(uKeyParams.y, 0.01, 0.5);
                    float luma = dot(col.rgb, vec3(0.299, 0.587, 0.114));
                    float alpha = smoothstep(thresh, thresh + soft, luma);
                    if (uKeyParams.z > 0.5) alpha = 1.0 - alpha;
                    col.a *= alpha;
                }
                return col;
            }

            vec3 applyBlendOp(vec3 dst, vec3 src, int mode) {
                if (mode == 1) return dst * src;
                if (mode == 2) return 1.0 - (1.0 - dst) * (1.0 - src);
                if (mode == 3) {
                    return mix(2.0 * dst * src, 1.0 - 2.0 * (1.0 - dst) * (1.0 - src), step(0.5, dst));
                }
                if (mode == 4) return min(dst, src);
                if (mode == 5) return max(dst, src);
                if (mode == 6) {
                    return mix(2.0 * dst * src, 1.0 - 2.0 * (1.0 - dst) * (1.0 - src), step(0.5, src));
                }
                if (mode == 7) {
                    vec3 d = mix((16.0 * dst - 12.0) * dst + 4.0 * dst, sqrt(max(dst, vec3(0.0))), step(0.25, dst));
                    vec3 lo = dst - (1.0 - 2.0 * src) * dst * (1.0 - dst);
                    vec3 hi = dst + (2.0 * src - 1.0) * (d - dst);
                    return mix(lo, hi, step(0.5, src));
                }
                if (mode == 8) return min(vec3(1.0), dst / max(vec3(0.002), 1.0 - src));
                if (mode == 9) return max(vec3(0.0), 1.0 - (1.0 - dst) / max(vec3(0.002), src));
                if (mode == 10) return max(vec3(0.0), dst + src - 1.0);
                if (mode == 11) return min(vec3(1.0), dst + src);
                if (mode == 12) return abs(dst - src);
                if (mode == 13) return dst + src - 2.0 * dst * src;
                return src;
            }

            vec4 sampleBase(vec2 uv) {
                if (uEffectMode == 4) {
                    float cells = max(uEffectAmount, 8.0);
                    vec2 q = floor(uv * cells) / cells + vec2(0.5 / cells);
                    return $texFn(uTexture, clamp(q, 0.0, 1.0));
                }
                if (uEffectMode == 6) {
                    float scale = max(uEffectAmount, 0.5);
                    vec2 step = uEffectDir * uTexelSize * scale;
                    vec4 acc = $texFn(uTexture, clamp(uv, 0.0, 1.0)) * 0.227027;
                    acc += $texFn(uTexture, clamp(uv + step * 1.384615, 0.0, 1.0)) * 0.316216;
                    acc += $texFn(uTexture, clamp(uv - step * 1.384615, 0.0, 1.0)) * 0.316216;
                    acc += $texFn(uTexture, clamp(uv + step * 3.230769, 0.0, 1.0)) * 0.070270;
                    acc += $texFn(uTexture, clamp(uv - step * 3.230769, 0.0, 1.0)) * 0.070270;
                    return acc;
                }
                if (uEffectMode == 7) {
                    vec4 c = $texFn(uTexture, uv);
                    float luma = dot(c.rgb, vec3(0.299, 0.587, 0.114));
                    float thr = clamp(uEffectParams.x, 0.1, 0.95);
                    float w = smoothstep(thr, min(thr + 0.3, 1.0), luma);
                    vec3 tint = mix(vec3(1.0), uTintColor.rgb, uTintColor.a);
                    return vec4(c.rgb * tint * w * uEffectAmount, c.a);
                }
                if (uEffectMode == 8) {
                    vec4 orig = $texFn(uBackdropTex, uv);
                    vec4 glow = $texFn(uTexture, uv);
                    vec3 mixed = 1.0 - (1.0 - orig.rgb) * (1.0 - clamp(glow.rgb * uEffectAmount, 0.0, 1.0));
                    return vec4(mixed, orig.a);
                }
                if (uEffectMode == 9) {
                    vec4 c = $texFn(uTexture, uv);
                    vec4 n = $texFn(uTexture, clamp(uv + vec2(0.0, -uTexelSize.y), 0.0, 1.0));
                    vec4 s = $texFn(uTexture, clamp(uv + vec2(0.0, uTexelSize.y), 0.0, 1.0));
                    vec4 w = $texFn(uTexture, clamp(uv + vec2(-uTexelSize.x, 0.0), 0.0, 1.0));
                    vec4 e = $texFn(uTexture, clamp(uv + vec2(uTexelSize.x, 0.0), 0.0, 1.0));
                    vec3 blur4 = (n.rgb + s.rgb + w.rgb + e.rgb) * 0.25;
                    c.rgb = clamp(c.rgb + (c.rgb - blur4) * uEffectAmount, 0.0, 1.0);
                    return c;
                }
                if (uEffectMode == 10) {
                    vec2 shift = vec2(uEffectAmount * uTexelSize.x, uEffectAmount * uTexelSize.y * 0.25);
                    float r = $texFn(uTexture, clamp(uv + shift, 0.0, 1.0)).r;
                    vec4 g = $texFn(uTexture, uv);
                    float b = $texFn(uTexture, clamp(uv - shift, 0.0, 1.0)).b;
                    return vec4(r, g.g, b, g.a);
                }
                if (uEffectMode == 11) {
                    vec2 dir = uEffectDir * uTexelSize * max(uEffectAmount, 1.0) * 0.25;
                    vec4 acc = vec4(0.0);
                    int iStart = (uEffectParams.x > 0.5) ? 0 : ((uEffectParams.x < -0.5) ? -8 : -4);
                    int iEnd = (uEffectParams.x > 0.5) ? 8 : ((uEffectParams.x < -0.5) ? 0 : 4);
                    for (int i = -8; i <= 8; i++) {
                        if (i >= iStart && i <= iEnd) {
                            acc += $texFn(uTexture, clamp(uv + dir * float(i), 0.0, 1.0));
                        }
                    }
                    return acc / 9.0;
                }
                if (uEffectMode == 23) {
                    vec4 c = $texFn(uTexture, uv);
                    float soften = clamp(uEffectAmount, 0.0, 1.0);
                    float brighten = clamp(uEffectParams.x, 0.0, 1.0);
                    vec2 fc = uEffectParams.yz;
                    float fr = uEffectParams.w;
                    float faceW = 1.0;
                    if (fr > 0.01) {
                        vec2 d = (vLocalCoord - fc) / vec2(fr, fr * 1.25);
                        faceW = 1.0 - smoothstep(0.65, 1.15, length(d));
                    }
                    float y = dot(c.rgb, vec3(0.299, 0.587, 0.114));
                    float cb = (c.b - y) * 0.564 + 0.5;
                    float cr = (c.r - y) * 0.713 + 0.5;
                    float skin = smoothstep(0.32, 0.42, cb) * (1.0 - smoothstep(0.49, 0.56, cb))
                               * smoothstep(0.51, 0.56, cr) * (1.0 - smoothstep(0.66, 0.74, cr));
                    float weight = (fr > 0.01) ? mix(faceW * 0.40, faceW, skin) : skin;
                    if (soften > 0.01 && weight > 0.01) {
                        vec2 stepPx = uTexelSize * (1.5 + soften * 2.5);
                        vec3 acc = vec3(0.0);
                        float wSum = 0.0;
                        for (int dy = -1; dy <= 1; dy++) {
                            for (int dx = -1; dx <= 1; dx++) {
                                vec3 s = $texFn(uTexture, clamp(uv + vec2(float(dx), float(dy)) * stepPx, 0.0, 1.0)).rgb;
                                float diff = length(s - c.rgb);
                                float bw = exp(-diff * diff * 28.0);
                                acc += s * bw;
                                wSum += bw;
                            }
                        }
                        vec3 smoothCol = acc / max(wSum, 0.001);
                        c.rgb = mix(c.rgb, smoothCol, soften * 0.85 * weight);
                    }
                    if (brighten > 0.01 && weight > 0.01) {
                        float lift = brighten * 0.24 * weight;
                        c.rgb = clamp(c.rgb * (1.0 + lift * 0.55) + vec3(lift * 0.14), 0.0, 1.0);
                    }
                    return c;
                }
                if (uEffectMode == 12) {
                    float amt = clamp(uEffectAmount, 0.05, 1.0);
                    float row = floor(uv.y * 26.0);
                    float n = hash12(vec2(row, floor(uTimeSec * 14.0)));
                    float trig = step(1.0 - amt * 0.45, n);
                    float jitter = (hash12(vec2(row * 3.1, floor(uTimeSec * 19.0))) - 0.5) * 0.08 * amt * trig;
                    vec2 gUv = vec2(fract(uv.x + jitter), uv.y);
                    float split = (0.008 + 0.015 * trig) * amt;
                    float r = $texFn(uTexture, clamp(gUv + vec2(split, 0.0), 0.0, 1.0)).r;
                    vec4 c = $texFn(uTexture, clamp(gUv, 0.0, 1.0));
                    float b = $texFn(uTexture, clamp(gUv - vec2(split, 0.0), 0.0, 1.0)).b;
                    return vec4(r, c.g, b, c.a);
                }
                if (uEffectMode == 13) {
                    float amt = clamp(uEffectAmount, 0.1, 1.0);
                    float wave = sin(uv.y * 45.0 + uTimeSec * 8.0) * 0.002 * amt;
                    vec2 vUv = vec2(clamp(uv.x + wave, 0.0, 1.0), uv.y);
                    float r = $texFn(uTexture, clamp(vUv + vec2(uTexelSize.x * 3.0 * amt, 0.0), 0.0, 1.0)).r;
                    vec4 c = $texFn(uTexture, vUv);
                    float b = $texFn(uTexture, clamp(vUv - vec2(uTexelSize.x * 3.0 * amt, 0.0), 0.0, 1.0)).b;
                    float scan = 1.0 - (0.14 * amt * (0.5 + 0.5 * sin(uv.y * 280.0)));
                    return vec4(vec3(r, c.g, b) * scan, c.a);
                }
                if (uEffectMode == 15) {
                    vec2 p = vLocalCoord * 2.0 - 1.0;
                    float r = length(p);
                    float k = clamp(uEffectAmount, 0.05, 1.0) * 0.55;
                    vec2 dist = p * (1.0 + k * r * r) / (1.0 + k);
                    vec2 fUv = clamp(dist * 0.5 + 0.5, 0.0, 1.0);
                    vec2 texShift = mix(uv, fUv, 0.9);
                    return $texFn(uTexture, clamp(texShift, 0.0, 1.0));
                }
                if (uEffectMode == 16) {
                    vec2 p = uv;
                    p.x += sin(uv.y * 22.0 + uTimeSec * 4.5) * uEffectAmount * uTexelSize.x;
                    p.y += cos(uv.x * 18.0 + uTimeSec * 3.5) * uEffectAmount * uTexelSize.y * 0.5;
                    return $texFn(uTexture, clamp(p, 0.0, 1.0));
                }
                if (uEffectMode == 17) {
                    vec2 p = uv - 0.5;
                    float r = length(p);
                    float a = atan(p.y, p.x) + uTimeSec * 0.35;
                    float seg = 6.2831853 / max(uEffectAmount, 3.0);
                    a = mod(a, seg);
                    a = abs(a - seg * 0.5);
                    vec2 kUv = vec2(cos(a), sin(a)) * r + 0.5;
                    return $texFn(uTexture, clamp(kUv, 0.0, 1.0));
                }
                if (uEffectMode == 22) {
                    if (uEffectAmount < 1.5) {
                        vec2 mUv = vec2(uv.x < 0.5 ? uv.x : 1.0 - uv.x, uv.y);
                        return $texFn(uTexture, mUv);
                    } else {
                        float panels = max(floor(uEffectAmount + 0.5), 2.0);
                        vec2 sUv = vec2(uv.x, fract(uv.y * panels));
                        return $texFn(uTexture, sUv);
                    }
                }
                vec4 c = $texFn(uTexture, uv);
                if (uEffectMode == 2 || uEffectMode == 3) {
                    vec2 step = uTexelSize * max(uEffectAmount, 2.0);
                    vec4 acc = c * 0.20;
                    acc += $texFn(uTexture, clamp(uv + vec2(-step.x, -step.y), 0.0, 1.0)) * 0.10;
                    acc += $texFn(uTexture, clamp(uv + vec2(0.0, -step.y), 0.0, 1.0)) * 0.10;
                    acc += $texFn(uTexture, clamp(uv + vec2(step.x, -step.y), 0.0, 1.0)) * 0.10;
                    acc += $texFn(uTexture, clamp(uv + vec2(-step.x, 0.0), 0.0, 1.0)) * 0.10;
                    acc += $texFn(uTexture, clamp(uv + vec2(step.x, 0.0), 0.0, 1.0)) * 0.10;
                    acc += $texFn(uTexture, clamp(uv + vec2(-step.x, step.y), 0.0, 1.0)) * 0.10;
                    acc += $texFn(uTexture, clamp(uv + vec2(0.0, step.y), 0.0, 1.0)) * 0.10;
                    acc += $texFn(uTexture, clamp(uv + vec2(step.x, step.y), 0.0, 1.0)) * 0.10;
                    if (uEffectMode == 2) {
                        c = mix(c, acc, 0.78);
                    } else {
                        c.rgb = 1.0 - (1.0 - c.rgb) * (1.0 - acc.rgb * 0.48);
                    }
                }
                return c;
            }

            void main() {
                if (vScreenUv.x > uWipeProg) discard;
                vec4 col = sampleBase(vTexCoord);
                if (uKeyMode != 0) {
                    col = applyChromaLumaKey(col);
                }
                if (uHasColorMatrix != 0) {
                    vec4 mapped = uColorMatrix * vec4(col.rgb, 1.0) + uColorOffset;
                    col.rgb = clamp(mapped.rgb, 0.0, 1.0);
                }
                if (uLutMix > 0.001) {
                    vec3 lutCol = applyLut(col.rgb);
                    col.rgb = mix(col.rgb, lutCol, clamp(uLutMix, 0.0, 1.0));
                }
                if (uEffectMode == 1) {
                    float d = length(vLocalCoord - vec2(0.5)) * 1.414;
                    float vig = smoothstep(0.45, 1.05, d) * clamp(uEffectAmount, 0.1, 1.0) * 0.75;
                    col.rgb *= (1.0 - vig);
                } else if (uEffectMode == 5) {
                    col.rgb = mix(col.rgb, uTintColor.rgb, uTintColor.a);
                } else if (uEffectMode == 14) {
                    float grain = (hash12(vLocalCoord * 640.0 + vec2(uTimeSec * 37.0)) - 0.5) * uEffectAmount;
                    col.rgb = clamp(col.rgb + vec3(grain), 0.0, 1.0);
                } else if (uEffectMode == 18) {
                    float lv = max(uEffectAmount, 2.0);
                    col.rgb = floor(col.rgb * lv + 0.5) / lv;
                } else if (uEffectMode == 19) {
                    col.rgb = mix(col.rgb, 1.0 - col.rgb, clamp(uEffectAmount, 0.0, 1.0));
                } else if (uEffectMode == 20) {
                    float sz = max(uEffectAmount, 4.0);
                    vec2 cell = fract(vLocalCoord * (1.0 / (sz * max(uTexelSize.x, 0.001)))) - 0.5;
                    float luma = dot(col.rgb, vec3(0.299, 0.587, 0.114));
                    float dotMask = smoothstep(luma * 0.7 + 0.05, luma * 0.7 - 0.05, length(cell));
                    col.rgb = mix(vec3(0.08), col.rgb * 1.15, dotMask);
                } else if (uEffectMode == 21) {
                    vec3 rb = hsv2rgb(vec3(fract(vLocalCoord.x * 0.7 + vLocalCoord.y * 0.3 + uTimeSec * 0.35), 0.85, 1.0));
                    col.rgb = mix(col.rgb, col.rgb * rb * 1.25, clamp(uEffectAmount, 0.0, 1.0) * 0.65);
                } else if (uEffectMode == 24) {
                    float fg = (uHasCutout != 0)
                        ? $texFn(uCutoutTex, clamp(vCutoutCoord, 0.0, 1.0)).r
                        : (1.0 - smoothstep(0.24, 0.44, length((vLocalCoord - vec2(0.5, 0.46)) * vec2(1.45, 0.95))));
                    vec2 cs = vec2(max(uTexelSize.x * 2.5, 0.006), max(uTexelSize.y * 2.5, 0.006));
                    float fn = (uHasCutout != 0) ? $texFn(uCutoutTex, clamp(vCutoutCoord + vec2(0.0, -cs.y), 0.0, 1.0)).r : fg;
                    float fs = (uHasCutout != 0) ? $texFn(uCutoutTex, clamp(vCutoutCoord + vec2(0.0, cs.y), 0.0, 1.0)).r : fg;
                    float fw = (uHasCutout != 0) ? $texFn(uCutoutTex, clamp(vCutoutCoord + vec2(-cs.x, 0.0), 0.0, 1.0)).r : fg;
                    float fe = (uHasCutout != 0) ? $texFn(uCutoutTex, clamp(vCutoutCoord + vec2(cs.x, 0.0), 0.0, 1.0)).r : fg;
                    float avgFg = (fn + fs + fw + fe) * 0.25;
                    float edge = clamp((abs(fg - fn) + abs(fg - fs) + abs(fg - fw) + abs(fg - fe)) * 1.4, 0.0, 1.0);
                    float halo = clamp(smoothstep(0.08, 0.65, avgFg) * (1.0 - smoothstep(0.45, 0.92, fg)) * 1.4, 0.0, 1.0);
                    int bKind = int(uEffectParams.x + 0.5);
                    if (bKind == 1) {
                        vec2 bs = uTexelSize * 6.0;
                        vec3 bg = col.rgb * 0.20;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(-bs.x, -bs.y), 0.0, 1.0)).rgb * 0.10;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(0.0, -bs.y), 0.0, 1.0)).rgb * 0.10;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(bs.x, -bs.y), 0.0, 1.0)).rgb * 0.10;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(-bs.x, 0.0), 0.0, 1.0)).rgb * 0.10;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(bs.x, 0.0), 0.0, 1.0)).rgb * 0.10;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(-bs.x, bs.y), 0.0, 1.0)).rgb * 0.10;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(0.0, bs.y), 0.0, 1.0)).rgb * 0.10;
                        bg += $texFn(uTexture, clamp(vTexCoord + vec2(bs.x, bs.y), 0.0, 1.0)).rgb * 0.10;
                        col.rgb = mix(bg, col.rgb, fg);
                    } else if (bKind == 2) {
                        vec3 gray = vec3(dot(col.rgb, vec3(0.299, 0.587, 0.114)));
                        col.rgb = mix(gray, col.rgb, fg);
                    } else if (bKind == 3) {
                        float vig = 1.0 - 0.52 * length(vLocalCoord - vec2(0.5));
                        col.rgb = mix(col.rgb * 0.25 * clamp(vig, 0.35, 1.0), col.rgb * 1.08, fg);
                    } else if (bKind == 4) {
                        vec3 bg = col.rgb * 0.42;
                        vec3 neonCol = mix(vec3(0.0, 0.92, 0.90), vec3(1.0, 0.22, 0.85), 0.5 + 0.5 * sin(uTimeSec * 4.0 + vLocalCoord.y * 9.0));
                        col.rgb = clamp(mix(bg, col.rgb, fg) + neonCol * (edge * 0.95 + halo * 0.45), 0.0, 1.0);
                    } else if (bKind == 5) {
                        vec3 bg = col.rgb * 0.52;
                        float wave = 0.65 + 0.35 * sin(uTimeSec * 5.0 - avgFg * 8.0);
                        col.rgb = clamp(mix(bg, col.rgb, fg) + vec3(1.0, 0.78, 0.26) * (halo * 0.85 + edge * 0.45) * wave, 0.0, 1.0);
                    } else if (bKind == 6) {
                        vec3 bg = col.rgb * 0.50;
                        float stripe = step(0.35, fract(vLocalCoord.y * 22.0 - uTimeSec * 1.8));
                        vec3 lineCol = mix(vec3(1.0, 0.25, 1.0), vec3(0.0, 0.95, 0.88), stripe);
                        col.rgb = clamp(mix(bg, col.rgb, fg) + lineCol * (edge * 0.9 + halo * 0.35), 0.0, 1.0);
                    } else if (bKind == 7) {
                        vec3 bg = mix(col.rgb, vec3(0.84, 0.76, 0.98), 0.38);
                        col.rgb = clamp(mix(bg, col.rgb, fg) + vec3(0.95, 0.82, 1.0) * halo * 0.38, 0.0, 1.0);
                    } else if (bKind == 8) {
                        vec3 rb = hsv2rgb(vec3(fract(vLocalCoord.x * 0.4 + uTimeSec * 0.45), 0.85, 1.0));
                        vec3 bg = mix(col.brg, col.rgb * rb * 1.15, 0.6);
                        col.rgb = mix(bg, col.rgb, fg);
                    } else if (bKind == 9) {
                        float row = floor(vLocalCoord.y * 28.0);
                        float jit = (hash12(vec2(row, floor(uTimeSec * 16.0))) - 0.5) * 0.035;
                        float r = $texFn(uTexture, clamp(vTexCoord + vec2(0.014 + jit, 0.0), 0.0, 1.0)).r;
                        float b = $texFn(uTexture, clamp(vTexCoord - vec2(0.014 - jit, 0.0), 0.0, 1.0)).b;
                        vec3 bg = vec3(r, col.g * 0.85, b);
                        col.rgb = mix(bg, col.rgb, fg);
                    } else if (bKind == 10) {
                        vec3 post = floor(col.rgb * 4.0 + 0.5) / 4.0;
                        vec3 ink = clamp(post - vec3(edge * 0.85), 0.0, 1.0);
                        vec3 subj = clamp((col.rgb - 0.5) * 1.32 + 0.5, 0.0, 1.0);
                        col.rgb = mix(ink, subj, fg);
                    }
                }
                if (uFlashColor.a > 0.001) {
                    col.rgb = mix(col.rgb, uFlashColor.rgb, uFlashColor.a);
                }
                float cutoutAlpha = (uHasCutout != 0 && uEffectMode != 24) ? $texFn(uCutoutTex, clamp(vCutoutCoord, 0.0, 1.0)).r : 1.0;
                float a = col.a * uOpacity * maskAlpha() * cutoutAlpha;
                if (a <= 0.001) discard;
                if (uBlendMode > 0) {
                    vec4 dst = $texFn(uBackdropTex, clamp(vScreenUv, 0.0, 1.0));
                    vec3 blended = applyBlendOp(dst.rgb, col.rgb, uBlendMode);
                    $fragOut = vec4(mix(dst.rgb, blended, a), max(dst.a, a));
                } else {
                    $fragOut = vec4(col.rgb, a);
                }
            }
        """.trimIndent()
    }

    class Program(val external: Boolean, val es3Requested: Boolean) {
        val id: Int
        val usesEs3: Boolean
        val aPos: Int
        val aTexCoord: Int
        val uMvpMatrix: Int
        val uTexMatrix: Int
        val uCropRect: Int
        val uTexture: Int
        val uBackdropTex: Int
        val uOpacity: Int
        val uWipeProg: Int
        val uColorMatrix: Int
        val uColorOffset: Int
        val uHasColorMatrix: Int
        val uLutTex: Int
        val uLutSize: Int
        val uLutMix: Int
        val uMaskShape: Int
        val uMaskRect: Int
        val uMaskExtra: Int
        val uKeyMode: Int
        val uKeyColor: Int
        val uKeyParams: Int
        val uEffectMode: Int
        val uEffectAmount: Int
        val uEffectDir: Int
        val uEffectParams: Int
        val uTimeSec: Int
        val uBlendMode: Int
        val uTexelSize: Int
        val uTintColor: Int
        val uFlashColor: Int
        val uCutoutTex: Int
        val uHasCutout: Int

        init {
            var compiledEs3 = es3Requested
            val progId = if (es3Requested) {
                try {
                    linkProgram(vertexShader(es3 = true), fragmentShader(external = external, es3 = true))
                } catch (t: Throwable) {
                    PerfLog.w("Shaders", "ES3 shader compile failed (external=$external), falling back to ES2", t)
                    compiledEs3 = false
                    linkProgram(vertexShader(es3 = false), fragmentShader(external = external, es3 = false))
                }
            } else {
                linkProgram(vertexShader(es3 = false), fragmentShader(external = external, es3 = false))
            }
            id = progId
            usesEs3 = compiledEs3
            aPos = GLES20.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES20.glGetAttribLocation(id, "aTexCoord")
            uMvpMatrix = GLES20.glGetUniformLocation(id, "uMvpMatrix")
            uTexMatrix = GLES20.glGetUniformLocation(id, "uTexMatrix")
            uCropRect = GLES20.glGetUniformLocation(id, "uCropRect")
            uTexture = GLES20.glGetUniformLocation(id, "uTexture")
            uBackdropTex = GLES20.glGetUniformLocation(id, "uBackdropTex")
            uOpacity = GLES20.glGetUniformLocation(id, "uOpacity")
            uWipeProg = GLES20.glGetUniformLocation(id, "uWipeProg")
            uColorMatrix = GLES20.glGetUniformLocation(id, "uColorMatrix")
            uColorOffset = GLES20.glGetUniformLocation(id, "uColorOffset")
            uHasColorMatrix = GLES20.glGetUniformLocation(id, "uHasColorMatrix")
            uLutTex = GLES20.glGetUniformLocation(id, if (usesEs3) "uLutTex3D" else "uLutTex2D")
            uLutSize = GLES20.glGetUniformLocation(id, "uLutSize")
            uLutMix = GLES20.glGetUniformLocation(id, "uLutMix")
            uMaskShape = GLES20.glGetUniformLocation(id, "uMaskShape")
            uMaskRect = GLES20.glGetUniformLocation(id, "uMaskRect")
            uMaskExtra = GLES20.glGetUniformLocation(id, "uMaskExtra")
            uKeyMode = GLES20.glGetUniformLocation(id, "uKeyMode")
            uKeyColor = GLES20.glGetUniformLocation(id, "uKeyColor")
            uKeyParams = GLES20.glGetUniformLocation(id, "uKeyParams")
            uEffectMode = GLES20.glGetUniformLocation(id, "uEffectMode")
            uEffectAmount = GLES20.glGetUniformLocation(id, "uEffectAmount")
            uEffectDir = GLES20.glGetUniformLocation(id, "uEffectDir")
            uEffectParams = GLES20.glGetUniformLocation(id, "uEffectParams")
            uTimeSec = GLES20.glGetUniformLocation(id, "uTimeSec")
            uBlendMode = GLES20.glGetUniformLocation(id, "uBlendMode")
            uTexelSize = GLES20.glGetUniformLocation(id, "uTexelSize")
            uTintColor = GLES20.glGetUniformLocation(id, "uTintColor")
            uFlashColor = GLES20.glGetUniformLocation(id, "uFlashColor")
            uCutoutTex = GLES20.glGetUniformLocation(id, "uCutoutTex")
            uHasCutout = GLES20.glGetUniformLocation(id, "uHasCutout")
        }

        fun release() {
            GLES20.glDeleteProgram(id)
        }
    }

    /** Unit quad centered at (0,0) in XY and standard GL UV (0,1)=TL, (1,0)=BR. */
    fun createQuadBuffers(): Pair<FloatBuffer, FloatBuffer> {
        val pos = floatArrayOf(
            -0.5f, -0.5f,
            0.5f, -0.5f,
            -0.5f, 0.5f,
            0.5f, 0.5f,
        )
        val uv = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f,
        )
        return toFloatBuffer(pos) to toFloatBuffer(uv)
    }

    private fun toFloatBuffer(arr: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(arr.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(arr)
            position(0)
        }

    fun uploadBitmapTexture(bitmap: Bitmap, recycleReuseTex: Int = 0): Int {
        val texId = if (recycleReuseTex != 0) recycleReuseTex else IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return texId
    }

    /** Uploads a `.cube` LUT as a native OpenGL ES 3.0 `GL_TEXTURE_3D` for hardware trilinear filtering. */
    fun uploadLutTexture3D(lut: CubeLut): Int {
        val n = lut.size
        val buf = ByteBuffer.allocateDirect(n * n * n * 4)
        for (b in 0 until n) {
            for (g in 0 until n) {
                for (r in 0 until n) {
                    val idx = ((b * n + g) * n + r) * 3
                    buf.put((lut.data[idx].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                    buf.put((lut.data[idx + 1].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                    buf.put((lut.data[idx + 2].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                    buf.put(255.toByte())
                }
            }
        }
        buf.position(0)
        val ids = IntArray(1)
        GLES30.glGenTextures(1, ids, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, ids[0])
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D, 0, GLES30.GL_RGBA8,
            n, n, n, 0,
            GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, buf,
        )
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, 0)
        return ids[0]
    }

    /** ES 2.0 fallback: packs `.cube` LUT into a 2D atlas texture. */
    fun uploadLutTexture2D(lut: CubeLut): Int {
        val n = lut.size
        val w = n * n
        val h = n
        val buf = ByteBuffer.allocateDirect(w * h * 4)
        for (g in 0 until n) {
            for (b in 0 until n) {
                for (r in 0 until n) {
                    val idx = ((b * n + g) * n + r) * 3
                    buf.put((lut.data[idx].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                    buf.put((lut.data[idx + 1].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                    buf.put((lut.data[idx + 2].coerceIn(0f, 1f) * 255f).roundToInt().toByte())
                    buf.put(255.toByte())
                }
            }
        }
        buf.position(0)
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return ids[0]
    }

    /** Converts an Android row-major 5x4 [ColorMatrix] to GL column-major 4x4 matrix + normalized offset. */
    fun colorMatrixToGl(cm: ColorMatrix): Pair<FloatArray, FloatArray> {
        val a = cm.array
        val mat = floatArrayOf(
            a[0], a[5], a[10], 0f,
            a[1], a[6], a[11], 0f,
            a[2], a[7], a[12], 0f,
            a[3], a[8], a[13], 1f,
        )
        val offset = floatArrayOf(a[4] / 255f, a[9] / 255f, a[14] / 255f, 0f)
        return mat to offset
    }

    private fun compileShader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(s)
            GLES20.glDeleteShader(s)
            throw IllegalStateException("Shader compile failed: $log")
        }
        return s
    }

    private fun linkProgram(vsSrc: String, fsSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vsSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fsSrc)
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs)
        GLES20.glAttachShader(p, fs)
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (ok[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(p)
            GLES20.glDeleteProgram(p)
            throw IllegalStateException("Program link failed: $log")
        }
        return p
    }
}
