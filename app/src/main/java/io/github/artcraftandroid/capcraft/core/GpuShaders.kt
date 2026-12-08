package io.github.artcraftandroid.capcraft.core

import android.graphics.Bitmap
import android.graphics.ColorMatrix
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.roundToInt

/**
 * OpenGL ES 2.0 shader programs and texture helpers for real-time GPU preview compositing.
 */
internal object GpuShaders {
    const val VERTEX_SHADER = """
        attribute vec2 aPos;
        attribute vec2 aTexCoord;
        uniform mat4 uMvpMatrix;
        uniform mat4 uTexMatrix;
        uniform vec4 uCropRect;
        varying vec2 vTexCoord;
        varying vec2 vLocalCoord;
        varying float vScreenX;
        void main() {
            vec4 pos = uMvpMatrix * vec4(aPos, 0.0, 1.0);
            gl_Position = pos;
            vScreenX = pos.x * 0.5 + 0.5;
            vLocalCoord = aTexCoord;
            float cx = mix(uCropRect.x, uCropRect.z, aTexCoord.x);
            float cy = mix(uCropRect.w, uCropRect.y, aTexCoord.y);
            vTexCoord = (uTexMatrix * vec4(cx, cy, 0.0, 1.0)).xy;
        }
    """

    private fun fragmentShader(external: Boolean): String {
        val extHeader = if (external) "#extension GL_OES_EGL_image_external : require\n" else ""
        val samplerType = if (external) "samplerExternalOES" else "sampler2D"
        return """
            ${extHeader}precision mediump float;
            uniform $samplerType uTexture;
            uniform float uOpacity;
            uniform float uWipeProg;
            uniform mat4 uColorMatrix;
            uniform vec4 uColorOffset;
            uniform int uHasColorMatrix;
            uniform sampler2D uLutTex;
            uniform float uLutSize;
            uniform float uLutMix;
            uniform int uMaskShape;
            uniform float uMaskSize;
            uniform int uMaskInvert;
            uniform int uEffectMode;
            uniform float uEffectAmount;
            uniform vec2 uTexelSize;
            uniform vec4 uTintColor;
            uniform vec4 uFlashColor;
            varying vec2 vTexCoord;
            varying vec2 vLocalCoord;
            varying float vScreenX;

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
                vec3 s0 = texture2D(uLutTex, vec2(u0, v)).rgb;
                vec3 s1 = texture2D(uLutTex, vec2(u1, v)).rgb;
                return mix(s0, s1, fb);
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
                vec2 p = vLocalCoord - vec2(0.5);
                float hs = max(uMaskSize * 0.5, 0.025);
                float inside = 1.0;
                if (uMaskShape == 0) {
                    inside = step(0.0, 0.5 - vLocalCoord.y);
                } else if (uMaskShape == 1) {
                    inside = 1.0 - smoothstep(hs - 0.01, hs + 0.01, abs(p.x));
                } else if (uMaskShape == 2) {
                    float d = length(p) / hs;
                    inside = 1.0 - smoothstep(0.98, 1.02, d);
                } else if (uMaskShape == 4) {
                    vec2 hp = vec2(p.x, -p.y + hs * 0.35) / max(hs * 1.15, 0.02);
                    hp.y -= sqrt(abs(hp.x)) * 0.55;
                    float d = length(hp);
                    inside = 1.0 - smoothstep(0.82, 0.88, d);
                } else if (uMaskShape == 5) {
                    float d = sdStar5(vec2(p.x, -p.y), hs, 0.45);
                    inside = 1.0 - smoothstep(-0.01, 0.01, d);
                } else {
                    float dx = abs(p.x) / hs;
                    float dy = abs(p.y) / hs;
                    float d = max(dx, dy);
                    inside = 1.0 - smoothstep(0.98, 1.02, d);
                }
                return (uMaskInvert != 0) ? (1.0 - inside) : inside;
            }

            vec4 sampleBase(vec2 uv) {
                if (uEffectMode == 4) {
                    float cells = 28.0;
                    vec2 q = floor(uv * cells) / cells + vec2(0.5 / cells);
                    return texture2D(uTexture, clamp(q, 0.0, 1.0));
                }
                vec4 c = texture2D(uTexture, uv);
                if (uEffectMode == 2 || uEffectMode == 3) {
                    vec2 step = uTexelSize * max(uEffectAmount, 2.0);
                    vec4 acc = c * 0.20;
                    acc += texture2D(uTexture, clamp(uv + vec2(-step.x, -step.y), 0.0, 1.0)) * 0.10;
                    acc += texture2D(uTexture, clamp(uv + vec2(0.0, -step.y), 0.0, 1.0)) * 0.10;
                    acc += texture2D(uTexture, clamp(uv + vec2(step.x, -step.y), 0.0, 1.0)) * 0.10;
                    acc += texture2D(uTexture, clamp(uv + vec2(-step.x, 0.0), 0.0, 1.0)) * 0.10;
                    acc += texture2D(uTexture, clamp(uv + vec2(step.x, 0.0), 0.0, 1.0)) * 0.10;
                    acc += texture2D(uTexture, clamp(uv + vec2(-step.x, step.y), 0.0, 1.0)) * 0.10;
                    acc += texture2D(uTexture, clamp(uv + vec2(0.0, step.y), 0.0, 1.0)) * 0.10;
                    acc += texture2D(uTexture, clamp(uv + vec2(step.x, step.y), 0.0, 1.0)) * 0.10;
                    if (uEffectMode == 2) {
                        c = mix(c, acc, 0.78);
                    } else {
                        c.rgb = 1.0 - (1.0 - c.rgb) * (1.0 - acc.rgb * 0.48);
                    }
                }
                return c;
            }

            void main() {
                if (vScreenX > uWipeProg) discard;
                vec4 col = sampleBase(vTexCoord);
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
                }
                if (uFlashColor.a > 0.001) {
                    col.rgb = mix(col.rgb, uFlashColor.rgb, uFlashColor.a);
                }
                float a = col.a * uOpacity * maskAlpha();
                if (a <= 0.001) discard;
                gl_FragColor = vec4(col.rgb, a);
            }
        """
    }

    class Program(val external: Boolean) {
        val id: Int
        val aPos: Int
        val aTexCoord: Int
        val uMvpMatrix: Int
        val uTexMatrix: Int
        val uCropRect: Int
        val uTexture: Int
        val uOpacity: Int
        val uWipeProg: Int
        val uColorMatrix: Int
        val uColorOffset: Int
        val uHasColorMatrix: Int
        val uLutTex: Int
        val uLutSize: Int
        val uLutMix: Int
        val uMaskShape: Int
        val uMaskSize: Int
        val uMaskInvert: Int
        val uEffectMode: Int
        val uEffectAmount: Int
        val uTexelSize: Int
        val uTintColor: Int
        val uFlashColor: Int

        init {
            id = linkProgram(VERTEX_SHADER, fragmentShader(external))
            aPos = GLES20.glGetAttribLocation(id, "aPos")
            aTexCoord = GLES20.glGetAttribLocation(id, "aTexCoord")
            uMvpMatrix = GLES20.glGetUniformLocation(id, "uMvpMatrix")
            uTexMatrix = GLES20.glGetUniformLocation(id, "uTexMatrix")
            uCropRect = GLES20.glGetUniformLocation(id, "uCropRect")
            uTexture = GLES20.glGetUniformLocation(id, "uTexture")
            uOpacity = GLES20.glGetUniformLocation(id, "uOpacity")
            uWipeProg = GLES20.glGetUniformLocation(id, "uWipeProg")
            uColorMatrix = GLES20.glGetUniformLocation(id, "uColorMatrix")
            uColorOffset = GLES20.glGetUniformLocation(id, "uColorOffset")
            uHasColorMatrix = GLES20.glGetUniformLocation(id, "uHasColorMatrix")
            uLutTex = GLES20.glGetUniformLocation(id, "uLutTex")
            uLutSize = GLES20.glGetUniformLocation(id, "uLutSize")
            uLutMix = GLES20.glGetUniformLocation(id, "uLutMix")
            uMaskShape = GLES20.glGetUniformLocation(id, "uMaskShape")
            uMaskSize = GLES20.glGetUniformLocation(id, "uMaskSize")
            uMaskInvert = GLES20.glGetUniformLocation(id, "uMaskInvert")
            uEffectMode = GLES20.glGetUniformLocation(id, "uEffectMode")
            uEffectAmount = GLES20.glGetUniformLocation(id, "uEffectAmount")
            uTexelSize = GLES20.glGetUniformLocation(id, "uTexelSize")
            uTintColor = GLES20.glGetUniformLocation(id, "uTintColor")
            uFlashColor = GLES20.glGetUniformLocation(id, "uFlashColor")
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

    fun uploadLutTexture(lut: CubeLut): Int {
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
        // Column-major 4x4 for mat4 * vec4(r, g, b, 1)
        val mat = floatArrayOf(
            a[0], a[5], a[10], 0f,
            a[1], a[6], a[11], 0f,
            a[2], a[7], a[12], 0f,
            a[3], a[8], a[13], 1f,
        )
        val offset = floatArrayOf(a[4] / 255f, a[9] / 255f, a[14] / 255f, 0f)
        return mat to offset
    }

    fun applyBlendMode(name: String) {
        when (name.lowercase()) {
            "multiply" -> GLES20.glBlendFunc(GLES20.GL_DST_COLOR, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            "screen" -> GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_COLOR)
            "add" -> GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE)
            else -> GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        }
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
