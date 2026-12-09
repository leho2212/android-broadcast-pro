package com.broadcastpro.app.settings

import android.content.Context
import com.broadcastpro.core.omt.OmtQuality

enum class Protocol(val label: String) {
    RTP("RTP/UDP + SDP"),
    SRT("SRT (MPEG-TS)"),
    RTSP("Servidor RTSP"),
    NDI("NDI"),
    OMT("OMT (Open Media Transport)"),
    RTMP("Plataformas (RTMP/RTMPS)"),
}

enum class SrtMode(val label: String) { CALLER("Caller"), LISTENER("Listener"), RENDEZVOUS("Rendezvous") }

enum class AudioInput(val label: String) {
    BUILTIN_MIC("Micrófono integrado"),
    USB("Entrada USB (micrófono o capturadora)"),
    NONE("Sin audio"),
}

/** Fuente de vídeo seleccionada: cámara Camera2 por id, o dispositivo USB UVC por nombre. */
data class SourceRef(val type: Type, val id: String) {
    enum class Type { CAMERA2, UVC, TEST }
    fun encode() = "${type.name}:$id"
    companion object {
        fun decode(s: String?): SourceRef? {
            if (s.isNullOrEmpty()) return null
            val t = s.substringBefore(':'); val id = s.substringAfter(':')
            return try { SourceRef(Type.valueOf(t), id) } catch (_: Exception) { null }
        }
    }
}

/** Configuración persistente de la transmisión. */
data class StreamSettings(
    val source: SourceRef? = null,
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
    val videoBitrateKbps: Int = 8000,
    val gopFrames: Int = 30,
    val protocol: Protocol = Protocol.SRT,
    /** Segunda salida simultánea (mismo codificador). null = ninguna. */
    val secondaryProtocol: Protocol? = null,
    // RTP
    val rtpHost: String = "192.168.1.100",
    val rtpPort: Int = 5004,
    val rtpPayloadType: Int = 96,
    // SRT
    val srtMode: SrtMode = SrtMode.CALLER,
    val srtHost: String = "192.168.1.100",
    val srtPort: Int = 9000,
    val srtLatencyMs: Int = 120,
    val srtPassphrase: String = "",
    val srtKeyLength: Int = 16,
    val srtStreamId: String = "",
    // RTSP
    val rtspPort: Int = 8554,
    val rtspPath: String = "live",
    val rtspMaxClients: Int = 4,
    // NDI
    val ndiName: String = "Android Broadcast Pro",
    // OMT: se anuncia como «EQUIPO (Fuente)». Equipo vacío = nombre del teléfono.
    val omtDeviceName: String = "",
    val omtSourceName: String = "Android Broadcast Pro",
    val omtQuality: OmtQuality = OmtQuality.DEFAULT,
    // Audio
    val audioInput: AudioInput = AudioInput.BUILTIN_MIC,
    val audioSampleRate: Int = 48000,
    val audioChannels: Int = 2,
    val audioBitrateKbps: Int = 128,
    val audioGain: Float = 1.0f,
    // Red y modo broadcast
    /** Nombre de la interfaz preferida (wlan0, eth0...). Vacío = automática. */
    val networkInterface: String = "",
    val keepScreenOn: Boolean = true,
    val thermalProtection: Boolean = true,
    /** Destinos RTMP/RTMPS (YouTube, Facebook, TikTok…); se guardan aparte, con la clave cifrada. */
    val rtmpDestinations: List<RtmpDestination> = emptyList(),
    /** Tamaño de la salida vertical 9:16 (TikTok, Instagram): 720x1280 o 1080x1920. */
    val verticalWidth: Int = 720,
    val verticalHeight: Int = 1280,
    /**
     * Cómo se sostiene el teléfono al transmitir. false (habitual): en horizontal; la salida vertical es un recorte
     * central 9:16. true: en vertical; se aplica el giro de la cámara y la salida vertical usa la imagen completa
     * (la horizontal es entonces un recorte central 16:9).
     */
    val phoneVertical: Boolean = false,
    /** Calidad automática: baja el bitrate si la red no da abasto y lo sube hasta el configurado cuando mejora. */
    val adaptiveBitrate: Boolean = true,
    /** Líneas guía verticales en la vista previa: 0 = automáticas (si hay destinos verticales), 1 = siempre, 2 = ocultas. */
    val verticalGuide: Int = 0,
) {
    val activeRtmp: List<RtmpDestination> get() = rtmpDestinations.filter { it.enabled }
    /** Destinos activos que reciben vídeo vertical 9:16. */
    val verticalRtmp: List<RtmpDestination> get() = if (usesRtmp) activeRtmp.filter { it.vertical } else emptyList()
    /** true si la transmisión solo tiene salidas verticales: entonces el codificador principal ya es vertical. */
    val onlyVertical: Boolean get() = protocol == Protocol.RTMP && (secondaryProtocol == null || secondaryProtocol == Protocol.RTMP) &&
        activeRtmp.isNotEmpty() && activeRtmp.all { it.vertical }
    /** Tamaño del codificador principal. */
    val mainWidth: Int get() = if (onlyVertical) verticalWidth else width
    val mainHeight: Int get() = if (onlyVertical) verticalHeight else height
    /** true si hace falta un segundo codificador vertical (hay destinos horizontales y verticales a la vez). */
    val needsVerticalEncoder: Boolean get() = !onlyVertical && verticalRtmp.isNotEmpty()
    val usesRtmp: Boolean get() = protocol == Protocol.RTMP || secondaryProtocol == Protocol.RTMP
    /** Las plataformas piden un fotograma clave cada 2 s como máximo. */
    val effectiveGop: Int get() = if (usesRtmp) gopFrames.coerceAtMost(fps * 2) else gopFrames

    companion object {
        private const val PREFS = "stream_settings"

        fun load(ctx: Context): StreamSettings {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val d = StreamSettings()
            fun <E : Enum<E>> enumOf(cls: Array<E>, key: String, def: E) = p.getString(key, null)?.let { n -> cls.firstOrNull { it.name == n } } ?: def
            return StreamSettings(
                source = SourceRef.decode(p.getString("source", null)),
                width = p.getInt("width", d.width),
                height = p.getInt("height", d.height),
                fps = p.getInt("fps", d.fps),
                videoBitrateKbps = p.getInt("vbr", d.videoBitrateKbps),
                gopFrames = p.getInt("gop", d.gopFrames),
                protocol = enumOf(Protocol.values(), "protocol", d.protocol),
                secondaryProtocol = p.getString("protocol2", null)?.let { n -> Protocol.values().firstOrNull { it.name == n } },
                rtpHost = p.getString("rtpHost", d.rtpHost)!!,
                rtpPort = p.getInt("rtpPort", d.rtpPort),
                rtpPayloadType = p.getInt("rtpPt", d.rtpPayloadType),
                srtMode = enumOf(SrtMode.values(), "srtMode", d.srtMode),
                srtHost = p.getString("srtHost", d.srtHost)!!,
                srtPort = p.getInt("srtPort", d.srtPort),
                srtLatencyMs = p.getInt("srtLatency", d.srtLatencyMs),
                srtPassphrase = p.getString("srtPass", d.srtPassphrase)!!,
                srtKeyLength = p.getInt("srtKeyLen", d.srtKeyLength),
                srtStreamId = p.getString("srtStreamId", d.srtStreamId)!!,
                rtspPort = p.getInt("rtspPort", d.rtspPort),
                rtspPath = p.getString("rtspPath", d.rtspPath)!!,
                rtspMaxClients = p.getInt("rtspMax", d.rtspMaxClients),
                ndiName = p.getString("ndiName", d.ndiName)!!,
                omtDeviceName = p.getString("omtDevice", d.omtDeviceName)!!,
                omtSourceName = p.getString("omtSource", d.omtSourceName)!!,
                omtQuality = enumOf(OmtQuality.values(), "omtQuality", d.omtQuality),
                audioInput = enumOf(AudioInput.values(), "audioInput", d.audioInput),
                audioSampleRate = p.getInt("asr", d.audioSampleRate),
                audioChannels = p.getInt("ach", d.audioChannels),
                audioBitrateKbps = p.getInt("abr", d.audioBitrateKbps),
                audioGain = p.getFloat("again", d.audioGain),
                networkInterface = p.getString("netIf", d.networkInterface)!!,
                keepScreenOn = p.getBoolean("screenOn", d.keepScreenOn),
                thermalProtection = p.getBoolean("thermal", d.thermalProtection),
                rtmpDestinations = PlatformStore.load(ctx),
                verticalWidth = p.getInt("vWidth", d.verticalWidth),
                verticalHeight = p.getInt("vHeight", d.verticalHeight),
                phoneVertical = p.getBoolean("phoneVertical", d.phoneVertical),
                adaptiveBitrate = p.getBoolean("autoQuality", d.adaptiveBitrate),
                verticalGuide = p.getInt("vGuide", d.verticalGuide),
            )
        }
    }

    fun save(ctx: Context) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("source", source?.encode())
            .putInt("width", width).putInt("height", height).putInt("fps", fps)
            .putInt("vbr", videoBitrateKbps).putInt("gop", gopFrames)
            .putString("protocol", protocol.name)
            .putString("protocol2", secondaryProtocol?.name)
            .putString("rtpHost", rtpHost).putInt("rtpPort", rtpPort).putInt("rtpPt", rtpPayloadType)
            .putString("srtMode", srtMode.name).putString("srtHost", srtHost).putInt("srtPort", srtPort)
            .putInt("srtLatency", srtLatencyMs).putString("srtPass", srtPassphrase).putInt("srtKeyLen", srtKeyLength)
            .putString("srtStreamId", srtStreamId)
            .putInt("rtspPort", rtspPort).putString("rtspPath", rtspPath).putInt("rtspMax", rtspMaxClients)
            .putString("ndiName", ndiName)
            .putString("omtDevice", omtDeviceName).putString("omtSource", omtSourceName).putString("omtQuality", omtQuality.name)
            .putString("audioInput", audioInput.name).putInt("asr", audioSampleRate).putInt("ach", audioChannels)
            .putInt("abr", audioBitrateKbps).putFloat("again", audioGain)
            .putString("netIf", networkInterface).putBoolean("screenOn", keepScreenOn).putBoolean("thermal", thermalProtection)
            .putInt("vWidth", verticalWidth).putInt("vHeight", verticalHeight).putBoolean("phoneVertical", phoneVertical)
            .putBoolean("autoQuality", adaptiveBitrate).putInt("vGuide", verticalGuide)
            .apply()
        PlatformStore.save(ctx, rtmpDestinations)
    }

    /** Valida la configuración del protocolo; devuelve un mensaje de error en español o null. */
    fun validate(p: Protocol = protocol): String? = when (p) {
        Protocol.RTP -> when {
            rtpHost.isBlank() -> "Indica la IP de destino RTP (el equipo con vMix)."
            rtpPort !in 1024..65532 || rtpPort % 2 != 0 -> "El puerto RTP debe ser par y estar entre 1024 y 65532."
            rtpPayloadType !in 96..127 -> "El Payload Type dinámico debe estar entre 96 y 127."
            else -> null
        }
        Protocol.SRT -> when {
            srtMode != SrtMode.LISTENER && srtHost.isBlank() -> "Indica la IP de destino SRT."
            srtPort !in 1..65535 -> "Puerto SRT no válido."
            srtLatencyMs !in 20..8000 -> "La latencia SRT debe estar entre 20 y 8000 ms."
            srtPassphrase.isNotEmpty() && srtPassphrase.length !in 10..79 -> "La contraseña SRT debe tener entre 10 y 79 caracteres."
            srtKeyLength !in listOf(16, 24, 32) -> "La longitud de clave SRT debe ser 16, 24 o 32."
            else -> null
        }
        Protocol.RTSP -> when {
            rtspPort !in 1024..65535 -> "El puerto RTSP debe estar entre 1024 y 65535 (Android no permite puertos < 1024 sin root)."
            rtspPath.isBlank() || rtspPath.contains(' ') -> "La ruta RTSP no puede estar vacía ni contener espacios."
            else -> null
        }
        Protocol.NDI -> if (ndiName.isBlank()) "Indica el nombre de la fuente NDI." else null
        Protocol.OMT -> when {
            omtSourceName.isBlank() -> "Indica el nombre de la fuente OMT."
            omtSourceName.contains('(') || omtSourceName.contains(')') || omtDeviceName.contains('(') || omtDeviceName.contains(')') ->
                "Los nombres OMT no pueden contener paréntesis (el formato es «EQUIPO (Fuente)»)."
            else -> null
        }
        Protocol.RTMP -> if (activeRtmp.isEmpty()) "Active al menos un destino en Configuración → Plataformas."
            else activeRtmp.mapNotNull { it.validate() }.firstOrNull()
    }
}
