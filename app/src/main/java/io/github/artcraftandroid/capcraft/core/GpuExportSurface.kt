package io.github.artcraftandroid.capcraft.core

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.view.Surface
import org.json.JSONObject

/**
 * Offscreen EGL14 context bound directly to a [MediaCodec] encoder input [Surface].
 * Enables zero-copy GPU compositing and shader effects during video export.
 */
internal class GpuExportSurface(
    private val encoderSurface: Surface,
    maxImageDim: Int,
) {
    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private val scene = GpuSceneRenderer(maxDecoders = 3, maxImageDimCap = maxImageDim.coerceAtLeast(720), exactMode = true)

    fun init() {
        val disp = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(disp != EGL14.EGL_NO_DISPLAY) { "EGL display unavailable" }
        val ver = IntArray(2)
        check(EGL14.eglInitialize(disp, ver, 0, ver, 1)) { "EGL init failed" }
        eglDisplay = disp

        val cfg = chooseConfig(disp) ?: throw IllegalStateException("No matching EGLConfig for encoder surface")
        val ctx = EGL14.eglCreateContext(
            disp,
            cfg,
            EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
            0,
        )
        check(ctx != EGL14.EGL_NO_CONTEXT) { "EGLContext creation failed" }
        eglContext = ctx

        val surf = EGL14.eglCreateWindowSurface(disp, cfg, encoderSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(surf != EGL14.EGL_NO_SURFACE) { "EGL encoder window surface creation failed" }
        eglSurface = surf

        check(EGL14.eglMakeCurrent(disp, surf, surf, ctx)) { "eglMakeCurrent failed" }
        scene.initGl()
    }

    fun renderFrame(doc: JSONObject, timeUs: Long, w: Int, h: Int) {
        if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            throw IllegalStateException("eglMakeCurrent failed mid-export")
        }
        scene.renderFrame(doc, timeUs, w, h, Motion.STILL)
        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, timeUs * 1000L)
        if (!EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            throw IllegalStateException("eglSwapBuffers failed during GPU export")
        }
    }

    fun release() {
        if (eglDisplay != EGL14.EGL_NO_DISPLAY && eglContext != EGL14.EGL_NO_CONTEXT) {
            runCatching {
                if (eglSurface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                }
                scene.releaseGl()
            }
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(eglDisplay, eglSurface)
            if (eglContext != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(eglDisplay, eglContext)
            EGL14.eglTerminate(eglDisplay)
        }
        eglSurface = EGL14.EGL_NO_SURFACE
        eglContext = EGL14.EGL_NO_CONTEXT
        eglDisplay = EGL14.EGL_NO_DISPLAY
    }

    private fun chooseConfig(disp: EGLDisplay): EGLConfig? {
        val recordableAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGLExt.EGL_RECORDABLE_ANDROID, 1,
            EGL14.EGL_NONE,
        )
        val fallbackAttribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8,
            EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1)
        val num = IntArray(1)
        if (EGL14.eglChooseConfig(disp, recordableAttribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            return configs[0]
        }
        if (EGL14.eglChooseConfig(disp, fallbackAttribs, 0, configs, 0, 1, num, 0) && num[0] > 0) {
            return configs[0]
        }
        return null
    }
}
