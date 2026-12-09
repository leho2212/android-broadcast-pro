package com.broadcastpro.app.ui

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import com.broadcastpro.app.audio.AudioEngine
import com.broadcastpro.app.net.NetworkManager
import com.broadcastpro.app.output.NdiSupport
import com.broadcastpro.app.settings.AudioInput
import com.broadcastpro.app.settings.PlatformPreset
import com.broadcastpro.app.settings.PlatformStore
import com.broadcastpro.app.settings.RtmpDestination
import com.broadcastpro.core.video.VideoOrientation
import com.broadcastpro.app.settings.Protocol
import com.broadcastpro.app.settings.SrtMode
import com.broadcastpro.app.settings.StreamSettings
import com.broadcastpro.app.util.AppLog
import kotlin.concurrent.thread

/** Configuración detallada de protocolos, audio, red y modo broadcast. */
class SettingsActivity : Activity() {
    private lateinit var s: StreamSettings
    private val net by lazy { NetworkManager(this) }

    // Campos
    private lateinit var rtpHost: EditText; private lateinit var rtpPort: EditText; private lateinit var rtpPt: EditText
    private lateinit var srtHost: EditText; private lateinit var srtPort: EditText; private lateinit var srtLatency: EditText
    private lateinit var srtPass: EditText; private lateinit var srtStreamId: EditText
    private lateinit var rtspPort: EditText; private lateinit var rtspPath: EditText; private lateinit var rtspMax: EditText
    private lateinit var ndiName: EditText
    private lateinit var omtDevice: EditText
    private lateinit var omtSource: EditText
    private var omtQuality = com.broadcastpro.core.omt.OmtQuality.DEFAULT
    private lateinit var gop: EditText
    private lateinit var screenOn: CheckBox; private lateinit var thermal: CheckBox
    private var srtMode = SrtMode.CALLER
    private var srtKeyLen = 16
    private var secondary: Protocol? = null
    private var audioInput = AudioInput.BUILTIN_MIC
    private var sampleRate = 48000
    private var channels = 2
    private var audioKbps = 128
    private var netIf = ""
    private var vSize = 720 to 1280
    private lateinit var phoneVertical: CheckBox
    private lateinit var adaptive: CheckBox
    /** Filas de destinos RTMP (plataformas). */
    private class DestRow(var preset: PlatformPreset, val enabled: CheckBox, val name: EditText, val url: EditText, val key: EditText, val hint: android.widget.TextView,
                          var orientation: VideoOrientation, var orientationSpinner: android.widget.Spinner? = null)
    private val destRows = ArrayList<DestRow>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        s = StreamSettings.load(this)
        srtMode = s.srtMode; srtKeyLen = s.srtKeyLength; secondary = s.secondaryProtocol
        audioInput = s.audioInput; sampleRate = s.audioSampleRate; channels = s.audioChannels; audioKbps = s.audioBitrateKbps
        netIf = s.networkInterface
        vSize = s.verticalWidth to s.verticalHeight
        setContentView(build().also { it.padForSystemBars() })
    }

    private fun build(): View {
        val scroll = ScrollView(this).apply { setBackgroundColor(Palette.BG) }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(24)) }
        scroll.addView(root)
        root.addView(label("CONFIGURACIÓN", 20f, Palette.TEXT, true))
        root.addView(label("Versión ${com.broadcastpro.app.BuildConfig.VERSION_NAME}", 11f, Palette.MUTED))

        val cols = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val c1 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val c2 = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, 0, 0) }
        cols.addView(c1, LinearLayout.LayoutParams(0, -2, 1f)); cols.addView(c2, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(cols)

        fun row(parent: LinearLayout, title: String, v: View) {
            val r = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            r.addView(label(title, 12f, Palette.MUTED), LinearLayout.LayoutParams(dp(120), -2))
            r.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
            parent.addView(r, lp(top = dp(6)))
        }

        // --- RTP
        c1.addView(sectionTitle("RTP / UDP (con SDP)"))
        rtpHost = field(s.rtpHost); rtpPort = field("${s.rtpPort}", true); rtpPt = field("${s.rtpPayloadType}", true)
        row(c1, "IP destino (vMix)", rtpHost); row(c1, "Puerto vídeo (par)", rtpPort); row(c1, "Payload Type", rtpPt)
        c1.addView(label("Audio AAC en puerto+2 (PT 97). RTCP en puerto+1 y puerto+3.", 11f, Palette.MUTED))

        // --- SRT
        c1.addView(sectionTitle("SRT (MPEG-TS)"))
        row(c1, "Modo", spinner(SrtMode.values().toList(), srtMode.ordinal, { it.label }) { srtMode = SrtMode.values()[it] })
        srtHost = field(s.srtHost); srtPort = field("${s.srtPort}", true); srtLatency = field("${s.srtLatencyMs}", true)
        srtPass = field(s.srtPassphrase, password = true); srtStreamId = field(s.srtStreamId)
        row(c1, "IP destino", srtHost); row(c1, "Puerto", srtPort); row(c1, "Latencia (ms)", srtLatency)
        row(c1, "Contraseña", srtPass)
        val keys = listOf(16, 24, 32)
        row(c1, "Cifrado", spinner(keys, keys.indexOf(srtKeyLen), { "AES-${it * 8}" }) { srtKeyLen = keys[it] })
        row(c1, "Stream ID", srtStreamId)
        c1.addView(label("Contraseña vacía = sin cifrado. Debe tener 10–79 caracteres y coincidir con vMix.", 11f, Palette.MUTED))

        // --- RTSP
        c1.addView(sectionTitle("Servidor RTSP"))
        rtspPort = field("${s.rtspPort}", true); rtspPath = field(s.rtspPath); rtspMax = field("${s.rtspMaxClients}", true)
        row(c1, "Puerto", rtspPort); row(c1, "Ruta", rtspPath); row(c1, "Máx. clientes", rtspMax)

        // --- NDI
        c1.addView(sectionTitle("NDI"))
        ndiName = field(s.ndiName).apply { isEnabled = NdiSupport.isAvailable }
        row(c1, "Nombre de fuente", ndiName)
        if (!NdiSupport.isAvailable) c1.addView(label(NdiSupport.UNAVAILABLE_REASON, 11f, Palette.WARN))
        else {
            c1.addView(label("vMix: Add Input → NDI/Desktop Capture → «NOMBRE-DEL-TELÉFONO (nombre de fuente)». ${NdiSupport.version}", 11f, Palette.MUTED))
            c1.addView(consoleButton("BUSCAR FUENTES NDI EN LA RED", Palette.PANEL_2) { findNdi() }, lp(top = dp(6)))
            c1.addView(consoleButton("AUTOPRUEBA NDI", Palette.PANEL_2) { ndiSelfTest() }, lp(top = dp(6)))
        }
        c1.addView(label(NdiSupport.TRADEMARK, 10f, Palette.MUTED))

        // --- OMT (Open Media Transport)
        c1.addView(sectionTitle("OMT (Open Media Transport)"))
        val omtOk = com.broadcastpro.app.output.OmtSupport.isAvailable
        omtQuality = s.omtQuality
        omtDevice = field(s.omtDeviceName).apply { hint = com.broadcastpro.app.output.OmtSupport.defaultDeviceName(this@SettingsActivity); isEnabled = omtOk }
        omtSource = field(s.omtSourceName).apply { isEnabled = omtOk }
        row(c1, "Nombre del equipo", omtDevice)
        row(c1, "Nombre de fuente", omtSource)
        val qualities = com.broadcastpro.core.omt.OmtQuality.values().toList()
        row(c1, "Calidad VMX", spinner(qualities, qualities.indexOf(omtQuality), { q -> when (q) {
            com.broadcastpro.core.omt.OmtQuality.DEFAULT -> "DEFAULT (la que pida vMix)"
            com.broadcastpro.core.omt.OmtQuality.LOW -> "LOW (≈ 80 Mbps a 1080p60)"
            com.broadcastpro.core.omt.OmtQuality.MEDIUM -> "MEDIUM (≈ 200 Mbps a 1080p60)"
            com.broadcastpro.core.omt.OmtQuality.HIGH -> "HIGH (≈ 290 Mbps a 1080p60)"
        } }) { omtQuality = qualities[it] })
        if (!omtOk) c1.addView(label(com.broadcastpro.app.output.OmtSupport.UNAVAILABLE_REASON, 11f, Palette.WARN))
        else {
            c1.addView(label("vMix: Add Input → NDI / OMT → «EQUIPO (Fuente)». Se anuncia por DNS-SD (_omt._tcp) en los puertos TCP 6400–6600. " +
                "OMT no comprime como H.264: necesita una red local rápida (Ethernet o Wi-Fi 5/6 de buena calidad).", 11f, Palette.MUTED))
            c1.addView(consoleButton("BUSCAR FUENTES OMT EN LA RED", Palette.PANEL_2) { findOmt() }, lp(top = dp(6)))
        }
        c1.addView(label("OMT: Open Media Transport (libomtnet y libvmx, licencia MIT) — Open Media Transport Contributors.", 10f, Palette.MUTED))

        // --- Plataformas
        c2.addView(sectionTitle("Plataformas: YouTube, Facebook, TikTok, Instagram (RTMP/RTMPS)"))
        c2.addView(label("Elija «Plataformas» como protocolo (o como segunda salida). Cada destino activo recibe su vídeo; " +
            "si uno falla, los demás siguen. Cada destino sube el vídeo completo: 3 destinos a 6 Mbps necesitan ≥ 18 Mbps de " +
            "subida estable y consumen unos 8 GB por hora. Las claves se guardan cifradas en el teléfono.", 11f, Palette.MUTED))
        c2.addView(label("Orientación: YouTube y Facebook en horizontal 16:9; TikTok e Instagram en vertical 9:16 (se puede cambiar por destino). " +
            "Si hay destinos horizontales y verticales a la vez, el teléfono codifica dos vídeos (más batería y calor).", 11f, Palette.MUTED))
        val dests = s.rtmpDestinations.ifEmpty { PlatformStore.load(this) }
        val rows = (dests + List((PlatformStore.MAX - dests.size).coerceAtLeast(0)) {
            RtmpDestination(PlatformPreset.CUSTOM, "Destino ${dests.size + it + 1}", "", "", false)
        }).take(PlatformStore.MAX)
        rows.forEach { d ->
            val en = CheckBox(this).apply { text = "Activo"; setTextColor(Palette.TEXT); isChecked = d.enabled }
            val name = field(d.name); val url = field(d.url); val key = field(d.streamKey, password = true)
            val hint = label(d.preset.hint, 10f, Palette.MUTED)
            val r = DestRow(d.preset, en, name, url, key, hint, d.orientation)
            destRows.add(r)
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            head.addView(en)
            head.addView(spinner(PlatformPreset.values().toList(), d.preset.ordinal, { it.label }) { i ->
                val p = PlatformPreset.values()[i]
                if (p != r.preset) {
                    r.preset = p
                    if (p.defaultUrl.isNotEmpty() || url.text.isBlank()) url.setText(p.defaultUrl)
                    if (name.text.isBlank() || PlatformPreset.values().any { it.label == name.text.toString() }) name.setText(p.label)
                    hint.text = p.hint
                    r.orientation = p.orientation
                    r.orientationSpinner?.setSelection(p.orientation.ordinal)
                }
            }, LinearLayout.LayoutParams(0, -2, 1f))
            c2.addView(head, lp(top = dp(8)))
            row(c2, "Nombre", name); row(c2, "URL servidor", url); row(c2, "Clave", key)
            val orients = VideoOrientation.values().toList()
            val os = spinner(orients, r.orientation.ordinal, { it.label }) { i -> r.orientation = orients[i] }
            r.orientationSpinner = os
            row(c2, "Orientación", os)
            c2.addView(hint)
        }

        // --- Vídeo vertical
        c2.addView(sectionTitle("Vídeo vertical 9:16 (TikTok, Instagram)"))
        val vs = com.broadcastpro.core.video.Framing.PORTRAIT_SIZES
        row(c2, "Resolución vertical", spinner(vs, vs.indexOf(vSize).coerceAtLeast(0), { "${it.first}x${it.second}" + if (it.first == 720) " (recomendada)" else "" }) { vSize = vs[it] })
        phoneVertical = CheckBox(this).apply { text = "Sostengo el teléfono en vertical (imagen vertical completa)"; setTextColor(Palette.TEXT); isChecked = s.phoneVertical }
        c2.addView(phoneVertical)
        c2.addView(label("Sin marcar (habitual): el teléfono va en horizontal y el vídeo vertical es un recorte central 9:16 de la imagen; " +
            "encuadre a la persona en el centro. Con 1080p el recorte se amplía (algo menos nítido): use 4K como resolución de captura " +
            "si el teléfono lo permite. Marcado: se aplica el giro de la cámara, el vertical usa la imagen completa y el horizontal " +
            "(YouTube/Facebook) pasa a ser un recorte central 16:9. Solo para cámaras del teléfono, no para capturadoras USB.", 11f, Palette.MUTED))

        // --- Salida simultánea
        c2.addView(sectionTitle("Salida simultánea (avanzado)"))
        val secOptions = listOf<Protocol?>(null) + Protocol.values().filter { (it != Protocol.NDI || NdiSupport.isAvailable) && (it != Protocol.OMT || com.broadcastpro.app.output.OmtSupport.isAvailable) }
        row(c2, "Segunda salida", spinner(secOptions, secOptions.indexOf(secondary), { it?.label ?: "Ninguna" }) { secondary = secOptions[it] })
        c2.addView(label("Usa la misma codificación (sin duplicarla). Solo se activa si el equipo tiene ≥ 4 GB de RAM y ≥ 6 núcleos.", 11f, Palette.MUTED))

        // --- Vídeo
        c2.addView(sectionTitle("Vídeo"))
        gop = field("${s.gopFrames}", true)
        row(c2, "GOP (fotogramas)", gop)
        c2.addView(label("Recomendado: igual a los FPS (1 fotograma clave por segundo).", 11f, Palette.MUTED))
        adaptive = CheckBox(this).apply { text = "Calidad automática según la conexión"; setTextColor(Palette.TEXT); isChecked = s.adaptiveBitrate }
        c2.addView(adaptive)
        c2.addView(label("Recomendado. Empieza con el bitrate elegido (la mejor calidad) y, si la red no da abasto, lo baja en segundos " +
            "para que la transmisión no se corte; cuando la red mejora lo vuelve a subir poco a poco hasta el elegido. La resolución no " +
            "cambia. Se aplica a plataformas (RTMP), SRT y RTSP; RTP por UDP no informa de congestión y NDI/OMT no dependen del bitrate.", 11f, Palette.MUTED))

        // --- Audio
        c2.addView(sectionTitle("Audio"))
        row(c2, "Entrada", spinner(AudioInput.values().toList(), audioInput.ordinal, { it.label }) { audioInput = AudioInput.values()[it] })
        val rates = listOf(44100, 48000)
        row(c2, "Muestreo", spinner(rates, rates.indexOf(sampleRate).coerceAtLeast(0), { "${it} Hz" }) { sampleRate = rates[it] })
        val chs = listOf(1, 2)
        row(c2, "Canales", spinner(chs, chs.indexOf(channels).coerceAtLeast(0), { if (it == 1) "Mono" else "Estéreo" }) { channels = chs[it] })
        val abr = listOf(64, 96, 128, 160, 192, 256)
        row(c2, "Bitrate AAC", spinner(abr, abr.indexOf(audioKbps).coerceAtLeast(2), { "$it kbps" }) { audioKbps = abr[it] })
        val devs = AudioEngine.inputDevices(this).joinToString("\n") { "• " + AudioEngine.describe(it) }
        c2.addView(label("Entradas detectadas:\n$devs", 11f, Palette.MUTED))

        // --- Red
        c2.addView(sectionTitle("Red"))
        val ifs = net.interfaces()
        val names = listOf("") + ifs.map { it.name }
        row(c2, "Interfaz", spinner(names, names.indexOf(netIf).coerceAtLeast(0), { n -> if (n.isEmpty()) "Automática (según destino: red local, VPN o datos móviles)" else ifs.first { it.name == n }.label }) { netIf = names[it] })
        c2.addView(consoleButton("DIAGNÓSTICO DE RED", Palette.ACCENT) { diagnose() }, lp(top = dp(6)))

        // --- Modo broadcast
        c2.addView(sectionTitle("Modo broadcast"))
        screenOn = CheckBox(this).apply { text = "Mantener la pantalla encendida"; setTextColor(Palette.TEXT); isChecked = s.keepScreenOn }
        thermal = CheckBox(this).apply { text = "Protección térmica (reduce bitrate y detiene en emergencia)"; setTextColor(Palette.TEXT); isChecked = s.thermalProtection }
        c2.addView(screenOn); c2.addView(thermal)
        c2.addView(consoleButton("VER REGISTRO DE ERRORES", Palette.PANEL_2) { showLog() }, lp(top = dp(6)))

        // --- STANDBY: imagen de espera elegida de la galería (se guarda dentro de la app para las próximas sesiones)
        c2.addView(sectionTitle("STANDBY · imagen de espera"))
        standbyPreview = android.widget.ImageView(this).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER; adjustViewBounds = true
            background = rounded(0xFF000000.toInt(), dp(4).toFloat(), 1)
        }
        c2.addView(standbyPreview, lp(-1, dp(120)))
        standbyLabel = label("", 12f, Palette.MUTED)
        c2.addView(standbyLabel)
        val sbRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        sbRow.addView(consoleButton("ELEGIR DE LA GALERÍA", Palette.ACCENT) {
            com.broadcastpro.app.production.pickStandbyImage(this, MainActivity.REQ_STANDBY)
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        sbRow.addView(consoleButton("QUITAR (CARTEL POR DEFECTO)", Palette.PANEL_2) {
            com.broadcastpro.app.production.StandbyImage.clear(this); showStandby()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        c2.addView(sbRow, lp(top = dp(4)))
        c2.addView(CheckBox(this).apply {
            text = "Iniciar las transmisiones en STANDBY (mostrando la imagen de espera)"; setTextColor(Palette.TEXT)
            isChecked = com.broadcastpro.app.production.ProductionState.load(this@SettingsActivity).standbyOnStart
            setOnCheckedChangeListener { _, on ->
                com.broadcastpro.app.production.ProductionState.load(this@SettingsActivity).copy(standbyOnStart = on).save(this@SettingsActivity)
            }
        })
        c2.addView(label("En la pantalla principal, STANDBY / EN VIVO cambia la imagen al aire sin cortar la transmisión.", 11f, Palette.MUTED))
        showStandby()

        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(consoleButton("GUARDAR", Palette.CONNECTED) { save() }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(6) })
        buttons.addView(consoleButton("CANCELAR", Palette.PANEL_2) { finish() }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(buttons, lp(top = dp(16)))
        return scroll
    }

    private lateinit var standbyPreview: android.widget.ImageView
    private lateinit var standbyLabel: android.widget.TextView

    private fun showStandby() {
        val custom = com.broadcastpro.app.production.StandbyImage.hasCustom(this)
        val f = com.broadcastpro.app.production.StandbyImage.file(this)
        standbyPreview.setImageBitmap(if (custom) android.graphics.BitmapFactory.decodeFile(f.path) else com.broadcastpro.app.production.StandbyImage.defaultCard(1280, 720))
        standbyLabel.text = if (custom) "Imagen propia guardada en la app (se conserva entre sesiones)." else "Sin imagen propia: se muestra el cartel «EN ESPERA»."
    }

    @Deprecated("API de Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != MainActivity.REQ_STANDBY || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        thread {
            val msg = try {
                val (w, h) = com.broadcastpro.app.production.StandbyImage.import(this, uri)
                "Imagen de espera guardada (${w}x$h)."
            } catch (ex: Exception) { AppLog.e("Imagen de STANDBY no válida", ex); "No se pudo cargar la imagen: ${ex.message}" }
            runOnUiThread { showStandby(); Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }
        }
    }

    private fun EditText.int(def: Int) = text.toString().trim().toIntOrNull() ?: def

    private fun collect(): StreamSettings = s.copy(
        rtpHost = rtpHost.text.toString().trim(), rtpPort = rtpPort.int(s.rtpPort), rtpPayloadType = rtpPt.int(s.rtpPayloadType),
        srtMode = srtMode, srtHost = srtHost.text.toString().trim(), srtPort = srtPort.int(s.srtPort),
        srtLatencyMs = srtLatency.int(s.srtLatencyMs), srtPassphrase = srtPass.text.toString(), srtKeyLength = srtKeyLen,
        srtStreamId = srtStreamId.text.toString().trim(),
        rtspPort = rtspPort.int(s.rtspPort), rtspPath = rtspPath.text.toString().trim().trim('/'), rtspMaxClients = rtspMax.int(s.rtspMaxClients).coerceIn(1, 10),
        ndiName = ndiName.text.toString().trim(),
        omtDeviceName = omtDevice.text.toString().trim(), omtSourceName = omtSource.text.toString().trim(), omtQuality = omtQuality,
        rtmpDestinations = destRows.mapIndexed { i, r ->
            val base = r.name.text.toString().trim().ifEmpty { r.preset.label }
            // Nombres únicos: identifican cada salida en las estadísticas.
            val n = if (destRows.take(i).any { it.name.text.toString().trim() == base }) "$base ${i + 1}" else base
            RtmpDestination(r.preset, n, r.url.text.toString().trim(), r.key.text.toString().trim(), r.enabled.isChecked, r.orientation)
        },
        verticalWidth = vSize.first, verticalHeight = vSize.second, phoneVertical = phoneVertical.isChecked,
        adaptiveBitrate = adaptive.isChecked,
        secondaryProtocol = secondary,
        gopFrames = gop.int(s.gopFrames).coerceIn(1, 600),
        audioInput = audioInput, audioSampleRate = sampleRate, audioChannels = channels, audioBitrateKbps = audioKbps,
        networkInterface = netIf, keepScreenOn = screenOn.isChecked, thermalProtection = thermal.isChecked,
    )

    private fun save() {
        val n = collect()
        val problems = listOfNotNull(n.validate(n.protocol), n.secondaryProtocol?.let { n.validate(it) })
        if (problems.isNotEmpty()) {
            AlertDialog.Builder(this).setTitle("Revisa la configuración").setMessage(problems.joinToString("\n")).setPositiveButton("Aceptar", null).show()
            return
        }
        n.save(this)
        AppLog.i("Configuración guardada: ${n.protocol}, ${n.secondaryProtocol ?: "sin salida secundaria"}")
        Toast.makeText(this, "Configuración guardada. Se aplica en la próxima transmisión.", Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun diagnose() {
        val n = collect()
        val dest = when (n.protocol) { Protocol.RTP -> n.rtpHost; Protocol.SRT -> n.srtHost; else -> n.srtHost.ifBlank { n.rtpHost } }
        val dlg = AlertDialog.Builder(this).setTitle("Diagnóstico de red").setMessage("Comprobando $dest…").setPositiveButton("Cerrar", null).show()
        thread {
            // 8088 = interfaz web de vMix (si está activada); solo informativo.
            val d = net.diagnose(dest, 8088)
            runOnUiThread { dlg.setMessage(d.lines.joinToString("\n")) }
        }
    }

    private fun findNdi() {
        val dlg = AlertDialog.Builder(this).setTitle("Fuentes NDI en la red").setMessage("Buscando durante 4 s…").setPositiveButton("Cerrar", null).show()
        thread {
            val list = NdiSupport.find(this, 4000)
            val text = if (list.isEmpty()) "No se encontró ninguna fuente NDI. Si vMix tiene salidas NDI activadas y no aparecen, " +
                "revise que el teléfono y el PC estén en la misma red y que el firewall de Windows permita NDI."
            else list.joinToString("\n") { "• ${it.first}  ${it.second}" }
            runOnUiThread { dlg.setMessage(text) }
        }
    }

    private fun findOmt() {
        val dlg = AlertDialog.Builder(this).setTitle("Fuentes OMT en la red").setMessage("Buscando por DNS-SD (_omt._tcp) durante 5 s…").setPositiveButton("Cerrar", null).show()
        thread {
            val list = com.broadcastpro.app.output.OmtSupport.discover(this, 5000)
            val text = if (list.isEmpty()) "No se encontró ninguna fuente OMT. Si hay emisores OMT en la red y no aparecen, revise que el " +
                "teléfono y el PC estén en la misma red y que el router no bloquee multidifusión (mDNS, puerto UDP 5353)."
            else list.joinToString("\n") { "• $it" }
            runOnUiThread { dlg.setMessage(text) }
        }
    }

    private fun ndiSelfTest() {
        val dlg = AlertDialog.Builder(this).setTitle("Autoprueba NDI").setMessage("Enviando y recibiendo NDI en el propio teléfono (≈10 s)…").setPositiveButton("Cerrar", null).show()
        thread {
            val r = NdiSupport.selfTest(this)
            AppLog.i("NDI autoprueba: $r")
            runOnUiThread { dlg.setMessage(r) }
        }
    }

    private fun showLog() {
        val text = AppLog.recentLines().takeLast(80).joinToString("\n").ifEmpty { "Sin eventos." }
        AlertDialog.Builder(this).setTitle("Registro (${AppLog.logFile?.path ?: ""})").setMessage(text).setPositiveButton("Cerrar", null).show()
    }
}
