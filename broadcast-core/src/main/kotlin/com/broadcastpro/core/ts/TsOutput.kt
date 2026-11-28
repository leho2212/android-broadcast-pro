package com.broadcastpro.core.ts

import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.output.BaseSink

/**
 * Transporte de bloques MPEG-TS (SRT, UDP...). La implementación SRT real vive en la
 * app Android (libsrt vía srtdroid); este núcleo solo conoce esta interfaz.
 */
interface TsTransport {
    /** Abre/conecta. Bloquea hasta conectar o lanza excepción. */
    fun open()
    fun send(chunk: ByteArray, length: Int)
    fun close()
    val isConnected: Boolean
}

/** Salida genérica «MPEG-TS sobre un transporte». */
open class TsOutput(name: String, protected val transport: TsTransport) : BaseSink(name) {
    private val muxer = TsMuxer({ data, len -> transport.send(data, len); stats.onPacket(len) })

    override fun onConfigChanged() {
        muxer.setVideoConfig(videoConfig)
        muxer.setAudioConfig(audioConfig)
    }

    override fun send(frame: EncodedFrame) {
        when (frame.kind) {
            MediaKind.VIDEO -> muxer.writeVideo(frame.data, frame.ptsUs, frame.isKeyFrame)
            MediaKind.AUDIO -> muxer.writeAudio(frame.data, frame.ptsUs)
        }
    }

    protected fun resetMuxer() = muxer.reset()

    override fun describeEndpoint() = name
}
