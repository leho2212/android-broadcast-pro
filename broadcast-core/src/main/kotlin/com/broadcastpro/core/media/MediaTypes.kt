package com.broadcastpro.core.media

/** Tipo de flujo elemental. */
enum class MediaKind { VIDEO, AUDIO }

/**
 * Unidad de acceso codificada, independiente del protocolo de salida.
 *
 * - VIDEO: unidad de acceso H.264 en formato Annex B (con códigos de inicio 00 00 00 01).
 * - AUDIO: trama AAC cruda (raw access unit, sin cabecera ADTS).
 *
 * [ptsUs] está siempre en el reloj común del motor (microsegundos, monotónico),
 * de modo que audio y vídeo comparten la misma base de tiempo.
 */
class EncodedFrame(
    val kind: MediaKind,
    val data: ByteArray,
    val ptsUs: Long,
    val isKeyFrame: Boolean,
) {
    val size: Int get() = data.size
}

/** Parámetros del flujo de vídeo H.264 necesarios para SDP, RTSP y MPEG-TS. */
class VideoConfig(
    val width: Int,
    val height: Int,
    val fps: Int,
    /** SPS sin código de inicio. */
    val sps: ByteArray,
    /** PPS sin código de inicio. */
    val pps: ByteArray,
    val bitrate: Int = 0,
) {
    override fun toString() = "VideoConfig(${width}x$height@$fps, sps=${sps.size}B, pps=${pps.size}B)"
}

/** Parámetros del flujo de audio AAC-LC. */
class AudioConfig(
    val sampleRate: Int,
    val channels: Int,
    /** AudioSpecificConfig (ISO 14496-3), normalmente 2 bytes. */
    val audioSpecificConfig: ByteArray,
    val bitrate: Int = 0,
) {
    override fun toString() = "AudioConfig(${sampleRate}Hz, ${channels}ch)"
}
