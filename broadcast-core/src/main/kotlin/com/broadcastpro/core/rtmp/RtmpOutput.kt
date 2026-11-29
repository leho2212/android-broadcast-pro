package com.broadcastpro.core.rtmp

import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.output.BaseSink
import com.broadcastpro.core.output.SinkState
import java.net.Socket

/**
 * Salida RTMP/RTMPS hacia una plataforma (YouTube, Facebook, TikTok…) o un servidor propio.
 * Usa el H.264 + AAC compartido (sin volver a codificar). Cada destino tiene su propia cola, estado y reconexión:
 * si una plataforma falla, las demás salidas siguen. Tras reconectar se reenvían las cabeceras y se espera un IDR.
 */
class RtmpOutput(
    name: String,
    private val target: RtmpTarget,
    private val socketFactory: (() -> Socket)? = null,
    private val log: (String) -> Unit = {},
    private val sslFactory: javax.net.ssl.SSLSocketFactory? = null,
) : BaseSink(name, maxQueuedFrames = 180) {
    private var client: RtmpClient? = null
    private var baseUs = Long.MIN_VALUE
    private var nextAttemptMs = 0L
    private var backoffMs = 1000L
    @Volatile private var lastError: String? = null

    override fun describeEndpoint(): String = target.safeDescription

    override fun onStart() { setState(SinkState.CONNECTING, "Conectando con ${target.safeDescription}") }

    override fun onStop() { client?.close(); client = null }

    override fun onIdle() { if (client == null) tryConnect() }

    override fun send(frame: EncodedFrame) {
        val c = client ?: tryConnect() ?: return
        if (baseUs == Long.MIN_VALUE) {
            if (frame.kind != MediaKind.VIDEO || !frame.isKeyFrame) return // el flujo empieza en un IDR
            baseUs = frame.ptsUs
        }
        val ts = ((frame.ptsUs - baseUs) / 1000).coerceAtLeast(0)
        val before = c.bytesSent
        try {
            when (frame.kind) {
                MediaKind.VIDEO -> c.sendVideo(frame.data, ts, frame.isKeyFrame)
                MediaKind.AUDIO -> audioConfig?.let { c.sendAudio(frame.data, ts, it) }
            }
            stats.onPacket((c.bytesSent - before).toInt())
        } catch (e: Exception) {
            fail("Conexión perdida: ${e.message}")
        }
    }

    private fun tryConnect(): RtmpClient? {
        val v = videoConfig ?: return null
        val now = System.currentTimeMillis()
        if (now < nextAttemptMs) return null
        val c = RtmpClient(target, socketFactory, sslFactory = sslFactory)
        return try {
            c.connect(v, audioConfig)
            client = c
            baseUs = Long.MIN_VALUE
            backoffMs = 1000
            lastError = null
            resyncOnKeyFrame()
            log("$name: publicando en ${target.safeDescription}")
            setState(SinkState.LIVE, "Publicando en ${target.safeDescription}")
            c
        } catch (e: Exception) {
            c.close()
            nextAttemptMs = now + backoffMs
            backoffMs = (backoffMs * 2).coerceAtMost(15_000)
            val msg = e.message ?: e.javaClass.simpleName
            if (msg != lastError) log("$name: no se pudo conectar: $msg")
            lastError = msg
            stats.reconnects.incrementAndGet()
            setState(SinkState.RECONNECTING, "Reintentando en ${backoffMs / 1000} s: $msg")
            null
        }
    }

    private fun fail(msg: String) {
        client?.close(); client = null
        log("$name: $msg")
        nextAttemptMs = System.currentTimeMillis() + 1000
        stats.reconnects.incrementAndGet()
        setState(SinkState.RECONNECTING, msg)
    }

    override fun onSendError(e: Exception) = fail(e.message ?: "error de envío")
}
