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
import android.os.SystemClock
import android.view.Surface
import com.broadcastpro.app.encode.MediaClock
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.video.Framing
import com.broadcastpro.core.video.MixerClock
import com.broadcastpro.core.video.PipLayout
import com.broadcastpro.core.video.PipPosition
import com.broadcastpro.core.video.PixelRect
import com.broadcastpro.core.video.SceneState
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Compositor / mezclador OpenGL ES 2.0 entre las fuentes y el codificador (o los codificadores). Es el único punto por
 * el que pasa la imagen antes de codificarse:
 *
 *   Fuente 1 (USB-C) → [inputSurface(0)] ┐
 *   Fuente 2 (cámara) → [inputSurface(1)] ├→ escena (STANDBY / fuente principal / PiP) + gráficos → codificador(es)
 *   Imagen de espera (textura fija)       ┘                                                  └→ vista previa
 *
 * La escena ([SceneState]) se cambia en cualquier momento con [setScene]: solo cambia lo que se dibuja en el siguiente
 * fotograma. Codificador, salidas y conexiones siguen exactamente igual (una sola sesión de transmisión), por eso
 * STANDBY ↔ EN VIVO, el cambio de fuente y el PiP no cortan el flujo.
 *
 * Ritmo: con una fuente al aire se compone un fotograma por cada fotograma de esa fuente (sin retardo añadido y con la
 * marca de su sensor). En STANDBY, o si la fuente deja de entregar más de 400 ms (desconectada, reabriéndose), el compositor sigue
 * entregando fotogramas al FPS configurado ([MixerClock]), así el codificador y los receptores nunca se quedan sin vídeo.
 *
 * Varias salidas con distinta orientación (p. ej. 1920x1080 para YouTube y 720x1280 para TikTok) salen de la misma escena:
 * cada una rellena su tamaño sin deformar y recorta lo que sobra, centrado ([Framing]); el PiP se coloca en cada salida
 * según su propio tamaño.
 *
 * Las salidas ([setTargets]) y las fuentes ([resetInput]/[closeInput]) se cambian en caliente sin recrear el contexto:
 * añadir un codificador vertical o la vista previa no obliga a reconectar las fuentes.
 */
class GlCompositor(fps: Int) {
    enum class Role { PREVIEW, MAIN, VERTICAL }

    /** Superficie de un codificador (o de la vista previa) y su tamaño. */
    class Target(val surface: Surface, val width: Int, val height: Int, val role: Role = Role.MAIN)

    /** Estado por salida: superficie EGL, textura de gráficos y gráficos pendientes. */
    private inner class Out(val t: Target) {
        var egl: EGLSurface = EGL14.EGL_NO_SURFACE
        var overlayTex = 0
        var hasOverlay = false
        var pending: Bitmap? = null
        @Volatile var pendingSet = false
        var cropLogged = false
        val isPreview get() = t.role == Role.PREVIEW
    }

    /** Entrada de vídeo (una por fuente): textura OES + SurfaceTexture donde escribe la cámara o la capturadora. */
    private inner class Input(val slot: Int) {
        var tex = 0
        var st: SurfaceTexture? = null
        var surface: Surface? = null
        var width = 1280; var height = 720
        @Volatile var available = false
        @Volatile var hasFrame = false
        var lastSourceNs = 0L
        var aligner = MediaClock.SourceAligner()
        val matrix = FloatArray(16)
        var generation = 0
        var frames = 0L
    }

    private val periodNs = 1_000_000_000L / fps.coerceIn(1, 120)
    private val clock = MixerClock(periodNs)
    private val thread = HandlerThread("gl-compositor").apply { start() }
    private val handler = Handler(thread.looper)
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    /** Superficie propia (fuera de pantalla) para tener el contexto activo aunque no haya ninguna salida. */
    private var idleSt: SurfaceTexture? = null
    private var idleSurface: Surface? = null
    private var idleEgl: EGLSurface = EGL14.EGL_NO_SURFACE
    private var outs: List<Out> = emptyList()
    private val inputs = listOf(Input(0), Input(1))
    private var progOes = 0
    private var prog2d = 0
    private var standbyTex = 0
    private var standbyW = 0; private var standbyH = 0
    private var pendingStandby: Bitmap? = null
    @Volatile private var pendingStandbySet = false
    @Volatile private var released = false
    private var lastDrawNs = 0L
    /** Coste medio de componer un fotograma (ns) y contador para aligerar la vista previa si el equipo no da abasto. */
    private var drawCostNs = 0L
    private var frameNo = 0L
    private var lastLeadNs = 0L
    private var nextTickMs = 0L

    @Volatile var scene: SceneState = SceneState(); private set
    /** true si el teléfono se sostiene en vertical: se aplica el giro de la cámara (matriz de la SurfaceTexture). */
    @Volatile var applySourceRotation = false
    @Volatile var framesComposited = 0L; private set

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(4 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
        // x, y, u, v (triangle strip)
        put(floatArrayOf(-1f, -1f, 0f, 0f, 1f, -1f, 1f, 0f, -1f, 1f, 0f, 1f, 1f, 1f, 1f, 1f)); position(0)
    }

    // ------------------------------------------------------------------ API (cualquier hilo)

    /**
     * Prepara la entrada [slot] para una fuente nueva de [width]x[height] y devuelve su superficie. Cada fuente nueva
     * recibe una superficie nueva, así la anterior (que puede tardar en cerrarse) nunca bloquea a la siguiente.
     */
    fun resetInput(slot: Int, width: Int, height: Int): Surface? {
        var s: Surface? = null
        sync {
            val inp = inputs[slot]
            releaseInput(inp)
            inp.width = width; inp.height = height
            val st = SurfaceTexture(inp.tex)
            st.setDefaultBufferSize(width, height)
            val gen = ++inp.generation
            st.setOnFrameAvailableListener({ if (gen == inp.generation) onFrame(inp) }, handler)
            inp.st = st
            inp.surface = Surface(st)
            inp.aligner = MediaClock.SourceAligner()
            inp.frames = 0
            s = inp.surface
            AppLog.i("Compositor: entrada ${slot + 1} preparada para ${width}x$height")
        }
        return s
    }

    /** Quita la fuente de la entrada [slot] (la imagen de esa fuente deja de dibujarse). */
    fun closeInput(slot: Int) { sync { releaseInput(inputs[slot]) } }

    /** true si la entrada [slot] ya entregó algún fotograma desde que se preparó. */
    fun inputHasSignal(slot: Int): Boolean = inputs.getOrNull(slot)?.hasFrame == true

    /** Fotogramas recibidos por la entrada [slot] desde que se preparó (diagnóstico). */
    fun inputFrames(slot: Int): Long = inputs.getOrNull(slot)?.frames ?: 0

    /** Cambia lo que sale al aire. Se aplica en el siguiente fotograma, sin tocar el codificador ni las salidas. */
    fun setScene(s: SceneState) {
        val prev = scene
        scene = s
        if (prev != s) handler.post { if (s.standby && !prev.standby) drawFrame(null) }
    }

    /** Imagen de espera (STANDBY). null = cartel por defecto (lo dibuja quien llama). */
    fun setStandbyImage(bmp: Bitmap?) {
        synchronized(this) { pendingStandby?.recycle(); pendingStandby = bmp?.copy(Bitmap.Config.ARGB_8888, false); pendingStandbySet = true }
    }

    /**
     * Sustituye las salidas. Las que siguen (misma superficie) conservan sus gráficos; las nuevas se conectan y las que
     * sobran se desconectan antes de volver (la superficie se puede liberar justo después).
     */
    fun setTargets(targets: List<Target>) {
        sync {
            val keep = outs.filter { o -> targets.any { it.surface === o.t.surface && it.width == o.t.width && it.height == o.t.height && it.role == o.t.role } }
            outs.filterNot { it in keep }.forEach { destroyOut(it) }
            val added = targets.filter { t -> keep.none { it.t.surface === t.surface } }.mapNotNull { t -> createOut(t) }
            // Primero los codificadores y al final la vista previa (su intercambio puede esperar a la pantalla).
            outs = (keep + added).sortedBy { if (it.isPreview) 1 else 0 }
            makeCurrent(null)
            AppLog.i("Compositor: salidas " + (if (outs.isEmpty()) "ninguna" else outs.joinToString(" + ") { "${it.t.role.name.lowercase()} ${it.t.width}x${it.t.height}" }))
        }
    }

    /** Tamaños de las salidas que llevan gráficos (codificadores), en el orden de [setOverlay]. */
    fun overlaySizes(): List<Pair<Int, Int>> = outs.filterNot { it.isPreview }.map { it.t.width to it.t.height }

    /** Sustituye la capa de gráficos de la salida [index] de [overlaySizes] (null = sin gráficos). Seguro desde cualquier hilo. */
    fun setOverlay(index: Int, bmp: Bitmap?) {
        val o = outs.filterNot { it.isPreview }.getOrNull(index) ?: return
        synchronized(this) { o.pending?.recycle(); o.pending = bmp?.copy(Bitmap.Config.ARGB_8888, false); o.pendingSet = true }
    }

    val hasEncoderTargets: Boolean get() = outs.any { !it.isPreview }

    /** Libera EGL, las entradas y el hilo (espera hasta 2 s). */
    fun release() {
        if (released) return
        released = true
        val done = CountDownLatch(1)
        val posted = handler.post {
            try {
                inputs.forEach { releaseInput(it) }
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    outs.forEach { if (it.egl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, it.egl) }
                    if (idleEgl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, idleEgl)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
                idleSurface?.release(); idleSt?.release()
            } catch (e: Exception) { AppLog.w("Error al liberar el compositor", e) }
            outs = emptyList()
            display = EGL14.EGL_NO_DISPLAY
            thread.quitSafely()
            done.countDown()
        }
        if (posted && Thread.currentThread() != thread) done.await(2, TimeUnit.SECONDS)
    }

    // ------------------------------------------------------------------ hilo GL

    /** Ejecuta [block] en el hilo GL y espera (hasta 3 s). Devuelve el error, si lo hubo. */
    private fun sync(block: () -> Unit): Throwable? {
        if (Thread.currentThread() == thread) return try { block(); null } catch (t: Throwable) { t }
        val done = CountDownLatch(1)
        var error: Throwable? = null
        if (!handler.post { try { block() } catch (t: Throwable) { error = t } finally { done.countDown() } }) return IllegalStateException("compositor detenido")
        if (!done.await(3, TimeUnit.SECONDS)) AppLog.w("Compositor: la operación tardó más de 3 s")
        error?.let { AppLog.w("Compositor: ${it.message}", it) }
        return error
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
        config = configs[0]
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        // Superficie de reposo: una SurfaceTexture propia que nadie consume (misma configuración que las salidas).
        idleSt = SurfaceTexture(0).apply { setDefaultBufferSize(16, 16) }
        idleSurface = Surface(idleSt)
        idleEgl = EGL14.eglCreateWindowSurface(display, config, idleSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(idleEgl != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface (reposo)" }
        check(EGL14.eglMakeCurrent(display, idleEgl, idleEgl, context)) { "eglMakeCurrent" }

        progOes = program(VS, FS_OES)
        prog2d = program(VS, FS_2D)
        val t = IntArray(3); GLES20.glGenTextures(3, t, 0)
        inputs[0].tex = t[0]; inputs[1].tex = t[1]; standbyTex = t[2]
        for (i in inputs) { GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, i.tex); texParams(GLES11Ext.GL_TEXTURE_EXTERNAL_OES) }
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, standbyTex); texParams(GLES20.GL_TEXTURE_2D)
        nextTickMs = SystemClock.uptimeMillis()
        handler.post(tick)
        AppLog.i("Compositor activo (OpenGL ES ${ver[0]}.${ver[1]}): 2 entradas de vídeo + imagen de espera, ${1_000_000_000L / periodNs} fps")
    }

    private fun createOut(t: Target): Out? {
        val o = Out(t)
        o.egl = EGL14.eglCreateWindowSurface(display, config, t.surface, intArrayOf(EGL14.EGL_NONE), 0)
        if (o.egl == EGL14.EGL_NO_SURFACE) { AppLog.w("Compositor: no se pudo conectar la salida ${t.width}x${t.height} (${t.role})"); return null }
        if (!o.isPreview) {
            val tx = IntArray(1); GLES20.glGenTextures(1, tx, 0)
            o.overlayTex = tx[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, o.overlayTex); texParams(GLES20.GL_TEXTURE_2D)
        } else if (EGL14.eglMakeCurrent(display, o.egl, o.egl, context)) {
            // La vista previa no debe frenar al codificador esperando el refresco de la pantalla.
            EGL14.eglSwapInterval(display, 0)
        }
        return o
    }

    private fun destroyOut(o: Out) {
        makeCurrent(null)
        if (o.overlayTex != 0) GLES20.glDeleteTextures(1, intArrayOf(o.overlayTex), 0)
        if (o.egl != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, o.egl)
        o.egl = EGL14.EGL_NO_SURFACE
        synchronized(this) { o.pending?.recycle(); o.pending = null }
    }

    private fun releaseInput(inp: Input) {
        inp.generation++
        inp.st?.setOnFrameAvailableListener(null)
        inp.surface?.release(); inp.st?.release()
        inp.surface = null; inp.st = null
        inp.available = false; inp.hasFrame = false
    }

    private fun makeCurrent(o: Out?): Boolean {
        if (display == EGL14.EGL_NO_DISPLAY) return false
        val s = o?.egl ?: idleEgl
        return EGL14.eglMakeCurrent(display, s, s, context)
    }

    /** Fuente cuyo ritmo marca la salida: la principal, si está al aire y entrega imagen. */
    private fun leadSlot(): Int? {
        val sc = scene
        if (sc.standby) return null
        return sc.program
    }

    private fun onFrame(inp: Input) {
        inp.available = true
        inp.frames++
        if (released) return
        if (leadSlot() == inp.slot) {
            lastLeadNs = System.nanoTime()
            drawFrame(inp.slot)
        }
    }

    /** Fotogramas propios: STANDBY o fuente principal sin imagen nueva durante más de STALL_NS (400 ms). */
    private val tick = object : Runnable {
        override fun run() {
            if (released) return
            val now = System.nanoTime()
            val lead = leadSlot()
            // En STANDBY se dibuja en cada periodo. Con una fuente al aire solo si lleva más de STALL_NS sin entregar
            // (desconectada o reabriéndose): un retraso puntual de la fuente no genera fotogramas repetidos, que costarían
            // codificación (y decodificación en NDI/OMT) sin aportar imagen nueva.
            if (lead == null || (now - lastLeadNs > STALL_NS && clock.tickDue(now, lastDrawNs))) drawFrame(null)
            nextTickMs += periodNs / 1_000_000
            val nowMs = SystemClock.uptimeMillis()
            if (nextTickMs < nowMs - 100) nextTickMs = nowMs
            handler.postAtTime(this, nextTickMs)
        }
    }

    // Al final de las propiedades: setup() usa [tick] y el resto de campos ya inicializados.
    init {
        val err = sync { setup() }
        if (err != null) { release(); throw IllegalStateException("No se pudo iniciar el compositor de vídeo: ${err.message}", err) }
    }

    /** Compone un fotograma. [lead] = entrada que lo provoca (su marca de tiempo se conserva) o null (fotograma propio). */
    private fun drawFrame(lead: Int?) {
        if (display == EGL14.EGL_NO_DISPLAY || released) return
        try {
            makeCurrent(null)
            for (inp in inputs) {
                val st = inp.st ?: continue
                if (!inp.available) continue
                inp.available = false
                st.updateTexImage()
                st.getTransformMatrix(inp.matrix)
                inp.lastSourceNs = st.timestamp
                if (!inp.hasFrame) AppLog.i("Compositor: primer fotograma de la Fuente ${inp.slot + 1}")
                inp.hasFrame = true
            }
            if (pendingStandbySet) synchronized(this) {
                val b = pendingStandby
                if (b != null) {
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, standbyTex)
                    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0)
                    standbyW = b.width; standbyH = b.height
                    b.recycle()
                } else { standbyW = 0; standbyH = 0 }
                pendingStandby = null; pendingStandbySet = false
            }
            if (outs.isEmpty()) return
            val now = System.nanoTime()
            val ts = if (lead != null && inputs[lead].hasFrame) {
                val inp = inputs[lead]
                val mono = if (inp.lastSourceNs > 0) inp.aligner.toCommonUs(inp.lastSourceNs / 1000) * 1000 else 0L
                clock.onSourceFrame(mono, now)
            } else clock.onTick(now)
            val sc = scene
            frameNo++
            // La vista previa nunca debe retrasar a los codificadores: si componer ocupa más de medio periodo, se
            // actualiza solo uno de cada dos fotogramas (en un teléfono normal se dibuja siempre).
            val skipPreview = drawCostNs > periodNs / 2 && frameNo % 2 == 0L
            for (o in outs) {
                if (o.isPreview && skipPreview) continue
                if (!makeCurrent(o)) continue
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
                render(o, sc)
                if (!o.isPreview) EGLExt.eglPresentationTimeANDROID(display, o.egl, ts)
                EGL14.eglSwapBuffers(display, o.egl)
            }
            lastDrawNs = now
            drawCostNs = (drawCostNs * 7 + (System.nanoTime() - now)) / 8
            framesComposited++
        } catch (e: Exception) {
            AppLog.w("Error al componer un fotograma", e)
        }
    }

    private fun render(o: Out, sc: SceneState) {
        val w = o.t.width; val h = o.t.height
        GLES20.glDisable(GLES20.GL_BLEND)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val full = PixelRect(0, 0, w, h)
        if (sc.standby) {
            if (standbyW > 0) {
                val r = PipLayout.containRect(standbyW, standbyH, w, h)
                GLES20.glViewport(r.x, r.glY(h), r.width, r.height)
                draw(prog2d, GLES20.GL_TEXTURE_2D, standbyTex, OVERLAY_FLIP)
            }
            // Solo en la vista previa: la fuente principal en pequeño, para encuadrar antes de pasar a EN VIVO.
            if (o.isPreview && inputs[sc.program].hasFrame) drawInset(o, inputs[sc.program], PipLayout.pipRect(w, h, PipPosition.BOTTOM_RIGHT, 0.25f))
        } else {
            val main = inputs[sc.program]
            if (main.hasFrame) drawInput(o, main, full)
            val sec = inputs[sc.secondary]
            if (sc.pip && sec.hasFrame) drawInset(o, sec, PipLayout.pipRect(w, h, sc.pipPosition, sc.pipSize))
        }
        if (o.hasOverlay) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glEnable(GLES20.GL_BLEND)
            // El mapa de bits de Android tiene alfa premultiplicado.
            GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
            draw(prog2d, GLES20.GL_TEXTURE_2D, o.overlayTex, OVERLAY_FLIP)
            GLES20.glDisable(GLES20.GL_BLEND)
        }
    }

    /** Ventana superpuesta con borde blanco. */
    private fun drawInset(o: Out, inp: Input, r: PixelRect) {
        val h = o.t.height
        val b = PipLayout.borderPx(o.t.width, h)
        val f = r.outset(b)
        GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        GLES20.glScissor(f.x, f.glY(h), f.width, f.height)
        GLES20.glClearColor(1f, 1f, 1f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
        drawInput(o, inp, r)
    }

    /**
     * Dibuja una fuente en [r] (coordenadas de la salida, origen arriba a la izquierda) rellenándolo sin deformar:
     * giro de la fuente (o solo la inversión vertical) × recorte central a la proporción de [r].
     */
    private fun drawInput(o: Out, inp: Input, r: PixelRect) {
        val rotate = applySourceRotation
        // Teléfono en horizontal: no se aplica la matriz de la SurfaceTexture, porque la cámara añade en ella el giro
        // del sensor (90°) pensado para pantallas en vertical. Se dibuja el búfer tal cual (solo se invierte v).
        val base = if (rotate) inp.matrix else OVERLAY_FLIP
        val (cw, ch) = Framing.contentAspect(inp.width, inp.height, rotate && Framing.swapsAxes(base))
        val (sx, sy) = Framing.cropScale(cw, ch, r.width, r.height)
        if (!o.cropLogged && r.width == o.t.width && (sx < 0.999f || sy < 0.999f)) {
            o.cropLogged = true
            AppLog.i("Salida ${o.t.width}x${o.t.height}: recorte central de la imagen %.0f %% del ancho × %.0f %% del alto".format(sx * 100, sy * 100))
        }
        GLES20.glViewport(r.x, r.glY(o.t.height), r.width, r.height)
        draw(progOes, GLES11Ext.GL_TEXTURE_EXTERNAL_OES, inp.tex, Framing.multiply(base, Framing.cropMatrix(sx, sy)))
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
        /** Sin fotogramas de la fuente al aire durante este tiempo, el compositor entrega los suyos (último fotograma). */
        private const val STALL_NS = 400_000_000L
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
