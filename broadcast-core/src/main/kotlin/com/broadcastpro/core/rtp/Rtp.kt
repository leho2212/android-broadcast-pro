package com.broadcastpro.core.rtp

import kotlin.random.Random

/** Paquete RTP ya serializado (cabecera de 12 bytes + carga útil). */
class RtpPacket(val data: ByteArray, val length: Int, val timestamp: Long, val isVideoKeyStart: Boolean = false) {
    val sequence: Int get() = ((data[2].toInt() and 0xFF) shl 8) or (data[3].toInt() and 0xFF)
}

/** Escritor de cabeceras RTP (RFC 3550) con número de secuencia propio. */
class RtpHeaderWriter(val payloadType: Int, val ssrc: Int = Random.nextInt(), initialSeq: Int = Random.nextInt(0, 65536)) {
    var sequence: Int = initialSeq and 0xFFFF
        private set
    var packetCount: Long = 0; private set
    var octetCount: Long = 0; private set
    var lastTimestamp: Long = 0; private set

    fun write(buf: ByteArray, marker: Boolean, timestamp: Long, payloadLength: Int) {
        buf[0] = 0x80.toByte() // V=2
        buf[1] = ((if (marker) 0x80 else 0) or (payloadType and 0x7F)).toByte()
        buf[2] = (sequence ushr 8).toByte()
        buf[3] = sequence.toByte()
        val ts = timestamp and 0xFFFFFFFFL
        buf[4] = (ts ushr 24).toByte(); buf[5] = (ts ushr 16).toByte()
        buf[6] = (ts ushr 8).toByte(); buf[7] = ts.toByte()
        buf[8] = (ssrc ushr 24).toByte(); buf[9] = (ssrc ushr 16).toByte()
        buf[10] = (ssrc ushr 8).toByte(); buf[11] = ssrc.toByte()
        sequence = (sequence + 1) and 0xFFFF
        packetCount++
        octetCount += payloadLength
        lastTimestamp = ts
    }

    companion object { const val HEADER_SIZE = 12 }
}

/** Convierte microsegundos a unidades de reloj RTP. */
fun usToRtp(us: Long, clockRate: Int): Long = (us * clockRate) / 1_000_000L

/**
 * Informe de emisor RTCP (SR, RFC 3550 §6.4.1). Permite al receptor (vMix/FFmpeg)
 * sincronizar audio y vídeo, que viajan en flujos RTP separados.
 */
object Rtcp {
    private const val NTP_EPOCH_OFFSET = 2208988800L

    fun senderReport(ssrc: Int, wallClockMs: Long, rtpTimestamp: Long, packets: Long, octets: Long, cname: String = "broadcastpro"): ByteArray {
        val cnameBytes = cname.toByteArray(Charsets.US_ASCII)
        // SDES: cabecera 4 + SSRC 4 + item (2 + len) + fin 1, rellenado a múltiplo de 4
        val sdesItems = 4 + 2 + cnameBytes.size + 1
        val sdesLen = 4 + ((sdesItems + 3) / 4) * 4
        val out = ByteArray(28 + sdesLen)
        out[0] = 0x80.toByte(); out[1] = 200.toByte() // SR
        out[2] = 0; out[3] = 6 // longitud en palabras de 32 bits - 1
        putInt(out, 4, ssrc)
        val seconds = wallClockMs / 1000 + NTP_EPOCH_OFFSET
        val fraction = ((wallClockMs % 1000) * 0x100000000L) / 1000
        putInt(out, 8, seconds.toInt()); putInt(out, 12, fraction.toInt())
        putInt(out, 16, rtpTimestamp.toInt())
        putInt(out, 20, packets.toInt()); putInt(out, 24, octets.toInt())
        // SDES con CNAME (obligatorio en un paquete RTCP compuesto)
        val o = 28
        out[o] = 0x81.toByte(); out[o + 1] = 202.toByte()
        val words = sdesLen / 4 - 1
        out[o + 2] = (words ushr 8).toByte(); out[o + 3] = words.toByte()
        putInt(out, o + 4, ssrc)
        out[o + 8] = 1 // CNAME
        out[o + 9] = cnameBytes.size.toByte()
        System.arraycopy(cnameBytes, 0, out, o + 10, cnameBytes.size)
        return out
    }

    private fun putInt(b: ByteArray, o: Int, v: Int) {
        b[o] = (v ushr 24).toByte(); b[o + 1] = (v ushr 16).toByte(); b[o + 2] = (v ushr 8).toByte(); b[o + 3] = v.toByte()
    }
}
