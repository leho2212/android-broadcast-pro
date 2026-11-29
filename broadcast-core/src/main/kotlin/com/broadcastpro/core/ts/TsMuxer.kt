package com.broadcastpro.core.ts

import com.broadcastpro.core.aac.Aac
import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.VideoConfig
import java.io.ByteArrayOutputStream

/**
 * Multiplexor MPEG-2 Transport Stream (ISO/IEC 13818-1) para H.264 + AAC (ADTS).
 * Se usa para SRT (MPEG-TS sobre SRT, formato que espera vMix).
 *
 * - PAT/PMT en cada fotograma clave y, como mínimo, cada [psiIntervalMs].
 * - PCR en el PID de vídeo, con indicador de acceso aleatorio en los IDR.
 * - AUD (NAL 9) al inicio de cada unidad de acceso y SPS/PPS antes de cada IDR.
 * - Los paquetes se entregan en bloques de hasta 7 × 188 = 1316 bytes (tamaño
 *   de carga estándar de SRT y de MPEG-TS sobre UDP); al final de cada trama se
 *   vacía el bloque para no añadir latencia.
 */
class TsMuxer(
    private val output: (ByteArray, Int) -> Unit,
    private val psiIntervalMs: Long = 250,
) {
    companion object {
        const val PACKET_SIZE = 188
        const val PACKETS_PER_CHUNK = 7
        const val PID_PMT = 0x1000
        const val PID_VIDEO = 0x100
        const val PID_AUDIO = 0x101
        const val STREAM_TYPE_H264 = 0x1B
        const val STREAM_TYPE_AAC_ADTS = 0x0F
        private const val PTS_OFFSET_90K = 90_000L      // 1,0 s
        private const val PCR_DELAY_90K = 63_000L       // 0,7 s (como el muxer de FFmpeg)
        private val AUD = byteArrayOf(0, 0, 0, 1, 0x09, 0xF0.toByte())
    }

    private var video: VideoConfig? = null
    private var audio: AudioConfig? = null
    private val cc = HashMap<Int, Int>()
    private var baseUs = Long.MIN_VALUE
    private var lastPsiNs = 0L
    /**
     * El flujo empieza siempre por PAT/PMT + IDR: hasta entonces se descarta todo, para que el
     * receptor no vea PIDs sin anunciar (FFmpeg/vMix podrían crear pistas duplicadas).
     */
    private var started = false
    private val chunk = ByteArray(PACKET_SIZE * PACKETS_PER_CHUNK)
    private var chunkLen = 0
    private val pkt = ByteArray(PACKET_SIZE)

    fun setVideoConfig(c: VideoConfig?) { video = c; lastPsiNs = 0 }
    fun setAudioConfig(c: AudioConfig?) { audio = c; lastPsiNs = 0 }

    /** Reinicia contadores y base de tiempos (p. ej. tras reconectar). */
    fun reset() { cc.clear(); baseUs = Long.MIN_VALUE; lastPsiNs = 0; chunkLen = 0; started = false }

    private fun to90k(ptsUs: Long): Long {
        if (baseUs == Long.MIN_VALUE) baseUs = ptsUs
        val v = (ptsUs - baseUs) * 9 / 100 + PTS_OFFSET_90K
        return (if (v < 0) 0 else v) and 0x1FFFFFFFFL
    }

    fun writeVideo(accessUnit: ByteArray, ptsUs: Long, keyFrame: Boolean) {
        val v = video ?: return
        if (!started) {
            if (!keyFrame) return
            started = true
        }
        val now = System.nanoTime()
        if (keyFrame || now - lastPsiNs > psiIntervalMs * 1_000_000) { writePsi(); lastPsiNs = now }
        val nals = H264.splitAnnexB(accessUnit)
        val es = ByteArrayOutputStream(accessUnit.size + 64)
        es.write(AUD)
        val hasSps = nals.any { H264.nalType(it) == H264.NAL_SPS }
        if (keyFrame && !hasSps) {
            es.write(H264.START_CODE); es.write(v.sps)
            es.write(H264.START_CODE); es.write(v.pps)
        }
        for (n in nals) {
            if (H264.nalType(n) == H264.NAL_AUD) continue
            es.write(H264.START_CODE); es.write(n)
        }
        val pts = to90k(ptsUs)
        val pcr = (pts - PCR_DELAY_90K).coerceAtLeast(0)
        writePes(PID_VIDEO, 0xE0, es.toByteArray(), pts, pcr, keyFrame, unboundedLength = true)
        flush()
    }

    fun writeAudio(rawAac: ByteArray, ptsUs: Long) {
        val a = audio ?: return
        if (video == null || !started) return // el programa se anuncia con el primer IDR
        val adts = Aac.adtsHeader(rawAac.size, a.sampleRate, a.channels)
        val es = ByteArray(adts.size + rawAac.size)
        System.arraycopy(adts, 0, es, 0, adts.size)
        System.arraycopy(rawAac, 0, es, adts.size, rawAac.size)
        writePes(PID_AUDIO, 0xC0, es, to90k(ptsUs), null, false, unboundedLength = false)
        flush()
    }

    private fun writePsi() {
        writeSection(0, buildPat())
        writeSection(PID_PMT, buildPmt())
    }

    private fun buildPat(): ByteArray {
        val s = ByteArrayOutputStream()
        s.write(0x00) // table_id
        val body = byteArrayOf(0x00, 0x01, 0xC1.toByte(), 0x00, 0x00, // tsid=1, version 0, current
            0x00, 0x01, (0xE0 or (PID_PMT ushr 8)).toByte(), (PID_PMT and 0xFF).toByte())
        val len = body.size + 4
        s.write(0xB0 or (len ushr 8)); s.write(len and 0xFF)
        s.write(body)
        return withCrc(s.toByteArray())
    }

    private fun buildPmt(): ByteArray {
        val streams = ByteArrayOutputStream()
        fun es(type: Int, pid: Int) {
            streams.write(type); streams.write(0xE0 or (pid ushr 8)); streams.write(pid and 0xFF)
            streams.write(0xF0); streams.write(0x00)
        }
        es(STREAM_TYPE_H264, PID_VIDEO)
        if (audio != null) es(STREAM_TYPE_AAC_ADTS, PID_AUDIO)
        val body = ByteArrayOutputStream()
        body.write(0x00); body.write(0x01) // program_number
        body.write(0xC1); body.write(0x00); body.write(0x00)
        body.write(0xE0 or (PID_VIDEO ushr 8)); body.write(PID_VIDEO and 0xFF) // PCR PID
        body.write(0xF0); body.write(0x00) // program_info_length
        body.write(streams.toByteArray())
        val b = body.toByteArray()
        val len = b.size + 4
        val s = ByteArrayOutputStream()
        s.write(0x02); s.write(0xB0 or (len ushr 8)); s.write(len and 0xFF); s.write(b)
        return withCrc(s.toByteArray())
    }

    private fun withCrc(section: ByteArray): ByteArray {
        val crc = Crc32Mpeg.compute(section, 0, section.size)
        return section + byteArrayOf((crc ushr 24).toByte(), (crc ushr 16).toByte(), (crc ushr 8).toByte(), crc.toByte())
    }

    private fun writeSection(pid: Int, section: ByteArray) {
        // Las secciones PSI caben en un paquete: pointer_field + sección + relleno 0xFF.
        pkt.fill(0xFF.toByte())
        pkt[0] = 0x47
        pkt[1] = (0x40 or (pid ushr 8)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or nextCc(pid)).toByte()
        pkt[4] = 0 // pointer_field
        System.arraycopy(section, 0, pkt, 5, section.size)
        emit(pkt)
    }

    private fun writePes(pid: Int, streamId: Int, es: ByteArray, pts: Long, pcr: Long?, randomAccess: Boolean, unboundedLength: Boolean) {
        val header = ByteArray(14)
        header[0] = 0; header[1] = 0; header[2] = 1; header[3] = streamId.toByte()
        val pesLen = es.size + 8
        if (unboundedLength || pesLen > 0xFFFF) { header[4] = 0; header[5] = 0 }
        else { header[4] = (pesLen ushr 8).toByte(); header[5] = pesLen.toByte() }
        header[6] = 0x80.toByte() // '10' + sin scrambling, data_alignment=0
        header[7] = 0x80.toByte() // PTS
        header[8] = 5
        header[9] = (0x21 or ((pts ushr 29).toInt() and 0x0E)).toByte()
        header[10] = (pts ushr 22).toByte()
        header[11] = (((pts ushr 14).toInt() and 0xFE) or 1).toByte()
        header[12] = (pts ushr 7).toByte()
        header[13] = (((pts shl 1).toInt() and 0xFE) or 1).toByte()

        val payload = ByteArray(header.size + es.size)
        System.arraycopy(header, 0, payload, 0, header.size)
        System.arraycopy(es, 0, payload, header.size, es.size)

        var offset = 0
        var first = true
        while (offset < payload.size) {
            offset += writeTsPacket(pid, first, payload, offset, if (first) pcr else null, first && randomAccess)
            first = false
        }
    }

    /** Escribe un paquete TS y devuelve cuántos bytes de carga consumió. */
    private fun writeTsPacket(pid: Int, pusi: Boolean, data: ByteArray, offset: Int, pcr: Long?, randomAccess: Boolean): Int {
        val remaining = data.size - offset
        // Tamaño mínimo del campo de adaptación (incluido su byte de longitud).
        var afLen = 0
        if (pcr != null || randomAccess) afLen = 2 + (if (pcr != null) 6 else 0)
        var payloadLen = minOf(remaining, 184 - afLen)
        val stuffing = 184 - afLen - payloadLen
        if (stuffing > 0) afLen += stuffing // el relleno va dentro del campo de adaptación
        pkt[0] = 0x47
        pkt[1] = ((if (pusi) 0x40 else 0) or (pid ushr 8)).toByte()
        pkt[2] = (pid and 0xFF).toByte()
        val afc = if (afLen > 0) 0x30 else 0x10
        pkt[3] = (afc or nextCc(pid)).toByte()
        var p = 4
        if (afLen > 0) {
            pkt[p++] = (afLen - 1).toByte() // adaptation_field_length
            if (afLen >= 2) {
                var flags = 0
                if (randomAccess) flags = flags or 0x40
                if (pcr != null) flags = flags or 0x10
                pkt[p++] = flags.toByte()
                if (pcr != null) {
                    pkt[p++] = (pcr ushr 25).toByte()
                    pkt[p++] = (pcr ushr 17).toByte()
                    pkt[p++] = (pcr ushr 9).toByte()
                    pkt[p++] = (pcr ushr 1).toByte()
                    pkt[p++] = (((pcr and 1L).toInt() shl 7) or 0x7E).toByte()
                    pkt[p++] = 0
                }
                while (p < 4 + afLen) pkt[p++] = 0xFF.toByte()
            }
        }
        System.arraycopy(data, offset, pkt, p, payloadLen)
        emit(pkt)
        return payloadLen
    }

    private fun nextCc(pid: Int): Int {
        val v = cc[pid] ?: 0
        cc[pid] = (v + 1) and 0x0F
        return v
    }

    private fun emit(packet: ByteArray) {
        System.arraycopy(packet, 0, chunk, chunkLen, PACKET_SIZE)
        chunkLen += PACKET_SIZE
        if (chunkLen == chunk.size) flush()
    }

    /** Entrega los paquetes pendientes. */
    fun flush() {
        if (chunkLen == 0) return
        output(chunk.copyOf(chunkLen), chunkLen)
        chunkLen = 0
    }
}

/** CRC-32/MPEG-2 (polinomio 0x04C11DB7, sin reflexión, valor inicial 0xFFFFFFFF). */
object Crc32Mpeg {
    private val table = IntArray(256).also { t ->
        for (i in 0 until 256) {
            var c = i shl 24
            repeat(8) { c = if (c and 0x80000000.toInt() != 0) (c shl 1) xor 0x04C11DB7 else c shl 1 }
            t[i] = c
        }
    }
    fun compute(data: ByteArray, off: Int, len: Int): Int {
        var crc = -1
        for (i in off until off + len) crc = (crc shl 8) xor table[((crc ushr 24) xor (data[i].toInt() and 0xFF)) and 0xFF]
        return crc
    }
}
