package com.broadcastpro.core.stats

import java.util.concurrent.atomic.AtomicLong

/**
 * Contadores de transporte reales de una salida. Seguro entre hilos.
 * Los valores derivados (bitrate) se calculan entre dos instantáneas consecutivas.
 */
class TransportStats {
    val bytesSent = AtomicLong()
    val packetsSent = AtomicLong()
    val framesSent = AtomicLong()
    val framesDropped = AtomicLong()
    val sendErrors = AtomicLong()
    val reconnects = AtomicLong()

    /** Datos que solo algunos protocolos conocen (SRT: pérdidas, retransmisiones, RTT). */
    @Volatile var packetsLost: Long = -1
    @Volatile var packetsRetransmitted: Long = -1
    @Volatile var rttMs: Double = -1.0
    @Volatile var linkBandwidthMbps: Double = -1.0
    @Volatile var clients: Int = -1
    /** Retraso de envío: vídeo que el codificador ya entregó y la salida aún no ha podido enviar (ms). */
    @Volatile var backlogMs: Long = 0

    private var lastBytes = 0L
    private var lastTimeNs = System.nanoTime()
    @Volatile private var lastBitrate = 0L

    fun onPacket(bytes: Int) { bytesSent.addAndGet(bytes.toLong()); packetsSent.incrementAndGet() }

    /** Devuelve una instantánea y actualiza la tasa de bits medida desde la anterior. */
    @Synchronized
    fun snapshot(): Snapshot {
        val now = System.nanoTime()
        val bytes = bytesSent.get()
        val dt = (now - lastTimeNs) / 1e9
        if (dt >= 0.5) {
            lastBitrate = ((bytes - lastBytes) * 8 / dt).toLong()
            lastBytes = bytes; lastTimeNs = now
        }
        return Snapshot(
            bitrateBps = lastBitrate,
            bytesSent = bytes,
            packetsSent = packetsSent.get(),
            framesSent = framesSent.get(),
            framesDropped = framesDropped.get(),
            sendErrors = sendErrors.get(),
            reconnects = reconnects.get(),
            packetsLost = packetsLost,
            packetsRetransmitted = packetsRetransmitted,
            rttMs = rttMs,
            linkBandwidthMbps = linkBandwidthMbps,
            clients = clients,
            backlogMs = backlogMs,
        )
    }

    data class Snapshot(
        val bitrateBps: Long,
        val bytesSent: Long,
        val packetsSent: Long,
        val framesSent: Long,
        val framesDropped: Long,
        val sendErrors: Long,
        val reconnects: Long,
        val packetsLost: Long,
        val packetsRetransmitted: Long,
        val rttMs: Double,
        val linkBandwidthMbps: Double,
        val clients: Int,
        val backlogMs: Long = 0,
    )
}
