package io.github.jqssun.airplay.renderer

import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

// decodes into an app-owned SurfaceTexture that outlives display surface
// gl thread blits it to any surface attached, so fullscreen toggles re-point display without restarting codec
class VideoPipeline {

    private val lock = Object()
    private var thread: Thread? = null
    @Volatile private var running = false

    private var egl: EglCore? = null
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var winW = 0
    private var winH = 0

    private var oesTex = 0
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTexMatrix = 0
    private var uSwap = 0
    private var uLuma = 0
    private var uChroma = 0
    private val texMatrix = FloatArray(16)
    @Volatile private var hasFrame = false

    private var surfaceTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null; private set

    @Volatile private var frameAvailable = false
    private var pendingDisplay: Surface? = null
    private var displayDirty = false
    private var binding = false
    private var redrawDirty = false
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var _swapChroma = false
    @Volatile private var colorStandard = MediaFormat.COLOR_STANDARD_BT709

    val swapChroma: Boolean get() = _swapChroma

    fun start() = synchronized(lock) {
        if (running) return@synchronized
        running = true
        frameAvailable = false
        hasFrame = false
        redrawDirty = false
        binding = false
        displayDirty = pendingDisplay != null
        thread = Thread({ _loop() }, "VideoPipeline").also { it.start() }
        while (inputSurface == null && running) lock.wait()
    }

    fun setDisplaySurface(surface: Surface?) = synchronized(lock) {
        pendingDisplay = surface
        displayDirty = true
        lock.notifyAll()
    }

    // blocks until GL releases the display surface so another producer can connect to it
    fun detachDisplay() = synchronized(lock) {
        pendingDisplay = null
        if (!running) {
            displayDirty = false
            return@synchronized
        }
        displayDirty = true
        lock.notifyAll()
        while (running && (displayDirty || binding)) lock.wait()
    }

    fun forgetFrame() {
        hasFrame = false
    }

    fun setSwapChroma(enabled: Boolean) = synchronized(lock) {
        if (_swapChroma == enabled) return@synchronized
        _swapChroma = enabled
        if (running) {
            redrawDirty = true
            lock.notifyAll()
        }
    }

    fun setColorStandard(standard: Int) = synchronized(lock) {
        if (colorStandard == standard) return@synchronized
        colorStandard = standard
        if (running) {
            redrawDirty = true
            lock.notifyAll()
        }
    }

    fun setVideoSize(w: Int, h: Int) {
        videoW = w
        videoH = h
        surfaceTexture?.setDefaultBufferSize(w, h)
    }

    fun release() {
        synchronized(lock) {
            if (!running) return
            running = false
            lock.notifyAll()
        }
        thread?.join()
        thread = null
    }

    private fun _loop() {
        try {
            egl = EglCore()
            _initGl()
        } catch (e: Exception) {
            Log.e(TAG, "GL init failed", e)
            egl?.close()
            egl = null
            synchronized(lock) {
                running = false
                displayDirty = false
                binding = false
                lock.notifyAll()
            }
            return
        }
        Matrix.setIdentityM(texMatrix, 0)
        synchronized(lock) {
            inputSurface = Surface(surfaceTexture)
            lock.notifyAll()
        }
        while (true) {
            var newDisplay: Surface? = null
            var displayChanged = false
            var doFrame = false
            var doRedraw = false
            synchronized(lock) {
                while (running && !frameAvailable && !displayDirty && !redrawDirty) lock.wait()
                if (running && displayDirty) {
                    newDisplay = pendingDisplay
                    displayChanged = true
                    displayDirty = false
                    binding = true
                }
                if (running && frameAvailable) {
                    frameAvailable = false
                    doFrame = true
                }
                if (running && redrawDirty) {
                    redrawDirty = false
                    doRedraw = true
                }
            }
            if (!running) break
            if (displayChanged) {
                _bindDisplay(newDisplay)
                synchronized(lock) {
                    binding = false
                    lock.notifyAll()
                }
            }
            if (doFrame) {
                _consumeAndDraw()
            } else if (doRedraw && hasFrame && window != EGL14.EGL_NO_SURFACE) {
                egl?.makeCurrent(window)
                _render()
            }
        }
        _releaseGl()
        synchronized(lock) {
            displayDirty = false
            binding = false
            lock.notifyAll()
        }
    }

    private fun _bindDisplay(surface: Surface?) {
        val egl = egl ?: return
        if (window != EGL14.EGL_NO_SURFACE) {
            egl.makeCurrent()
            egl.destroySurface(window)
            window = EGL14.EGL_NO_SURFACE
        }
        if (surface == null || !surface.isValid) return
        window = egl.windowSurface(surface)
        if (window == EGL14.EGL_NO_SURFACE) {
            Log.w(TAG, "eglCreateWindowSurface failed: ${EGL14.eglGetError()}")
            return
        }
        egl.makeCurrent(window)
        winW = egl.query(window, EGL14.EGL_WIDTH)
        winH = egl.query(window, EGL14.EGL_HEIGHT)
        // an idle source sends no new frames, so repaint last one or new surface stays black
        if (hasFrame) _render()
    }

    private fun _consumeAndDraw() {
        val st = surfaceTexture ?: return
        val egl = egl ?: return
        if (window == EGL14.EGL_NO_SURFACE) {
            // no display: keep consuming so decoder doesn't stall
            egl.makeCurrent()
            st.updateTexImage()
            hasFrame = true
            return
        }
        egl.makeCurrent(window)
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        hasFrame = true
        _render()
    }

    private fun _render() {
        val (luma, chroma) = when (colorStandard) {
            MediaFormat.COLOR_STANDARD_BT601_NTSC, MediaFormat.COLOR_STANDARD_BT601_PAL -> LUMA_BT601 to CHROMA_BT601
            MediaFormat.COLOR_STANDARD_BT2020 -> LUMA_BT2020 to CHROMA_BT2020
            else -> LUMA_BT709 to CHROMA_BT709
        }
        GLES20.glViewport(0, 0, winW, winH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glUniform1f(uSwap, if (_swapChroma) 1f else 0f)
        GLES20.glUniform3f(uLuma, luma[0], luma[1], luma[2])
        GLES20.glUniform4f(uChroma, chroma[0], chroma[1], chroma[2], chroma[3])
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, POS)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, TEX)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
        egl?.swap(window)
    }

    private fun _initGl() {
        program = _buildProgram()
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
        uSwap = GLES20.glGetUniformLocation(program, "uSwap")
        uLuma = GLES20.glGetUniformLocation(program, "uLuma")
        uChroma = GLES20.glGetUniformLocation(program, "uChroma")
        val tex = IntArray(1)
        GLES20.glGenTextures(1, tex, 0)
        oesTex = tex[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        surfaceTexture = SurfaceTexture(oesTex).also {
            if (videoW > 0 && videoH > 0) it.setDefaultBufferSize(videoW, videoH)
            it.setOnFrameAvailableListener {
                synchronized(lock) { frameAvailable = true; lock.notifyAll() }
            }
        }
    }

    private fun _buildProgram(): Int {
        val vs = _shader(GLES20.GL_VERTEX_SHADER, VERT)
        val fs = _shader(GLES20.GL_FRAGMENT_SHADER, FRAG)
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
        }
    }

    private fun _shader(type: Int, src: String): Int {
        return GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src)
            GLES20.glCompileShader(it)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) Log.e(TAG, "shader compile failed: ${GLES20.glGetShaderInfoLog(it)}")
        }
    }

    private fun _releaseGl() {
        hasFrame = false
        surfaceTexture?.release()
        surfaceTexture = null
        inputSurface?.release()
        inputSurface = null
        egl?.let {
            if (window != EGL14.EGL_NO_SURFACE) {
                it.makeCurrent()
                it.destroySurface(window)
            }
            it.close()
        }
        egl = null
        window = EGL14.EGL_NO_SURFACE
    }

    companion object {
        private const val TAG = "VideoPipeline"

        private val POS = _fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val TEX = _fb(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

        // luma weights (Kr, Kg, Kb) and chroma coefficients (2*(1-Kr), 2*(1-Kb), 2*Kb*(1-Kb)/Kg, 2*Kr*(1-Kr)/Kg)
        private val LUMA_BT709 = floatArrayOf(0.2126f, 0.7152f, 0.0722f)
        private val CHROMA_BT709 = floatArrayOf(1.5748f, 1.8556f, 0.187324f, 0.468124f)
        private val LUMA_BT601 = floatArrayOf(0.2990f, 0.5870f, 0.1140f)
        private val CHROMA_BT601 = floatArrayOf(1.4020f, 1.7720f, 0.344136f, 0.714136f)
        private val LUMA_BT2020 = floatArrayOf(0.2627f, 0.6780f, 0.0593f)
        private val CHROMA_BT2020 = floatArrayOf(1.4746f, 1.8814f, 0.164553f, 0.571353f)

        private fun _fb(a: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder())
                .asFloatBuffer().apply { put(a); position(0) }

        private const val VERT =
            "attribute vec2 aPos;\n" +
            "attribute vec2 aTex;\n" +
            "uniform mat4 uTexMatrix;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "  gl_Position = vec4(aPos, 0.0, 1.0);\n" +
            "  vTex = (uTexMatrix * vec4(aTex, 0.0, 1.0)).xy;\n" +
            "}\n"

        private const val FRAG =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform float uSwap;\n" +
            "uniform vec3 uLuma;\n" +
            "uniform vec4 uChroma;\n" +
            "void main() {\n" +
            "  vec4 c = texture2D(sTex, vTex);\n" +
            "  if (uSwap > 0.5) {\n" +
            "    float y = dot(c.rgb, uLuma);\n" +
            "    float cb = (c.b - y) / uChroma.y;\n" +
            "    float cr = (c.r - y) / uChroma.x;\n" +
            "    c.r = y + uChroma.x * cb;\n" +
            "    c.b = y + uChroma.y * cr;\n" +
            "    c.g = y - uChroma.z * cr - uChroma.w * cb;\n" +
            "    c.rgb = clamp(c.rgb, 0.0, 1.0);\n" +
            "  }\n" +
            "  gl_FragColor = c;\n" +
            "}\n"
    }
}
