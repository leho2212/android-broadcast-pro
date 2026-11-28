package com.broadcastpro.core.rtp

import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.output.BaseSink
import com.broadcastpro.core.output.SinkState
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Salida RTP/UDP directa (RFC 3550 + RFC 6184 + RFC 3640). No es RTSP ni MPEG-TS:
 * se envían flujos RTP elementales y el receptor necesita el archivo SDP generado.
 *
 * Puertos (convención RFC 3550): vídeo RTP = [videoPort], RTCP = videoPort+1;
 * audio RTP = videoPort+2, RTCP = videoPort+3.
 */
class RtpUdpOutput(
    private val destination: String,
    val videoPort: Int,
    val videoPayloadType: Int = 96,
    val audioPayloadType: Int = 97,
    private val mtuPayload: Int = 1200,
    private val ttl: Int = 16,
    /** Fábrica de sockets: en Android permite enlazar el socket a una red concreta (Wi-Fi/Ethernet). */
    private val socketFactory: () -> DatagramSocket = { DatagramSocket() },
    private val clockUs: () -> Long = { System.nanoTime() / 1000 },
    private val includeAudio: Boolean = true,
) : BaseSink("RTP") {
    init {
        require(videoPort in 1024..65532 && videoPort % 2 == 0) { "El puerto RTP de vídeo debe ser par y estar entre 1024 y 65532" }
    }

    val audioPort get() = videoPort + 2
    private lateinit var socket: DatagramSocket
    private lateinit var addr: InetAddress
    private val video = H264RtpPacketizer(videoPayloadType, mtuPayload)
    private var audio: AacRtpPacketizer? = null
    private var lastRtcpNs = 0L

    override fun onStart() {
        addr = InetAddress.getByName(destination)
        socket = socketFactory()
        if (addr.isMulticastAddress) {
            try { (socket as? java.net.MulticastSocket)?.timeToLive = ttl } catch (_: Exception) {}
        }
        socket.sendBufferSize = 1 shl 20
        setState(SinkState.LIVE, "RTP → $destination:$videoPort")
    }

    override fun onStop() { if (::socket.isInitialized) socket.close() }

    override fun onConfigChanged() {
        videoConfig?.let { video.setParameterSets(it.sps, it.pps) }
        val a = audioConfig
        if (a != null && (audio == null || audio!!.sampleRate != a.sampleRate)) {
            audio = AacRtpPacketizer(audioPayloadType, a.sampleRate, mtuPayload)
        }
    }

    /** SDP que el receptor (vMix, FFmpeg, VLC) debe abrir. */
    fun buildSdp(sourceAddress: String): String? {
        val v = videoConfig ?: return null
        val a = if (includeAudio) audioConfig else null
        return SdpBuilder.build(
            sessionName = "Android Broadcast Pro RTP",
            originAddress = sourceAddress,
            connectionAddress = destination,
            video = v, videoMedia = SdpBuilder.Media(videoPort, videoPayloadType),
            audio = a, audioMedia = a?.let { SdpBuilder.Media(audioPort, audioPayloadType) },
        )
    }

    override fun send(frame: EncodedFrame) {
        when (frame.kind) {
            MediaKind.VIDEO -> video.packetize(frame.data, frame.ptsUs) { p -> sendPacket(p.data, p.length, videoPort) }
            MediaKind.AUDIO -> if (includeAudio) audio?.packetize(frame.data, frame.ptsUs) { p -> sendPacket(p.data, p.length, audioPort) }
        }
        maybeSendRtcp()
        if (state != SinkState.LIVE) setState(SinkState.LIVE, null)
    }

    override fun onIdle() = maybeSendRtcp()

    private fun sendPacket(data: ByteArray, len: Int, port: Int) {
        socket.send(DatagramPacket(data, len, InetSocketAddress(addr, port)))
        stats.onPacket(len)
    }

    private fun maybeSendRtcp() {
        val now = System.nanoTime()
        if (now - lastRtcpNs < 1_000_000_000L) return
        lastRtcpNs = now
        val wall = System.currentTimeMillis()
        val nowUs = clockUs()
        val vh = video.header
        if (vh.packetCount > 0) {
            val sr = Rtcp.senderReport(vh.ssrc, wall, usToRtp(nowUs, 90_000), vh.packetCount, vh.octetCount)
            socket.send(DatagramPacket(sr, sr.size, InetSocketAddress(addr, videoPort + 1)))
        }
        val a = audio
        if (a != null && a.header.packetCount > 0) {
            val sr = Rtcp.senderReport(a.header.ssrc, wall, usToRtp(nowUs, a.clockRate), a.header.packetCount, a.header.octetCount)
            socket.send(DatagramPacket(sr, sr.size, InetSocketAddress(addr, audioPort + 1)))
        }
    }

    override fun describeEndpoint() = "rtp://$destination:$videoPort (vídeo PT $videoPayloadType)" +
        if (includeAudio) " + audio :$audioPort (PT $audioPayloadType)" else ""
}
