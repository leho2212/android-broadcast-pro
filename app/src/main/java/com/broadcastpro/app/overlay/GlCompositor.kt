package com.broadcastpro.app.overlay

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.video.Framing
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch

/**
 * Compositor OpenGL ES 2.0 entre la fuente y el codificador (o los codificadores):
 * fuente → [inputSurface] (SurfaceTexture OES) → por cada salida: imagen encuadrada + capa de gráficos
 * (textura RGBA con alfa) → superficie de su codificador, conservando la marca de tiempo de cada fotograma.
 *
 * Varias salidas con distinta orientación (p. ej. 1920x1080 para YouTube y 720x1280 para TikTok) salen de la misma
 * fuente: cada una rellena su tamaño sin deformar y recorta lo que sobra, centrado ([Framing]).
 * Coste: una pasada de GPU por salida y fotograma (dos cuadriláteros); no añade fotogramas de retardo.
 *
 * @param srcWidth / srcHeight tamaño del búfer de la fuente (la resolución de captura).
 * @param applySourceRotation true si el teléfono se sostiene en vertical: se aplica el giro de la cámara (matriz de la
 *   SurfaceTexture), con lo que la imagen queda en vertical. false (habitual, teléfono en horizontal): se ignora.
 */
class GlCompositor(
    targets: List<Target>,
    private val srcWidth: Int,
    private val srcHeight: Int,
    private val applySourceRotation: Boolean = false,
) {
    /** Superficie de un codificador y su tamaño. */
    class Target(val surface: Surface, val width: Int, val height: Int)

    /** Estado por salida: superficie EGL, textura de gráficos y gráficos pendientes. */
    private inner class Out(val t: Target) {
        var egl: EGLSurface = EGL14.EGL_NO_SURFACE
        var overlayTex = 0
        var hasOverlay = false
        var pending: Bitmap? = null
        @Volatile var pendingSet = false
        var cropKey = ""
        var matrix = OVERLAY_FLIP
    }

    private val outs = targets.map { Out(it) }
    private val thread = HandlerThread("gl-compositor").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private lateinit var st: SurfaceTexture
    lateinit var inputSurface: Surface; private set
    private var oesTex = 0
    private var progOes = 0
    private var prog2d = 0
    private val stMatrix = FloatArray(16)
    private var transformLogged = false
    @Volatile var framesComposited = 0L; private set

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(4 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        // x, y, u, v (triangle strip)
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)); position(0)
    }

    init {
        require(targets.isNotEmpty()) { "El compositor necesita al menos una salida" }
        val done = CountDownLatch(1)
        var error: Throwable? = null
        handler.post { try { setup() } catch (t: Throwable) { error = t } finally { done.countDown() } }
        done.await()
        error?.let { release(wait = true); throw IllegalStateException("No se pudo iniciar el compositor de gráficos: ${it.message}", it) }
    }

    /** Sustituye la capa de gráficos de la salida [index] (null = sin gráficos). Seguro desde cualquier hilo. */
    fun setOverlay(index: Int, bmp: Bitmap?) {
        val o = outs.getOrNull(index) ?: return
        synchronized(this) { o.pending?.recycle(); o.pending = bmp?.copy(Bitmap.Config.ARGB_8888, false); o.pendingSet = true }
    }

    val targetCount: Int get() = outs.size
    fun targetSize(index: Int): Pair<Int, Int> = outs[index].t.let { it.width to it.height }

    /**
     * Libera EGL, la textura de entrada y el hilo. Con [wait] espera a que termine (hasta 2 s): necesario antes de crear
     * otro compositor sobre las mismas superficies de codificador (una superficie solo admite un productor EGL a la vez).
     */
    fun release(wait: Boolean = false) {
        val done = CountDownLatch(1)
        val posted = handler.post {
            try {
                if (::st.isInitialized) st.release()
                if (::inputSurface.isInitialized) inputSurface.release()
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    outs.forEach { if (it.egl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, it.egl) }
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            } catch (e: Exception) { AppLog.w("Error al liberar el compositor", e) }
            display = EGL14.EGL_NO_DISPLAY
            thread.quitSafely()
            done.countDown()
        }
        if (wait && posted && Thread.currentThread() != thread) done.await(2, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE,
        )
        val configs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        for (o in outs) {
            o.egl = EGL14.eglCreateWindowSurface(display, configs[0], o.t.surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(o.egl != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
        }
        check(EGL14.eglMakeCurrent(display, outs[0].egl, outs[0].egl, context)) { "eglMakeCurrent" }

        progOes = program(VS, FS_OES)
        prog2d = program(VS, FS_2D)
        val t = IntArray(1 + outs.size); GLES20.glGenTextures(t.size, t, 0)
        oesTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        outs.forEachIndexed { i, o ->
            o.overlayTex = t[1 + i]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, o.overlayTex)
            texParams(GLES20.GL_TEXTURE_2D)
        }

        st = SurfaceTexture(oesTex).apply {
            setDefaultBufferSize(srcWidth, srcHeight)
            setOnFrameAvailableListener({ drawFrame() }, handler)
        }
        inputSurface = Surface(st)
        AppLog.i("Compositor activo: fuente ${srcWidth}x$srcHeight → " + outs.joinToString(" + ") { "${it.t.width}x${it.t.height}" } +
            (if (applySourceRotation) " (teléfono en vertical: se aplica el giro de la cámara)" else "") + " (OpenGL ES ${ver[0]}.${ver[1]})")
    }

    /**
     * Matriz de textura de una salida: giro de la fuente (o solo la inversión vertical) × recorte central.
     * Se recalcula solo si cambia la matriz de la fuente (p. ej. al cambiar de cámara).
     */
    private fun matrixFor(o: Out, base: FloatArray): FloatArray {
        val key = base.joinToString(",")
        if (key == o.cropKey) return o.matrix
        val (cw, ch) = Framing.contentAspect(srcWidth, srcHeight, applySourceRotation && Framing.swapsAxes(base))
        val (sx, sy) = Framing.cropScale(cw, ch, o.t.width, o.t.height)
        o.matrix = Framing.multiply(base, Framing.cropMatrix(sx, sy))
        o.cropKey = key
        if (sx < 0.999f || sy < 0.999f)
            AppLog.i("Salida ${o.t.width}x${o.t.height}: recorte central de la imagen %.0f %% del ancho × %.0f %% del alto".format(sx * 100, sy * 100))
        return o.matrix
    }

    private fun drawFrame() {
        if (display == EGL14.EGL_NO_DISPLAY) return
        try {
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)
            if (!transformLogged) {
                transformLogged = true
                if (!stMatrix.contentEquals(OVERLAY_FLIP))
                    AppLog.i(if (applySourceRotation) "La fuente pide un giro de imagen (cámara): se aplica (teléfono en vertical)"
                             else "La fuente pide una transformación de imagen (p. ej. giro de la cámara); se ignora (teléfono en horizontal)")
            }
            // Teléfono en horizontal: no se aplica la matriz de la SurfaceTexture, porque la cámara añade en ella el giro
            // del sensor (90°) pensado para pantallas en vertical. Se dibuja el búfer tal cual (solo se invierte v).
            val base = if (applySourceRotation) stMatrix.copyOf() else OVERLAY_FLIP
            for (o in outs) {
                if (!EGL14.eglMakeCurrent(display, o.egl, o.egl, context)) continue
                if (o.pendingSet) synchronized(this) {
                    val b = o.pending
                    if (b != null) {
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, o.overlayTex)
                        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
                        b.recycle()
                    }
                    o.hasOverlay = b != null
                    o.pending = null; o.pendingSet = false
                }
                GLES20.glViewport(0, 0, o.t.width, o.t.height)
                GLES20.glDisable(GLES20.GL_BLEND)
                draw(progOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex, matrixFor(o, base))
                if (o.hasOverlay) {
                    GLES20.glEnable(GLES20.GL_BLEND)
                    // El mapa de bits de Android tiene alfa premultiplicado.
                    GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
                    draw(prog2d, GLES20.GL_TEXTURE_2D, o.overlayTex, OVERLAY_FLIP)
                }
                EGLExt.eglPresentationTimeANDROID(display, o.egl, st.timestamp)
                EGL14.eglSwapBuffers(display, o.egl)
            }
            framesComposited++
        } catch (e: Exception) {
            AppLog.w("Error al componer un fotograma", e)
        }
    }

    private fun draw(prog: Int, target: Int, tex: Int, texMatrix: FloatArray) {
        GLES20.glUseProgram(prog)
        val aPos = GLES20.glGetAttribLocation(prog, "aPos")
        val aTex = GLES20.glGetAttribLocation(prog, "aTex")
        quad.position(0)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aPos)
        quad.position(2)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 16, quad)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(prog, "uTexMatrix"), 1, false, texMatrix, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(target, tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "uTex"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun texParams(target: Int) {
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun program(vs: String, fs: String): Int {
        fun shader(type: Int, src: String) = GLES20.glCreateShader(type).also {
            GLES20.glShaderSource(it, src); GLES20.glCompileShader(it)
            val ok = IntArray(1); GLES20.glGetShaderiv(it, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(it) }
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        /** Los mapas de bits tienen el origen arriba; OpenGL abajo: se invierte la coordenada v. */
        private val OVERLAY_FLIP = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
        private const val VS = """
            attribute vec4 aPos; attribute vec4 aTex; uniform mat4 uTexMatrix; varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = (uTexMatrix * aTex).xy; }"""
        private const val FS_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float; varying vec2 vTex; uniform samplerExternalOES uTex;
            void main() { gl_FragColor = texture2D(uTex, vTex); }"""
        private const val FS_2D = """
            precision mediump float; varying vec2 vTex; uniform sampler2D uTex;
            void main() { gl_FragColor = texture2D(uTex, vTex); }"""
    }
}
