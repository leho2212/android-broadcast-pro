package com.broadcastpro.core.omt

import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * Open Media Transport (OMT): formato de trama y metadatos del protocolo.
 *
 * Implementación en Kotlin de la parte emisora, escrita a partir del código fuente oficial de libomtnet
 * (https://github.com/openmediatransport/libomtnet, commit 27aa7ee, licencia MIT,
 * Copyright (c) 2025 Open Media Transport Contributors): OMTFrame.cs, OMTBinary.cs, OMTConstants.cs,
 * OMTMetadata.cs, OMTChannel.cs, OMTSend.cs y codecs/OMTFPA1Codec.cs. Los valores y las cadenas XML son los
 * mismos byte a byte: los receptores comparan las cadenas de control de forma exacta.
 */

/** Tipos de trama (OMTFrameType). */
object OmtFrameType {
    const val METADATA = 1
    const val VIDEO = 2
    const val AUDIO = 4
}

/** Códecs (OMTCodec, FourCC en little-endian). */
object OmtCodec {
    const val VMX1 = 0x31584D56
    const val FPA1 = 0x31415046
}

/** Indicadores de vídeo (OMTVideoFlags). */
object OmtVideoFlags {
    const val NONE = 0
    const val INTERLACED = 1
    const val ALPHA = 2
    const val PREMULTIPLIED = 4
    const val PREVIEW = 8
    const val HIGH_BIT_DEPTH = 16
}

/** Calidad OMT (OMTQuality). DEFAULT deja que el receptor sugiera la calidad. */
enum class OmtQuality(val value: Int, val label: String) {
    DEFAULT(0, "Default"), LOW(1, "Low"), MEDIUM(50, "Medium"), HIGH(100, "High");

    /** Perfil VMX equivalente (VMXProfile) que usa OMTSend.CreateCodec. */
    val vmxProfile: Int get() = when (this) {
        DEFAULT -> VMX_PROFILE_OMT_SQ
        LOW -> VMX_PROFILE_OMT_LQ
        MEDIUM -> VMX_PROFILE_OMT_SQ
        HIGH -> VMX_PROFILE_OMT_HQ
    }

    companion object {
        const val VMX_PROFILE_OMT_LQ = 133
        const val VMX_PROFILE_OMT_SQ = 166
        const val VMX_PROFILE_OMT_HQ = 199
        fun fromLabel(s: String?): OmtQuality? = values().firstOrNull { it.label == s }
    }
}

/** Estado de tally que envían los receptores (vMix: programa / previo). */
data class OmtTally(val preview: Boolean, val program: Boolean)

object OmtConstants {
    const val VERSION = 1
    const val HEADER_LENGTH = 16
    const val EXT_HEADER_VIDEO = 32
    const val EXT_HEADER_AUDIO = 24
    const val PORT_START = 6400
    const val PORT_END = 6600
    const val VIDEO_MAX_SIZE = 10_485_760
    const val AUDIO_MAX_SIZE = 1_048_576
    const val METADATA_MAX_SIZE = 65_536
    const val NETWORK_SEND_BUFFER = 65_536
    const val SERVICE_TYPE = "_omt._tcp"
    const val MAX_FULLNAME_LENGTH = 63
}

/** Cadenas de control exactas (OMTMetadataConstants / OMTMetadataTemplates). */
object OmtMetadata {
    const val SUBSCRIBE_VIDEO = "<OMTSubscribe Video=\"true\" />"
    const val SUBSCRIBE_AUDIO = "<OMTSubscribe Audio=\"true\" />"
    const val SUBSCRIBE_METADATA = "<OMTSubscribe Metadata=\"true\" />"
    const val PREVIEW_ON = "<OMTSettings Preview=\"true\" />"
    const val PREVIEW_OFF = "<OMTSettings Preview=\"false\" />"
    // El «==» es una errata del protocolo original que debe mantenerse por compatibilidad.
    const val TALLY_PREVIEW = "<OMTTally Preview=\"true\" Program==\"false\" />"
    const val TALLY_PROGRAM = "<OMTTally Preview=\"false\" Program==\"true\" />"
    const val TALLY_PREVIEWPROGRAM = "<OMTTally Preview=\"true\" Program==\"true\" />"
    const val TALLY_NONE = "<OMTTally Preview=\"false\" Program==\"false\" />"
    const val SUGGESTED_QUALITY_PREFIX = "<OMTSettings Quality="

    fun tally(t: OmtTally) = when {
        t.preview && t.program -> TALLY_PREVIEWPROGRAM
        t.program -> TALLY_PROGRAM
        t.preview -> TALLY_PREVIEW
        else -> TALLY_NONE
    }

    /** Igual que OMTSenderInfo.ToXML (XmlTextWriter con sangría, sin declaración). */
    fun senderInfo(productName: String, manufacturer: String, version: String) =
        "<OMTInfo ProductName=\"${xml(productName)}\" Manufacturer=\"${xml(manufacturer)}\" Version=\"${xml(version)}\" />"

    /** Calidad sugerida por un receptor: <OMTSettings Quality="High" />. */
    fun parseSuggestedQuality(x: String): OmtQuality? =
        Regex("Quality\\s*=\\s*\"([A-Za-z]+)\"").find(x)?.groupValues?.get(1)?.let { OmtQuality.fromLabel(it) }

    private fun xml(s: String) = s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")
}

/** Cabecera común de 16 bytes y cabeceras extendidas (little-endian, como OMTBinary). */
object OmtFrameWriter {
    fun header(type: Int, timestamp: Long, metadataLength: Int, dataLength: Int): ByteBuffer =
        ByteBuffer.allocate(OmtConstants.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(OmtConstants.VERSION.toByte())
            put(type.toByte())
            putLong(timestamp)
            putShort(metadataLength.toShort())
            putInt(dataLength)
            flip()
        }

    /** Cabecera + cabecera extendida de vídeo. dataLength incluye la cabecera extendida, como en OMTFrame. */
    fun videoHeaders(
        timestamp: Long, payloadLength: Int, frameMetadataLength: Int, width: Int, height: Int,
        frameRateN: Int, frameRateD: Int, aspect: Float, flags: Int, colorSpace: Int,
    ): ByteArray {
        val b = ByteBuffer.allocate(OmtConstants.HEADER_LENGTH + OmtConstants.EXT_HEADER_VIDEO).order(ByteOrder.LITTLE_ENDIAN)
        b.put(header(OmtFrameType.VIDEO, timestamp, frameMetadataLength, OmtConstants.EXT_HEADER_VIDEO + payloadLength))
        b.putInt(OmtCodec.VMX1).putInt(width).putInt(height).putInt(frameRateN).putInt(frameRateD)
        b.putFloat(aspect).putInt(flags).putInt(colorSpace)
        return b.array()
    }

    fun audioHeaders(timestamp: Long, payloadLength: Int, sampleRate: Int, samplesPerChannel: Int, channels: Int, activeChannels: Int): ByteArray {
        val b = ByteBuffer.allocate(OmtConstants.HEADER_LENGTH + OmtConstants.EXT_HEADER_AUDIO).order(ByteOrder.LITTLE_ENDIAN)
        b.put(header(OmtFrameType.AUDIO, timestamp, 0, OmtConstants.EXT_HEADER_AUDIO + payloadLength))
        b.putInt(OmtCodec.FPA1).putInt(sampleRate).putInt(samplesPerChannel).putInt(channels).putInt(activeChannels).putInt(0)
        return b.array()
    }

    /** Trama de metadatos: XML en UTF-8 sin terminador (OMTBuffer.FromMetadata). */
    fun metadata(xml: String, timestamp: Long = 0): ByteArray {
        val x = xml.toByteArray(Charsets.UTF_8)
        val h = header(OmtFrameType.METADATA, timestamp, 0, x.size)
        return ByteArray(OmtConstants.HEADER_LENGTH + x.size).also { h.get(it, 0, OmtConstants.HEADER_LENGTH); System.arraycopy(x, 0, it, OmtConstants.HEADER_LENGTH, x.size) }
    }
}

/**
 * Audio FPA1: float de 32 bits, planar, solo los canales con señal (OMTFPA1Codec.Encode).
 * Convierte PCM de 16 bits entrelazado (salida del decodificador AAC) a ese formato.
 */
object Fpa1 {
    class Packed(val data: ByteArray, val length: Int, val activeChannels: Int, val samplesPerChannel: Int)

    fun fromPcm16Interleaved(pcm: ShortArray, samples: Int, channels: Int, out: ByteArray? = null): Packed {
        val spc = samples / channels
        val need = spc * channels * 4
        val dst = if (out != null && out.size >= need) out else ByteArray(need)
        val bb = ByteBuffer.wrap(dst).order(ByteOrder.LITTLE_ENDIAN)
        var active = 0
        var pos = 0
        for (c in 0 until channels) {
            var any = false
            for (i in 0 until spc) if (pcm[i * channels + c].toInt() != 0) { any = true; break }
            if (!any) continue
            active = active or (1 shl c)
            for (i in 0 until spc) { bb.putFloat(pos, pcm[i * channels + c] / 32768f); pos += 4 }
        }
        return Packed(dst, pos, active, spc)
    }
}

/** Nombre completo anunciado «EQUIPO (Fuente)», recortado a 63 caracteres como OMTAddress.LimitNameLength. */
fun omtFullName(machine: String, source: String): String {
    var name = source.trim().ifEmpty { "Android" }
    val m = machine.trim().ifEmpty { "ANDROID" }
    val over = "$m ($name)".length - OmtConstants.MAX_FULLNAME_LENGTH
    if (over > 0 && over < name.length) name = name.substring(0, name.length - over).trim()
    return "$m ($name)"
}
