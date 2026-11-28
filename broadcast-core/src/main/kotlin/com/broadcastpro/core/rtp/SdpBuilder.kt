package com.broadcastpro.core.rtp

import com.broadcastpro.core.aac.Aac
import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.VideoConfig

/**
 * Generador de descripciones SDP (RFC 4566) para:
 * - RTP directo (el receptor abre el archivo .sdp, p. ej. vMix o FFmpeg/VLC).
 * - Respuesta DESCRIBE del servidor RTSP (con atributos a=control).
 */
object SdpBuilder {
    data class Media(
        val port: Int,
        val payloadType: Int,
        val control: String? = null,
    )

    fun build(
        sessionName: String,
        originAddress: String,
        connectionAddress: String,
        video: VideoConfig?,
        videoMedia: Media?,
        audio: AudioConfig?,
        audioMedia: Media?,
        sessionControl: String? = null,
    ): String {
        val sb = StringBuilder()
        val sessId = System.currentTimeMillis() / 1000
        sb.append("v=0\r\n")
        sb.append("o=- $sessId 1 IN IP4 $originAddress\r\n")
        sb.append("s=").append(sessionName).append("\r\n")
        sb.append("c=IN IP4 ").append(connectionAddress).append("\r\n")
        sb.append("t=0 0\r\n")
        sb.append("a=tool:AndroidBroadcastPro\r\n")
        if (sessionControl != null) sb.append("a=control:").append(sessionControl).append("\r\n")
        if (video != null && videoMedia != null) {
            val pt = videoMedia.payloadType
            sb.append("m=video ${videoMedia.port} RTP/AVP $pt\r\n")
            sb.append("a=rtpmap:$pt H264/90000\r\n")
            sb.append("a=fmtp:$pt packetization-mode=1;profile-level-id=${H264.profileLevelId(video.sps)};sprop-parameter-sets=${H264.spropParameterSets(video.sps, video.pps)}\r\n")
            sb.append("a=framerate:${video.fps}\r\n")
            sb.append("a=framesize:$pt ${video.width}-${video.height}\r\n")
            if (videoMedia.control != null) sb.append("a=control:${videoMedia.control}\r\n")
        }
        if (audio != null && audioMedia != null) {
            val pt = audioMedia.payloadType
            sb.append("m=audio ${audioMedia.port} RTP/AVP $pt\r\n")
            sb.append("a=rtpmap:$pt mpeg4-generic/${audio.sampleRate}/${audio.channels}\r\n")
            sb.append("a=fmtp:$pt streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=${Aac.toHex(audio.audioSpecificConfig)}\r\n")
            if (audioMedia.control != null) sb.append("a=control:${audioMedia.control}\r\n")
        }
        return sb.toString()
    }
}
