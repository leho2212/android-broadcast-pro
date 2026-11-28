package com.broadcastpro.core.rtp

import com.broadcastpro.core.h264.H264

/**
 * Empaquetador RTP de H.264 según RFC 6184, packetization-mode=1:
 * - NAL única cuando cabe en la MTU.
 * - Fragmentación FU-A cuando no cabe.
 * El bit marcador se activa en el último paquete de cada unidad de acceso.
 * Antes de cada IDR se reenvían SPS y PPS dentro de banda para que un receptor
 * que se une a mitad de la transmisión pueda decodificar.
 */
class H264RtpPacketizer(
    payloadType: Int = 96,
    private val maxPayload: Int = 1200,
    ssrc: Int? = null,
) {
    val header = if (ssrc != null) RtpHeaderWriter(payloadType, ssrc) else RtpHeaderWriter(payloadType)
    val clockRate = 90_000

    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    fun setParameterSets(sps: ByteArray, pps: ByteArray) { this.sps = sps; this.pps = pps }

    /** Empaqueta una unidad de acceso Annex B. [ptsUs] en el reloj común. */
    fun packetize(accessUnit: ByteArray, ptsUs: Long, sink: (RtpPacket) -> Unit) {
        val nals = H264.splitAnnexB(accessUnit).filter {
            val t = H264.nalType(it)
            t != H264.NAL_AUD // el AUD no es necesario en RTP
        }.toMutableList()
        if (nals.isEmpty()) return
        val isIdr = H264.containsIdr(nals)
        if (isIdr && nals.none { H264.nalType(it) == H264.NAL_SPS }) {
            val s = sps; val p = pps
            if (s != null && p != null) { nals.add(0, p); nals.add(0, s) }
        }
        val ts = usToRtp(ptsUs, clockRate)
        var first = true
        for ((i, nal) in nals.withIndex()) {
            val lastNal = i == nals.lastIndex
            if (nal.size <= maxPayload) {
                val buf = ByteArray(RtpHeaderWriter.HEADER_SIZE + nal.size)
                header.write(buf, lastNal, ts, nal.size)
                System.arraycopy(nal, 0, buf, RtpHeaderWriter.HEADER_SIZE, nal.size)
                sink(RtpPacket(buf, buf.size, ts, isIdr && first)); first = false
            } else {
                val nalHeader = nal[0].toInt() and 0xFF
                val fuIndicator = (nalHeader and 0xE0) or 28
                val type = nalHeader and 0x1F
                var offset = 1
                val chunk = maxPayload - 2
                while (offset < nal.size) {
                    val len = minOf(chunk, nal.size - offset)
                    val start = offset == 1
                    val end = offset + len >= nal.size
                    val buf = ByteArray(RtpHeaderWriter.HEADER_SIZE + 2 + len)
                    header.write(buf, lastNal && end, ts, len + 2)
                    buf[12] = fuIndicator.toByte()
                    buf[13] = ((if (start) 0x80 else 0) or (if (end) 0x40 else 0) or type).toByte()
                    System.arraycopy(nal, offset, buf, 14, len)
                    sink(RtpPacket(buf, buf.size, ts, isIdr && first)); first = false
                    offset += len
                }
            }
        }
    }
}
