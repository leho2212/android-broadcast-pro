package com.broadcastpro.core.aac

/** Utilidades AAC (ISO 14496-3). Solo AAC-LC (audioObjectType = 2). */
object Aac {
    private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    fun sampleRateIndex(sampleRate: Int): Int {
        val idx = SAMPLE_RATES.indexOf(sampleRate)
        require(idx >= 0) { "Frecuencia de muestreo no soportada por AAC: $sampleRate" }
        return idx
    }

    fun sampleRateFromIndex(idx: Int): Int = SAMPLE_RATES[idx]

    /** AudioSpecificConfig de 2 bytes para AAC-LC. */
    fun audioSpecificConfig(sampleRate: Int, channels: Int): ByteArray {
        val aot = 2
        val sri = sampleRateIndex(sampleRate)
        val v = (aot shl 11) or (sri shl 7) or (channels shl 3)
        return byteArrayOf((v ushr 8).toByte(), v.toByte())
    }

    /** Extrae (sampleRate, channels) de un AudioSpecificConfig. */
    fun parseAudioSpecificConfig(asc: ByteArray): Pair<Int, Int> {
        require(asc.size >= 2)
        val v = ((asc[0].toInt() and 0xFF) shl 8) or (asc[1].toInt() and 0xFF)
        val sri = (v ushr 7) and 0x0F
        val ch = (v ushr 3) and 0x0F
        return sampleRateFromIndex(sri) to ch
    }

    /** Cabecera ADTS de 7 bytes (sin CRC) para una trama AAC cruda de [payloadLength] bytes. */
    fun adtsHeader(payloadLength: Int, sampleRate: Int, channels: Int): ByteArray {
        val frameLength = payloadLength + 7
        require(frameLength < 8192) { "Trama AAC demasiado grande para ADTS" }
        val profile = 1 // AAC-LC (objectType - 1)
        val sri = sampleRateIndex(sampleRate)
        val h = ByteArray(7)
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte() // MPEG-4, layer 0, sin CRC
        h[2] = ((profile shl 6) or (sri shl 2) or ((channels ushr 2) and 1)).toByte()
        h[3] = (((channels and 3) shl 6) or ((frameLength ushr 11) and 3)).toByte()
        h[4] = ((frameLength ushr 3) and 0xFF).toByte()
        h[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
        return h
    }

    /** Hex en mayúsculas (para el parámetro config= del SDP). */
    fun toHex(b: ByteArray) = b.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
}
