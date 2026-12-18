package io.github.jqssun.airplay.renderer

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

// decodes into an app-owned SurfaceTexture that outlives display surface
// gl thread blits it to any surface attached, so fullscreen toggles re-point display without restarting codec
class VideoPipeline(
    private val onFirstDisplay: (Long) -> Unit,
    private val onDisplayFailure: (Long, Exception) -> Unit,
) {

    private val lock = Object()
    private var thread: Thread? = null
    @Volatile private var running = false

    private var egl: EglCore? = null
    private var boundDisplay: Surface? = null
    private var retriedDisplay = false
    private var window: EGLSurface = EGL14.EGL_NO_SURFACE
    private var winW = 0
    private var winH = 0

    private var oesTex = 0
    private var program = 0
    private var aPos = 0
    private var aTex = 0
    private var uTexMatrix = 0
    private val texMatrix = FloatArray(16)
    private var hasFrame = false
    @Volatile private var sessionId = 0L
    private var displayed = false

    private var surfaceTexture: SurfaceTexture? = null
    var inputSurface: Surface? = null; private set

    @Volatile private var frameAvailable = false
    private var pendingDisplay: Surface? = null
    private var displayDirty = false
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0

    // The old texture may still be bound while the next sender negotiates its first frame.
    fun discardSession() {
        sessionId = 0L
    }

    fun start(sid: Long) {
        // Reuse the texture for surface changes and decoder retries within one session.
        // A queued buffer from another sender must never count as this sender's first frame.
        if (sid != sessionId || !running) release()
        synchronized(lock) {
            if (running) return
            check(thread?.isAlive != true) { "Previous EGL worker is still releasing" }
            sessionId = sid
            retriedDisplay = false
            displayed = false
            running = true
            thread = Thread({ _loop() }, "VideoPipeline").also { it.start() }
            if (!_awaitChange { inputSurface == null }) {
                running = false
                lock.notifyAll()
                error("EGL input surface timeout")
            }
        }
    }

    // Vendor EGL can stall. Never let surfaceDestroyed wait indefinitely on the UI thread.
    private inline fun _awaitChange(pending: () -> Boolean): Boolean {
        val deadline = SystemClock.uptimeMillis() + SURFACE_WAIT_MS
        while (running && pending()) {
            val remaining = deadline - SystemClock.uptimeMillis()
            if (remaining <= 0) return false
            lock.wait(remaining)
        }
        return true
    }

    fun setDisplaySurface(surface: Surface?) = synchronized(lock) {
        pendingDisplay = surface
        displayDirty = true
        lock.notifyAll()
        // surfaceDestroyed requires detaching EGLSurface before returning so the native window isn't torn down mid-draw
        if (surface == null && running && Thread.currentThread() !== thread) {
            try {
                if (!_awaitChange { displayDirty }) Log.w(TAG, "EGL detach timeout")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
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
        } ?: return
        worker.join(SURFACE_WAIT_MS)
        if (worker.isAlive) Log.w(TAG, "EGL release timeout") else thread = null
    }

    private fun _loop() {
        try {
            egl = EglCore()
            _initGl()
            _drawLoop()
        } catch (e: Exception) {
            Log.e(TAG, "GL pipeline failed", e)
            // A missing input surface already goes through bounded decoder startup retries.
            if (running && inputSurface != null) onDisplayFailure(sessionId, e)
        } finally {
            try {
                _releaseGl()
            } finally {
                synchronized(lock) { running = false; lock.notifyAll() }
            }
        }
    }

    private fun _drawLoop() {
        Matrix.setIdentityM(texMatrix, 0)
        synchronized(lock) {
            if (!running) return
            inputSurface = Surface(surfaceTexture)
            if (pendingDisplay != null) displayDirty = true
            lock.notifyAll()
        }
        while (true) {
            var newDisplay: Surface? = null
            var displayChanged = false
            var doFrame = false
            synchronized(lock) {
                while (running && !frameAvailable && !displayDirty) lock.wait()
                if (running && displayDirty) {
                    newDisplay = pendingDisplay
                    displayChanged = true
                }
                if (running && frameAvailable) {
                    frameAvailable = false
                    doFrame = true
                }
            }
            if (!running) break
            if (displayChanged) {
                if (newDisplay !== boundDisplay) retriedDisplay = false
                _bindDisplay(newDisplay)
                synchronized(lock) {
                    if (pendingDisplay === newDisplay && !retryPending) displayDirty = false
                    lock.notifyAll()
                }
            }
            if (doFrame) {
                if (retryPending) frameAvailable = true else _consumeAndDraw()
            }
        }
    }

    // Retry one failed bind/swap on the live window. An old Surface can disappear
    // while a replacement is already queued, which is a normal lifecycle event.
    private var retryPending = false
    private fun _displayError(operation: String) {
        val code = EGL14.eglGetError()
        synchronized(lock) {
            if (!running || sessionId == 0L || boundDisplay !== pendingDisplay || boundDisplay?.isValid != true) return
            check(!retriedDisplay) { "$operation failed ($code)" }
            retriedDisplay = true
            retryPending = true
            displayDirty = true
        }
    }

    private fun _bindDisplay(surface: Surface?) {
        retryPending = false
        boundDisplay = surface
        val egl = egl ?: return
        if (window != EGL14.EGL_NO_SURFACE) {
            egl.makeCurrent()
            egl.destroySurface(window)
            window = EGL14.EGL_NO_SURFACE
        }
        if (surface == null || !surface.isValid) return
        window = egl.windowSurface(surface)
        if (window == EGL14.EGL_NO_SURFACE) return _displayError("eglCreateWindowSurface")
        if (!egl.makeCurrent(window)) return _displayError("eglMakeCurrent")
        winW = egl.query(window, EGL14.EGL_WIDTH)
        winH = egl.query(window, EGL14.EGL_HEIGHT)
        // an idle source sends no new frames, so repaint last one or new surface stays black
        if (hasFrame) _render()
    }

    private fun _consumeAndDraw() {
        val st = surfaceTexture ?: return
        val egl = egl ?: return
        if (window == EGL14.EGL_NO_SURFACE) {
            // no display: keep consuming so decoder doesn't stall, and capture transform matrix for first repaint
            egl.makeCurrent()
            st.updateTexImage()
            st.getTransformMatrix(texMatrix)
            hasFrame = true
            return
        }
        if (!egl.makeCurrent(window)) return _displayError("eglMakeCurrent")
        st.updateTexImage()
        st.getTransformMatrix(texMatrix)
        hasFrame = true
        _render()
    }

    private fun _render() {
        if (sessionId == 0L) return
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
        if (egl?.swap(window) != true) return _displayError("eglSwapBuffers")
        retriedDisplay = false
        if (!displayed) {
            displayed = true
            onFirstDisplay(sessionId)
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
            it.setOnFrameAvailableListener { source ->
                synchronized(lock) {
                    if (source === surfaceTexture) {
                        frameAvailable = true
                        lock.notifyAll()
                    }
                }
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
        val st: SurfaceTexture?
        synchronized(lock) {
            st = surfaceTexture
            surfaceTexture = null
            inputSurface?.release()
            inputSurface = null
            frameAvailable = false
            hasFrame = false
            displayDirty = pendingDisplay != null
            lock.notifyAll()
        }
        st?.release()
        egl?.let {
            if (window != EGL14.EGL_NO_SURFACE) it.destroySurface(window)
            it.close()
        }
        egl = null
        boundDisplay = null
        window = EGL14.EGL_NO_SURFACE
    }

    companion object {
        private const val TAG = "VideoPipeline"
        private const val SURFACE_WAIT_MS = 1_000L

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
