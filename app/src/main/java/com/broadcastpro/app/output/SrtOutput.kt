package com.broadcastpro.app.output

import com.broadcastpro.app.settings.SrtMode
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.output.BaseSink
import com.broadcastpro.core.output.SinkState
import com.broadcastpro.core.ts.TsMuxer
import io.github.thibaultbee.srtdroid.core.Srt
import io.github.thibaultbee.srtdroid.core.enums.SockOpt
import io.github.thibaultbee.srtdroid.core.enums.Transtype
import io.github.thibaultbee.srtdroid.core.models.SrtSocket
import java.net.InetSocketAddress

/**
 * Salida SRT real (libsrt mediante srtdroid) con MPEG-TS (H.264 + AAC), el formato
 * que recibe vMix en sus entradas SRT.
 *
 * - Caller: el teléfono llama a vMix (vMix en modo Listener).
 * - Listener: el teléfono escucha y vMix llama (vMix en modo Caller).
 * - Rendezvous: ambos extremos se llaman a la vez (útil con NAT/firewall).
 * Reconexión automática con espera progresiva; tras reconectar se reinicia el TS y
 * se pide un fotograma clave para que vMix muestre imagen de inmediato.
 * Recuperación de paquetes: ARQ de SRT con la latencia configurada (TSBPD + NAK).
 */
class SrtOutput(
    private val mode: SrtMode,
    private val host: String,
    private val port: Int,
    private val latencyMs: Int,
    private val passphrase: String,
    private val keyLength: Int,
    private val streamId: String,
) : BaseSink("SRT") {
    @Volatile private var socket: SrtSocket? = null
    @Volatile private var listenSocket: SrtSocket? = null
    @Volatile private var running = false
    private var connector: Thread? = null
    private val muxer = TsMuxer({ data, len -> writeChunk(data, len) })
    /** Serializa el acceso nativo a libsrt (envío, estadísticas y cierre desde hilos distintos). */
    private val lock = Any()

    override fun onStart() {
        Srt.startUp()
        running = true
        connector = Thread({ connectLoop() }, "srt-connect").apply { isDaemon = true; start() }
    }

    override fun onStop() {
        running = false
        synchronized(lock) {
            try { socket?.close() } catch (_: Exception) {}
            socket = null
        }
        try { listenSocket?.close() } catch (_: Exception) {}
        listenSocket = null
        connector?.interrupt()
        try { connector?.join(2000) } catch (_: InterruptedException) {}
    }

    override fun onConfigChanged() {
        muxer.setVideoConfig(videoConfig)
        muxer.setAudioConfig(audioConfig)
    }

    private fun configure(s: SrtSocket) {
        s.setSockFlag(SockOpt.TRANSTYPE, Transtype.LIVE)
        s.setSockFlag(SockOpt.LATENCY, latencyMs)
        s.setSockFlag(SockOpt.PAYLOADSIZE, TsMuxer.PACKET_SIZE * TsMuxer.PACKETS_PER_CHUNK)
        s.setSockFlag(SockOpt.CONNTIMEO, 3000)
        s.setSockFlag(SockOpt.SNDSYN, true)
        if (passphrase.isNotEmpty()) {
            s.setSockFlag(SockOpt.PASSPHRASE, passphrase)
            s.setSockFlag(SockOpt.PBKEYLEN, keyLength)
        }
        if (streamId.isNotEmpty()) s.setSockFlag(SockOpt.STREAMID, streamId)
    }

    private fun connectLoop() {
        var backoffMs = 500L
        var lastStatsNs = 0L
        while (running) {
            val current = socket
            if (current != null) {
                // Conectado: estadísticas cada segundo.
                val now = System.nanoTime()
                if (now - lastStatsNs > 1_000_000_000L) {
                    lastStatsNs = now
                    try {
                        val st = synchronized(lock) { if (socket === current) current.bstats(false) else null } ?: continue
                        stats.packetsLost = st.pktSndLossTotal.toLong()
                        stats.packetsRetransmitted = st.pktRetransTotal.toLong()
                        stats.rttMs = st.msRTT
                        stats.linkBandwidthMbps = st.mbpsBandwidth
                    } catch (_: Exception) {}
                }
                try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                continue
            }
            setState(if (stats.reconnects.get() == 0L) SinkState.CONNECTING else SinkState.RECONNECTING,
                when (mode) {
                    SrtMode.CALLER -> "Llamando a srt://$host:$port"
                    SrtMode.LISTENER -> "Escuchando en el puerto $port (esperando a vMix)"
                    SrtMode.RENDEZVOUS -> "Rendezvous con $host:$port"
                })
            if (mode == SrtMode.LISTENER) setState(SinkState.WAITING_FOR_RECEIVER, "Escuchando en srt://0.0.0.0:$port")
            try {
                val s = when (mode) {
                    SrtMode.CALLER -> SrtSocket().also { configure(it); it.connect(host, port) }
                    SrtMode.RENDEZVOUS -> SrtSocket().also {
                        configure(it)
                        it.rendezVous(InetSocketAddress("0.0.0.0", port), InetSocketAddress(host, port))
                    }
                    SrtMode.LISTENER -> {
                        val ls = listenSocket ?: SrtSocket().also {
                            configure(it)
                            it.setSockFlag(SockOpt.REUSEADDR, true)
                            it.bind("0.0.0.0", port)
                            it.listen(1)
                            listenSocket = it
                        }
                        val accepted = ls.accept()
                        AppLog.i("SRT: receptor conectado desde ${accepted.second}")
                        accepted.first
                    }
                }
                if (!running) { s.close(); break }
                muxer.reset()
                socket = s
                backoffMs = 500
                AppLog.i("SRT conectado (${mode.label}) $host:$port, latencia $latencyMs ms${if (passphrase.isNotEmpty()) ", cifrado AES-${keyLength * 8}" else ""}")
                resyncOnKeyFrame()
                setState(SinkState.LIVE, "SRT ${mode.label} conectado")
            } catch (e: Exception) {
                if (!running) break
                AppLog.w("SRT: no se pudo conectar (${e.message}); reintento en $backoffMs ms")
                setState(SinkState.RECONNECTING, "SRT: ${e.message ?: "sin respuesta"}. Reintentando…")
                try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
                backoffMs = (backoffMs * 2).coerceAtMost(5000)
            }
        }
    }

    private fun writeChunk(data: ByteArray, len: Int) = synchronized(lock) {
        val s = socket ?: return
        try {
            val n = s.send(data, 0, len)
            if (n < 0) throw java.io.IOException("srt_send devolvió $n")
            stats.onPacket(len)
        } catch (e: Exception) {
            if (!running) return
            AppLog.w("SRT: conexión perdida (${e.message})")
            socket = null
            try { s.close() } catch (_: Exception) {}
            stats.reconnects.incrementAndGet()
            setState(SinkState.RECONNECTING, "Conexión SRT perdida. Reconectando…")
        }
    }

    override fun send(frame: EncodedFrame) {
        if (socket == null) { stats.framesDropped.incrementAndGet(); return }
        when (frame.kind) {
            MediaKind.VIDEO -> muxer.writeVideo(frame.data, frame.ptsUs, frame.isKeyFrame)
            MediaKind.AUDIO -> muxer.writeAudio(frame.data, frame.ptsUs)
        }
    }

    override fun describeEndpoint(): String = when (mode) {
        SrtMode.CALLER -> "srt://$host:$port (Caller → vMix en Listener)"
        SrtMode.LISTENER -> "srt://<IP del teléfono>:$port (Listener ← vMix en Caller)"
        SrtMode.RENDEZVOUS -> "srt://$host:$port (Rendezvous)"
    } + ", latencia $latencyMs ms"
}
