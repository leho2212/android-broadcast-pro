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
    val sdpFile: File?,
    val uptimeSec: Long,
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
    private var source: VideoSource? = null
    private var previewSurface: Surface? = null
    private var encoder: VideoEncoder? = null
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
    private var compositor: com.broadcastpro.app.overlay.GlCompositor? = null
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
        settings = s
        s.save(context)
        if (sourceChanged && !broadcasting) restartSource()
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

    private fun encoderTarget(): Surface? = compositor?.inputSurface ?: encoder?.inputSurface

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
        val bmp = if (o.enabled && o.anyVisible) overlayRenderer.render(o, settings.width, settings.height, overlayPreview) else null
        overlayPreview = bmp
        overlayVersion++
        compositor?.setOverlay(bmp)
        if (o.enabled && o.animated) main.postDelayed(overlayTick, 1000 - System.currentTimeMillis() % 1000)
        notifyChanged()
    }

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        source?.setSurfaces(surface, encoderTarget())
    }

    fun startPreview() {
        wantSource = true
        if (source == null) restartSource()
    }

    fun stopPreview() {
        if (broadcasting) return
        wantSource = false
        source?.close(); source = null
        notifyChanged()
    }

    val currentSource: VideoSource? get() = source

    private fun createSource(ref: SourceRef?): VideoSource? {
        return when (ref?.type) {
            SourceRef.Type.UVC -> UsbCaptureEngine.list(context).firstOrNull { it.key == ref.id }?.let { UsbCaptureEngine(context, it) }
            SourceRef.Type.CAMERA2 -> CameraEngine(context, ref.id)
            SourceRef.Type.TEST -> com.broadcastpro.app.capture.TestPatternSource()
            null -> CameraEngine.list(context).firstOrNull { !it.isFront }?.let { CameraEngine(context, it.id) }
                ?: CameraEngine.list(context).firstOrNull()?.let { CameraEngine(context, it.id) }
        }
    }

    private fun restartSource() {
        source?.close()
        source = null
        if (!wantSource) return
        val s = try { createSource(settings.source) } catch (e: Exception) { AppLog.e("Fuente no disponible", e); null }
        if (s == null) {
            sourceMessage = "Fuente no disponible. Conecta la capturadora o elige otra cámara en CAMBIAR FUENTE."
            notifyChanged()
            return
        }
        if (s is CameraEngine) adaptToCamera(s)
        source = s
        sourceMessage = "Abriendo ${s.description}…"
        try {
            s.open(settings.width, settings.height, settings.fps, sourceListener)
            s.setSurfaces(previewSurface, encoderTarget())
        } catch (e: Exception) {
            AppLog.e("No se pudo abrir la fuente", e)
            sourceMessage = e.message
            lastError = e.message
        }
        notifyChanged()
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

    /** Protocolo forzado por el botón NDI/OMT al iniciar sin otra transmisión (null = el de la configuración). */
    private var protocolOverride: Protocol? = null
    /** Salidas NDI/OMT añadidas con su botón a una transmisión ya en curso (se reponen si se reinicia el codificador). */
    private val extras = linkedSetOf<Protocol>()
    /** Ajustes efectivos de la transmisión en curso. */
    private val active: StreamSettings
        get() = protocolOverride?.let { settings.copy(protocol = it, secondaryProtocol = null) } ?: settings

    private fun isOutputOf(p: Protocol, o: OutputSink) = when (p) {
        Protocol.NDI -> o is com.broadcastpro.app.output.NdiOutput
        Protocol.OMT -> o is OmtOutput
        else -> false
    }
    private fun outputActive(p: Protocol) = hub?.outputs?.any { isOutputOf(p, it) } == true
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

    /** Si añadir NDI/OMT a la transmisión en curso supera lo recomendado para este teléfono, el motivo; si no, null. */
    fun addWarning(p: Protocol): String? {
        if (!broadcasting || outputActive(p)) return null
        val (ok, why) = canRunSimultaneous()
        return if (ok) null else why
    }
    fun ndiAddWarning(): String? = addWarning(Protocol.NDI)
    fun omtAddWarning(): String? = addWarning(Protocol.OMT)

    /**
     * Botones NDI y OMT: sin transmisión, inicia una transmisión solo por ese protocolo; con una transmisión en curso,
     * lo añade como salida adicional con la misma codificación (sin cortar la salida principal).
     * Si el teléfono está por debajo de lo recomendado, solo se añade con [force] (confirmación del operador).
     */
    fun startExtra(p: Protocol, force: Boolean = false): String? {
        availability(p)?.let { return it }
        if (outputActive(p)) return null
        if (!broadcasting) return startBroadcast(only = p)
        val h = hub ?: return "No hay transmisión activa."
        val s = active
        s.validate(p)?.let { return it }
        val (ok, why) = canRunSimultaneous()
        if (!ok && !force) return "Este teléfono no admite ${p.label} a la vez que ${s.protocol.label}: $why. " +
            "Detenga la transmisión y pulse INICIAR ${p.name} para emitir solo por ${p.name}."
        if (!ok) AppLog.w("${p.name} añadido por decisión del operador aunque el teléfono está por debajo de lo recomendado: $why")
        val r = routeFor(p, s)
        r.plan.error?.let { return it }
        return try {
            routes[p] = r
            h.add(createOutput(p, s))
            extras += p
            AppLog.i("${p.name} añadido a la transmisión en curso (${r.plan.description})")
            notifyChanged()
            null
        } catch (e: Exception) {
            routes.remove(p)
            AppLog.e("No se pudo iniciar ${p.name}", e)
            "No se pudo iniciar ${p.name}: ${e.message}"
        }
    }

    /** Apaga NDI/OMT. Devuelve true si era la única salida: entonces quien llama debe detener la transmisión entera. */
    fun stopExtra(p: Protocol): Boolean {
        val h = hub ?: return false
        val outs = h.outputs.filter { isOutputOf(p, it) }
        if (outs.isEmpty()) return false
        if (outs.size == h.outputs.size) return true
        outs.forEach { h.remove(it); outputMessages.remove(it.name) }
        routes.remove(p)
        extras -= p
        AppLog.i("${p.name} detenido; la transmisión principal continúa")
        notifyChanged()
        return false
    }

    fun startNdi(force: Boolean = false): String? = startExtra(Protocol.NDI, force)
    fun stopNdi(): Boolean = stopExtra(Protocol.NDI)
    fun startOmt(force: Boolean = false): String? = startExtra(Protocol.OMT, force)
    fun stopOmt(): Boolean = stopExtra(Protocol.OMT)

    fun startBroadcast(only: Protocol? = null): String? {
        if (broadcasting) return null
        wantSource = true
        if (source == null) restartSource() // puede ajustar resolución/FPS a la cámara
        protocolOverride = only
        val s = active
        for (p in listOfNotNull(s.protocol, s.secondaryProtocol)) availability(p)?.let { return it }
        s.validate(s.protocol)?.let { return it }
        s.secondaryProtocol?.let { p -> s.validate(p)?.let { return "Salida secundaria: $it" } }
        if (!VideoEncoder.supports(s.width, s.height, s.fps)) {
            return "El codificador H.264 de este dispositivo no admite ${s.width}x${s.height} a ${s.fps} FPS."
        }
        if (source == null) return sourceMessage ?: "No hay fuente de vídeo."
        // Red: se admiten Wi-Fi, Ethernet, USB, VPN y datos móviles. Solo se bloquea si no hay ninguna red.
        val primary = routeFor(s.protocol, s)
        primary.plan.error?.let { return it }
        routes.clear()
        routes[s.protocol] = primary
        s.secondaryProtocol?.takeIf { it != s.protocol }?.let { routes[it] = routeFor(it, s) }
        iface = ifaceOf(primary)
        routeWarnings = routes.values.flatMap { it.plan.warnings }.distinct()
        if (s.usesRtmp) {
            val n = s.activeRtmp.size
            val mbps = n * (s.videoBitrateKbps + s.audioBitrateKbps) / 1000.0
            routeWarnings = routeWarnings + "Plataformas: $n destino(s) → subida necesaria ≈ %.1f Mbps y ≈ %.1f GB por hora. "
                .format(mbps, mbps * 3600 / 8 / 1000) + "El fotograma clave se fija cada ${s.effectiveGop} fotogramas (≤ 2 s), como piden las plataformas."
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
        val enc = VideoEncoder(s.width, s.height, s.fps, s.videoBitrateKbps * 1000, s.effectiveGop,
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
        if (s.audioInput != AudioInput.NONE) {
            val a = AudioEngine(context, s.audioInput, s.audioSampleRate, s.audioChannels, s.audioBitrateKbps * 1000,
                onConfig = { c -> h.onAudioConfig(c); main.post { writeSdpIfNeeded() } },
                onFrame = { f -> h.onFrame(f) },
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
                val (ok, why) = canRunSimultaneous()
                if (ok) createOutputs(second, s).forEach { h.add(it) }
                else { lastError = "Salida simultánea desactivada: $why"; AppLog.w(lastError!!) }
            }
        } catch (e: Exception) {
            AppLog.e("No se pudo iniciar la salida", e)
            stopBroadcastInternal()
            return "No se pudo iniciar ${s.protocol.label}: ${e.message}"
        }
        // Gráficos: el compositor OpenGL se interpone entre la fuente y el codificador.
        if (overlay.enabled) {
            compositor = try { com.broadcastpro.app.overlay.GlCompositor(enc.inputSurface, s.width, s.height) } catch (e: Exception) {
                AppLog.e("Gráficos desactivados", e); lastError = e.message; null
            }
            pushOverlay()
        }
        source?.setSurfaces(previewSurface, encoderTarget())
        broadcasting = true
        startedAtNs = System.nanoTime()
        AppLog.i("Transmisión iniciada: ${s.protocol.label}${s.secondaryProtocol?.let { " + ${it.label}" } ?: ""}, ${s.width}x${s.height}@${s.fps}, ${s.videoBitrateKbps} kbps")
        notifyChanged()
        return null
    }

    /** Salidas de un protocolo. «Plataformas» crea una salida RTMP por destino activo, todas con la misma codificación. */
    private fun createOutputs(p: Protocol, s: StreamSettings): List<OutputSink> =
        if (p == Protocol.RTMP) s.activeRtmp.map { d ->
            com.broadcastpro.core.rtmp.RtmpOutput(d.name, d.target(),
                socketFactory = { java.net.Socket().also { sock -> routes[Protocol.RTMP]?.iface?.network?.bindSocket(sock) } },
                log = { AppLog.i(it) })
        } else listOf(createOutput(p, s))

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
        val only = protocolOverride; val extra = extras.toList()
        stopBroadcastInternal()
        main.postDelayed({
            // Se reponen las salidas añadidas: el operador ya las confirmó (force).
            val err = startBroadcast(only) ?: extra.firstNotNullOfOrNull { startExtra(it, force = true) }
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
        protocolOverride = null
        extras.clear()
        source?.setSurfaces(previewSurface, null)
        compositor?.release(); compositor = null
        main.removeCallbacks(overlayTick)
        hub?.removeAll(); hub = null
        audio?.stop(); audio = null
        encoder?.stop(); encoder = null
        outputMessages.clear()
        sdpFile = null
        if (processBound) { network.bindProcessTo(null); processBound = false }
        routes.clear()
        routeWarnings = emptyList()
    }

    fun requestKeyFrame() = encoder?.requestKeyFrame()

    fun setBitrateFactor(factor: Double) {
        val e = encoder ?: return
        e.setBitrate((settings.videoBitrateKbps * 1000 * factor).toInt())
    }

    fun setMuted(m: Boolean) { audioMuted = m; audio?.muted = m; notifyChanged() }
    fun setGain(g: Float) { audio?.gain = g; settings = settings.copy(audioGain = g); settings.save(context) }
    val isBroadcasting get() = broadcasting

    fun release() {
        stopBroadcastInternal()
        wantSource = false
        source?.close(); source = null
    }

    // ------------------------------------------------------------------ estado

    fun status(): EngineStatus {
        val outs = hub?.outputs?.map { OutputStatus(it.name, it.state, outputMessages[it.name], it.describeEndpoint(), it.stats.snapshot()) } ?: emptyList()
        val tally = when {
            !broadcasting && lastError != null && source == null -> Tally.ERROR
            !broadcasting -> Tally.IDLE
            outs.any { it.state == SinkState.ERROR } -> Tally.ERROR
            sourceMessage != null -> Tally.DISCONNECTED
            outs.any { it.state == SinkState.LIVE } -> Tally.LIVE
            outs.any { it.state == SinkState.RECONNECTING } -> Tally.DISCONNECTED
            else -> Tally.CONNECTED // servidor activo esperando receptor
        }
        val e = encoder
        // Sin transmitir, se muestra la ruta que se usaría con la configuración actual.
        val preview = if (broadcasting) null else try { routeFor(settings.protocol, settings) } catch (_: Exception) { null }
        return EngineStatus(
            previewing = source != null,
            broadcasting = broadcasting,
            tally = tally,
            sourceDescription = source?.description ?: "Sin fuente",
            sourceMessage = sourceMessage,
            encoderInfo = e?.let { "${it.codecName} · ${it.bitrateMode} ${it.bitrate / 1000} kbps" } ?: "",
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
            sdpFile = sdpFile,
            uptimeSec = if (broadcasting) (System.nanoTime() - startedAtNs) / 1_000_000_000L else 0,
        )
    }

    fun clearError() { lastError = null; notifyChanged() }

    private fun notifyChanged() { onStatusChanged?.invoke() }
}
