package io.github.jqssun.airplay.renderer

import android.graphics.PixelFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.view.Surface

class EglCore : AutoCloseable {

    private val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    private val config: EGLConfig
    private val context: EGLContext
    private val pbuffer: EGLSurface

    init {
        EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)
        val attribs = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_NONE
        )
        val configs = arrayOfNulls<EGLConfig>(32)
        val num = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, configs.size, num, 0)
        val available = configs.take(num[0].coerceIn(0, configs.size)).filterNotNull()
        // prefer exact 8-bit RGBA/RGBX configs over 10-bit or BGRA for 8-bit SDR surfaces
        config = available.firstOrNull { c ->
            _attrib(c, EGL14.EGL_RED_SIZE) == 8 &&
                _attrib(c, EGL14.EGL_GREEN_SIZE) == 8 &&
                _attrib(c, EGL14.EGL_BLUE_SIZE) == 8 &&
                _attrib(c, EGL14.EGL_NATIVE_VISUAL_ID).let {
                    it == PixelFormat.RGBA_8888 || it == PixelFormat.RGBX_8888
                }
        } ?: available.firstOrNull { c ->
            _attrib(c, EGL14.EGL_RED_SIZE) == 8 &&
                _attrib(c, EGL14.EGL_GREEN_SIZE) == 8 &&
                _attrib(c, EGL14.EGL_BLUE_SIZE) == 8
        } ?: available.firstOrNull() ?: error("no egl config")
        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        pbuffer = EGL14.eglCreatePbufferSurface(
            display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0
        )
        makeCurrent()
    }

    private fun _attrib(cfg: EGLConfig, attr: Int): Int {
        val v = IntArray(1)
        return if (EGL14.eglGetConfigAttrib(display, cfg, attr, v, 0)) v[0] else -1
    }

    fun makeCurrent(surface: EGLSurface = pbuffer) = EGL14.eglMakeCurrent(display, surface, surface, context)

    fun windowSurface(surface: Surface): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)

    fun destroySurface(surface: EGLSurface) = EGL14.eglDestroySurface(display, surface)

    fun swap(surface: EGLSurface) = EGL14.eglSwapBuffers(display, surface)

    fun query(surface: EGLSurface, what: Int): Int {
        val v = IntArray(1)
        EGL14.eglQuerySurface(display, surface, what, v, 0)
        return v[0]
    }

    override fun close() {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        EGL14.eglDestroySurface(display, pbuffer)
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }
}
