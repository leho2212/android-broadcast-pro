package com.broadcastpro.app.engine

import android.app.ActivityManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.broadcastpro.app.audio.AudioEngine
import com.broadcastpro.app.capture.CameraEngine
import com.broadcastpro.app.capture.SourceListener
import com.broadcastpro.app.capture.UsbCaptureEngine
import com.broadcastpro.app.capture.VideoSource
import com.broadcastpro.app.encode.MediaClock
import com.broadcastpro.app.encode.VideoEncoder
import com.broadcastpro.app.net.LocalInterface
import com.broadcastpro.app.net.NetworkManager
import com.broadcastpro.app.net.Route
import com.broadcastpro.app.settings.SrtMode
import com.broadcastpro.core.net.Direction
import com.broadcastpro.app.output.NdiSupport
import com.broadcastpro.app.output.OmtOutput
import com.broadcastpro.app.output.OmtSupport
import com.broadcastpro.app.output.SrtOutput
import com.broadcastpro.app.settings.AudioInput
import com.broadcastpro.app.settings.Protocol
import com.broadcastpro.app.settings.SourceRef
import com.broadcastpro.app.settings.StreamSettings
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.output.OutputSink
import com.broadcastpro.core.output.SinkState
import com.broadcastpro.core.output.StreamHub
import com.broadcastpro.core.rtp.RtpUdpOutput
import com.broadcastpro.core.rtsp.RtspServer
import com.broadcastpro.core.stats.TransportStats
import com.broadcastpro.core.video.Framing
import java.io.File

/** Estado global mostrado por la interfaz y la notificación. */
enum class Tally { IDLE, LIVE, CONNECTED, DISCONNECTED, ERROR }

data class OutputStatus(val name: String, val state: SinkState, val message: String?, val endpoint: String, val stats: TransportStats.Snapshot)

data class EngineStatus(
    val previewing: Boolean,
    val broadcasting: Boolean,
    val tally: Tally,
    val sourceDescription: String,
    val sourceMessage: String?,
    val encoderInfo: String,
    val videoFramesEncoded: Long,
    val outputs: List<OutputStatus>,
    val audioPeakDb: Float,
    val audioRmsDb: Float,
    val audioMuted: Boolean,
    val audioDevice: String,
    val localInterface: LocalInterface?,
    /** Red por la que sale (o saldría) la salida principal. */
    val route: String,
    /** Avisos de red que no impiden transmitir (p. ej. IP privada por datos móviles). */
    val networkWarnings: List<String>,
    val lastError: String?,
    /** Calidad automática: bitrate actual frente al configurado y estado de la red ("" si está desactivada). */
    val qualityInfo: String,
    val sdpFile: File?,
    val uptimeSec: Long,
    /** Escena al aire (STANDBY / EN VIVO, fuente principal, PiP); "" sin compositor. */
    val sceneInfo: String = "",
    /** Estado de la Fuente 2 (null = desactivada). */
    val source2Info: String? = null,
)

/**
 * Orquestador: fuente de vídeo → codificador H.264 + audio AAC → StreamHub → salidas.
 * La captura y la codificación no conocen el protocolo: cada protocolo es una
 * implementación de OutputSink. Una única codificación alimenta una o dos salidas.
 */
class BroadcastEngine(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    val network = NetworkManager(context)

    var settings: StreamSettings = StreamSettings.load(context); private set
    /** Fuente 1 (USB-C / la elegida en CAMBIAR FUENTE) y Fuente 2 (cámara integrada del teléfono). */
    private val sources = arrayOfNulls<VideoSource>(2)
    private var source: VideoSource?
        get() = sources[0]
        set(v) { sources[0] = v }
    private var previewSurface: Surface? = null
    private var previewW = 1280; private var previewH = 720
    private var encoder: VideoEncoder? = null
    /** Segundo codificador 9:16 para TikTok/Instagram cuando a la vez hay destinos horizontales (YouTube/Facebook). */
    private var vEncoder: VideoEncoder? = null
    @Volatile private var vHub: StreamHub? = null
    /** Última configuración de audio (para el codificador vertical que se añade en directo). */
    @Volatile private var lastAudioConfig: com.broadcastpro.core.media.AudioConfig? = null
    private var vBitrateBps = 0
    private val overlayBitmaps = arrayOfNulls<android.graphics.Bitmap>(2)
    /** Calidad automática según la red (null = desactivada) y factor de la protección térmica. */
    private var abr: com.broadcastpro.core.net.AdaptiveBitrate? = null
    private var abrReason = ""
    private var abrLastLogMs = 0L
    private var thermalFactor = 1.0
    private var mainBitrateBps = 0
    private val abrPrev = HashMap<OutputSink, LongArray>()
    private val abrTick = object : Runnable { override fun run() { adaptBitrate(); if (abr != null) main.postDelayed(this, 1000) } }
    private var audio: AudioEngine? = null
    private var hub: StreamHub? = null
    private val outputMessages = HashMap<String, String?>()
    private var sourceMessage: String? = null
    private var lastError: String? = null
    private var wantSource = false
    private var broadcasting = false
    private var startedAtNs = 0L
    private var iface: LocalInterface? = null
    private val routes = HashMap<Protocol, Route>()
    private var routeWarnings: List<String> = emptyList()
    private var processBound = false
    /**
     * Compositor OpenGL entre las fuentes y el codificador: existe mientras hay fuentes abiertas (vista previa y directo).
     * Mezcla Fuente 1, Fuente 2 (PiP) e imagen de espera antes de codificar. null solo si el teléfono no tiene OpenGL ES 2
     * utilizable: entonces la Fuente 1 escribe directamente en el codificador, como antes, sin STANDBY ni PiP.
     */
    private var compositor: com.broadcastpro.app.overlay.GlCompositor? = null
    private var compositorError: String? = null
    /** Preferencias de producción (Fuente 2, PiP, STANDBY al iniciar), guardadas entre sesiones. */
    var production: com.broadcastpro.app.production.ProductionState = com.broadcastpro.app.production.ProductionState.load(context); private set
    /** Lo que sale al aire ahora: STANDBY o EN VIVO, fuente principal y PiP. */
    var scene: com.broadcastpro.core.video.SceneState = com.broadcastpro.core.video.SceneState(
        pipPosition = production.pipPosition, pipSize = production.pipSize); private set
    private var source2Message: String? = null
    private var source2Failures = 0
    private val overlayRenderer = com.broadcastpro.app.overlay.OverlayRenderer(context)
    /** Estado de los gráficos sobre la imagen (se aplica en directo). */
    var overlay: com.broadcastpro.app.overlay.OverlayState = com.broadcastpro.app.overlay.OverlayState.load(context); private set
    /** Última capa de gráficos dibujada (para mostrarla sobre la vista previa). */
    @Volatile var overlayPreview: android.graphics.Bitmap? = null; private set
    var overlayVersion = 0; private set
    private val overlayTick = object : Runnable { override fun run() { pushOverlay() } }
    private var sdpFile: File? = null
    @Volatile private var audioMuted = false
    var onStatusChanged: (() -> Unit)? = null

    // ----------------------------------------------------------------- fuente

    fun applySettings(s: StreamSettings) {
        val sourceChanged = s.source != settings.source || s.width != settings.width || s.height != settings.height || s.fps != settings.fps
        val fpsChanged = s.fps != settings.fps
        settings = s
        s.save(context)
        if (sourceChanged && !broadcasting) {
            if (fpsChanged && compositor != null) restartAllSources() else restartSource()
        }
        notifyChanged()
    }

    /**
     * Cambia la fuente (también en directo): la nueva fuente se conecta a la misma
     * superficie del codificador, así que las salidas no se interrumpen.
     */
    fun switchSource(ref: SourceRef, width: Int = settings.width, height: Int = settings.height, fps: Int = settings.fps) {
        settings = settings.copy(source = ref, width = width, height = height, fps = fps)
        settings.save(context)
        wantSource = true
        restartSource()
        encoder?.requestKeyFrame()
    }

    /** Sin compositor (sin OpenGL), la Fuente 1 escribe directamente en la vista previa y en el codificador. */
    private fun attachDirect() {
        if (compositor == null) source?.setSurfaces(previewSurface, encoder?.inputSurface)
    }

    /** Cambia los gráficos (también en directo). */
    fun setOverlay(o: com.broadcastpro.app.overlay.OverlayState) {
        overlay = o
        o.save(context)
        pushOverlay()
    }

    val overlayActive: Boolean get() = compositor != null

    private fun pushOverlay() {
        main.removeCallbacks(overlayTick)
        val o = overlay
        val visible = o.enabled && o.anyVisible
        // Una capa por salida, dibujada a su tamaño (horizontal y/o vertical); la primera se muestra en la vista previa.
        val c = compositor
        val sizes = c?.overlaySizes()?.takeIf { it.isNotEmpty() } ?: listOf(active.mainWidth to active.mainHeight)
        sizes.take(overlayBitmaps.size).forEachIndexed { i, (w, h) ->
            val bmp = if (visible) overlayRenderer.render(o, w, h, overlayBitmaps[i]) else null
            overlayBitmaps[i] = bmp
            c?.setOverlay(i, bmp)
        }
        overlayPreview = overlayBitmaps[0]
        overlayVersion++
        if (o.enabled && o.animated) main.postDelayed(overlayTick, 1000 - System.currentTimeMillis() % 1000)
        notifyChanged()
    }

    /** Superficie de la vista previa (null al destruirse) y su tamaño en píxeles. */
    fun setPreviewSurface(surface: Surface?, width: Int = previewW, height: Int = previewH) {
        previewSurface = surface
        if (width > 0 && height > 0) { previewW = width; previewH = height }
        if (compositor != null) updateTargets() else attachDirect()
    }

    fun startPreview() {
        wantSource = true
        if (source == null) restartSource()
        if (sources[1] == null && production.source2Enabled) openSlot(1)
    }

    fun stopPreview() {
        if (broadcasting) return
        wantSource = false
        closeAllSources()
        notifyChanged()
    }

    private fun closeAllSources() {
        for (i in sources.indices) { sources[i]?.close(); sources[i] = null }
        compositor?.release(); compositor = null
        compositorError = null
    }

    /** Fuente cuyos controles de imagen se muestran: la principal (la que está al aire). */
    val currentSource: VideoSource? get() = sources[scene.program] ?: source
    /** Fuente 2 (cámara del teléfono), si está abierta. */
    val source2: VideoSource? get() = sources[1]
    /** true si alguna fuente es una cámara del teléfono (tipo del servicio en primer plano). */
    val usesPhoneCamera: Boolean get() = sources.any { it is CameraEngine }
    /** Motivo por el que no hay STANDBY / PiP (sin OpenGL), o null. */
    val productionUnavailable: String? get() = if (compositor == null && wantSource && compositorError != null) compositorError else null

    private fun createSource(ref: SourceRef?): VideoSource? {
        return when (ref?.type) {
            SourceRef.Type.UVC -> UsbCaptureEngine.list(context).firstOrNull { it.key == ref.id }?.let { UsbCaptureEngine(context, it) }
            SourceRef.Type.CAMERA2 -> CameraEngine(context, ref.id)
            SourceRef.Type.TEST -> com.broadcastpro.app.capture.TestPatternSource(inverted = ref.id == "bars2")
            null -> CameraEngine.list(context).firstOrNull { !it.isFront }?.let { CameraEngine(context, it.id) }
                ?: CameraEngine.list(context).firstOrNull()?.let { CameraEngine(context, it.id) }
        }
    }

    /** Crea el compositor si aún no existe (con las fuentes abiertas vive también fuera del directo, para la vista previa). */
    private fun ensureCompositor(): com.broadcastpro.app.overlay.GlCompositor? {
        compositor?.let { return it }
        if (compositorError != null) return null
        return try {
            com.broadcastpro.app.overlay.GlCompositor(settings.fps).also { c ->
                compositor = c
                c.setScene(scene)
                c.setStandbyImage(com.broadcastpro.app.production.StandbyImage.load(context, active.mainWidth, active.mainHeight))
                standbyStamp = com.broadcastpro.app.production.StandbyImage.file(context).let { if (it.exists()) it.lastModified() else 0L }
                updateTargets()
            }
        } catch (e: Exception) {
            AppLog.e("Compositor no disponible", e)
            compositorError = "Compositor OpenGL no disponible (${e.message}): sin STANDBY, PiP ni Fuente 2."
            null
        }
    }

    /**
     * Conecta al compositor las salidas actuales: codificador principal, codificador vertical (si existe) y vista previa.
     * Se hace en caliente: las fuentes siguen conectadas a sus entradas y nada se reinicia.
     */
    private fun updateTargets(): String? {
        val c = compositor ?: return compositorError ?: "sin compositor OpenGL"
        val s = active
        val list = listOfNotNull(
            encoder?.let { com.broadcastpro.app.overlay.GlCompositor.Target(it.inputSurface, s.mainWidth, s.mainHeight, com.broadcastpro.app.overlay.GlCompositor.Role.MAIN) },
            vEncoder?.let { com.broadcastpro.app.overlay.GlCompositor.Target(it.inputSurface, s.verticalWidth, s.verticalHeight, com.broadcastpro.app.overlay.GlCompositor.Role.VERTICAL) },
            previewSurface?.takeIf { it.isValid }?.let { com.broadcastpro.app.overlay.GlCompositor.Target(it, previewW, previewH, com.broadcastpro.app.overlay.GlCompositor.Role.PREVIEW) },
        )
        c.applySourceRotation = s.phoneVertical
        c.setTargets(list)
        overlayBitmaps.fill(null)
        pushOverlay()
        encoder?.requestKeyFrame(); vEncoder?.requestKeyFrame()
        return null
    }

    private fun restartSource() = openSlot(0)

    /** Cierra y vuelve a abrir las dos fuentes con un compositor nuevo (cambio de FPS sin transmisión). */
    private fun restartAllSources() {
        closeAllSources()
        if (!wantSource) return
        openSlot(0)
        if (production.source2Enabled) openSlot(1)
    }

    /**
     * Abre la fuente de la entrada [slot] (0 = Fuente 1, 1 = Fuente 2) y la conecta a su entrada del compositor. En directo
     * no toca el codificador: mientras la fuente se abre, el compositor sigue entregando fotogramas.
     */
    private fun openSlot(slot: Int) {
        sources[slot]?.close(); sources[slot] = null
        compositor?.closeInput(slot)
        if (!wantSource) return
        if (slot == 1) { openSource2(); return }
        val s = try { createSource(settings.source) } catch (e: Exception) { AppLog.e("Fuente no disponible", e); null }
        if (s == null) {
            sourceMessage = "Fuente 1 no disponible. Conecta la capturadora o elige otra cámara en CAMBIAR FUENTE."
            ensureCompositor()
            notifyChanged()
            return
        }
        if (s is CameraEngine) adaptToCamera(s)
        source = s
        sourceMessage = "Abriendo ${s.description}…"
        try {
            s.open(settings.width, settings.height, settings.fps, sourceListener)
            val c = ensureCompositor()
            if (c != null) s.setSurfaces(null, c.resetInput(0, settings.width, settings.height))
            else s.setSurfaces(previewSurface, encoder?.inputSurface)
        } catch (e: Exception) {
            AppLog.e("No se pudo abrir la fuente", e)
            sourceMessage = e.message
            lastError = e.message
        }
        notifyChanged()
    }

    /** Fuente 2: cámara integrada (frontal o trasera) o, en pruebas automáticas, una segunda señal de prueba. */
    private fun openSource2() {
        val c = ensureCompositor()
        if (c == null) { source2Message = compositorError; notifyChanged(); return }
        val p = production
        val src: VideoSource
        var w = settings.width; var h = settings.height; var f = settings.fps
        if (p.source2Test) {
            src = com.broadcastpro.app.capture.TestPatternSource(inverted = true)
        } else {
            val usedBySource1 = (source as? CameraEngine)?.cameraId
            val cams = try { CameraEngine.list(context).filter { !it.isExternal } } catch (_: Exception) { emptyList() }
            val facing = if (p.source2Front) "frontal" else "trasera"
            val pick = cams.firstOrNull { it.isFront == p.source2Front && it.id != usedBySource1 }
            if (pick == null) {
                source2Message = if (cams.any { it.isFront == p.source2Front }) "La cámara $facing ya es la Fuente 1. Elija la otra cámara para la Fuente 2."
                                 else "Este teléfono no tiene cámara $facing."
                AppLog.w("Fuente 2: $source2Message")
                notifyChanged(); return
            }
            if (usedBySource1 != null && !concurrentAllowed(usedBySource1, pick.id)) {
                source2Message = "Este teléfono no permite usar dos cámaras integradas a la vez. Use una capturadora USB-C como Fuente 1."
                AppLog.w("Fuente 2: $source2Message")
                notifyChanged(); return
            }
            val cam = CameraEngine(context, pick.id)
            val d = cam.descriptor
            val size = listOf(w to h, 1920 to 1080, 1280 to 720).firstOrNull { d.sizes.contains(it) }
                ?: d.sizes.firstOrNull { it.first * 9 == it.second * 16 } ?: d.sizes.firstOrNull()
            if (size == null) { source2Message = "La cámara $facing no ofrece ningún tamaño de vídeo."; notifyChanged(); return }
            w = size.first; h = size.second
            if (!d.supportsFps(f)) f = if (d.supportsFps(30)) 30 else d.fpsRanges.maxOfOrNull { it.upper } ?: 30
            src = cam
        }
        sources[1] = src
        source2Message = "Abriendo ${src.description}…"
        try {
            src.open(w, h, f, source2Listener)
            src.setSurfaces(null, c.resetInput(1, w, h))
            AppLog.i("Fuente 2: ${src.description} ${w}x$h@$f")
        } catch (e: Exception) {
            AppLog.e("No se pudo abrir la Fuente 2", e)
            source2Message = "No se pudo abrir la Fuente 2: ${e.message}"
            sources[1]?.close(); sources[1] = null
        }
        notifyChanged()
    }

    /** Dos cámaras integradas a la vez solo si Android lo declara (Android 11+, getConcurrentCameraIds). */
    private fun concurrentAllowed(a: String, b: String): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        return try {
            val m = context.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
            m.concurrentCameraIds.any { it.contains(a) && it.contains(b) }
        } catch (_: Exception) { false }
    }

    private val source2Listener = object : SourceListener {
        override fun onSourceStarted(description: String) = main.post {
            source2Message = null
            source2Failures = 0
            AppLog.i("Fuente 2 activa: $description")
            notifyChanged()
        }.let {}
        override fun onSourceDisconnected(reason: String) = main.post {
            source2Failures++
            if (source2Failures > 3) {
                source2Message = "Fuente 2: $reason. No se pudo recuperar (¿otra app usa la cámara o el teléfono no admite dos cámaras a la vez?). Vuelva a activarla."
                AppLog.w(source2Message!!)
                sources[1]?.close(); sources[1] = null
                compositor?.closeInput(1)
            } else {
                source2Message = "Fuente 2: $reason. Reintentando…"
                main.postDelayed({ if (wantSource && production.source2Enabled && source2Message != null) openSlot(1) }, 2000)
            }
            notifyChanged()
        }.let {}
        override fun onSourceError(message: String) = main.post {
            source2Message = "Fuente 2: $message"
            notifyChanged()
        }.let {}
    }

    // ----------------------------------------------------------- producción

    /** Aplica la escena al compositor (siguiente fotograma) y la registra. No toca codificador ni salidas. */
    private fun applyScene(s: com.broadcastpro.core.video.SceneState) {
        if (s == scene) return
        scene = s
        compositor?.setScene(s)
        AppLog.i("Escena: ${s.describe()}" + if (broadcasting) " (sin cortar la transmisión)" else "")
        notifyChanged()
    }

    private fun needCompositor(): String? = if (ensureCompositor() == null) (compositorError ?: "Compositor OpenGL no disponible") else null

    /** STANDBY (imagen de espera) o EN VIVO (fuente principal), también en directo. */
    fun setStandby(on: Boolean): String? {
        needCompositor()?.let { return it }
        applyScene(scene.copy(standby = on))
        return null
    }

    /** Toda transmisión empieza en STANDBY. */
    fun setStandbyOnStart(on: Boolean) { production = production.copy(standbyOnStart = on).also { it.save(context) }; notifyChanged() }

    private var standbyStamp = -1L

    /** Recarga la imagen de espera si cambió (tras elegir otra en la galería o quitarla en Configuración). */
    fun reloadStandbyImage(force: Boolean = false) {
        val f = com.broadcastpro.app.production.StandbyImage.file(context)
        val stamp = if (f.exists()) f.lastModified() else 0L
        if (!force && stamp == standbyStamp) return
        standbyStamp = stamp
        compositor?.setStandbyImage(com.broadcastpro.app.production.StandbyImage.load(context, active.mainWidth, active.mainHeight))
        AppLog.i("Imagen de STANDBY actualizada" + if (stamp != 0L) "" else " (cartel por defecto)")
        notifyChanged()
    }

    /** Cambio directo de fuente: [slot] 0 = Fuente 1 (USB-C), 1 = Fuente 2 (cámara). Instantáneo, también en directo. */
    fun setProgram(slot: Int): String? {
        needCompositor()?.let { return it }
        if (slot == 1 && sources[1] == null) return source2Message ?: "Active primero la Fuente 2 (cámara del teléfono)."
        if (slot == 0 && source == null) return sourceMessage ?: "La Fuente 1 no está disponible."
        applyScene(scene.copy(program = slot, standby = false))
        return null
    }

    fun setPip(on: Boolean): String? {
        needCompositor()?.let { return it }
        if (on && sources[scene.secondary] == null) return if (scene.secondary == 1) (source2Message ?: "Active primero la Fuente 2 (cámara del teléfono) para el PiP.")
                                                          else (sourceMessage ?: "La Fuente 1 no está disponible para el PiP.")
        applyScene(scene.copy(pip = on))
        return null
    }

    /** Intercambia la fuente principal y la ventana secundaria. */
    fun swapPip(): String? {
        needCompositor()?.let { return it }
        if (sources[scene.secondary] == null) return "Hacen falta las dos fuentes para intercambiarlas."
        applyScene(scene.swapped())
        return null
    }

    fun setPipPosition(p: com.broadcastpro.core.video.PipPosition) {
        production = production.copy(pipPosition = p).also { it.save(context) }
        applyScene(scene.copy(pipPosition = p))
    }

    fun setPipSize(size: Float) {
        val s = com.broadcastpro.core.video.PipLayout.clampSize(size)
        production = production.copy(pipSize = s).also { it.save(context) }
        applyScene(scene.withPipSize(s))
    }

    /**
     * Activa o desactiva la Fuente 2 (cámara del teléfono) y elige frontal o trasera. Se puede hacer en directo: la
     * cámara se abre en su propia entrada del compositor sin tocar la Fuente 1 ni la transmisión.
     */
    fun setSource2(enabled: Boolean, front: Boolean = production.source2Front, test: Boolean = production.source2Test): String? {
        needCompositor()?.let { return it }
        val changed = enabled != production.source2Enabled || front != production.source2Front || test != production.source2Test
        production = production.copy(source2Enabled = enabled, source2Front = front, source2Test = test).also { it.save(context) }
        source2Failures = 0
        if (!enabled) {
            sources[1]?.close(); sources[1] = null
            compositor?.closeInput(1)
            source2Message = null
            if (scene.program == 1 || scene.pip) applyScene(scene.copy(program = if (scene.program == 1) 0 else scene.program, pip = false))
            AppLog.i("Fuente 2 desactivada")
        } else if (changed || sources[1] == null) {
            wantSource = true
            openSlot(1)
        }
        notifyChanged()
        return null
    }

    fun source2Status(): String = when {
        !production.source2Enabled -> "desactivada"
        source2Message != null -> source2Message!!
        sources[1] != null -> sources[1]!!.description + if (compositor?.inputHasSignal(1) == true) "" else " (esperando imagen)"
        else -> "—"
    }

    /**
     * Si la cámara elegida no admite la resolución o los FPS guardados, se elige la mejor
     * combinación real (1080p → 720p → 4K) en lugar de fallar, y se informa en el registro.
     */
    private fun adaptToCamera(cam: CameraEngine) {
        val d = cam.descriptor
        var w = settings.width; var h = settings.height; var f = settings.fps
        if (!d.sizes.contains(w to h)) {
            val pick = listOf(1920 to 1080, 1280 to 720, 3840 to 2160).firstOrNull { d.sizes.contains(it) && VideoEncoder.supports(it.first, it.second, 30) }
                ?: d.sizes.firstOrNull { it.first * 9 == it.second * 16 && VideoEncoder.supports(it.first, it.second, 30) }
                ?: d.sizes.firstOrNull()
            if (pick != null) { w = pick.first; h = pick.second }
        }
        if (!d.supportsFps(f)) f = if (d.supportsFps(30)) 30 else d.fpsRanges.maxOfOrNull { it.upper } ?: 30
        if (w != settings.width || h != settings.height || f != settings.fps) {
            AppLog.w("${d.label} no admite ${settings.width}x${settings.height}@${settings.fps}; se usa ${w}x$h@$f")
            settings = settings.copy(width = w, height = h, fps = f)
            settings.save(context)
        }
    }

    private val sourceListener = object : SourceListener {
        override fun onSourceStarted(description: String) = main.post {
            sourceMessage = null
            AppLog.i("Fuente activa: $description")
            notifyChanged()
        }.let {}
        override fun onSourceDisconnected(reason: String) = main.post {
            sourceMessage = "$reason. Reintentando…"
            notifyChanged()
            scheduleSourceRecovery()
        }.let {}
        override fun onSourceError(message: String) = main.post {
            sourceMessage = message
            lastError = message
            notifyChanged()
        }.let {}
    }

    /** Recupera la fuente tras una interrupción (p. ej. otra app usó la cámara). */
    private fun scheduleSourceRecovery() {
        main.postDelayed({
            if (!wantSource) return@postDelayed
            if (sourceMessage == null) return@postDelayed
            val ref = settings.source
            if (ref?.type == SourceRef.Type.UVC && UsbCaptureEngine.list(context).none { it.key == ref.id }) {
                // La capturadora sigue desconectada: el motor UVC la reabre al reconectarla.
                scheduleSourceRecovery()
                return@postDelayed
            }
            AppLog.i("Intentando recuperar la fuente de vídeo")
            restartSource()
        }, 2000)
    }

    // ----------------------------------------------------------- transmisión

    /** Comprueba si el dispositivo puede mantener dos salidas simultáneas. */
    fun canRunSimultaneous(): Pair<Boolean, String> {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val gb = mi.totalMem / (1024.0 * 1024 * 1024)
        val cores = Runtime.getRuntime().availableProcessors()
        val ok = gb >= 3.5 && cores >= 6 && !am.isLowRamDevice
        return ok to "RAM %.1f GB, %d núcleos%s".format(gb, cores, if (ok) "" else " (se requieren ≥ 4 GB y ≥ 6 núcleos)")
    }

    /** Ajustes forzados al iniciar desde un botón individual (null = los de la configuración, botón INICIAR). */
    private var override: StreamSettings? = null
    /** Ajustes efectivos de la transmisión en curso. */
    private val active: StreamSettings get() = override ?: settings
    /** Clave de cada salida en curso: "RTP", "SRT", "RTSP", "NDI", "OMT" o "RTMP:<n.º de destino>". */
    private val sinkKeys = java.util.concurrent.ConcurrentHashMap<OutputSink, String>()
    /** Envío periódico de fotogramas clave cuando se añade una plataforma a un codificador con GOP > 2 s. */
    private var gopForced = false
    private val gopTick = object : Runnable {
        override fun run() {
            if (!broadcasting || !gopForced) return
            if (allOutputs().any { it is com.broadcastpro.core.rtmp.RtmpOutput }) encoder?.requestKeyFrame()
            main.postDelayed(this, 2000)
        }
    }

    private fun allOutputs(): List<OutputSink> = (hub?.outputs ?: emptyList()) + (vHub?.outputs ?: emptyList())
    private fun keyOf(o: OutputSink): String? = sinkKeys[o]
    private fun protocolOf(key: String): Protocol? =
        if (key.startsWith(RTMP_PREFIX)) Protocol.RTMP else Protocol.values().firstOrNull { it.name == key }
    private fun destOf(key: String): Pair<Int, com.broadcastpro.app.settings.RtmpDestination>? =
        key.removePrefix(RTMP_PREFIX).toIntOrNull()?.let { i -> settings.rtmpDestinations.getOrNull(i)?.let { i to it } }

    /** true si la salida [key] está en curso. */
    fun isOutputActive(key: String): Boolean = allOutputs().any { keyOf(it) == key }
    /** Claves de las salidas en curso, en orden de inicio. */
    fun activeOutputKeys(): List<String> = allOutputs().mapNotNull { keyOf(it) }.distinct()

    /**
     * Una salida que se puede iniciar y detener por separado (botón propio en la pantalla principal).
     * [available]: motivo si este teléfono/APK no la admite. [setup]: qué falta configurar antes de poder iniciarla.
     */
    data class OutputChoice(val key: String, val label: String, val protocol: Protocol, val available: String?, val setup: String? = null)

    /**
     * Salidas con botón individual. En la pantalla principal ([mainScreen]): SRT, NDI, OMT y cada destino de plataforma,
     * con TikTok e Instagram siempre presentes (si falta su URL o clave, el botón lleva a configurarlas). RTP/UDP y RTSP
     * siguen disponibles en Configuración (protocolo principal) y para la automatización de pruebas.
     */
    fun outputChoices(mainScreen: Boolean = true): List<OutputChoice> {
        val s = settings
        val list = mutableListOf<OutputChoice>()
        if (!mainScreen) list += OutputChoice("RTP", "RTP/UDP", Protocol.RTP, null)
        list += OutputChoice("SRT", "SRT ${s.srtMode.label}", Protocol.SRT, null)
        if (!mainScreen) list += OutputChoice("RTSP", "RTSP", Protocol.RTSP, null)
        list += OutputChoice("NDI", "NDI", Protocol.NDI, availability(Protocol.NDI))
        list += OutputChoice("OMT", "OMT", Protocol.OMT, availability(Protocol.OMT))
        s.rtmpDestinations.forEachIndexed { i, d ->
            val setup = when {
                d.url.isBlank() -> "Falta la URL del servidor de ${d.name}."
                d.streamKey.isBlank() -> "Falta la clave de transmisión de ${d.name}."
                else -> null
            }
            list += OutputChoice("$RTMP_PREFIX$i", "${d.name} ${if (d.vertical) "9:16" else "16:9"}", Protocol.RTMP, null,
                setup?.let { "$it ${d.preset.hint}" })
        }
        if (mainScreen) for (p in listOf(com.broadcastpro.app.settings.PlatformPreset.TIKTOK, com.broadcastpro.app.settings.PlatformPreset.INSTAGRAM)) {
            if (s.rtmpDestinations.none { it.preset == p }) list += OutputChoice("$SETUP_PREFIX${p.name}", "${p.label} 9:16", Protocol.RTMP, null,
                "Añada el destino ${p.label} en Configuración → Plataformas. ${p.hint}")
        }
        return list
    }

    /** true si iniciar [key] obliga a rehacer la codificación (transmisión solo vertical y salida horizontal). */
    fun restartNeededFor(key: String): Boolean = broadcasting && !isOutputActive(key) && active.onlyVertical &&
        !(key.startsWith(RTMP_PREFIX) && destOf(key)?.second?.vertical == true)

    /** Ajustes para emitir exactamente las salidas [keys] (las de vMix van con vídeo horizontal; las plataformas, en su orientación). */
    private fun settingsFor(keys: Collection<String>): StreamSettings {
        val rtmp = keys.filter { it.startsWith(RTMP_PREFIX) }.mapNotNull { k -> destOf(k)?.first }.toSet()
        val others = keys.mapNotNull { protocolOf(it) }.filter { it != Protocol.RTMP }.distinct()
        val dests = settings.rtmpDestinations.mapIndexed { i, d -> d.copy(enabled = i in rtmp) }
        return when {
            rtmp.isNotEmpty() -> settings.copy(protocol = Protocol.RTMP, secondaryProtocol = others.firstOrNull(), rtmpDestinations = dests)
            others.isNotEmpty() -> settings.copy(protocol = others.first(), secondaryProtocol = null, rtmpDestinations = dests)
            else -> settings
        }
    }

    private fun isOutputOf(p: Protocol, o: OutputSink) = keyOf(o)?.let { protocolOf(it) } == p
    private fun outputActive(p: Protocol) = allOutputs().any { isOutputOf(p, it) }
    private fun availability(p: Protocol): String? = when (p) {
        Protocol.NDI -> if (NdiSupport.isAvailable) null else NdiSupport.UNAVAILABLE_REASON
        Protocol.OMT -> if (OmtSupport.isAvailable) null else OmtSupport.UNAVAILABLE_REASON
        else -> null
    }

    /** true si alguna salida NDI está funcionando. */
    val ndiActive: Boolean get() = outputActive(Protocol.NDI)
    /** true si la salida OMT está funcionando. */
    val omtActive: Boolean get() = outputActive(Protocol.OMT)
    /** Salida OMT en curso (para mostrar su estado). */
    val omtOutput: OmtOutput? get() = hub?.outputs?.filterIsInstance<OmtOutput>()?.firstOrNull()

    /** NDI y OMT decodifican y recodifican: si añadirlos supera lo recomendado para este teléfono, el motivo; si no, null. */
    fun addWarning(p: Protocol): String? {
        if (!broadcasting || outputActive(p) || (p != Protocol.NDI && p != Protocol.OMT)) return null
        val (ok, why) = canRunSimultaneous()
        return if (ok) null else why
    }
    fun ndiAddWarning(): String? = addWarning(Protocol.NDI)
    fun omtAddWarning(): String? = addWarning(Protocol.OMT)

    /** Botones NDI/OMT (compatibilidad): equivalen a los botones individuales de esas salidas. */
    fun startExtra(p: Protocol, force: Boolean = false): String? = startOutput(p.name, force)
    fun stopExtra(p: Protocol): Boolean = stopOutput(p.name)

    /**
     * Botón individual de una salida. Sin transmisión, empieza a emitir solo por esa salida. Con una transmisión en
     * curso, la añade sin cortar las demás: misma codificación si coincide la orientación, o el codificador vertical
     * 9:16 si es un destino vertical y la transmisión es horizontal. Solo si la transmisión es solo vertical y se añade
     * una salida horizontal hay que rehacer la codificación (las demás salidas se cortan ≈ 1-2 s y se reconectan).
     * NDI/OMT en teléfonos por debajo de lo recomendado solo se añaden con [force] (confirmación del operador).
     */
    fun startOutput(key: String, force: Boolean = false): String? {
        val p = protocolOf(key) ?: return "Salida desconocida: $key"
        availability(p)?.let { return it }
        val dest = if (p == Protocol.RTMP) (destOf(key)?.second ?: return "El destino de plataforma ya no existe.") else null
        dest?.validate()?.let { return it }
        if (isOutputActive(key)) return null
        if (!broadcasting) return startWith(settingsFor(listOf(key)))
        val h = hub ?: return "No hay transmisión activa."
        val s = active
        val label = dest?.name ?: p.name
        if (dest == null) s.validate(p)?.let { return it }
        if (p == Protocol.NDI || p == Protocol.OMT) {
            val (ok, why) = canRunSimultaneous()
            if (!ok && !force) return "Este teléfono no admite ${p.label} a la vez que otra salida: $why. " +
                "Detenga la transmisión y pulse ${p.name} para emitir solo por ${p.name}."
            if (!ok) AppLog.w("${p.name} añadido por decisión del operador aunque el teléfono está por debajo de lo recomendado: $why")
        }
        val mainPortrait = s.onlyVertical
        val wantsPortrait = dest?.vertical == true
        if (mainPortrait && !wantsPortrait) {
            // La codificación en curso es 9:16: para una salida horizontal se rehace la cadena con todas las salidas.
            AppLog.w("$label necesita vídeo horizontal: se rehace la codificación con todas las salidas")
            return restartWith(activeOutputKeys() + key)
        }
        val r = if (p == Protocol.RTMP) network.route(s.networkInterface, runCatching { dest!!.target().host }.getOrNull(), com.broadcastpro.core.net.Direction.OUTBOUND)
                else routeFor(p, s)
        r.plan.error?.let { return it }
        return try {
            if (p != Protocol.RTMP || routes[p] == null) routes[p] = r
            if (dest != null) {
                val target = if (wantsPortrait && !mainPortrait)
                    vHub ?: ensureVertical(listOf(dest)) ?: return lastError ?: "No se pudo iniciar el vídeo vertical."
                    else h
                target.add(createRtmpOutput(destOf(key)!!.first, dest))
                if (s.effectiveGop > s.fps * 2 && !gopForced) { gopForced = true; main.postDelayed(gopTick, 2000) }
            } else {
                h.add(createOutput(p, s).also { sinkKeys[it] = key })
                if (p == Protocol.RTP) main.post { writeSdpIfNeeded() }
            }
            AppLog.i("$label añadido a la transmisión en curso (${r.plan.description})")
            notifyChanged()
            null
        } catch (e: Exception) {
            if (activeOutputKeys().none { protocolOf(it) == p }) routes.remove(p)
            AppLog.e("No se pudo iniciar $label", e)
            "No se pudo iniciar $label: ${e.message}"
        }
    }

    /** Detiene una salida sin tocar las demás. Devuelve true si era la única: entonces quien llama detiene la transmisión. */
    fun stopOutput(key: String): Boolean {
        val all = allOutputs()
        val outs = all.filter { keyOf(it) == key }
        if (outs.isEmpty()) return false
        if (outs.size == all.size) return true
        outs.forEach { o -> hub?.remove(o); vHub?.remove(o); sinkKeys.remove(o); outputMessages.remove(o.name) }
        protocolOf(key)?.let { p -> if (activeOutputKeys().none { protocolOf(it) == p }) routes.remove(p) }
        if (vHub != null && vHub!!.outputs.isEmpty()) stopVerticalLive()
        AppLog.i("${destOf(key)?.second?.name ?: key} detenido; las demás salidas continúan")
        notifyChanged()
        return false
    }

    /** Rehace la cadena de codificación con exactamente las salidas [keys] (orientación o recuperación tras un error). */
    private fun restartWith(keys: List<String>): String? {
        val list = keys.distinct()
        stopBroadcastInternal()
        if (list.isEmpty()) return null
        val err = startWith(settingsFor(list))
        if (err != null) return err
        // NDI/OMT y salidas de vMix adicionales: el operador ya las había confirmado (force).
        list.filterNot { isOutputActive(it) }.forEach { k -> startOutput(k, force = true)?.let { lastError = it; AppLog.w("Al reponer $k: $it") } }
        notifyChanged()
        return null
    }

    /** Codificador vertical en directo para el primer destino 9:16 añadido a una transmisión horizontal. */
    private fun ensureVertical(dests: List<com.broadcastpro.app.settings.RtmpDestination>): StreamHub? {
        val s = active
        val kbps = Framing.scaledBitrateKbps(s.videoBitrateKbps, s.width, s.height, s.verticalWidth, s.verticalHeight)
        val vh = startVerticalEncoder(s, kbps, dests.joinToString { it.name }) ?: return null
        lastAudioConfig?.let { vh.onAudioConfig(it) }
        val err = rebuildCompositor()
        if (err != null || compositor == null) {
            stopVerticalLive()
            lastError = "Destinos verticales desactivados: ${err ?: "sin compositor OpenGL"}."
            return null
        }
        applyBitrate()
        return vh
    }

    /** Quita el codificador vertical en directo: primero se rehace el compositor sin su superficie y luego se detiene. */
    private fun stopVerticalLive() {
        vHub?.let { v -> v.outputs.forEach { sinkKeys.remove(it) }; v.removeAll() }
        vHub = null
        val ve = vEncoder
        vEncoder = null
        vBitrateBps = 0
        if (broadcasting) rebuildCompositor()
        ve?.stop()
    }

    /** Conecta al compositor las salidas actuales (en caliente, sin reconectar las fuentes). */
    private fun rebuildCompositor(): String? = updateTargets()

    private fun needsCompositor(s: StreamSettings) = overlay.enabled || vEncoder != null || s.onlyVertical || s.phoneVertical ||
        s.mainWidth * s.height != s.mainHeight * s.width

    fun startNdi(force: Boolean = false): String? = startExtra(Protocol.NDI, force)
    fun stopNdi(): Boolean = stopExtra(Protocol.NDI)
    fun startOmt(force: Boolean = false): String? = startExtra(Protocol.OMT, force)
    fun stopOmt(): Boolean = stopExtra(Protocol.OMT)

    /** Botón INICIAR: salidas de la configuración; [only] fuerza un único protocolo. */
    fun startBroadcast(only: Protocol? = null): String? =
        if (broadcasting) null else startWith(only?.let { settings.copy(protocol = it, secondaryProtocol = null) })

    private fun startWith(ov: StreamSettings?): String? {
        if (broadcasting) return null
        wantSource = true
        if (source == null) restartSource() // puede ajustar resolución/FPS a la cámara
        override = ov
        val s = active
        for (p in listOfNotNull(s.protocol, s.secondaryProtocol)) availability(p)?.let { return it }
        s.validate(s.protocol)?.let { return it }
        s.secondaryProtocol?.let { p -> s.validate(p)?.let { return "Salida secundaria: $it" } }
        if (!VideoEncoder.supports(s.mainWidth, s.mainHeight, s.fps)) {
            return "El codificador H.264 de este dispositivo no admite ${s.mainWidth}x${s.mainHeight} a ${s.fps} FPS."
        }
        if (source == null) {
            // Sin Fuente 1 se puede transmitir con la Fuente 2 o con la imagen de espera (necesitan el compositor).
            if (compositor == null || (sources[1] == null && !scene.standby)) return sourceMessage ?: "No hay fuente de vídeo."
            if (!scene.standby && scene.program == 0) applyScene(scene.copy(program = 1))
        }
        if (production.standbyOnStart && compositor != null) applyScene(scene.copy(standby = true))
        // Red: se admiten Wi-Fi, Ethernet, USB, VPN y datos móviles. Solo se bloquea si no hay ninguna red.
        val primary = routeFor(s.protocol, s)
        primary.plan.error?.let { return it }
        routes.clear()
        routes[s.protocol] = primary
        s.secondaryProtocol?.takeIf { it != s.protocol }?.let { routes[it] = routeFor(it, s) }
        iface = ifaceOf(primary)
        routeWarnings = routes.values.flatMap { it.plan.warnings }.distinct()
        val vKbps = Framing.scaledBitrateKbps(s.videoBitrateKbps, s.width, s.height, s.verticalWidth, s.verticalHeight)
        if (s.usesRtmp) {
            val n = s.activeRtmp.size
            val nv = s.verticalRtmp.size
            val mbps = ((n - nv) * s.videoBitrateKbps + nv * vKbps + n * s.audioBitrateKbps) / 1000.0
            routeWarnings = routeWarnings + "Plataformas: $n destino(s) → subida necesaria ≈ %.1f Mbps y ≈ %.1f GB por hora. "
                .format(mbps, mbps * 3600 / 8 / 1000) + "El fotograma clave se fija cada ${s.effectiveGop} fotogramas (≤ 2 s), como piden las plataformas."
            if (nv > 0 && !s.phoneVertical) {
                val up = Framing.upscale(s.width, s.height, s.verticalWidth, s.verticalHeight)
                routeWarnings = routeWarnings + "Vertical ${s.verticalWidth}x${s.verticalHeight} (${s.verticalRtmp.joinToString { it.name }}): " +
                    "recorte central 9:16 de la imagen horizontal; encuadre a la persona en el centro." +
                    (if (up > 1.05f) " Con ${s.width}x${s.height} el recorte se amplía %.1f× (algo menos nítido); con 4K o sosteniendo el teléfono en vertical se evita.".format(up) else "")
            }
        }
        routes.forEach { (p, r) -> AppLog.i("Ruta de ${p.label}: ${r.plan.description}") }
        routeWarnings.forEach { AppLog.w("Aviso de red: $it") }
        // libsrt crea sus sockets en código nativo: para que salgan por la interfaz elegida se fija la red del proceso.
        val srt = routes[Protocol.SRT]
        if (s.srtMode != SrtMode.LISTENER && srt?.iface?.network != null) {
            network.bindProcessTo(srt.iface); processBound = true
        }

        val h = StreamHub { encoder?.requestKeyFrame() }
        h.stateListener = { sink, state, msg ->
            main.post {
                outputMessages[sink.name] = msg
                if (msg != null) AppLog.i("${sink.name}: $state — $msg")
                notifyChanged()
            }
        }
        hub = h
        val mainKbps = if (s.onlyVertical) vKbps else s.videoBitrateKbps
        val enc = VideoEncoder(s.mainWidth, s.mainHeight, s.fps, mainKbps * 1000, s.effectiveGop,
            onConfig = { c -> h.onVideoConfig(c); main.post { writeSdpIfNeeded() } },
            onFrame = { f -> h.onFrame(f) },
            onError = { msg -> main.post { lastError = msg; notifyChanged(); recoverEncoder() } })
        try {
            enc.start()
        } catch (e: Exception) {
            AppLog.e("No se pudo iniciar el codificador", e)
            hub = null
            if (processBound) { network.bindProcessTo(null); processBound = false }
            return "No se pudo iniciar el codificador de vídeo: ${e.message}"
        }
        encoder = enc
        mainBitrateBps = mainKbps * 1000
        // Destinos verticales junto a horizontales: segundo codificador 9:16 alimentado por el mismo compositor.
        val vh = if (s.needsVerticalEncoder) startVerticalEncoder(s, vKbps, s.verticalRtmp.joinToString { it.name }) else null
        lastAudioConfig = null
        if (s.audioInput != AudioInput.NONE) {
            // El audio va al reparto principal y al vertical (que puede añadirse o quitarse en directo).
            val a = AudioEngine(context, s.audioInput, s.audioSampleRate, s.audioChannels, s.audioBitrateKbps * 1000,
                onConfig = { c -> lastAudioConfig = c; h.onAudioConfig(c); vHub?.onAudioConfig(c); main.post { writeSdpIfNeeded() } },
                onFrame = { f -> h.onFrame(f); vHub?.onFrame(f) },
                onError = { msg -> main.post { lastError = msg; notifyChanged() } })
            a.gain = s.audioGain
            a.muted = audioMuted
            try { a.start(); audio = a } catch (e: Exception) {
                AppLog.e("Audio no disponible", e)
                lastError = "Audio no disponible: ${e.message}. Se transmite solo vídeo."
            }
        }
        try {
            createOutputs(s.protocol, s).forEach { h.add(it) }
            val second = s.secondaryProtocol
            if (second != null && second != s.protocol) {
                // Con plataformas, la segunda salida es una salida de vMix ligera (RTP/SRT/RTSP): no hace falta comprobarlo.
                val (ok, why) = if (s.protocol == Protocol.RTMP && second != Protocol.NDI && second != Protocol.OMT) true to "" else canRunSimultaneous()
                if (ok) createOutputs(second, s).forEach { h.add(it) }
                else { lastError = "Salida simultánea desactivada: $why"; AppLog.w(lastError!!) }
            }
            vh?.let { v -> createRtmpOutputs(s, s.verticalRtmp).forEach { v.add(it) } }
        } catch (e: Exception) {
            AppLog.e("No se pudo iniciar la salida", e)
            stopBroadcastInternal()
            return "No se pudo iniciar ${s.protocol.label}: ${e.message}"
        }
        // Compositor OpenGL entre la fuente y el codificador: gráficos, encuadre 9:16/16:9 y segundo codificador vertical.
        // Se usa siempre que el teléfono lo permita: así una salida vertical o los gráficos se pueden añadir en directo
        // sin que la fuente tenga que volver a conectarse directamente a la superficie del codificador.
        // Compositor OpenGL entre las fuentes y el codificador: escena (STANDBY / fuente / PiP), gráficos, encuadre
        // 9:16/16:9 y segundo codificador vertical. Ya existe desde la vista previa: solo se le conectan los codificadores,
        // sin reconectar las fuentes.
        run {
            if (ensureCompositor() != null) updateTargets()
            else if (needsCompositor(s)) lastError = "${compositorError ?: "Compositor OpenGL no disponible"}: sin gráficos" +
                (if (vh != null || s.onlyVertical || s.phoneVertical) " ni encuadre vertical" else "") + "."
            if (compositor == null && vh != null) {
                // Sin compositor el codificador vertical no recibiría imagen: se quitan los destinos verticales.
                stopVertical()
            }
            if (compositor == null && s.mainWidth * s.height != s.mainHeight * s.width) {
                // La salida principal no tiene la proporción de la fuente: sin compositor saldría deformada.
                val err = lastError
                stopBroadcastInternal()
                return err ?: "No se pudo preparar el encuadre ${s.mainWidth}x${s.mainHeight}."
            }
            pushOverlay()
        }
        attachDirect()
        broadcasting = true
        startedAtNs = System.nanoTime()
        if (s.adaptiveBitrate) {
            abr = com.broadcastpro.core.net.AdaptiveBitrate(mainKbps)
            abrReason = ""
            abrPrev.clear()
            main.postDelayed(abrTick, 1000)
        }
        AppLog.i("Transmisión iniciada: ${s.protocol.label}${s.secondaryProtocol?.let { " + ${it.label}" } ?: ""}, ${s.mainWidth}x${s.mainHeight}@${s.fps}, $mainKbps kbps" +
            (vEncoder?.let { " + vertical ${s.verticalWidth}x${s.verticalHeight}, ${vBitrateBps / 1000} kbps" } ?: ""))
        notifyChanged()
        return null
    }

    /**
     * Salidas de un protocolo en el codificador principal. «Plataformas» crea una salida RTMP por destino activo; los
     * destinos verticales van al codificador vertical, salvo que todos lo sean (entonces el principal ya es vertical).
     */
    private fun createOutputs(p: Protocol, s: StreamSettings): List<OutputSink> =
        if (p == Protocol.RTMP) createRtmpOutputs(s, if (s.onlyVertical) s.activeRtmp else s.activeRtmp.filterNot { it.vertical })
        else listOf(createOutput(p, s).also { sinkKeys[it] = p.name })

    /** Una salida RTMP por destino; la clave lleva su posición en la lista de destinos. */
    private fun createRtmpOutputs(s: StreamSettings, list: List<com.broadcastpro.app.settings.RtmpDestination>): List<OutputSink> =
        list.map { d -> createRtmpOutput(s.rtmpDestinations.indexOf(d), d) }

    private fun createRtmpOutput(index: Int, d: com.broadcastpro.app.settings.RtmpDestination): OutputSink =
        com.broadcastpro.core.rtmp.RtmpOutput(d.name, d.target(),
            socketFactory = { java.net.Socket().also { sock -> routes[Protocol.RTMP]?.iface?.network?.bindSocket(sock) } },
            log = { AppLog.i(it) }).also { sinkKeys[it] = "$RTMP_PREFIX$index" }

    /**
     * Inicia el codificador vertical 9:16 y su reparto de salidas. Si el teléfono no puede (no admite el tamaño o no
     * tiene un segundo codificador por hardware), lo avisa y la transmisión horizontal sigue sin los destinos verticales.
     */
    private fun startVerticalEncoder(s: StreamSettings, kbps: Int, names: String): StreamHub? {
        val why = when {
            !VideoEncoder.supports(s.verticalWidth, s.verticalHeight, s.fps) ->
                "el codificador no admite ${s.verticalWidth}x${s.verticalHeight} a ${s.fps} FPS"
            VideoEncoder.maxInstances() in 1..1 -> "el teléfono solo tiene un codificador H.264 por hardware"
            else -> null
        }
        if (why != null) {
            lastError = "Destinos verticales ($names) desactivados: $why. Transmita a ellos por separado (solo destinos verticales)."
            AppLog.w(lastError!!)
            return null
        }
        val vh = StreamHub { vEncoder?.requestKeyFrame() }
        vh.stateListener = hub?.stateListener
        val ve = VideoEncoder(s.verticalWidth, s.verticalHeight, s.fps, kbps * 1000, s.effectiveGop,
            onConfig = { c -> vh.onVideoConfig(c) },
            onFrame = { f -> vh.onFrame(f) },
            onError = { msg -> main.post { lastError = "Vertical: $msg"; notifyChanged(); recoverEncoder() } })
        return try {
            ve.start()
            vEncoder = ve; vHub = vh; vBitrateBps = kbps * 1000
            AppLog.i("Codificador vertical ${s.verticalWidth}x${s.verticalHeight} @ $kbps kbps para: $names")
            vh
        } catch (e: Exception) {
            AppLog.e("No se pudo iniciar el codificador vertical", e)
            runCatching { ve.stop() }
            lastError = "Destinos verticales ($names) desactivados: no se pudo iniciar un segundo codificador (${e.message}). " +
                "Transmita a ellos por separado (solo destinos verticales)."
            null
        }
    }

    private fun stopVertical() {
        vHub?.removeAll(); vHub = null
        vEncoder?.stop(); vEncoder = null
        vBitrateBps = 0
    }

    private fun createOutput(p: Protocol, s: StreamSettings): OutputSink = when (p) {
        Protocol.RTP -> RtpUdpOutput(
            destination = s.rtpHost, videoPort = s.rtpPort, videoPayloadType = s.rtpPayloadType,
            audioPayloadType = if (s.rtpPayloadType == 97) 98 else 97,
            socketFactory = { network.udpSocket(routes[Protocol.RTP]?.iface) }, clockUs = MediaClock::nowUs,
            includeAudio = s.audioInput != AudioInput.NONE,
        )
        Protocol.SRT -> SrtOutput(s.srtMode, s.srtHost, s.srtPort, s.srtLatencyMs, s.srtPassphrase, s.srtKeyLength, s.srtStreamId)
        Protocol.RTSP -> RtspServer(
            port = s.rtspPort, path = s.rtspPath, maxClients = s.rtspMaxClients,
            clockUs = MediaClock::nowUs, includeAudio = s.audioInput != AudioInput.NONE, log = { AppLog.i("RTSP: $it") },
        )
        Protocol.NDI -> if (NdiSupport.isAvailable) com.broadcastpro.app.output.NdiOutput(context, s.ndiName, s.fps)
                        else throw IllegalStateException(NdiSupport.UNAVAILABLE_REASON)
        Protocol.OMT -> OmtOutput(context, s.omtDeviceName.ifBlank { OmtSupport.defaultDeviceName(context) }, s.omtSourceName, s.omtQuality, s.fps)
        Protocol.RTMP -> throw IllegalStateException("RTMP usa createOutputs()")
    }

    /** Guarda el SDP de la salida RTP en Android/data/.../files/sdp/ para enviarlo a vMix. */
    private fun writeSdpIfNeeded() {
        val rtp = hub?.outputs?.filterIsInstance<RtpUdpOutput>()?.firstOrNull() ?: return
        val sdp = rtp.buildSdp(sdpOrigin()) ?: return
        try {
            val dir = File(context.getExternalFilesDir(null) ?: context.filesDir, "sdp").apply { mkdirs() }
            val f = File(dir, "broadcastpro.sdp")
            f.writeText(sdp)
            sdpFile = f
            notifyChanged()
        } catch (e: Exception) { AppLog.w("No se pudo guardar el SDP", e) }
    }

    fun currentSdp(): String? = hub?.outputs?.filterIsInstance<RtpUdpOutput>()?.firstOrNull()?.buildSdp(sdpOrigin())

    private fun sdpOrigin(): String = routes[Protocol.RTP]?.plan?.advertisedIp ?: iface?.ipv4 ?: "0.0.0.0"

    /** Ruta de una salida según su sentido: hacia vMix (Caller, Rendezvous, RTP) o desde vMix (RTSP, Listener). */
    private fun routeFor(p: Protocol, s: StreamSettings): Route = when (p) {
        Protocol.RTP -> network.route(s.networkInterface, s.rtpHost, Direction.OUTBOUND)
        Protocol.SRT -> if (s.srtMode == SrtMode.LISTENER) network.route(s.networkInterface, null, Direction.INBOUND)
                        else network.route(s.networkInterface, s.srtHost, Direction.OUTBOUND)
        Protocol.RTSP, Protocol.NDI, Protocol.OMT -> network.route(s.networkInterface, null, Direction.INBOUND)
        Protocol.RTMP -> network.route(s.networkInterface, s.activeRtmp.firstOrNull()?.let { runCatching { it.target().host }.getOrNull() }, Direction.OUTBOUND)
    }

    private fun ifaceOf(r: Route): LocalInterface? =
        r.iface ?: r.plan.advertisedIp?.let { ip -> network.interfaces().firstOrNull { it.ipv4 == ip } }

    private fun recoverEncoder() {
        if (!broadcasting) return
        AppLog.w("Reiniciando la cadena de codificación tras un error")
        val ov = override; val keys = activeOutputKeys()
        stopBroadcastInternal()
        main.postDelayed({
            // Se reponen exactamente las salidas que estaban en curso (las añadidas con su botón ya se confirmaron).
            val err = if (keys.isEmpty()) startWith(ov) else restartWith(keys)
            err?.let { lastError = it; notifyChanged() }
        }, 1000)
    }

    fun stopBroadcast() {
        stopBroadcastInternal()
        AppLog.i("Transmisión detenida por el usuario")
        notifyChanged()
    }

    private fun stopBroadcastInternal() {
        broadcasting = false
        override = null
        gopForced = false
        main.removeCallbacks(gopTick)
        // Primero se desconectan los codificadores del compositor (que sigue con la vista previa) y después se detienen.
        val enc = encoder; val ve = vEncoder
        encoder = null; vEncoder = null
        if (compositor != null) updateTargets() else source?.setSurfaces(previewSurface, null)
        main.removeCallbacks(overlayTick)
        main.removeCallbacks(abrTick)
        abr = null; abrPrev.clear()
        hub?.removeAll(); hub = null
        vHub?.removeAll(); vHub = null
        ve?.stop(); vBitrateBps = 0
        sinkKeys.clear()
        audio?.stop(); audio = null
        enc?.stop()
        outputMessages.clear()
        sdpFile = null
        if (processBound) { network.bindProcessTo(null); processBound = false }
        routes.clear()
        routeWarnings = emptyList()
    }

    fun requestKeyFrame() { encoder?.requestKeyFrame(); vEncoder?.requestKeyFrame() }

    /** Protección térmica: limita el bitrate a una fracción del configurado (1.0 = sin límite). */
    fun setBitrateFactor(factor: Double) {
        thermalFactor = factor
        applyBitrate()
    }

    /** Bitrate efectivo = configurado × el menor de (calidad automática, protección térmica), en ambos codificadores. */
    private fun applyBitrate() {
        val e = encoder ?: return
        val f = minOf(abr?.factor ?: 1.0, thermalFactor)
        e.setBitrate((mainBitrateBps * f).toInt())
        vEncoder?.setBitrate((vBitrateBps * f).toInt())
    }

    /**
     * Calidad automática (cada segundo): mide el retraso de envío, los descartes, las pérdidas SRT y las reconexiones de
     * las salidas de red activas (horizontal y vertical comparten la misma subida) y ajusta el bitrate de los dos
     * codificadores con [com.broadcastpro.core.net.AdaptiveBitrate].
     */
    private fun adaptBitrate() {
        val a = abr ?: return
        val sinks = (hub?.outputs ?: emptyList()) + (vHub?.outputs ?: emptyList())
        val samples = sinks.filter { it.networkAdaptive && (it.state == SinkState.LIVE || it.state == SinkState.RECONNECTING) }.map { o ->
            val st = o.stats.snapshot()
            val prev = abrPrev[o]
            val cur = longArrayOf(st.framesDropped, st.reconnects, st.packetsLost, st.packetsSent)
            abrPrev[o] = cur
            val dDrop = if (prev == null) 0 else cur[0] - prev[0]
            val dRec = if (prev == null) 0 else cur[1] - prev[1]
            val dLost = if (prev == null || st.packetsLost < 0 || prev[2] < 0) -1 else cur[2] - prev[2]
            val dSent = if (prev == null) 0 else cur[3] - prev[3]
            com.broadcastpro.core.net.AdaptiveBitrate.Sample(
                backlogMs = st.backlogMs, droppedFrames = dDrop, reconnects = dRec,
                lossRatio = if (dLost >= 0 && dSent > 0) dLost.toDouble() / dSent else -1.0,
                throughputKbps = st.bitrateBps / 1000, live = o.state == SinkState.LIVE,
            )
        }
        val now = android.os.SystemClock.elapsedRealtime()
        val change = a.update(now, samples)
        if (now - abrLastLogMs >= 5000) {
            abrLastLogMs = now
            AppLog.i("Calidad automática (estado): ${a.health}, ${a.currentKbps}/${a.maxKbps} kbps, espera ${a.holdMs / 1000} s, " +
                samples.joinToString(prefix = "salidas: ") { "retraso ${it.backlogMs} ms, descartes ${it.droppedFrames}, reconexiones ${it.reconnects}, ${it.throughputKbps} kbps, ${if (it.live) "LIVE" else "reconectando"}" } +
                sinks.filter { it.networkAdaptive }.joinToString(prefix = " · estados: ") { "${it.name}=${it.state}" })
        }
        if (change == null) return
        abrReason = change.reason
        AppLog.i("Calidad automática: vídeo a ${change.kbps} kbps de ${a.maxKbps} (${change.reason})" +
            (vEncoder?.let { " · vertical a ${(vBitrateBps * a.factor / 1000).toInt()} kbps" } ?: ""))
        applyBitrate()
        notifyChanged()
    }

    private fun qualityInfo(): String {
        val a = abr ?: return ""
        val pct = (a.factor * 100).toInt()
        val state = when (a.health) {
            com.broadcastpro.core.net.AdaptiveBitrate.Health.HEALTHY -> if (pct >= 100) "red estable, calidad máxima" else "red estable, subiendo"
            com.broadcastpro.core.net.AdaptiveBitrate.Health.NEUTRAL -> "esperando datos de la red"
            com.broadcastpro.core.net.AdaptiveBitrate.Health.CONGESTED -> "red lenta, bajando"
            com.broadcastpro.core.net.AdaptiveBitrate.Health.SEVERE -> "red saturada, bajando"
        }
        return "AUTO %.1f / %.1f Mbps (%d %%) · %s".format(a.currentKbps / 1000.0, a.maxKbps / 1000.0, pct, state) +
            (if (thermalFactor < 1.0) " · limitado por temperatura al ${(thermalFactor * 100).toInt()} %" else "")
    }

    fun setMuted(m: Boolean) { audioMuted = m; audio?.muted = m; notifyChanged() }
    fun setGain(g: Float) { audio?.gain = g; settings = settings.copy(audioGain = g); settings.save(context) }
    val isBroadcasting get() = broadcasting

    fun release() {
        stopBroadcastInternal()
        wantSource = false
        closeAllSources()
    }

    // ------------------------------------------------------------------ estado

    fun status(): EngineStatus {
        val outs = ((hub?.outputs ?: emptyList()) + (vHub?.outputs ?: emptyList())).map { OutputStatus(it.name, it.state, outputMessages[it.name], it.describeEndpoint(), it.stats.snapshot()) }
        val tally = when {
            !broadcasting && lastError != null && source == null && sources[1] == null -> Tally.ERROR
            !broadcasting -> Tally.IDLE
            outs.any { it.state == SinkState.ERROR } -> Tally.ERROR
            programMessage() != null -> Tally.DISCONNECTED
            outs.any { it.state == SinkState.LIVE } -> Tally.LIVE
            outs.any { it.state == SinkState.RECONNECTING } -> Tally.DISCONNECTED
            else -> Tally.CONNECTED // servidor activo esperando receptor
        }
        val e = encoder
        // Sin transmitir, se muestra la ruta que se usaría con la configuración actual.
        val preview = if (broadcasting) null else try { routeFor(settings.protocol, settings) } catch (_: Exception) { null }
        return EngineStatus(
            previewing = sources.any { it != null },
            broadcasting = broadcasting,
            tally = tally,
            sourceDescription = (sources[scene.program] ?: source)?.description ?: "Sin fuente",
            sourceMessage = sourceMessage,
            sceneInfo = if (compositor != null) scene.describe() else "",
            source2Info = if (production.source2Enabled) source2Status() else null,
            encoderInfo = e?.let { "${it.codecName} · ${it.bitrateMode} ${it.bitrate / 1000} kbps" +
                (vEncoder?.let { v -> " · vertical ${active.verticalWidth}x${active.verticalHeight} ${v.bitrate / 1000} kbps" } ?: "") } ?: "",
            videoFramesEncoded = e?.framesEncoded ?: 0,
            outputs = outs,
            audioPeakDb = audio?.peakDb ?: -90f,
            audioRmsDb = audio?.rmsDb ?: -90f,
            audioMuted = audioMuted,
            audioDevice = audio?.deviceName ?: if (settings.audioInput == AudioInput.NONE) "Sin audio" else "—",
            localInterface = if (broadcasting) iface else preview?.let { ifaceOf(it) },
            route = if (broadcasting) routes[active.protocol]?.plan?.description ?: "—" else preview?.plan?.description ?: "—",
            networkWarnings = if (broadcasting) routeWarnings else preview?.plan?.let { listOfNotNull(it.error) + it.warnings } ?: emptyList(),
            lastError = lastError,
            qualityInfo = if (broadcasting) qualityInfo() else "",
            sdpFile = sdpFile,
            uptimeSec = if (broadcasting) (System.nanoTime() - startedAtNs) / 1_000_000_000L else 0,
        )
    }

    fun clearError() { lastError = null; notifyChanged() }

    /** Aviso de la fuente que está al aire (en STANDBY no hay ninguna). */
    private fun programMessage(): String? = when {
        compositor == null -> sourceMessage
        scene.standby -> null
        scene.program == 1 -> source2Message
        else -> sourceMessage
    }

    private companion object { const val RTMP_PREFIX = "RTMP:"; const val SETUP_PREFIX = "CONFIGURAR:" }

    private fun notifyChanged() { onStatusChanged?.invoke() }
}
