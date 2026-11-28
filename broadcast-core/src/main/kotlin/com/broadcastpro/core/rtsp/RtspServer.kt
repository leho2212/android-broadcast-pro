package com.broadcastpro.core.rtsp

import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.output.BaseSink
import com.broadcastpro.core.output.SinkState
import com.broadcastpro.core.rtp.AacRtpPacketizer
import com.broadcastpro.core.rtp.H264RtpPacketizer
import com.broadcastpro.core.rtp.RtpPacket
import com.broadcastpro.core.rtp.Rtcp
import com.broadcastpro.core.rtp.SdpBuilder
import com.broadcastpro.core.rtp.usToRtp
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/**
 * Servidor RTSP 1.0 (RFC 2326) integrado. El teléfono actúa como servidor y vMix
 * (o FFmpeg/VLC) se conecta a rtsp://IP:puerto/ruta.
 *
 * Métodos: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER.
 * Transportes: RTP/AVP sobre UDP unicast y RTP/AVP/TCP intercalado (interleaved).
 * Pistas: trackID=0 (H.264) y trackID=1 (AAC, si hay audio).
 *
 * Un único empaquetado RTP alimenta a todos los clientes; a cada cliente se le
 * reescribe el número de secuencia para que empiece en el valor anunciado en RTP-Info,
 * y el vídeo de cada cliente empieza siempre en un fotograma clave.
 */
class RtspServer(
    val port: Int = 8554,
    path: String = "live",
    private val maxClients: Int = 4,
    private val sessionTimeoutSec: Int = 60,
    private val bindAddress: InetAddress? = null,
    private val clockUs: () -> Long = { System.nanoTime() / 1000 },
    private val includeAudio: Boolean = true,
    private val log: (String) -> Unit = {},
) : BaseSink("RTSP") {
    val path: String = path.trim('/')
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val sessions = ConcurrentHashMap<String, Session>()
    private val connections = ConcurrentHashMap.newKeySet<Socket>()

    private val ssrcVideo = Random.nextInt()
    private val ssrcAudio = Random.nextInt()
    private val video = H264RtpPacketizer(96, 1200, ssrcVideo)
    private var audio: AacRtpPacketizer? = null

    // Sockets UDP del servidor: [0]=RTP, [1]=RTCP para cada pista.
    private val udpVideo = arrayOfNulls<DatagramSocket>(2)
    private val udpAudio = arrayOfNulls<DatagramSocket>(2)
    private var lastRtcpNs = 0L
    private var lastReapNs = 0L

    @Volatile private var running = false

    val playingClients: Int get() = sessions.values.count { it.playing }

    override fun onStart() {
        running = true
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(bindAddress, port), 8)
        server = ss
        for (arr in arrayOf(udpVideo, udpAudio)) {
            val (rtp, rtcp) = openUdpPair()
            arr[0] = rtp; arr[1] = rtcp
            startRtcpReceiver(rtcp)
        }
        acceptThread = Thread({ acceptLoop(ss) }, "rtsp-accept").apply { isDaemon = true; start() }
        stats.clients = 0
        setState(SinkState.WAITING_FOR_RECEIVER, "Servidor RTSP en el puerto $port, ruta /$path")
    }

    /** Abre un par de sockets UDP contiguos (RTP par, RTCP impar) cuando es posible. */
    private fun openUdpPair(): Pair<DatagramSocket, DatagramSocket> {
        for (attempt in 0 until 50) {
            val base = 20000 + Random.nextInt(0, 20000) * 2
            try {
                val a = DatagramSocket(InetSocketAddress(bindAddress, base))
                try {
                    val b = DatagramSocket(InetSocketAddress(bindAddress, base + 1))
                    a.sendBufferSize = 1 shl 20
                    return a to b
                } catch (e: SocketException) { a.close() }
            } catch (_: SocketException) {}
        }
        return DatagramSocket() to DatagramSocket()
    }

    override fun onStop() {
        running = false
        try { server?.close() } catch (_: Exception) {}
        for (s in sessions.values) s.close()
        sessions.clear()
        for (c in connections) try { c.close() } catch (_: Exception) {}
        connections.clear()
        for (s in udpVideo + udpAudio) s?.close()
        acceptThread?.join(1000)
    }

    override fun onConfigChanged() {
        videoConfig?.let { video.setParameterSets(it.sps, it.pps) }
        val a = audioConfig
        if (a != null && (audio == null || audio!!.sampleRate != a.sampleRate)) audio = AacRtpPacketizer(97, a.sampleRate, 1200, ssrcAudio)
    }

    override fun describeEndpoint() = "rtsp://<IP>:$port/$path"

    // ------------------------------------------------------------------ envío

    override fun send(frame: EncodedFrame) {
        val targets = sessions.values.filter { it.playing }
        when (frame.kind) {
            MediaKind.VIDEO -> video.packetize(frame.data, frame.ptsUs) { p -> for (s in targets) s.deliver(0, p) }
            MediaKind.AUDIO -> if (includeAudio) audio?.packetize(frame.data, frame.ptsUs) { p -> for (s in targets) s.deliver(1, p) }
        }
        housekeeping()
    }

    override fun onIdle() = housekeeping()

    private fun housekeeping() {
        val now = System.nanoTime()
        if (now - lastRtcpNs >= 1_000_000_000L) {
            lastRtcpNs = now
            val wall = System.currentTimeMillis()
            val us = clockUs()
            for (s in sessions.values) if (s.playing) s.sendSenderReports(wall, us)
        }
        if (now - lastReapNs >= 2_000_000_000L) {
            lastReapNs = now
            val limit = System.currentTimeMillis() - sessionTimeoutSec * 1000L
            for (s in sessions.values) {
                if (!s.tcp && s.lastActivityMs < limit) {
                    log("Sesión ${s.id} caducada (sin actividad en $sessionTimeoutSec s)")
                    removeSession(s)
                }
            }
        }
    }

    private fun updateState() {
        val n = playingClients
        stats.clients = n
        if (n > 0) setState(SinkState.LIVE, "$n cliente(s) RTSP") else setState(SinkState.WAITING_FOR_RECEIVER, "Esperando clientes RTSP")
    }

    private fun removeSession(s: Session) {
        sessions.remove(s.id)
        s.close()
        updateState()
    }

    // ------------------------------------------------------------- RTCP entrante

    private fun startRtcpReceiver(sock: DatagramSocket) {
        Thread({
            val buf = ByteArray(1500)
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    sock.receive(p)
                    val from = p.address
                    // Un informe de receptor (RR) mantiene viva la sesión UDP.
                    for (s in sessions.values) if (s.clientAddress == from) s.lastActivityMs = System.currentTimeMillis()
                } catch (_: Exception) {
                    if (!running) break
                }
            }
        }, "rtsp-rtcp-rx").apply { isDaemon = true; start() }
    }

    // ------------------------------------------------------------ conexiones TCP

    private fun acceptLoop(ss: ServerSocket) {
        while (running) {
            val c = try { ss.accept() } catch (_: Exception) { break }
            if (connections.size >= maxClients * 2) {
                try { c.close() } catch (_: Exception) {}
                continue
            }
            c.tcpNoDelay = true
            connections.add(c)
            Thread({ handleConnection(c) }, "rtsp-client-${c.inetAddress.hostAddress}").apply { isDaemon = true; start() }
        }
    }

    private class Request(val method: String, val uri: String, val headers: Map<String, String>, val body: String) {
        fun header(name: String) = headers[name.lowercase()]
        val cseq get() = header("cseq") ?: "0"
    }

    private fun handleConnection(c: Socket) {
        val input = BufferedInputStream(c.getInputStream())
        val out = c.getOutputStream()
        val owned = HashSet<String>()
        log("Conexión RTSP desde ${c.inetAddress.hostAddress}")
        try {
            while (running) {
                val req = readRequest(input) ?: break
                owned.forEach { sessions[it]?.lastActivityMs = System.currentTimeMillis() }
                val resp = try { handle(req, c, out, owned) } catch (e: Exception) {
                    log("Error procesando ${req.method}: ${e.message}")
                    Response(500, "Internal Server Error")
                }
                writeResponse(out, req.cseq, resp)
                resp.after?.invoke()
            }
        } catch (_: Exception) {
        } finally {
            for (id in owned) sessions[id]?.let { if (it.tcp || it.connection == c) removeSession(it) }
            connections.remove(c)
            try { c.close() } catch (_: Exception) {}
            log("Conexión RTSP cerrada: ${c.inetAddress.hostAddress}")
        }
    }

    /** Lee una petición RTSP, descartando datos intercalados ($) que envíe el cliente (RTCP RR). */
    private fun readRequest(input: InputStream): Request? {
        while (true) {
            input.mark(1)
            val first = input.read()
            if (first < 0) return null
            if (first == '$'.code) {
                input.read() // canal
                val len = (input.read() shl 8) or input.read()
                var skip = len.toLong()
                while (skip > 0) { val n = input.skip(skip); if (n <= 0) return null; skip -= n }
                continue
            }
            input.reset()
            break
        }
        val lines = ArrayList<String>()
        val sb = StringBuilder()
        while (true) {
            val ch = input.read()
            if (ch < 0) return null
            if (ch == '\n'.code) {
                val line = sb.toString().trimEnd('\r')
                sb.setLength(0)
                if (line.isEmpty()) { if (lines.isEmpty()) continue else break }
                lines.add(line)
                if (lines.size > 100) return null
            } else {
                sb.append(ch.toChar())
                if (sb.length > 8192) return null
            }
        }
        val parts = lines[0].split(" ")
        if (parts.size < 3) return null
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (len > 0) String(input.readNBytes(len)) else ""
        return Request(parts[0].uppercase(), parts[1], headers, body)
    }

    private class Response(
        val code: Int,
        val reason: String,
        val headers: List<Pair<String, String>> = emptyList(),
        val body: String? = null,
        val after: (() -> Unit)? = null,
    )

    private fun writeResponse(out: OutputStream, cseq: String, r: Response) {
        val sb = StringBuilder()
        sb.append("RTSP/1.0 ${r.code} ${r.reason}\r\n")
        sb.append("CSeq: $cseq\r\n")
        sb.append("Server: AndroidBroadcastPro/1.0\r\n")
        for ((k, v) in r.headers) sb.append("$k: $v\r\n")
        val body = r.body?.toByteArray(Charsets.UTF_8)
        if (body != null) sb.append("Content-Length: ${body.size}\r\n")
        sb.append("\r\n")
        synchronized(out) {
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
            if (body != null) out.write(body)
            out.flush()
        }
    }

    /** Extrae la ruta de un URI rtsp://host:puerto/ruta. */
    private fun uriPath(uri: String): String {
        if (uri == "*") return ""
        val noScheme = uri.substringAfter("://", uri)
        val p = if (uri.contains("://")) noScheme.substringAfter('/', "") else uri.trimStart('/')
        return p.substringBefore('?').trim('/')
    }

    private fun pathMatches(p: String) = p == path || p.startsWith("$path/")

    private fun handle(req: Request, c: Socket, out: OutputStream, owned: MutableSet<String>): Response {
        val p = uriPath(req.uri)
        if (req.method != "OPTIONS" && req.method != "GET_PARAMETER" && req.method != "SET_PARAMETER" && !pathMatches(p)) {
            return Response(404, "Not Found")
        }
        return when (req.method) {
            "OPTIONS" -> Response(200, "OK", listOf("Public" to "OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, TEARDOWN, GET_PARAMETER, SET_PARAMETER"))
            "DESCRIBE" -> describe(req, c)
            "SETUP" -> setup(req, c, out, owned, p)
            "PLAY" -> play(req, owned)
            "PAUSE" -> {
                val s = sessionOf(req) ?: return Response(454, "Session Not Found")
                s.playing = false; updateState()
                Response(200, "OK", listOf("Session" to s.id))
            }
            "TEARDOWN" -> {
                val s = sessionOf(req)
                if (s != null) { owned.remove(s.id); removeSession(s) }
                Response(200, "OK")
            }
            "GET_PARAMETER", "SET_PARAMETER" -> {
                sessionOf(req)?.lastActivityMs = System.currentTimeMillis()
                Response(200, "OK", sessionOf(req)?.let { listOf("Session" to it.id) } ?: emptyList())
            }
            else -> Response(501, "Not Implemented")
        }
    }

    private fun sessionOf(req: Request): Session? = req.header("session")?.substringBefore(';')?.trim()?.let { sessions[it] }

    private fun describe(req: Request, c: Socket): Response {
        // Si el codificador aún arranca, se espera brevemente a tener SPS/PPS.
        val deadline = System.currentTimeMillis() + 5000
        while (videoConfig == null && System.currentTimeMillis() < deadline) Thread.sleep(50)
        val v = videoConfig ?: return Response(503, "Service Unavailable")
        val a = if (includeAudio) audioConfig else null
        val host = c.localAddress.hostAddress
        val base = "rtsp://$host:$port/$path/"
        val sdp = SdpBuilder.build(
            sessionName = "Android Broadcast Pro",
            originAddress = host,
            connectionAddress = "0.0.0.0",
            video = v, videoMedia = SdpBuilder.Media(0, 96, "trackID=0"),
            audio = a, audioMedia = a?.let { SdpBuilder.Media(0, 97, "trackID=1") },
            sessionControl = "*",
        )
        return Response(200, "OK", listOf("Content-Base" to base, "Content-Type" to "application/sdp"), sdp)
    }

    private fun setup(req: Request, c: Socket, out: OutputStream, owned: MutableSet<String>, p: String): Response {
        val track = Regex("trackID=(\\d+)").find(p)?.groupValues?.get(1)?.toInt() ?: 0
        if (track !in 0..1 || (track == 1 && (audioConfig == null || !includeAudio))) return Response(404, "Not Found")
        val transport = req.header("transport") ?: return Response(461, "Unsupported Transport")
        var session = sessionOf(req)
        if (session == null) {
            if (sessions.size >= maxClients) return Response(453, "Not Enough Bandwidth")
            if (req.header("session") != null) return Response(454, "Session Not Found")
        }
        val tcp = transport.contains("RTP/AVP/TCP", ignoreCase = true)
        if (session == null) {
            session = Session(newSessionId(), c, out, tcp)
            sessions[session.id] = session
            owned.add(session.id)
        }
        val t = session.tracks[track]
        val replyTransport: String
        if (tcp) {
            val m = Regex("interleaved=(\\d+)(?:-(\\d+))?").find(transport)
            val ch = m?.groupValues?.get(1)?.toInt() ?: (track * 2)
            t.rtpChannel = ch; t.rtcpChannel = ch + 1
            session.startTcpWriter()
            replyTransport = "RTP/AVP/TCP;unicast;interleaved=$ch-${ch + 1};ssrc=%08X".format(if (track == 0) ssrcVideo else ssrcAudio)
        } else {
            val m = Regex("client_port=(\\d+)(?:-(\\d+))?").find(transport) ?: return Response(461, "Unsupported Transport")
            t.clientRtpPort = m.groupValues[1].toInt()
            t.clientRtcpPort = m.groupValues[2].takeIf { it.isNotEmpty() }?.toInt() ?: (t.clientRtpPort + 1)
            val socks = if (track == 0) udpVideo else udpAudio
            replyTransport = "RTP/AVP;unicast;client_port=${t.clientRtpPort}-${t.clientRtcpPort};server_port=${socks[0]!!.localPort}-${socks[1]!!.localPort};ssrc=%08X"
                .format(if (track == 0) ssrcVideo else ssrcAudio)
        }
        t.configured = true
        return Response(200, "OK", listOf("Transport" to replyTransport, "Session" to "${session.id};timeout=$sessionTimeoutSec"))
    }

    private fun play(req: Request, owned: MutableSet<String>): Response {
        val s = sessionOf(req) ?: return Response(454, "Session Not Found")
        val info = s.tracks.withIndex().filter { it.value.configured }.joinToString(",") { (i, t) ->
            "url=rtsp://${s.connection.localAddress.hostAddress}:$port/$path/trackID=$i;seq=${t.initialSeq}"
        }
        return Response(200, "OK", listOf("Session" to s.id, "Range" to "npt=0.000-", "RTP-Info" to info), after = {
            s.playing = true
            updateState()
            listener?.requestKeyFrame()
            log("Cliente ${s.clientAddress.hostAddress} reproduciendo (${if (s.tcp) "TCP" else "UDP"})")
        })
    }

    private fun newSessionId(): String {
        while (true) {
            val id = "%08X".format(Random.nextInt()).trimStart('-')
            if (!sessions.containsKey(id)) return id
        }
    }

    // ----------------------------------------------------------------- sesión

    private class TrackState {
        var configured = false
        var clientRtpPort = 0
        var clientRtcpPort = 0
        var rtpChannel = 0
        var rtcpChannel = 1
        val initialSeq = Random.nextInt(0, 65536)
        var firstSourceSeq = -1
        var started = false
        var packets = 0L
        var octets = 0L
    }

    private inner class Session(val id: String, val connection: Socket, val out: OutputStream, val tcp: Boolean) {
        val clientAddress: InetAddress = connection.inetAddress
        val tracks = arrayOf(TrackState(), TrackState())
        @Volatile var playing = false
        @Volatile var lastActivityMs = System.currentTimeMillis()
        private var tcpQueue: ArrayBlockingQueue<ByteArray>? = null
        private var tcpWriter: Thread? = null
        @Volatile private var closed = false

        fun startTcpWriter() {
            if (tcpWriter != null) return
            val q = ArrayBlockingQueue<ByteArray>(4096)
            tcpQueue = q
            tcpWriter = Thread({
                try {
                    while (!closed) {
                        val b = q.poll(500, TimeUnit.MILLISECONDS) ?: continue
                        synchronized(out) { out.write(b); if (q.isEmpty()) out.flush() }
                    }
                } catch (_: Exception) {
                    closed = true
                    try { connection.close() } catch (_: Exception) {}
                }
            }, "rtsp-tcp-$id").apply { isDaemon = true; start() }
        }

        /** Entrega un paquete RTP compartido a este cliente (track 0 = vídeo, 1 = audio). */
        fun deliver(track: Int, p: RtpPacket) {
            val t = tracks[track]
            if (!t.configured || closed) return
            if (!t.started) {
                if (track == 0 && !p.isVideoKeyStart) return // el vídeo empieza en un IDR
                if (track == 1 && !tracks[0].started && tracks[0].configured) return // audio tras el primer IDR
                t.started = true
                t.firstSourceSeq = p.sequence
            }
            val data = p.data.copyOf(p.length)
            val seq = (p.sequence - t.firstSourceSeq + t.initialSeq) and 0xFFFF
            data[2] = (seq ushr 8).toByte(); data[3] = seq.toByte()
            t.packets++; t.octets += (p.length - 12)
            try {
                if (tcp) {
                    val framed = ByteArray(4 + data.size)
                    framed[0] = '$'.code.toByte(); framed[1] = t.rtpChannel.toByte()
                    framed[2] = (data.size ushr 8).toByte(); framed[3] = data.size.toByte()
                    System.arraycopy(data, 0, framed, 4, data.size)
                    if (!tcpQueue!!.offer(framed)) {
                        // Cliente lento: se descarta y se reanuda en el siguiente IDR.
                        stats.framesDropped.incrementAndGet()
                        tracks[0].started = false
                        tracks[1].started = false
                        return
                    }
                } else {
                    val s = if (track == 0) udpVideo[0]!! else udpAudio[0]!!
                    s.send(DatagramPacket(data, data.size, InetSocketAddress(clientAddress, t.clientRtpPort)))
                }
                stats.onPacket(data.size)
            } catch (e: Exception) {
                stats.sendErrors.incrementAndGet()
            }
        }

        fun sendSenderReports(wallMs: Long, nowUs: Long) {
            for ((i, t) in tracks.withIndex()) {
                if (!t.configured || !t.started) continue
                val clock = if (i == 0) 90_000 else (audio?.clockRate ?: continue)
                val sr = Rtcp.senderReport(if (i == 0) ssrcVideo else ssrcAudio, wallMs, usToRtp(nowUs, clock), t.packets, t.octets)
                try {
                    if (tcp) {
                        val framed = ByteArray(4 + sr.size)
                        framed[0] = '$'.code.toByte(); framed[1] = t.rtcpChannel.toByte()
                        framed[2] = (sr.size ushr 8).toByte(); framed[3] = sr.size.toByte()
                        System.arraycopy(sr, 0, framed, 4, sr.size)
                        tcpQueue?.offer(framed)
                    } else {
                        val s = if (i == 0) udpVideo[1]!! else udpAudio[1]!!
                        s.send(DatagramPacket(sr, sr.size, InetSocketAddress(clientAddress, t.clientRtcpPort)))
                    }
                } catch (_: Exception) {}
            }
        }

        fun close() {
            closed = true
            playing = false
            tcpWriter?.interrupt()
            if (tcp) try { connection.close() } catch (_: Exception) {}
        }
    }
}
