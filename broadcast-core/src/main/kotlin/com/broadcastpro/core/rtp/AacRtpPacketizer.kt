package com.broadcastpro.core.rtp

/**
 * Empaquetador RTP de AAC según RFC 3640 (mpeg4-generic, mode=AAC-hbr,
 * sizelength=13, indexlength=3, indexdeltalength=3). Una trama AAC por paquete;
 * si una trama excede la MTU se fragmenta (todas las partes llevan la misma
 * cabecera AU y solo la última lleva el bit marcador).
 */
class AacRtpPacketizer(
    payloadType: Int = 97,
    val sampleRate: Int,
    private val maxPayload: Int = 1200,
    ssrc: Int? = null,
) {
    val header = if (ssrc != null) RtpHeaderWriter(payloadType, ssrc) else RtpHeaderWriter(payloadType)
    val clockRate = sampleRate

    fun packetize(rawAac: ByteArray, ptsUs: Long, sink: (RtpPacket) -> Unit) {
        val ts = usToRtp(ptsUs, clockRate)
        val auSize = rawAac.size
        val chunk = maxPayload - 4
        var offset = 0
        do {
            val len = minOf(chunk, auSize - offset)
            val last = offset + len >= auSize
            val buf = ByteArray(RtpHeaderWriter.HEADER_SIZE + 4 + len)
            header.write(buf, last, ts, len + 4)
            buf[12] = 0; buf[13] = 16 // AU-headers-length = 16 bits
            val auHeader = (auSize shl 3) // AU-size (13 bits) + AU-Index (3 bits) = 0
            buf[14] = (auHeader ushr 8).toByte(); buf[15] = auHeader.toByte()
            System.arraycopy(rawAac, offset, buf, 16, len)
            sink(RtpPacket(buf, buf.size, ts))
            offset += len
        } while (offset < auSize)
    }
}
