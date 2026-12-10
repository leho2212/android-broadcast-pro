package com.broadcastpro.app.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.broadcastpro.app.capture.CameraControls
import com.broadcastpro.app.capture.CameraEngine
import com.broadcastpro.app.capture.UsbCaptureEngine
import com.broadcastpro.app.encode.VideoEncoder
import com.broadcastpro.app.engine.BroadcastEngine
import com.broadcastpro.app.engine.EngineStatus
import com.broadcastpro.app.engine.Tally
import com.broadcastpro.app.output.NdiSupport
import com.broadcastpro.app.production.pickStandbyImage
import com.broadcastpro.app.service.BroadcastService
import com.broadcastpro.app.settings.Protocol
import com.broadcastpro.app.settings.SourceRef
import com.broadcastpro.app.settings.SrtMode
import com.broadcastpro.app.settings.StreamSettings
import com.broadcastpro.core.output.SinkState

/**
 * Pantalla principal estilo consola de producción: vista previa con tally, selección
 * de fuente y protocolo, parámetros de calidad, estado, vúmetro y estadísticas reales.
 */
class MainActivity : Activity() {
    private var service: BroadcastService? = null
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var surfaceView: SurfaceView
    private lateinit var previewFrame: AspectFrame
    private lateinit var overlayTally: TextView
    private lateinit var overlayInfo: TextView
    private lateinit var lampLive: TallyLamp
    private lateinit var lampConnected: TallyLamp
    private lateinit var lampDisconnected: TallyLamp
    private lateinit var lampError: TallyLamp
    private lateinit var statusText: TextView
    private lateinit var statsText: TextView
    private lateinit var destinationText: TextView
    private lateinit var meter: AudioMeterView
    private lateinit var muteButton: TextView
    private lateinit var startButton: View
    private lateinit var stopButton: View
    /** Botones individuales: uno por salida (RTP/UDP, SRT, RTSP, NDI, OMT y cada destino de plataforma). */
    private lateinit var outputsBox: LinearLayout
    private val outputButtons = LinkedHashMap<String, Pair<BroadcastEngine.OutputChoice, android.widget.Button>>()
    private var outputsSignature = ""
    /** Si OMT funciona en este teléfono (libvmx existe solo para 64 bits; carga la biblioteca nativa). */
    private val omtInApk by lazy { com.broadcastpro.app.output.OmtSupport.isAvailable }
    /** Si el APK incluye NDI (se comprueba una vez; carga la biblioteca nativa). */
    private val ndiInApk by lazy { com.broadcastpro.app.output.NdiSupport.isAvailable }
    private lateinit var qualityBox: LinearLayout
    private lateinit var protocolBox: LinearLayout
    private lateinit var cameraControlsBox: LinearLayout
    private lateinit var sdpButton: View
    private var surfaceReady = false
    private var lastQualityKey = ""

    companion object { private const val REQ_PERMS = 10; private const val REQ_SAVE_SDP = 11; private const val REQ_LOGO = 12; const val REQ_STANDBY = 13 }
    // Producción: STANDBY / EN VIVO, Fuente 1 / Fuente 2 y PiP.
    private lateinit var standbyBtn: android.widget.Button
    private lateinit var liveBtn: android.widget.Button
    private lateinit var src1Btn: android.widget.Button
    private lateinit var src2Btn: android.widget.Button
    private lateinit var src2Toggle: android.widget.Button
    private lateinit var src2Facing: android.widget.Button
    private lateinit var pipBtn: android.widget.Button
    private lateinit var pipSwapBtn: android.widget.Button
    private lateinit var pipPosBtn: android.widget.Button
    private lateinit var pipSizeLabel: TextView
    private lateinit var standbyOnStartBox: android.widget.CheckBox
    private lateinit var productionInfo: TextView
    private lateinit var sceneTag: TextView
    private var previewW = 0; private var previewH = 0
    private lateinit var overlayImage: android.widget.ImageView
    private lateinit var cropGuide: CropGuideView
    private lateinit var guideButton: android.widget.TextView
    private var shownOverlayVersion = -1

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as BroadcastService.LocalBinder).service
            service = s
            s.statusListener = { refresh() }
            if (surfaceReady) s.engine.setPreviewSurface(surfaceView.holder.surface, previewW, previewH)
            if (hasPermissions()) s.engine.startPreview()
            rebuildQuality(); rebuildProtocol(); rebuildCameraControls()
            refresh()
            handleAutomation(intent)
        }
        override fun onServiceDisconnected(name: ComponentName?) { service = null }
    }

    private val engine get() = service?.engine

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.decorView.setBackgroundColor(Palette.BG)
        setContentView(buildLayout().also { it.padForSystemBars() })
        requestPermissionsIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        bindService(Intent(this, BroadcastService::class.java), connection, Context.BIND_AUTO_CREATE)
        ui.post(ticker)
    }

    override fun onStop() {
        ui.removeCallbacks(ticker)
        service?.statusListener = null
        // Sin transmisión, se libera la cámara al salir; en directo sigue en segundo plano.
        if (service?.engine?.isBroadcasting != true) service?.engine?.stopPreview()
        unbindService(connection)
        service = null
        super.onStop()
    }

    private val ticker = object : Runnable {
        override fun run() { refresh(); ui.postDelayed(this, 500) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAutomation(intent)
    }

    /**
     * Automatización para pruebas de extremo a extremo en el emulador de CI.
     * Solo funciona en compilaciones depurables (APK debug); en release se ignora.
     *   adb shell am start -n com.broadcastpro.app/.ui.MainActivity --es abp_cmd start --es abp_protocol RTSP
     */
    private fun handleAutomation(i: Intent?) {
        if (i == null || (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        val cmd = i.getStringExtra("abp_cmd") ?: return
        i.removeExtra("abp_cmd")
        val svc = service ?: return
        when (cmd) {
            "stop" -> onStop_()
            // Mismo efecto que pulsar el botón individual de una salida (abp_key: RTP, SRT, RTSP, NDI, OMT o RTMP:<n>).
            "output_toggle" -> svc.engine.outputChoices(mainScreen = false).firstOrNull { it.key == i.getStringExtra("abp_key") }?.let { onOutput(it, confirmed = true) }
            "ndi_toggle" -> onNdi(force = i.getBooleanExtra("abp_force", false)) // mismo efecto que pulsar el botón NDI
            "omt_toggle" -> { // mismo efecto que pulsar el botón OMT
                i.getStringExtra("abp_omt_source")?.let { n -> svc.engine.applySettings(svc.engine.settings.copy(omtSourceName = n)) }
                i.getStringExtra("abp_omt_device")?.let { n -> svc.engine.applySettings(svc.engine.settings.copy(omtDeviceName = n)) }
                i.getStringExtra("abp_omt_quality")?.let { q -> com.broadcastpro.core.omt.OmtQuality.fromLabel(q)?.let { svc.engine.applySettings(svc.engine.settings.copy(omtQuality = it)) } }
                onExtra(Protocol.OMT, force = i.getBooleanExtra("abp_force", false))
            }
            // Descubrimiento DNS-SD de fuentes OMT desde el propio teléfono (resultado en logcat: «OMT prueba descubrimiento»).
            "omt_discover" -> kotlin.concurrent.thread {
                val list = com.broadcastpro.app.output.OmtSupport.discover(this, 6000)
                com.broadcastpro.app.util.AppLog.i("OMT prueba descubrimiento: ${list.size} fuente(s): ${list.joinToString(" | ")}")
            }
            "overlay" -> svc.engine.setOverlay(svc.engine.overlay.copy(enabled = i.getBooleanExtra("abp_overlay", false)))
            // Imagen de STANDBY desde un archivo (mismo código que al elegirla en la galería).
            "standby_image" -> i.getStringExtra("abp_path")?.let { path ->
                try {
                    val (w, h) = com.broadcastpro.app.production.StandbyImage.importFile(this, java.io.File(path))
                    svc.engine.reloadStandbyImage(force = true)
                    com.broadcastpro.app.util.AppLog.i("Automatización: imagen de STANDBY ${w}x$h")
                } catch (ex: Exception) { com.broadcastpro.app.util.AppLog.e("Automatización: imagen de STANDBY no válida", ex) }
            }
            // Escena (mismo efecto que los botones de Producción): abp_standby, abp_program (1/2), abp_pip, abp_pip_pos, abp_pip_size (%), abp_swap.
            "scene" -> {
                val e = svc.engine
                val errs = mutableListOf<String?>()
                if (i.hasExtra("abp_source2")) errs += applySource2Extra(i.getStringExtra("abp_source2"))
                if (i.hasExtra("abp_program")) errs += e.setProgram(i.getIntExtra("abp_program", 1) - 1)
                if (i.hasExtra("abp_pip_pos")) com.broadcastpro.core.video.PipPosition.values().firstOrNull { it.name == i.getStringExtra("abp_pip_pos") }?.let { e.setPipPosition(it) }
                if (i.hasExtra("abp_pip_size")) e.setPipSize(i.getIntExtra("abp_pip_size", 30) / 100f)
                if (i.hasExtra("abp_pip")) errs += e.setPip(i.getBooleanExtra("abp_pip", false))
                if (i.getBooleanExtra("abp_swap", false)) errs += e.swapPip()
                if (i.hasExtra("abp_standby")) errs += e.setStandby(i.getBooleanExtra("abp_standby", false))
                errs.filterNotNull().forEach { com.broadcastpro.app.util.AppLog.w("Automatización escena: $it") }
                com.broadcastpro.app.util.AppLog.i("Automatización: escena ${e.scene.describe()}")
                refresh()
            }
            // Plantilla prediseñada con todos los elementos visibles (capturas de CI de cada plantilla).
            "overlay_theme" -> com.broadcastpro.app.overlay.OverlayTheme.values().firstOrNull { it.name == i.getStringExtra("abp_theme") }?.let { t ->
                svc.engine.setOverlay(svc.engine.overlay.copy(theme = t, lowerThirdOn = true, clockOn = true, scoreOn = true, liveOn = true,
                    clockCorner = com.broadcastpro.app.overlay.Corner.TOP_RIGHT, liveCorner = com.broadcastpro.app.overlay.Corner.TOP_LEFT,
                    title = "María Fernanda López", subtitle = "Directora de Informativos", teamA = "Local", teamB = "Visitante", scoreA = 2, scoreB = 1))
            }
            // Pruebas NDI en el propio dispositivo (resultado en logcat con la etiqueta «NDI prueba»).
            "ndi_selftest" -> kotlin.concurrent.thread {
                com.broadcastpro.app.util.AppLog.i("NDI prueba autoprueba: " + com.broadcastpro.app.output.NdiSupport.selfTest(this))
            }
            "ndi_probe" -> {
                val name = svc.engine.settings.ndiName
                kotlin.concurrent.thread {
                    val r = if (com.broadcastpro.app.output.NdiSupport.isAvailable)
                        com.broadcastpro.app.output.NdiNative.nReceiveProbe(name, 10000, 4000) else "FALLO: NDI no disponible"
                    com.broadcastpro.app.util.AppLog.i("NDI prueba transmisión: $r")
                }
            }
            "start" -> {
                var st = svc.engine.settings
                i.getStringExtra("abp_protocol")?.let { p -> st = st.copy(protocol = Protocol.valueOf(p)) }
                i.getStringExtra("abp_ndi_name")?.let { n -> st = st.copy(ndiName = n) }
                i.getStringExtra("abp_omt_source")?.let { n -> st = st.copy(omtSourceName = n) }
                // Gráficos para la prueba de CI: rótulo inferior y reloj.
                if (i.hasExtra("abp_overlay")) {
                    val on = i.getBooleanExtra("abp_overlay", false)
                    svc.engine.setOverlay(svc.engine.overlay.copy(enabled = on, lowerThirdOn = on, clockOn = on, title = "ABP CI", subtitle = "Prueba de gráficos",
                        theme = com.broadcastpro.app.overlay.OverlayTheme.CLASICO, accent = com.broadcastpro.app.overlay.AccentColor.ROJO,
                        logoOn = false, scoreOn = false, liveOn = false, clockCorner = com.broadcastpro.app.overlay.Corner.TOP_LEFT))
                }
                // Destinos RTMP de prueba: abp_rtmp_url/key (+ abp_rtmp_vertical) y opcionalmente un segundo destino
                // abp_rtmp_url2/key2 (+ abp_rtmp_vertical2), p. ej. uno horizontal (YouTube) y otro vertical (TikTok).
                i.getStringExtra("abp_rtmp_url")?.let { u ->
                    fun dest(name: String, url: String, key: String?, vertical: Boolean) = com.broadcastpro.app.settings.RtmpDestination(
                        com.broadcastpro.app.settings.PlatformPreset.CUSTOM, name, url, key ?: "", true,
                        if (vertical) com.broadcastpro.core.video.VideoOrientation.PORTRAIT else com.broadcastpro.core.video.VideoOrientation.LANDSCAPE)
                    st = st.copy(rtmpDestinations = listOfNotNull(
                        dest("RTMP prueba", u, i.getStringExtra("abp_rtmp_key"), i.getBooleanExtra("abp_rtmp_vertical", false)),
                        i.getStringExtra("abp_rtmp_url2")?.let { u2 -> dest("RTMP prueba vertical", u2, i.getStringExtra("abp_rtmp_key2"), i.getBooleanExtra("abp_rtmp_vertical2", true)) },
                    ))
                }
                if (i.hasExtra("abp_abr")) st = st.copy(adaptiveBitrate = i.getBooleanExtra("abp_abr", true))
                if (i.hasExtra("abp_vertical_height")) st = st.copy(verticalWidth = i.getIntExtra("abp_vertical_width", 720), verticalHeight = i.getIntExtra("abp_vertical_height", 1280))
                i.getStringExtra("abp_host")?.let { h -> st = st.copy(rtpHost = h, srtHost = h) }
                if (i.hasExtra("abp_port")) i.getIntExtra("abp_port", 0).let { p -> st = st.copy(rtpPort = p, srtPort = p, rtspPort = p) }
                if (i.hasExtra("abp_width")) st = st.copy(width = i.getIntExtra("abp_width", 1280), height = i.getIntExtra("abp_height", 720))
                if (i.hasExtra("abp_fps")) st = st.copy(fps = i.getIntExtra("abp_fps", 30))
                if (i.hasExtra("abp_bitrate")) st = st.copy(videoBitrateKbps = i.getIntExtra("abp_bitrate", 4000))
                i.getStringExtra("abp_source")?.let { src ->
                    st = st.copy(source = if (src == "test") SourceRef(SourceRef.Type.TEST, "bars") else SourceRef(SourceRef.Type.CAMERA2, src))
                }
                if (i.hasExtra("abp_source2")) applySource2Extra(i.getStringExtra("abp_source2"))?.let { com.broadcastpro.app.util.AppLog.w("Automatización: $it") }
                if (i.hasExtra("abp_standby_on_start")) svc.engine.setStandbyOnStart(i.getBooleanExtra("abp_standby_on_start", false))
                if (i.hasExtra("abp_standby")) svc.engine.setStandby(i.getBooleanExtra("abp_standby", false))
                if (i.hasExtra("abp_audio")) st = st.copy(audioInput = if (i.getBooleanExtra("abp_audio", true))
                    com.broadcastpro.app.settings.AudioInput.BUILTIN_MIC else com.broadcastpro.app.settings.AudioInput.NONE)
                svc.engine.applySettings(st)
                com.broadcastpro.app.util.AppLog.i("Automatización: inicio ${st.protocol} ${st.width}x${st.height}@${st.fps}")
                // abp_no_start: solo prepara los ajustes (las salidas se encienden luego con output_toggle).
                if (!i.getBooleanExtra("abp_no_start", false)) ui.postDelayed({ onStart_() }, 2500)
            }
        }
    }

    // ----------------------------------------------------------------- permisos

    private fun hasPermissions() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestPermissionsIfNeeded() {
        val perms = mutableListOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), REQ_PERMS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (hasPermissions()) { engine?.startPreview(); rebuildQuality(); rebuildCameraControls() }
        else Toast.makeText(this, "Sin permiso de cámara solo se pueden usar capturadoras USB.", Toast.LENGTH_LONG).show()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            Toast.makeText(this, "Sin permiso de micrófono la transmisión será sin audio.", Toast.LENGTH_LONG).show()
    }

    // ------------------------------------------------------------------ diseño

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Palette.BG)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        // Columna izquierda: vista previa + controles de cámara
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        previewFrame = AspectFrame(this).apply { background = rounded(0xFF000000.toInt(), dp(6).toFloat(), 1) }
        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) {}
            override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                surfaceReady = true
                previewW = width; previewH = height
                engine?.setPreviewSurface(h.surface, width, height)
            }
            override fun surfaceDestroyed(h: SurfaceHolder) {
                surfaceReady = false
                engine?.setPreviewSurface(null)
            }
        })
        previewFrame.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        // Los gráficos se muestran encima de la vista previa (en el vídeo se componen con OpenGL).
        // FIT_CENTER: los gráficos de una salida vertical se ven centrados, justo sobre la zona que se recorta.
        overlayImage = android.widget.ImageView(this).apply { scaleType = android.widget.ImageView.ScaleType.FIT_CENTER }
        previewFrame.addView(overlayImage, FrameLayout.LayoutParams(-1, -1))
        cropGuide = CropGuideView(this)
        previewFrame.addView(cropGuide, FrameLayout.LayoutParams(-1, -1))
        // Botón de las líneas guía verticales: AUTO (si hay destinos verticales) → SIEMPRE → OCULTAS.
        guideButton = label("GUÍA 9:16", 11f, 0xFFFFFFFF.toInt(), true).apply {
            setPadding(dp(8), dp(4), dp(8), dp(4)); background = rounded(0x99000000.toInt(), dp(4).toFloat())
            setOnClickListener {
                val e = engine ?: return@setOnClickListener
                e.applySettings(e.settings.copy(verticalGuide = (e.settings.verticalGuide + 1) % 3))
                updateCropGuide(e.settings)
            }
        }
        previewFrame.addView(guideButton, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
        overlayTally = label("PREVIEW", 14f, 0xFFFFFFFF.toInt(), true).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4)); background = rounded(Palette.OFF, dp(4).toFloat())
        }
        previewFrame.addView(overlayTally, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { setMargins(dp(8), dp(8), 0, 0) })
        overlayInfo = label("", 11f, Palette.TEXT).apply { setShadowLayer(3f, 0f, 0f, 0xFF000000.toInt()) }
        previewFrame.addView(overlayInfo, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(8), 0, 0, dp(6)) })
        // Indicador de lo que sale al aire: STANDBY (imagen de espera) o la fuente / PiP en vivo.
        sceneTag = label("", 13f, 0xFF000000.toInt(), true).apply {
            setPadding(dp(10), dp(4), dp(10), dp(4)); visibility = View.GONE
        }
        previewFrame.addView(sceneTag, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { setMargins(0, dp(8), 0, 0) })
        left.addView(previewFrame, lp(-1, 0, 1f))
        cameraControlsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(ScrollView(this).apply { addView(cameraControlsBox) }, lp(-1, dp(120), 0f, dp(6)))
        root.addView(left, LinearLayout.LayoutParams(0, -1, 1.7f))

        // Columna derecha: consola
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(8), 0, 0, 0) }
        val scroll = ScrollView(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(col)

        val tallyRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        lampLive = TallyLamp(this, "LIVE", Palette.LIVE)
        lampConnected = TallyLamp(this, "CONNECTED", Palette.CONNECTED)
        lampDisconnected = TallyLamp(this, "DISCONNECTED", Palette.WARN)
        lampError = TallyLamp(this, "ERROR", Palette.ERROR)
        for (l in listOf(lampLive, lampConnected, lampDisconnected, lampError)) tallyRow.addView(l, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        col.addView(tallyRow)

        val statusPanel = panel()
        statusText = label("", 12f)
        statusPanel.addView(statusText)
        col.addView(statusPanel, lp(top = dp(6)))

        startButton = consoleButton("● INICIAR TRANSMISIÓN", Palette.LIVE) { onStart_() }
        stopButton = consoleButton("■ DETENER TRANSMISIÓN", Palette.OFF) { onStop_() }
        col.addView(startButton, lp(top = dp(6)))
        col.addView(stopButton, lp(top = dp(4)))
        col.addView(sectionTitle("Producción · STANDBY, fuentes y PiP"))
        col.addView(buildProductionPanel())
        // Cada salida con su propio botón: se inicia y se detiene por separado sin cortar las demás.
        col.addView(sectionTitle("Salidas · inicio individual"))
        outputsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(outputsBox)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(consoleButton("CAMBIAR FUENTE", Palette.PANEL_2) { chooseSource() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(4) })
        row.addView(consoleButton("CONFIGURACIÓN", Palette.PANEL_2) { startActivity(Intent(this, SettingsActivity::class.java)) }, LinearLayout.LayoutParams(0, -2, 1f))
        col.addView(row, lp(top = dp(4)))
        col.addView(consoleButton("GRÁFICOS", Palette.PANEL_2) { overlayDialog() }, lp(top = dp(4)))

        col.addView(sectionTitle("Protocolo y destino"))
        protocolBox = panel()
        col.addView(protocolBox)

        col.addView(sectionTitle("Calidad"))
        qualityBox = panel()
        col.addView(qualityBox)

        col.addView(sectionTitle("Audio"))
        val audioPanel = panel()
        meter = AudioMeterView(this)
        audioPanel.addView(meter, lp(-1, dp(16)))
        val audioRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        muteButton = consoleButton("SILENCIAR", Palette.PANEL_2) {
            val e = engine ?: return@consoleButton
            e.setMuted(!(e.status().audioMuted))
        }
        audioRow.addView(muteButton, LinearLayout.LayoutParams(-2, -2))
        val gain = SeekBar(this).apply {
            max = 200
            progress = (StreamSettings.load(this@MainActivity).audioGain * 100).toInt()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) engine?.setGain(p / 100f) }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        audioRow.addView(label("Volumen", 12f, Palette.MUTED).apply { setPadding(dp(8), 0, dp(4), 0) })
        audioRow.addView(gain, LinearLayout.LayoutParams(0, -2, 1f))
        audioPanel.addView(audioRow, lp(top = dp(4)))
        col.addView(audioPanel)

        col.addView(sectionTitle("Red y estadísticas"))
        val statsPanel = panel()
        statsText = label("", 12f).apply { typeface = android.graphics.Typeface.MONOSPACE }
        statsPanel.addView(statsText)
        sdpButton = consoleButton("GUARDAR / COMPARTIR SDP", Palette.ACCENT) { sdpActions() }
        statsPanel.addView(sdpButton, lp(top = dp(6)))
        col.addView(statsPanel)

        right.addView(scroll, lp(-1, -1))
        root.addView(right, LinearLayout.LayoutParams(0, -1, 1f))
        return root
    }

    // -------------------------------------------------------------- secciones

    private fun currentSettings() = engine?.settings ?: StreamSettings.load(this)

    private fun rebuildProtocol() {
        protocolBox.removeAllViews()
        val s = currentSettings()
        val protocols = Protocol.values().toList()
        val sp = spinner(protocols, protocols.indexOf(s.protocol),
            { p -> when {
                p == Protocol.NDI && !NdiSupport.isAvailable -> "NDI (no disponible en esta compilación)"
                p == Protocol.OMT && !omtInApk -> "OMT (no disponible en este teléfono)"
                else -> p.label
            } }) { i ->
            val p = protocols[i]
            if (p == Protocol.NDI && !NdiSupport.isAvailable) {
                Toast.makeText(this, NdiSupport.UNAVAILABLE_REASON, Toast.LENGTH_LONG).show()
                rebuildProtocol(); return@spinner
            }
            if (p == Protocol.OMT && !omtInApk) {
                Toast.makeText(this, com.broadcastpro.app.output.OmtSupport.UNAVAILABLE_REASON, Toast.LENGTH_LONG).show()
                rebuildProtocol(); return@spinner
            }
            if (engine?.isBroadcasting == true) {
                Toast.makeText(this, "Detén la transmisión para cambiar de protocolo.", Toast.LENGTH_SHORT).show()
                rebuildProtocol(); return@spinner
            }
            engine?.applySettings(currentSettings().copy(protocol = p))
            rebuildProtocol()
        }
        protocolBox.addView(sp, lp())
        destinationText = label(destinationSummary(s), 12f, Palette.MUTED).apply { setPadding(0, dp(6), 0, 0) }
        protocolBox.addView(destinationText)
    }

    private fun destinationSummary(s: StreamSettings): String {
        fun one(p: Protocol): String = when (p) {
            Protocol.RTP -> "RTP → ${s.rtpHost}:${s.rtpPort} (vídeo PT ${s.rtpPayloadType}), audio :${s.rtpPort + 2}"
            Protocol.SRT -> when (s.srtMode) {
                SrtMode.CALLER -> "SRT Caller → ${s.srtHost}:${s.srtPort}"
                SrtMode.LISTENER -> "SRT Listener en el puerto ${s.srtPort}"
                SrtMode.RENDEZVOUS -> "SRT Rendezvous ↔ ${s.srtHost}:${s.srtPort}"
            } + " · latencia ${s.srtLatencyMs} ms" + if (s.srtPassphrase.isNotEmpty()) " · AES-${s.srtKeyLength * 8}" else ""
            Protocol.RTSP -> "rtsp://${engine?.status()?.localInterface?.ipv4 ?: "<IP>"}:${s.rtspPort}/${s.rtspPath}"
            Protocol.NDI -> "NDI «${s.ndiName}»"
            Protocol.OMT -> "OMT «" + com.broadcastpro.core.omt.omtFullName(s.omtDeviceName.ifBlank { com.broadcastpro.app.output.OmtSupport.defaultDeviceName(this) }, s.omtSourceName) + "» · calidad ${s.omtQuality.label}"
            Protocol.RTMP -> s.activeRtmp.joinToString(" + ") { it.name }.ifEmpty { "sin destinos activos" }
        }
        return one(s.protocol) + (s.secondaryProtocol?.let { "\n+ simultánea: " + one(it) } ?: "")
    }

    private data class Choice(val w: Int, val h: Int, val label: String)

    private fun rebuildQuality() {
        qualityBox.removeAllViews()
        val e = engine
        val s = currentSettings()
        val src = e?.currentSource
        // Resoluciones realmente admitidas por la fuente y por el codificador.
        val candidates = listOf(Choice(1280, 720, "720p"), Choice(1920, 1080, "1080p"), Choice(3840, 2160, "4K UHD"))
        val res: List<Choice>
        val fpsFor: (Choice) -> List<Int>
        when (src) {
            is CameraEngine -> {
                val d = src.descriptor
                res = candidates.filter { d.sizes.contains(it.w to it.h) && listOf(25, 30, 50, 60).any { f -> d.supportsFps(f) && VideoEncoder.supports(it.w, it.h, f) } }
                fpsFor = { c -> listOf(25, 30, 50, 60).filter { d.supportsFps(it) && VideoEncoder.supports(c.w, c.h, it) } }
            }
            is UsbCaptureEngine -> {
                val modes = src.modes
                res = if (modes.isEmpty()) candidates.filter { it.h <= 1080 } else candidates.filter { c -> modes.any { it.width == c.w && it.height == c.h } }
                fpsFor = { c -> modes.filter { it.width == c.w && it.height == c.h }.flatMap { it.fps }.distinct().filter { it in listOf(25, 30, 50, 60) && VideoEncoder.supports(c.w, c.h, it) }.sorted().ifEmpty { listOf(30) } }
            }
            is com.broadcastpro.app.capture.TestPatternSource -> {
                res = candidates.filter { VideoEncoder.supports(it.w, it.h, 30) }
                fpsFor = { c -> listOf(25, 30, 50, 60).filter { VideoEncoder.supports(c.w, c.h, it) } }
            }
            else -> { res = candidates.take(2); fpsFor = { listOf(30) } }
        }
        if (res.isEmpty()) { qualityBox.addView(label("La fuente actual no ofrece 720p, 1080p ni 4K compatibles con el codificador.", 12f, Palette.WARN)); return }
        val curRes = res.indexOfFirst { it.w == s.width && it.h == s.height }.let { if (it < 0) 0 else it }
        val fpsList = fpsFor(res[curRes])
        val curFps = fpsList.indexOf(s.fps).let { if (it < 0) fpsList.indexOf(30).coerceAtLeast(0) else it }
        val bitrates = listOf(2000, 3000, 4500, 6000, 8000, 10000, 12000, 16000, 20000, 25000, 35000, 45000)
        val curBr = bitrates.indexOf(s.videoBitrateKbps).let { if (it < 0) bitrates.indexOf(8000) else it }
        val live = e?.isBroadcasting == true

        fun row(title: String, v: View) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            r.addView(label(title, 12f, Palette.MUTED), LinearLayout.LayoutParams(dp(76), -2))
            r.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
            qualityBox.addView(r, lp(top = dp(4)))
        }
        row("Resolución", spinner(res, curRes, { it.label }) { i ->
            if (live) { Toast.makeText(this, "Detén la transmisión para cambiar la resolución.", Toast.LENGTH_SHORT).show(); rebuildQuality(); return@spinner }
            val c = res[i]
            val f = fpsFor(c).let { if (s.fps in it) s.fps else it.firstOrNull() ?: 30 }
            engine?.applySettings(currentSettings().copy(width = c.w, height = c.h, fps = f, videoBitrateKbps = recommendedBitrate(c.h, f)))
            ui.postDelayed({ rebuildQuality() }, 300)
        }.apply { isEnabled = !live })
        row("FPS", spinner(fpsList, curFps, { "$it fps" }) { i ->
            if (live) { rebuildQuality(); return@spinner }
            engine?.applySettings(currentSettings().copy(fps = fpsList[i]))
        }.apply { isEnabled = !live })
        row("Bitrate", spinner(bitrates, curBr, { "${it / 1000.0} Mbps" }) { i ->
            engine?.applySettings(currentSettings().copy(videoBitrateKbps = bitrates[i]))
            if (live) engine?.setBitrateFactor(1.0)
        })
        row("GOP", label("${s.gopFrames} fotogramas (${"%.1f".format(s.gopFrames.toFloat() / s.fps)} s) · ajustable en Configuración", 12f))
        if (s.height >= 2160) qualityBox.addView(label("4K depende del codificador y de la temperatura del equipo: verifica la estabilidad antes de usarlo en directo.", 11f, Palette.WARN))
        previewFrame.ratio = s.width.toFloat() / s.height
        // La vista previa la dibuja el compositor (lo mismo que sale al aire): 960 de ancho bastan para el panel de la
        // pantalla y no restan GPU al codificador.
        val k = if (engine?.productionUnavailable != null) 1f else minOf(1f, 960f / s.width)
        surfaceView.holder.setFixedSize((s.width * k).toInt() / 2 * 2, (s.height * k).toInt() / 2 * 2)
    }

    private fun recommendedBitrate(h: Int, fps: Int): Int {
        val base = when { h >= 2160 -> 35000; h >= 1080 -> 8000; else -> 4500 }
        return if (fps >= 50) (base * 1.5).toInt().let { listOf(6000, 12000, 45000).first { b -> b >= it } } else base
    }

    private fun rebuildCameraControls() {
        cameraControlsBox.removeAllViews()
        val cam = engine?.currentSource as? CameraEngine
        if (cam == null) {
            cameraControlsBox.addView(label(
                if (engine?.currentSource is UsbCaptureEngine) "Fuente USB: los controles de imagen se ajustan en la cámara o capturadora." else "",
                12f, Palette.MUTED))
            return
        }
        val d = cam.descriptor
        fun slider(title: String, max: Int, value: Int, enabled: Boolean = true, onChange: (Int) -> Unit) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            r.addView(label(title, 12f, Palette.MUTED), LinearLayout.LayoutParams(dp(90), -2))
            r.addView(SeekBar(this).apply {
                this.max = max; progress = value; isEnabled = enabled
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
                    override fun onStartTrackingTouch(sb: SeekBar?) {}
                    override fun onStopTrackingTouch(sb: SeekBar?) {}
                })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            cameraControlsBox.addView(r)
        }
        val c = cam.controls
        val zr = d.zoomRange
        slider("Zoom %.1f–%.0fx".format(zr.lower, zr.upper), 100, (((c.zoom - zr.lower) / (zr.upper - zr.lower).coerceAtLeast(0.01f)) * 100).toInt(), zr.upper > zr.lower) { p ->
            cam.updateControls(cam.controls.copy(zoom = zr.lower + (zr.upper - zr.lower) * p / 100f))
        }
        if (d.supportsManualFocus) {
            slider("Enfoque manual", 100, ((c.focusDistance / d.minFocusDistance) * 100).toInt()) { p ->
                cam.updateControls(cam.controls.copy(autoFocus = false, focusDistance = d.minFocusDistance * p / 100f))
            }
        }
        val range = d.aeCompRange
        if (range.upper > range.lower) {
            slider("Exposición %+.1f EV".format(c.exposureCompensation * d.aeCompStep), range.upper - range.lower, c.exposureCompensation - range.lower) { p ->
                cam.updateControls(cam.controls.copy(exposureCompensation = range.lower + p))
            }
        }
        val toggles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun toggle(text: String, on: Boolean, enabled: Boolean = true, action: () -> Unit) {
            toggles.addView(consoleButton(text, if (on) Palette.ACCENT else Palette.PANEL_2) { action(); ui.postDelayed({ rebuildCameraControls() }, 100) }.apply { isEnabled = enabled; textSize = 11f },
                LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(4) })
        }
        toggle("AF AUTO", c.autoFocus, d.supportsAf) { cam.updateControls(cam.controls.copy(autoFocus = true, focusLocked = false)) }
        toggle("BLOQUEAR AF", c.focusLocked, d.supportsAf) { cam.updateControls(cam.controls.copy(autoFocus = true, focusLocked = !cam.controls.focusLocked)) }
        toggle("BLOQ. AE", c.aeLock) { cam.updateControls(cam.controls.copy(aeLock = !cam.controls.aeLock)) }
        toggle("BLOQ. AWB", c.awbLock) { cam.updateControls(cam.controls.copy(awbLock = !cam.controls.awbLock)) }
        cameraControlsBox.addView(HorizontalScroll(toggles))
        val awbNames = mapOf(
            CaptureRequest.CONTROL_AWB_MODE_AUTO to "Balance de blancos: Auto",
            CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT to "Luz día (5500 K)",
            CaptureRequest.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Nublado",
            CaptureRequest.CONTROL_AWB_MODE_INCANDESCENT to "Incandescente (3200 K)",
            CaptureRequest.CONTROL_AWB_MODE_FLUORESCENT to "Fluorescente",
            CaptureRequest.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Fluorescente cálido",
            CaptureRequest.CONTROL_AWB_MODE_SHADE to "Sombra",
            CaptureRequest.CONTROL_AWB_MODE_TWILIGHT to "Crepúsculo",
        )
        val modes = d.awbModes.filter { it in awbNames }
        if (modes.size > 1) {
            cameraControlsBox.addView(spinner(modes, modes.indexOf(c.awbMode), { awbNames[it]!! }) { i ->
                cam.updateControls(cam.controls.copy(awbMode = modes[i]))
            }, lp(top = dp(4)))
        }
    }

    @Suppress("FunctionName")
    private fun HorizontalScroll(child: View) = android.widget.HorizontalScrollView(this).apply { addView(child) }

    // ---------------------------------------------------------------- acciones

    private fun onStart_() {
        val s = service ?: return
        if (s.engine.settings.audioInput != com.broadcastpro.app.settings.AudioInput.NONE &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            s.engine.applySettings(s.engine.settings.copy(audioInput = com.broadcastpro.app.settings.AudioInput.NONE))
            Toast.makeText(this, "Sin permiso de micrófono: se transmite sin audio.", Toast.LENGTH_LONG).show()
        }
        s.engine.clearError()
        val err = s.startBroadcast()
        if (err != null) {
            AlertDialog.Builder(this).setTitle("No se pudo iniciar").setMessage(err).setPositiveButton("Aceptar", null).show()
        } else {
            if (s.engine.settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            // Avisos de red que no bloquean (p. ej. IP privada por datos móviles): se transmite igualmente.
            val st = s.engine.status()
            if (st.networkWarnings.isNotEmpty()) {
                AlertDialog.Builder(this).setTitle("Transmitiendo por ${st.route}")
                    .setMessage(st.networkWarnings.joinToString("\n\n"))
                    .setPositiveButton("Aceptar", null).show()
            }
        }
        rebuildQuality(); refresh()
    }

    private fun onNdi(force: Boolean = false) = onExtra(Protocol.NDI, force)

    /**
     * Botones NDI y OMT. Sin transmisión, emite solo por ese protocolo; con una transmisión en curso, lo añade sin
     * cortarla (nunca se detiene otra salida). En teléfonos por debajo de lo recomendado se pide confirmación antes.
     */
    private fun onExtra(p: Protocol, force: Boolean = false) {
        val s = service ?: return
        val e = s.engine
        val on = if (p == Protocol.OMT) e.omtActive else e.ndiActive
        val n = p.name
        if (!force && !on) e.addWarning(p)?.let { why ->
            AlertDialog.Builder(this).setTitle("¿Añadir $n a la transmisión?")
                .setMessage("Este teléfono está por debajo de lo recomendado para emitir $n a la vez que otra salida ($why). " +
                    "$n decodifica el vídeo y lo vuelve a codificar, así que puede calentarse o perder fotogramas. " +
                    "La transmisión en curso no se detiene. Alternativa: detenga la transmisión y pulse INICIAR $n para emitir solo por $n.")
                .setPositiveButton("Añadir de todos modos") { _, _ -> onExtra(p, force = true) }
                .setNegativeButton("Cancelar", null).show()
            return
        }
        if (on) { s.stopExtra(p); if (!e.isBroadcasting) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); rebuildQuality(); refresh(); return }
        if (e.settings.audioInput != com.broadcastpro.app.settings.AudioInput.NONE &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            e.applySettings(e.settings.copy(audioInput = com.broadcastpro.app.settings.AudioInput.NONE))
            Toast.makeText(this, "Sin permiso de micrófono: $n sale sin audio.", Toast.LENGTH_LONG).show()
        }
        e.clearError()
        val wasLive = e.isBroadcasting
        val err = s.startExtra(p, force)
        if (err != null) {
            com.broadcastpro.app.util.AppLog.w("Botón $n: $err")
            AlertDialog.Builder(this).setTitle("No se pudo iniciar $n").setMessage(err).setPositiveButton("Aceptar", null).show()
        } else {
            if (e.settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val msg = if (p == Protocol.OMT) {
                val name = e.omtOutput?.publishedName ?: e.settings.omtSourceName
                if (wasLive) "OMT añadido: «$name» anunciado en la red junto a la transmisión en curso."
                else "OMT iniciado: en vMix, Add Input → NDI / OMT y elija «$name»."
            } else {
                if (wasLive) "NDI añadido: «${e.settings.ndiName}» visible en la red junto a la transmisión en curso."
                else "NDI iniciado: en vMix, Add Input → NDI y elija «${e.settings.ndiName}»."
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        }
        rebuildQuality(); refresh()
    }

    /** Crea los botones individuales (2 por fila) cuando cambia la lista de salidas (p. ej. destinos editados). */
    private fun rebuildOutputButtons(choices: List<BroadcastEngine.OutputChoice>) {
        outputsBox.removeAllViews(); outputButtons.clear()
        choices.chunked(2).forEach { pair ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            pair.forEachIndexed { i, c ->
                val b = consoleButton("▶ ${c.label}", Palette.ACCENT) { onOutput(c) }
                b.textSize = 12f
                outputButtons[c.key] = c to b
                row.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i == 0) marginEnd = dp(4) })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
            outputsBox.addView(row, lp(top = dp(4)))
        }
    }

    /** Estado de cada botón individual: ▶ (apagada) o ■ EN VIVO (encendida); gris si no está disponible en este teléfono. */
    private fun refreshOutputButtons(e: BroadcastEngine, st: EngineStatus) {
        val choices = e.outputChoices()
        val sig = choices.joinToString("|") { "${it.key}=${it.label}=${it.available != null}=${it.setup != null}" }
        if (sig != outputsSignature) { outputsSignature = sig; rebuildOutputButtons(choices) }
        for ((key, pair) in outputButtons) {
            val (c, b) = pair
            val on = e.isOutputActive(key)
            b.text = when {
                c.available != null -> "${c.label}\n(no disponible)"
                c.setup != null && !on -> "⚙ ${c.label}\n(configurar)"
                on -> "■ ${c.label}\nEN VIVO · detener"
                else -> "▶ ${c.label}"
            }
            b.alpha = when { c.available != null -> 0.4f; c.setup != null && !on -> 0.7f; else -> 1f }
            val color = when {
                on -> Palette.LIVE
                st.broadcasting -> Palette.PANEL_2
                else -> Palette.ACCENT
            }
            b.background = rounded(color, dp(6).toFloat(), if (on) 0 else dp(1), Palette.BORDER)
        }
    }

    /** Botón individual: inicia la salida sola, la añade a la transmisión en curso o la detiene, sin tocar las demás. */
    private fun onOutput(c: BroadcastEngine.OutputChoice, confirmed: Boolean = false) {
        val s = service ?: return
        val e = s.engine
        c.available?.let { why ->
            AlertDialog.Builder(this).setTitle("${c.label} no disponible").setMessage(why).setPositiveButton("Aceptar", null).show(); return
        }
        if (c.setup != null && !e.isOutputActive(c.key)) {
            AlertDialog.Builder(this).setTitle("Configurar ${c.label}").setMessage(c.setup)
                .setPositiveButton("Abrir Configuración") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
                .setNegativeButton("Cancelar", null).show(); return
        }
        if (c.protocol == Protocol.NDI || c.protocol == Protocol.OMT) { onExtra(c.protocol); return }
        if (e.isOutputActive(c.key)) {
            s.stopOutput(c.key)
            if (!e.isBroadcasting) window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Toast.makeText(this, "${c.label} detenido." + if (e.isBroadcasting) " Las demás salidas siguen en directo." else "", Toast.LENGTH_SHORT).show()
            rebuildQuality(); refresh(); return
        }
        if (!confirmed && e.restartNeededFor(c.key)) {
            AlertDialog.Builder(this).setTitle("¿Añadir ${c.label}?")
                .setMessage("La transmisión en curso es solo vertical 9:16 y ${c.label} necesita vídeo horizontal. Para añadirla se rehace " +
                    "la codificación: las salidas en curso se cortan 1-2 segundos y se reconectan solas.")
                .setPositiveButton("Añadir") { _, _ -> onOutput(c, confirmed = true) }
                .setNegativeButton("Cancelar", null).show()
            return
        }
        if (e.settings.audioInput != com.broadcastpro.app.settings.AudioInput.NONE &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            e.applySettings(e.settings.copy(audioInput = com.broadcastpro.app.settings.AudioInput.NONE))
            Toast.makeText(this, "Sin permiso de micrófono: se transmite sin audio.", Toast.LENGTH_LONG).show()
        }
        e.clearError()
        val wasLive = e.isBroadcasting
        val err = s.startOutput(c.key)
        if (err != null) {
            com.broadcastpro.app.util.AppLog.w("Botón ${c.label}: $err")
            AlertDialog.Builder(this).setTitle("No se pudo iniciar ${c.label}").setMessage(err).setPositiveButton("Aceptar", null).show()
        } else {
            if (e.settings.keepScreenOn) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Toast.makeText(this, if (wasLive) "${c.label} añadido sin cortar las demás salidas." else "${c.label} iniciado.", Toast.LENGTH_SHORT).show()
            val st = e.status()
            if (!wasLive && st.networkWarnings.isNotEmpty()) {
                AlertDialog.Builder(this).setTitle("Transmitiendo por ${st.route}")
                    .setMessage(st.networkWarnings.joinToString("\n\n")).setPositiveButton("Aceptar", null).show()
            }
        }
        rebuildQuality(); refresh()
    }

    private fun onStop_() {
        service?.stopBroadcast()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        rebuildQuality(); refresh()
    }

    private fun chooseSource() {
        val e = engine ?: return
        val cams = if (hasPermissions()) CameraEngine.list(this) else emptyList()
        val usb = UsbCaptureEngine.list(this)
        val labels = cams.map { it.label } + usb.map { "USB UVC: ${it.label}" } + "Señal de prueba (barras de color)"
        val refs = cams.map { SourceRef(SourceRef.Type.CAMERA2, it.id) } + usb.map { SourceRef(SourceRef.Type.UVC, it.key) } + SourceRef(SourceRef.Type.TEST, "bars")
        if (labels.isEmpty()) {
            Toast.makeText(this, "No se detectaron cámaras ni capturadoras USB.", Toast.LENGTH_LONG).show(); return
        }
        AlertDialog.Builder(this)
            .setTitle(if (e.isBroadcasting) "Cambiar fuente (en directo, misma resolución)" else "Seleccionar fuente")
            .setItems(labels.toTypedArray()) { _, i ->
                e.switchSource(refs[i])
                ui.postDelayed({ rebuildQuality(); rebuildCameraControls() }, 1500)
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ------------------------------------------------------------- producción

    /**
     * Controles de producción: STANDBY / EN VIVO, imagen de espera, Fuente 1 (USB-C) / Fuente 2 (cámara del teléfono)
     * y PiP. Todos actúan antes del codificador: se pueden usar en plena transmisión sin cortarla.
     */
    private fun buildProductionPanel(): View {
        val p = panel()
        fun row(vararg views: View): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            views.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i < views.size - 1) marginEnd = dp(4) }) }
        }
        fun act(err: String?) { if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show(); refresh() }
        standbyBtn = consoleButton("STANDBY", Palette.PANEL_2) { act(engine?.setStandby(true)) }
        liveBtn = consoleButton("EN VIVO", Palette.PANEL_2) { act(engine?.setStandby(false)) }
        p.addView(row(standbyBtn, liveBtn))
        val pick = consoleButton("IMAGEN DE ESPERA…", Palette.PANEL_2) { pickStandbyImage(this, REQ_STANDBY) }
        standbyOnStartBox = android.widget.CheckBox(this).apply {
            text = "Iniciar en STANDBY"; setTextColor(Palette.TEXT); textSize = 12f
            setOnCheckedChangeListener { b, on -> if (b.isPressed) engine?.setStandbyOnStart(on) }
        }
        p.addView(row(pick, standbyOnStartBox), lp(top = dp(4)))
        src1Btn = consoleButton("FUENTE 1 · USB-C", Palette.PANEL_2) { act(engine?.setProgram(0)) }
        src2Btn = consoleButton("FUENTE 2 · CÁMARA", Palette.PANEL_2) {
            val e = engine ?: return@consoleButton
            if (!e.production.source2Enabled) act(e.setSource2(true)) else act(e.setProgram(1))
        }
        p.addView(row(src1Btn, src2Btn), lp(top = dp(6)))
        src2Toggle = consoleButton("ACTIVAR FUENTE 2", Palette.PANEL_2) {
            val e = engine ?: return@consoleButton
            act(e.setSource2(!e.production.source2Enabled))
        }
        src2Facing = consoleButton("CÁMARA TRASERA", Palette.PANEL_2) {
            val e = engine ?: return@consoleButton
            act(e.setSource2(true, front = !e.production.source2Front, test = false))
        }
        p.addView(row(src2Toggle, src2Facing), lp(top = dp(4)))
        pipBtn = consoleButton("PiP: NO", Palette.PANEL_2) { val e = engine ?: return@consoleButton; act(e.setPip(!e.scene.pip)) }
        pipSwapBtn = consoleButton("⇄ INTERCAMBIAR", Palette.PANEL_2) { act(engine?.swapPip()) }
        p.addView(row(pipBtn, pipSwapBtn), lp(top = dp(6)))
        pipPosBtn = consoleButton("POSICIÓN ↗", Palette.PANEL_2) { val e = engine ?: return@consoleButton; e.setPipPosition(e.scene.pipPosition.next()); refresh() }
        val minus = consoleButton("− TAMAÑO", Palette.PANEL_2) { val e = engine ?: return@consoleButton; e.setPipSize(e.scene.pipSize - com.broadcastpro.core.video.PipLayout.STEP); refresh() }
        val plus = consoleButton("+ TAMAÑO", Palette.PANEL_2) { val e = engine ?: return@consoleButton; e.setPipSize(e.scene.pipSize + com.broadcastpro.core.video.PipLayout.STEP); refresh() }
        p.addView(row(pipPosBtn, minus, plus), lp(top = dp(4)))
        pipSizeLabel = label("", 11f, Palette.MUTED)
        p.addView(pipSizeLabel, lp(top = dp(2)))
        productionInfo = label("", 11f, Palette.MUTED)
        p.addView(productionInfo, lp(top = dp(2)))
        return p
    }

    private fun refreshProduction(e: BroadcastEngine, st: EngineStatus) {
        val sc = e.scene
        val pr = e.production
        fun paint(b: android.widget.Button, on: Boolean, color: Int) { b.background = rounded(if (on) color else Palette.PANEL_2, dp(6).toFloat()) }
        paint(standbyBtn, sc.standby, Palette.WARN)
        paint(liveBtn, !sc.standby, Palette.LIVE)
        standbyBtn.setTextColor(if (sc.standby) 0xFF000000.toInt() else Palette.TEXT)
        val f1 = e.settings.source
        src1Btn.text = when (f1?.type) {
            com.broadcastpro.app.settings.SourceRef.Type.UVC -> "FUENTE 1 · USB-C"
            com.broadcastpro.app.settings.SourceRef.Type.TEST -> "FUENTE 1 · PRUEBA"
            else -> "FUENTE 1 · CÁMARA"
        }
        src2Btn.text = if (pr.source2Enabled) "FUENTE 2 · ${if (pr.source2Test) "PRUEBA" else if (pr.source2Front) "FRONTAL" else "TRASERA"}" else "FUENTE 2 · CÁMARA"
        paint(src1Btn, !sc.standby && sc.program == 0, Palette.LIVE)
        paint(src2Btn, !sc.standby && sc.program == 1, Palette.LIVE)
        src2Toggle.text = if (pr.source2Enabled) "DESACTIVAR FUENTE 2" else "ACTIVAR FUENTE 2"
        src2Facing.text = if (pr.source2Front) "CÁMARA FRONTAL ⇄" else "CÁMARA TRASERA ⇄"
        pipBtn.text = if (sc.pip) "PiP: SÍ" else "PiP: NO"
        paint(pipBtn, sc.pip, Palette.ACCENT)
        pipPosBtn.text = "POSICIÓN ${sc.pipPosition.arrow}"
        pipSizeLabel.text = "PiP: Fuente ${sc.secondary + 1} en ventana · ${sc.pipPosition.label} · tamaño ${(sc.pipSize * 100).toInt()} % del ancho"
        if (!standbyOnStartBox.isPressed) standbyOnStartBox.isChecked = pr.standbyOnStart
        productionInfo.text = buildString {
            append("Imagen de espera: ${if (com.broadcastpro.app.production.StandbyImage.hasCustom(this@MainActivity)) "propia (galería)" else "cartel por defecto"}")
            append("\nFuente 2: ${st.source2Info ?: "desactivada"}")
            e.productionUnavailable?.let { append("\n⚠ $it") }
        }
        // Etiqueta sobre la vista previa.
        when {
            st.sceneInfo.isEmpty() -> sceneTag.visibility = View.GONE
            sc.standby -> { sceneTag.visibility = View.VISIBLE; sceneTag.text = "STANDBY"; sceneTag.background = rounded(Palette.WARN, dp(4).toFloat()); sceneTag.setTextColor(0xFF000000.toInt()) }
            else -> {
                sceneTag.visibility = View.VISIBLE
                sceneTag.text = "EN VIVO · FUENTE ${sc.program + 1}" + if (sc.pip) " + PiP" else ""
                sceneTag.background = rounded(Palette.LIVE, dp(4).toFloat()); sceneTag.setTextColor(0xFFFFFFFF.toInt())
            }
        }
    }

    /** Copia la imagen elegida en la galería y la pone como imagen de espera (también en directo). */
    private fun importStandby(uri: android.net.Uri) {
        Toast.makeText(this, "Cargando imagen de espera…", Toast.LENGTH_SHORT).show()
        kotlin.concurrent.thread {
            val msg = try {
                val (w, h) = com.broadcastpro.app.production.StandbyImage.import(this, uri)
                "Imagen de espera guardada (${w}x$h). Se usará también en las próximas sesiones."
            } catch (ex: Exception) {
                com.broadcastpro.app.util.AppLog.e("Imagen de STANDBY no válida", ex)
                "No se pudo cargar la imagen: ${ex.message}"
            }
            ui.post {
                engine?.reloadStandbyImage(force = true)
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                refresh()
            }
        }
    }

    /** Automatización: abp_source2 = test2 | front | back | off. */
    private fun applySource2Extra(v: String?): String? {
        val e = engine ?: return null
        return when (v) {
            "off", null -> e.setSource2(false)
            "test2" -> e.setSource2(true, front = false, test = true)
            "front" -> e.setSource2(true, front = true, test = false)
            else -> e.setSource2(true, front = false, test = false)
        }
    }

    private fun sdpActions() {
        val sdp = engine?.currentSdp()
        if (sdp == null) {
            Toast.makeText(this, "El SDP se genera al iniciar una transmisión RTP (necesita SPS/PPS del codificador).", Toast.LENGTH_LONG).show(); return
        }
        AlertDialog.Builder(this).setTitle("SDP para vMix / receptor RTP").setMessage(sdp)
            .setPositiveButton("Compartir") { _, _ ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, "broadcastpro.sdp").putExtra(Intent.EXTRA_TEXT, sdp), "Enviar SDP"))
            }
            .setNeutralButton("Guardar archivo…") { _, _ ->
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/sdp").putExtra(Intent.EXTRA_TITLE, "broadcastpro.sdp"), REQ_SAVE_SDP)
            }
            .setNegativeButton("Cerrar", null).show()
    }

    @Deprecated("API de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_STANDBY && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            importStandby(uri)
            return
        }
        if (requestCode == REQ_LOGO && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            try {
                val bmp = contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) } ?: error("imagen no válida")
                java.io.FileOutputStream(com.broadcastpro.app.overlay.OverlayState.logoFile(this)).use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
                engine?.let { it.setOverlay(it.overlay.copy(logoOn = true)) }
                Toast.makeText(this, "Logotipo cargado", Toast.LENGTH_SHORT).show()
            } catch (ex: Exception) { Toast.makeText(this, "No se pudo cargar el logotipo: ${ex.message}", Toast.LENGTH_LONG).show() }
            return
        }
        if (requestCode == REQ_SAVE_SDP && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val sdp = engine?.currentSdp() ?: return
            try {
                contentResolver.openOutputStream(uri)?.use { it.write(sdp.toByteArray()) }
                Toast.makeText(this, "SDP guardado", Toast.LENGTH_SHORT).show()
            } catch (ex: Exception) { Toast.makeText(this, "No se pudo guardar: ${ex.message}", Toast.LENGTH_LONG).show() }
        }
    }

    // ------------------------------------------------------------------ estado

    /** Muestra sobre la vista previa la zona que sale en los destinos verticales (recorte central 9:16). */
    private fun updateCropGuide(st: com.broadcastpro.app.settings.StreamSettings) {
        val v = st.verticalRtmp
        guideButton.text = when (st.verticalGuide) { 1 -> "GUÍA 9:16: SIEMPRE"; 2 -> "GUÍA 9:16: OCULTA"; else -> "GUÍA 9:16: AUTO" }
        val show = when (st.verticalGuide) { 1 -> true; 2 -> false; else -> v.isNotEmpty() }
        // Con el teléfono en vertical la imagen completa ya es la vertical: no hay recorte que marcar.
        if (!show || st.phoneVertical) { cropGuide.widthFraction = 0f; return }
        cropGuide.widthFraction = com.broadcastpro.core.video.Framing.cropScale(st.width, st.height, st.verticalWidth, st.verticalHeight).first
        cropGuide.caption = "9:16" + if (v.isNotEmpty()) " · " + v.joinToString(" · ") { it.name } else " (sin destinos verticales activos)"
    }

    private fun refresh() {
        val s = service ?: return
        if (s.engine.overlayVersion != shownOverlayVersion) {
            shownOverlayVersion = s.engine.overlayVersion
            overlayImage.setImageBitmap(null); overlayImage.setImageBitmap(s.engine.overlayPreview)
        }
        updateCropGuide(s.engine.settings)
        val st = s.engine.status()
        lampLive.set(st.tally == Tally.LIVE)
        lampConnected.set(st.tally == Tally.CONNECTED || st.tally == Tally.LIVE)
        lampDisconnected.set(st.tally == Tally.DISCONNECTED)
        lampError.set(st.tally == Tally.ERROR)
        val (tallyText, tallyColor) = when (st.tally) {
            Tally.LIVE -> "● LIVE" to Palette.LIVE
            Tally.CONNECTED -> "CONNECTED · esperando receptor" to Palette.CONNECTED
            Tally.DISCONNECTED -> "DISCONNECTED" to Palette.WARN
            Tally.ERROR -> "ERROR" to Palette.ERROR
            Tally.IDLE -> "PREVIEW" to Palette.OFF
        }
        overlayTally.text = tallyText
        overlayTally.background = rounded(tallyColor, dp(4).toFloat())
        val ss = s.engine.settings
        overlayInfo.text = (if (st.sceneInfo.isNotEmpty()) "${st.sceneInfo}\n" else "") + "${st.sourceDescription}\n${ss.width}x${ss.height} · ${ss.fps} fps · ${ss.videoBitrateKbps / 1000.0} Mbps" +
            if (st.broadcasting) " · %02d:%02d:%02d".format(st.uptimeSec / 3600, st.uptimeSec / 60 % 60, st.uptimeSec % 60) else ""

        startButton.isEnabled = !st.broadcasting
        startButton.alpha = if (st.broadcasting) 0.4f else 1f
        stopButton.isEnabled = st.broadcasting
        stopButton.background = rounded(if (st.broadcasting) Palette.LIVE else Palette.OFF, dp(6).toFloat())
        stopButton.alpha = if (st.broadcasting) 1f else 0.5f
        refreshOutputButtons(s.engine, st)

        statusText.text = buildString {
            append(if (st.broadcasting) "EN TRANSMISIÓN" else "Listo para transmitir")
            st.sourceMessage?.let { append("\nFuente: $it") }
            for (o in st.outputs) {
                append("\n${o.name}: ${stateLabel(o.state)}")
                o.message?.let { append(" — $it") }
            }
            st.lastError?.let { append("\n⚠ $it") }
        }
        statusText.setTextColor(if (st.lastError != null) Palette.WARN else Palette.TEXT)

        meter.muted = st.audioMuted
        meter.setLevels(st.audioPeakDb, st.audioRmsDb)
        muteButton.text = if (st.audioMuted) "ACTIVAR AUDIO" else "SILENCIAR"
        muteButton.background = rounded(if (st.audioMuted) Palette.LIVE else Palette.PANEL_2, dp(6).toFloat())

        statsText.text = buildString {
            append("Red      : ${st.route}\n")
            append("IP local : ${st.localInterface?.label ?: "sin red"}\n")
            st.networkWarnings.forEach { append("⚠ $it\n") }
            if (st.encoderInfo.isNotEmpty()) append("Códec    : ${st.encoderInfo}\n")
            if (st.qualityInfo.isNotEmpty()) append("Calidad  : ${st.qualityInfo}\n")
            append("Audio    : ${st.audioDevice}\n")
            for (o in st.outputs) {
                val x = o.stats
                append("[${o.name}] ${o.endpoint}\n")
                append("  bitrate real ${"%.2f".format(x.bitrateBps / 1e6)} Mbps · paquetes ${x.packetsSent}\n")
                append("  tramas ${x.framesSent} · descartadas ${x.framesDropped} · errores ${x.sendErrors}\n")
                if (x.packetsLost >= 0) append("  perdidos ${x.packetsLost} · retransmitidos ${x.packetsRetransmitted}\n")
                if (x.rttMs >= 0) append("  RTT ${"%.1f".format(x.rttMs)} ms · ancho de banda est. ${"%.1f".format(x.linkBandwidthMbps)} Mbps\n")
                if (x.clients >= 0) append("  clientes ${x.clients}\n")
                if (o.name == "OMT") s.engine.omtOutput?.let { omt ->
                    append("  fuente «${omt.publishedName}» · puerto TCP ${omt.port}\n")
                    append("  ${ss.width}x${ss.height} · ${ss.fps} fps · calidad ${omt.activeQuality.label} · receptores ${omt.receivers}\n")
                    append("  VMX ${"%.1f".format(omt.avgEncodeMs)} ms/fotograma · vídeo enviado ${omt.videoFramesSent}" +
                        (if (omt.tallyText.isNotEmpty()) " · tally ${omt.tallyText}" else "") + "\n")
                }
                if (x.reconnects > 0) append("  reconexiones ${x.reconnects}\n")
            }
            append("Temp.    : ${s.thermalLabel()} · batería ${s.batteryPct}% ${if (s.charging) "(cargando)" else ""} ${"%.1f".format(s.batteryTempC)} °C")
        }
        sdpButton.visibility = if (st.outputs.any { it.name == "RTP" }) View.VISIBLE else View.GONE
        refreshProduction(s.engine, st)

        // Reconstruye las opciones de calidad cuando cambia la fuente (p. ej. modos UVC detectados).
        val key = st.sourceDescription + ((s.engine.currentSource as? UsbCaptureEngine)?.modes?.size ?: 0) + st.broadcasting
        if (key != lastQualityKey) { lastQualityKey = key; rebuildQuality(); rebuildCameraControls(); rebuildProtocol() }
    }

    private fun stateLabel(s: SinkState) = when (s) {
        SinkState.IDLE -> "inactivo"
        SinkState.CONNECTING -> "conectando"
        SinkState.WAITING_FOR_RECEIVER -> "esperando receptor"
        SinkState.LIVE -> "EN DIRECTO"
        SinkState.RECONNECTING -> "reconectando"
        SinkState.ERROR -> "error"
        SinkState.STOPPED -> "detenido"
    }

    override fun onResume() {
        super.onResume()
        val e = engine ?: return
        // Recoge los cambios hechos en Configuración.
        if (!e.isBroadcasting) e.applySettings(StreamSettings.load(this))
        e.setStandbyOnStart(com.broadcastpro.app.production.ProductionState.load(this).standbyOnStart)
        e.reloadStandbyImage()
        rebuildProtocol(); rebuildQuality()
    }

    // ----------------------------------------------------------------- gráficos

    /** Panel de gráficos: cada cambio se aplica al instante (también en directo). */
    private fun overlayDialog() {
        val eng = engine ?: return
        var o = eng.overlay
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(8), dp(16), dp(8)) }
        fun apply(n: com.broadcastpro.app.overlay.OverlayState) { o = n; eng.setOverlay(n) }
        fun check(text: String, value: Boolean, on: (Boolean) -> Unit) = android.widget.CheckBox(this).apply {
            this.text = text; setTextColor(Palette.TEXT); isChecked = value; setOnCheckedChangeListener { _, c -> on(c) }
        }
        fun edit(value: String, on: (String) -> Unit) = field(value).apply {
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(e: android.text.Editable?) { on(e.toString()) }
            })
        }
        val corners = com.broadcastpro.app.overlay.Corner.values().toList()
        box.addView(check("Gráficos activados (el compositor se inicia con la transmisión)", o.enabled) { apply(o.copy(enabled = it)) })
        if (eng.isBroadcasting && !eng.overlayActive) box.addView(label("Para que los gráficos salgan en el vídeo, actívelos y reinicie la transmisión.", 11f, Palette.WARN))
        box.addView(sectionTitle("Plantilla prediseñada"))
        val themes = com.broadcastpro.app.overlay.OverlayTheme.values().toList()
        box.addView(spinner(themes, o.theme.ordinal, { it.label }) { apply(o.copy(theme = themes[it])) })
        val accents = com.broadcastpro.app.overlay.AccentColor.values().toList()
        box.addView(spinner(accents, o.accent.ordinal, { "Color: ${it.label}" }) { apply(o.copy(accent = accents[it])) })
        box.addView(sectionTitle("Etiqueta EN VIVO"))
        box.addView(check("Mostrar etiqueta (con punto parpadeante)", o.liveOn) { apply(o.copy(liveOn = it)) })
        box.addView(spinner(corners, o.liveCorner.ordinal, { it.label }) { apply(o.copy(liveCorner = corners[it])) })
        box.addView(edit(o.liveText) { apply(o.copy(liveText = it)) })
        box.addView(sectionTitle("Logotipo (PNG con transparencia)"))
        box.addView(check("Mostrar logotipo", o.logoOn) { apply(o.copy(logoOn = it)) })
        box.addView(spinner(corners, o.logoCorner.ordinal, { it.label }) { apply(o.copy(logoCorner = corners[it])) })
        box.addView(consoleButton("ELEGIR LOGOTIPO…", Palette.PANEL_2) {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), REQ_LOGO)
        })
        val sizes = listOf(6, 9, 12, 16, 20, 25)
        box.addView(spinner(sizes, sizes.indexOf(o.logoSizePct).coerceAtLeast(2), { "Tamaño $it % del ancho" }) { apply(o.copy(logoSizePct = sizes[it])) })
        box.addView(sectionTitle("Rótulo inferior"))
        box.addView(check("Mostrar rótulo", o.lowerThirdOn) { apply(o.copy(lowerThirdOn = it)) })
        box.addView(edit(o.title) { apply(o.copy(title = it)) })
        box.addView(edit(o.subtitle) { apply(o.copy(subtitle = it)) })
        box.addView(sectionTitle("Reloj"))
        box.addView(check("Mostrar reloj (hora del teléfono)", o.clockOn) { apply(o.copy(clockOn = it)) })
        box.addView(spinner(corners, o.clockCorner.ordinal, { it.label }) { apply(o.copy(clockCorner = corners[it])) })
        box.addView(sectionTitle("Marcador"))
        box.addView(check("Mostrar marcador", o.scoreOn) { apply(o.copy(scoreOn = it)) })
        box.addView(edit(o.teamA) { apply(o.copy(teamA = it)) })
        box.addView(edit(o.teamB) { apply(o.copy(teamB = it)) })
        val scoreRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val scoreText = label("${o.scoreA} - ${o.scoreB}", 18f, Palette.TEXT, true).apply { gravity = Gravity.CENTER }
        fun score(da: Int, db: Int) {
            apply(o.copy(scoreA = (o.scoreA + da).coerceAtLeast(0), scoreB = (o.scoreB + db).coerceAtLeast(0)))
            scoreText.text = "${o.scoreA} - ${o.scoreB}"
        }
        for ((t, a) in listOf("A +1" to { score(1, 0) }, "A −1" to { score(-1, 0) })) scoreRow.addView(consoleButton(t, Palette.PANEL_2) { a() }, LinearLayout.LayoutParams(0, -2, 1f))
        scoreRow.addView(scoreText, LinearLayout.LayoutParams(0, -2, 1.2f))
        for ((t, a) in listOf("B +1" to { score(0, 1) }, "B −1" to { score(0, -1) })) scoreRow.addView(consoleButton(t, Palette.PANEL_2) { a() }, LinearLayout.LayoutParams(0, -2, 1f))
        box.addView(scoreRow)
        AlertDialog.Builder(this).setTitle("Gráficos sobre la imagen").setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Cerrar", null).show()
    }
}
