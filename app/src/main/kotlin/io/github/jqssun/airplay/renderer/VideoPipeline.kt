package io.github.jqssun.airplay.renderer

import android.graphics.SurfaceTexture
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
class VideoPipeline(
    private val onFirstDisplay: (Long) -> Unit,
    private val onDisplayError: (Long, String) -> Unit,
) {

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
    private val texMatrix = FloatArray(16)
    @Volatile private var sessionId = 0L
    private var latchedSession = 0L
    private var displayedSession = 0L
    private var errorSession = 0L

    private var surfaceTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null; private set

    private var pendingFrame = 0L
    private var pendingDisplay: Surface? = null
    private var displayDirty = false
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0

    fun discardSession() {
        sessionId = 0L
    }

    fun start(sid: Long) = synchronized(lock) {
        if (!running) {
            running = true
            thread = Thread({ _loop() }, "VideoPipeline").also { it.start() }
            while (inputSurface == null && running) lock.wait()
        }
        if (!running || sid == sessionId) return@synchronized
        sessionId = sid
        // Reuse the input Surface, but never credit a previous listener's queued
        // callback or a repaint of its cached texture to the new sender.
        surfaceTexture?.setOnFrameAvailableListener { source ->
            synchronized(lock) {
                if (source === surfaceTexture && sessionId == sid) {
                    pendingFrame = sid
                    lock.notifyAll()
                }
            }
        }
    }

    fun setDisplaySurface(surface: Surface?) = synchronized(lock) {
        pendingDisplay = surface
        displayDirty = true
        lock.notifyAll()
        // surfaceDestroyed requires detaching EGLSurface before returning so the native window isn't torn down mid-draw
        if (surface == null && Thread.currentThread() !== thread) {
            // A concurrent release sets running=false before destroying the EGL window.
            var interrupted = false
            while (thread != null && displayDirty) {
                try { lock.wait() } catch (_: InterruptedException) { interrupted = true }
            }
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    fun setVideoSize(w: Int, h: Int) = synchronized(lock) {
        videoW = w
        videoH = h
        surfaceTexture?.setDefaultBufferSize(w, h)
    }

    fun release() {
        val worker = synchronized(lock) {
            running = false
            lock.notifyAll()
            thread
        }
        worker?.join()
    }

    private fun _loop() {
        try {
            egl = EglCore()
            _initGl()
            Matrix.setIdentityM(texMatrix, 0)
            synchronized(lock) {
                inputSurface = Surface(surfaceTexture)
                if (pendingDisplay != null) displayDirty = true
                lock.notifyAll()
            }
        } catch (e: Exception) {
            Log.e(TAG, "GL init failed", e)
            _releaseGl()
            return
        }
        var frame = 0L
        while (true) {
            var newDisplay: Surface? = null
            var displayChanged = false
            synchronized(lock) {
                while (running && pendingFrame == 0L && !displayDirty) lock.wait()
                if (running && displayDirty) {
                    newDisplay = pendingDisplay
                    displayChanged = true
                }
                if (pendingFrame != 0L) {
                    frame = pendingFrame
                    pendingFrame = 0L
                }
            }
            if (!running) break
            try {
                if (displayChanged) _bindDisplay(newDisplay)
                // Retain a static frame across a failed makeCurrent. Wait for a new
                // frame or Surface change instead of spinning or releasing a live codec's input.
                if (frame != 0L && _consumeAndDraw(frame)) frame = 0L
            } catch (e: RuntimeException) {
                _displayError(e.javaClass.simpleName)
            } finally {
                if (displayChanged) synchronized(lock) {
                    if (pendingDisplay === newDisplay) displayDirty = false
                    lock.notifyAll()
                }
            }
        }
        _releaseGl()
    }

    private fun _displayError(reason: String) {
        val sid = sessionId
        if (sid != 0L && errorSession != sid) {
            errorSession = sid
            onDisplayError(sid, reason)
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
            return _displayError("eglCreateWindowSurface:${EGL14.eglGetError()}")
        }
        winW = egl.query(window, EGL14.EGL_WIDTH)
        winH = egl.query(window, EGL14.EGL_HEIGHT)
        // an idle source sends no new frames, so repaint last one or new surface stays black
        if (latchedSession != 0L && latchedSession == sessionId) {
            if (egl.makeCurrent(window)) _render() else _displayError("eglMakeCurrent:${EGL14.eglGetError()}")
        }
    }

    private fun _consumeAndDraw(sid: Long): Boolean {
        val st = surfaceTexture ?: return false
        val egl = egl ?: return false
        val draw = window != EGL14.EGL_NO_SURFACE && egl.makeCurrent(window)
        // Keep draining into the pbuffer while a display is missing or being replaced.
        if (!draw) {
            if (window != EGL14.EGL_NO_SURFACE) _displayError("eglMakeCurrent:${EGL14.eglGetError()}")
            if (!egl.makeCurrent()) return false
        }
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        latchedSession = sid
        if (draw) _render()
        return true
    }

    private fun _render() {
        val sid = latchedSession
        if (sid == 0L || sid != sessionId) return
        GLES20.glViewport(0, 0, winW, winH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, POS)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, TEX)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(aPos)
        GLES20.glDisableVertexAttribArray(aTex)
        if (egl?.swap(window) != true) return _displayError("eglSwapBuffers:${EGL14.eglGetError()}")
        if (sid == sessionId && displayedSession != sid) {
            displayedSession = sid
            onFirstDisplay(sid)
        }
    }

    private fun _initGl() {
        program = _buildProgram()
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix")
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
        val st: SurfaceTexture?
        synchronized(lock) {
            st = surfaceTexture
            surfaceTexture = null
            inputSurface?.release()
            inputSurface = null
            pendingFrame = 0L
            latchedSession = 0L
            sessionId = 0L
        }
        try {
            st?.release()
            egl?.let {
                if (window != EGL14.EGL_NO_SURFACE) it.destroySurface(window)
                it.close()
            }
        } finally {
            egl = null
            window = EGL14.EGL_NO_SURFACE
            synchronized(lock) {
                displayDirty = pendingDisplay != null
                thread = null
                running = false
                lock.notifyAll()
            }
        }
    }

    companion object {
        private const val TAG = "VideoPipeline"

        private val POS = _fb(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        private val TEX = _fb(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))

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
            "precision mediump float;\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "void main() {\n" +
            "  gl_FragColor = texture2D(sTex, vTex);\n" +
            "}\n"
    }
}
