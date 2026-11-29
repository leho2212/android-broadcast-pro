package com.broadcastpro.core.output

import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.VideoConfig
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Reparte la salida de un único codificador entre varias salidas (transmisiones
 * simultáneas sin codificación duplicada). Guarda la última configuración para que
 * una salida añadida después la reciba igualmente.
 */
class StreamHub(private val keyFrameRequester: () -> Unit) : SinkListener {
    private val sinks = CopyOnWriteArrayList<OutputSink>()
    @Volatile private var videoConfig: VideoConfig? = null
    @Volatile private var audioConfig: AudioConfig? = null
    var stateListener: ((OutputSink, SinkState, String?) -> Unit)? = null

    val outputs: List<OutputSink> get() = sinks.toList()

    fun add(sink: OutputSink) {
        videoConfig?.let { sink.onVideoConfig(it) }
        audioConfig?.let { sink.onAudioConfig(it) }
        sinks.add(sink)
        sink.start(this)
        keyFrameRequester()
    }

    /** Quita y detiene una salida sin afectar a las demás (p. ej. apagar NDI en directo). */
    fun remove(sink: OutputSink) {
        if (sinks.remove(sink)) sink.stop()
    }

    fun removeAll() {
        for (s in sinks) s.stop()
        sinks.clear()
    }

    fun onVideoConfig(c: VideoConfig) { videoConfig = c; sinks.forEach { it.onVideoConfig(c) } }
    fun onAudioConfig(c: AudioConfig) { audioConfig = c; sinks.forEach { it.onAudioConfig(c) } }
    fun onFrame(f: EncodedFrame) { for (s in sinks) s.onFrame(f) }

    override fun onStateChanged(sink: OutputSink, state: SinkState, message: String?) {
        stateListener?.invoke(sink, state, message)
    }

    override fun requestKeyFrame() = keyFrameRequester()
}
