package com.broadcastpro.core.h264

import java.io.ByteArrayOutputStream
import java.util.Base64

/** Utilidades de flujo elemental H.264 (ISO 14496-10). */
object H264 {
    const val NAL_SLICE = 1
    const val NAL_IDR = 5
    const val NAL_SEI = 6
    const val NAL_SPS = 7
    const val NAL_PPS = 8
    const val NAL_AUD = 9

    val START_CODE = byteArrayOf(0, 0, 0, 1)

    fun nalType(nal: ByteArray): Int = if (nal.isEmpty()) -1 else nal[0].toInt() and 0x1F

    /**
     * Divide un búfer Annex B en unidades NAL (sin código de inicio).
     * Acepta códigos de inicio de 3 y 4 bytes.
     */
    fun splitAnnexB(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): List<ByteArray> {
        val end = offset + length
        val result = ArrayList<ByteArray>()
        var i = findStartCode(data, offset, end)
        if (i < 0) {
            // Sin código de inicio: se considera una sola NAL.
            if (length > 0) result.add(data.copyOfRange(offset, end))
            return result
        }
        while (i >= 0) {
            val scLen = if (data[i + 2].toInt() == 1) 3 else 4
            val nalStart = i + scLen
            val next = findStartCode(data, nalStart, end)
            var nalEnd = if (next < 0) end else next
            // Elimina ceros finales (trailing_zero_8bits) antes del siguiente código.
            while (nalEnd > nalStart && data[nalEnd - 1].toInt() == 0 && next >= 0) nalEnd--
            if (nalEnd > nalStart) result.add(data.copyOfRange(nalStart, nalEnd))
            i = next
        }
        return result
    }

    /** Devuelve la posición del siguiente código de inicio (00 00 01 o 00 00 00 01) o -1. */
    fun findStartCode(data: ByteArray, from: Int, end: Int): Int {
        var i = from
        while (i + 2 < end) {
            if (data[i].toInt() == 0 && data[i + 1].toInt() == 0) {
                if (data[i + 2].toInt() == 1) return i
                if (i + 3 < end && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1) return i
            }
            i++
        }
        return -1
    }

    /** Construye un búfer Annex B a partir de NALs. */
    fun toAnnexB(nals: List<ByteArray>): ByteArray {
        val out = ByteArrayOutputStream(nals.sumOf { it.size + 4 })
        for (n in nals) { out.write(START_CODE); out.write(n) }
        return out.toByteArray()
    }

    /** Busca SPS y PPS en un búfer Annex B (p. ej. csd-0 + csd-1 de MediaCodec). */
    fun findSpsPps(annexB: ByteArray): Pair<ByteArray?, ByteArray?> {
        var sps: ByteArray? = null
        var pps: ByteArray? = null
        for (nal in splitAnnexB(annexB)) {
            when (nalType(nal)) {
                NAL_SPS -> if (sps == null) sps = nal
                NAL_PPS -> if (pps == null) pps = nal
            }
        }
        return sps to pps
    }

    fun containsIdr(nals: List<ByteArray>) = nals.any { nalType(it) == NAL_IDR }

    /** profile-level-id para SDP (RFC 6184): 3 bytes del SPS en hexadecimal. */
    fun profileLevelId(sps: ByteArray): String {
        require(sps.size >= 4) { "SPS demasiado corto" }
        return "%02X%02X%02X".format(sps[1].toInt() and 0xFF, sps[2].toInt() and 0xFF, sps[3].toInt() and 0xFF)
    }

    /** sprop-parameter-sets para SDP (RFC 6184). */
    fun spropParameterSets(sps: ByteArray, pps: ByteArray): String {
        val enc = Base64.getEncoder()
        return enc.encodeToString(sps) + "," + enc.encodeToString(pps)
    }

    /** Resolución codificada en el SPS (tiene en cuenta el recorte). */
    fun parseSpsResolution(sps: ByteArray): Pair<Int, Int> {
        val r = BitReader(removeEmulationPrevention(sps), 1) // salta la cabecera NAL
        val profileIdc = r.bits(8)
        r.bits(16) // constraint flags + level
        r.ue() // seq_parameter_set_id
        var chromaFormatIdc = 1
        if (profileIdc in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chromaFormatIdc = r.ue()
            if (chromaFormatIdc == 3) r.bits(1)
            r.ue(); r.ue(); r.bits(1)
            if (r.bits(1) == 1) {
                val count = if (chromaFormatIdc != 3) 8 else 12
                for (i in 0 until count) {
                    if (r.bits(1) == 1) skipScalingList(r, if (i < 6) 16 else 64)
                }
            }
        }
        r.ue() // log2_max_frame_num_minus4
        val pocType = r.ue()
        if (pocType == 0) {
            r.ue()
        } else if (pocType == 1) {
            r.bits(1); r.se(); r.se()
            val n = r.ue()
            repeat(n) { r.se() }
        }
        r.ue() // max_num_ref_frames
        r.bits(1)
        val widthMbs = r.ue() + 1
        val heightMapUnits = r.ue() + 1
        val frameMbsOnly = r.bits(1)
        if (frameMbsOnly == 0) r.bits(1)
        r.bits(1) // direct_8x8_inference
        var cropL = 0; var cropR = 0; var cropT = 0; var cropB = 0
        if (r.bits(1) == 1) { cropL = r.ue(); cropR = r.ue(); cropT = r.ue(); cropB = r.ue() }
        val subW = if (chromaFormatIdc == 1 || chromaFormatIdc == 2) 2 else 1
        val subH = if (chromaFormatIdc == 1) 2 else 1
        val cropUnitX = if (chromaFormatIdc == 0) 1 else subW
        val cropUnitY = (if (chromaFormatIdc == 0) 1 else subH) * (2 - frameMbsOnly)
        val width = widthMbs * 16 - cropUnitX * (cropL + cropR)
        val height = heightMapUnits * 16 * (2 - frameMbsOnly) - cropUnitY * (cropT + cropB)
        return width to height
    }

    private fun skipScalingList(r: BitReader, size: Int) {
        var last = 8; var next = 8
        for (j in 0 until size) {
            if (next != 0) next = (last + r.se() + 256) % 256
            last = if (next == 0) last else next
        }
    }

    fun removeEmulationPrevention(nal: ByteArray): ByteArray {
        val out = ByteArrayOutputStream(nal.size)
        var zeros = 0
        for (b in nal) {
            val v = b.toInt() and 0xFF
            if (zeros >= 2 && v == 3) { zeros = 0; continue }
            out.write(v)
            zeros = if (v == 0) zeros + 1 else 0
        }
        return out.toByteArray()
    }

    private class BitReader(private val d: ByteArray, startByte: Int) {
        private var pos = startByte * 8
        fun bits(n: Int): Int {
            var v = 0
            repeat(n) {
                val byte = d[pos ushr 3].toInt() and 0xFF
                v = (v shl 1) or ((byte ushr (7 - (pos and 7))) and 1)
                pos++
            }
            return v
        }
        fun ue(): Int {
            var zeros = 0
            while (bits(1) == 0) zeros++
            return if (zeros == 0) 0 else (1 shl zeros) - 1 + bits(zeros)
        }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
    }
}
