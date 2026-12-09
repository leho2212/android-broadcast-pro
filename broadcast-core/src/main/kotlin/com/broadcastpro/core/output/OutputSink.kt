package com.broadcastpro.core.output

import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.VideoConfig
import com.broadcastpro.core.stats.TransportStats

/** Estado de una salida, usado por la interfaz para los indicadores LIVE/CONNECTED/... */
enum class SinkState {
    IDLE,
    /** Intentando conectar (SRT caller, rendezvous). */
    CONNECTING,
    /** Esperando a que un receptor se conecte (RTSP, SRT listener). */
    WAITING_FOR_RECEIVER,
    /** Enviando datos a al menos un receptor. */
    LIVE,
    /** Conexión perdida; se reintenta automáticamente. */
    RECONNECTING,
    ERROR,
    STOPPED,
}

interface SinkListener {
    fun onStateChanged(sink: OutputSink, state: SinkState, message: String?)
    /** La salida necesita un fotograma clave (nuevo cliente, reconexión). */
    fun requestKeyFrame()
}

/**
 * Contrato común de todas las salidas (RTP, SRT, RTSP, NDI...).
 * La captura y la codificación no conocen el protocolo: un único codificador
 * alimenta a una o varias salidas a través de [StreamHub], sin codificar dos veces.
 * Para añadir un protocolo nuevo basta con implementar esta interfaz.
 */
interface OutputSink {
    val name: String
    val state: SinkState
    val stats: TransportStats

    /** Arranca la salida. Puede lanzar excepción si la configuración no es válida. */
    fun start(listener: SinkListener)
    fun stop()

    fun onVideoConfig(config: VideoConfig)
    fun onAudioConfig(config: AudioConfig)
    fun onFrame(frame: EncodedFrame)

    /** Texto con la información de conexión (URL, puerto...) para mostrar al usuario. */
    fun describeEndpoint(): String

    /**
     * true si la salida depende del ancho de banda de la red (RTMP, SRT, RTSP...): su retraso acumulado sirve para la
     * calidad automática. Las que decodifican en el teléfono (NDI, OMT) dependen de la CPU y no cuentan.
     */
    val networkAdaptive: Boolean get() = true
}
