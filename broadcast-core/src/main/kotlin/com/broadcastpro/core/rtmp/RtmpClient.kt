package com.broadcastpro.core.rtmp

import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.VideoConfig
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** Destino RTMP/RTMPS: URL del servidor (p. ej. `rtmps://live-api-s.facebook.com:443/rtmp/`) y clave de transmisión. */
data class RtmpTarget(val serverUrl: String, val streamKey: String) {
    val uri: URI = URI(serverUrl.trim().trimEnd('/'))
    val secure: Boolean get() = uri.scheme.equals("rtmps", ignoreCase = true)
    val host: String get() = uri.host ?: throw IllegalArgumentException("URL RTMP sin servidor: $serverUrl")
    val port: Int get() = if (uri.port > 0) uri.port else if (secure) 443 else 1935
    /** Aplicación RTMP: la ruta de la URL (p. ej. `live2` en YouTube, `rtmp` en Facebook). */
    val app: String get() = uri.rawPath.trim('/').ifEmpty { throw IllegalArgumentException("La URL RTMP no incluye la aplicación (ruta): $serverUrl") }
    val tcUrl: String get() = "${uri.scheme}://$host${if (uri.port > 0) ":${uri.port}" else ""}/$app"

    /** URL sin la clave, apta para mostrar y para registros. */
    val safeDescription: String get() = "${uri.scheme}://$host:$port/$app"

    companion object {
        fun validate(url: String, key: String): String? {
            val u = try { URI(url.trim()) } catch (_: Exception) { return "URL no válida." }
            if (u.scheme?.lowercase() !in setOf("rtmp", "rtmps")) return "La URL debe empezar por rtmp:// o rtmps://"
            if (u.host.isNullOrBlank()) return "La URL no incluye el servidor."
            if (u.rawPath.isNullOrBlank() || u.rawPath.trim('/').isEmpty()) return "La URL no incluye la aplicación (p. ej. /live2)."
            if (key.isBlank()) return "Falta la clave de transmisión."
            return null
        }
    }
}

/**
 * Cliente RTMP de publicación (Adobe RTMP 1.0) con vídeo H.264 y audio AAC en formato FLV, sobre TCP o TLS (RTMPS).
 * Secuencia: handshake simple → connect → releaseStream/FCPublish → createStream → publish → @setDataFrame onMetaData →
 * cabeceras AVC/AAC → fotogramas. No es seguro entre hilos: lo usa un único hilo de envío.
 */
class RtmpClient(
    private val target: RtmpTarget,
    private val socketFactory: (() -> Socket)? = null,
    private val connectTimeoutMs: Int = 8000,
    /** Fábrica TLS para RTMPS; por defecto la del sistema (valida el certificado del servidor). */
    private val sslFactory: SSLSocketFactory? = null,
) {
    private lateinit var socket: Socket
    private lateinit var input: DataInputStream
    private lateinit var output: BufferedOutputStream
    private var outChunkSize = 128
    private var inChunkSize = 128
    private var streamId = 0
    private var txId = 0
    private var bytesIn = 0L
    private var lastAck = 0L
    private var windowAck = 2_500_000L
    private val inState = HashMap<Int, ChunkIn>()
    var bytesSent = 0L; private set

    private class ChunkIn(var ts: Long = 0, var len: Int = 0, var type: Int = 0, var sid: Int = 0, var delta: Long = 0,
                          var buf: ByteArrayOutputStream? = null)

    /** Conecta y deja el flujo listo para publicar. Lanza IOException con un mensaje legible si el servidor rechaza. */
    fun connect(video: VideoConfig, audio: AudioConfig?) {
        val s = socketFactory?.invoke() ?: Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(target.host, target.port), connectTimeoutMs)
        socket = if (target.secure) {
            (sslFactory ?: SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(s, target.host, target.port, true).also {
                (it as SSLSocket).startHandshake()
            }
        } else s
        socket.soTimeout = 10_000
        input = DataInputStream(BufferedInputStream(socket.getInputStream(), 64 * 1024))
        output = BufferedOutputStream(socket.getOutputStream(), 64 * 1024)
        handshake()

        setChunkSize(4096)
        command(3, 0, "connect", ++txId, linkedMapOf(
            "app" to target.app, "type" to "nonprivate", "flashVer" to "FMLE/3.0 (compatible; AndroidBroadcastPro)",
            "tcUrl" to target.tcUrl, "swfUrl" to target.tcUrl,
        ))
        val connectTx = txId
        waitFor { name, args -> if (name == "_result" && args.firstOrNull() == connectTx.toDouble()) true
            else if (name == "_error" && args.firstOrNull() == connectTx.toDouble()) throw IOException("El servidor rechazó connect: ${describe(args)}") else false }

        command(3, 0, "releaseStream", ++txId, null, target.streamKey)
        command(3, 0, "FCPublish", ++txId, null, target.streamKey)
        command(3, 0, "createStream", ++txId, null)
        val csTx = txId
        waitFor { name, args ->
            if (name == "_result" && args.firstOrNull() == csTx.toDouble()) { streamId = (args.getOrNull(2) as? Double)?.toInt() ?: 1; true }
            else if (name == "_error" && args.firstOrNull() == csTx.toDouble()) throw IOException("createStream rechazado: ${describe(args)}") else false
        }
        command(4, streamId, "publish", ++txId, null, target.streamKey, "live")
        waitFor { name, args ->
            if (name != "onStatus") return@waitFor false
            val info = args.getOrNull(2) as? Map<*, *>
            val code = info?.get("code")?.toString() ?: ""
            when {
                code == "NetStream.Publish.Start" -> true
                code.contains("Publish") && (code.contains("BadName") || code.contains("Failed") || code.contains("Rejected")) ||
                    info?.get("level") == "error" -> throw IOException("Publicación rechazada ($code): ${info?.get("description") ?: ""}. Revise la clave de transmisión.")
                else -> false
            }
        }
        socket.soTimeout = 0

        // Metadatos y cabeceras de códec.
        val meta = linkedMapOf<String, Any?>(
            "width" to video.width.toDouble(), "height" to video.height.toDouble(), "framerate" to video.fps.toDouble(),
            "videocodecid" to 7.0, "videodatarate" to video.bitrate / 1000.0, "encoder" to "Android Broadcast Pro",
        )
        if (audio != null) meta.putAll(linkedMapOf("audiocodecid" to 10.0, "audiosamplerate" to audio.sampleRate.toDouble(),
            "audiosamplesize" to 16.0, "stereo" to (audio.channels == 2), "audiodatarate" to audio.bitrate / 1000.0))
        writeMessage(4, 0x12, streamId, 0, Amf0.encode("@setDataFrame", "onMetaData", Amf0.EcmaArray(meta)))
        writeMessage(6, 0x09, streamId, 0, Flv.avcSequenceHeader(video.sps, video.pps))
        if (audio != null) writeMessage(4, 0x08, streamId, 0, Flv.aacSequenceHeader(audio.audioSpecificConfig, audio.sampleRate, audio.channels))
        output.flush()
    }

    fun sendVideo(annexB: ByteArray, tsMs: Long, keyFrame: Boolean) {
        writeMessage(6, 0x09, streamId, tsMs, Flv.avcNalu(annexB, keyFrame))
        output.flush()
        serviceInput()
    }

    fun sendAudio(raw: ByteArray, tsMs: Long, cfg: AudioConfig) {
        writeMessage(4, 0x08, streamId, tsMs, Flv.aacRaw(raw, cfg.sampleRate, cfg.channels))
        output.flush()
    }

    fun close() {
        try {
            if (streamId != 0) {
                command(3, 0, "FCUnpublish", ++txId, null, target.streamKey)
                command(3, 0, "deleteStream", ++txId, null, streamId.toDouble())
                output.flush()
            }
        } catch (_: Exception) {}
        try { socket.close() } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ handshake

    private fun handshake() {
        val c1 = ByteArray(1536).also { java.util.Random().nextBytes(it); for (i in 0 until 8) it[i] = 0 }
        output.write(3); output.write(c1); output.flush()
        val s0 = input.readUnsignedByte()
        if (s0 != 3) throw IOException("Versión RTMP inesperada del servidor ($s0)")
        val s1 = ByteArray(1536); input.readFully(s1)
        output.write(s1); output.flush() // C2 = eco de S1
        val s2 = ByteArray(1536); input.readFully(s2)
        bytesIn += 1 + 1536 * 2
    }

    // ------------------------------------------------------------------ escritura

    private fun setChunkSize(n: Int) {
        writeMessage(2, 0x01, 0, 0, byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        outChunkSize = n
    }

    private fun command(csid: Int, sid: Int, name: String, tx: Int, obj: Map<String, Any?>?, vararg extra: Any?) {
        writeMessage(csid, 0x14, sid, 0, Amf0.encode(name, tx.toDouble(), obj, *extra))
        output.flush()
    }

    /** Escribe un mensaje: primer fragmento con cabecera tipo 0 y el resto tipo 3. */
    private fun writeMessage(csid: Int, type: Int, sid: Int, tsMs: Long, payload: ByteArray) {
        val ts = tsMs and 0xFFFFFFFFL
        val ext = ts >= 0xFFFFFF
        val h = ByteArrayOutputStream(18)
        h.write(csid and 0x3F)
        val t24 = if (ext) 0xFFFFFF else ts.toInt()
        h.write(t24 ushr 16); h.write(t24 ushr 8); h.write(t24)
        h.write(payload.size ushr 16); h.write(payload.size ushr 8); h.write(payload.size)
        h.write(type)
        h.write(sid); h.write(sid ushr 8); h.write(sid ushr 16); h.write(sid ushr 24) // little endian
        if (ext) writeInt(h, ts.toInt())
        output.write(h.toByteArray())
        var off = 0
        while (off < payload.size) {
            if (off > 0) {
                output.write(0xC0 or (csid and 0x3F))
                if (ext) { val e = ByteArrayOutputStream(4); writeInt(e, ts.toInt()); output.write(e.toByteArray()) }
            }
            val n = minOf(outChunkSize, payload.size - off)
            output.write(payload, off, n)
            off += n
        }
        bytesSent += payload.size + h.size()
    }

    private fun writeInt(o: ByteArrayOutputStream, v: Int) { o.write(v ushr 24); o.write(v ushr 16); o.write(v ushr 8); o.write(v) }

    // ------------------------------------------------------------------ lectura

    /** Lee mensajes hasta que [match] devuelva true para un comando AMF0. */
    private fun waitFor(match: (String, List<Any?>) -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < deadline) {
            val (type, payload) = readMessage() ?: continue
            if (type == 0x14) {
                val v = Amf0.decode(payload)
                val name = v.firstOrNull() as? String ?: continue
                if (match(name, v.drop(1))) return
            }
        }
        throw IOException("El servidor RTMP no respondió a tiempo")
    }

    /** Atiende mensajes de control pendientes sin bloquear (acuses, ping, cambios de tamaño de fragmento). */
    private fun serviceInput() {
        try {
            while (input.available() > 0) {
                val (type, payload) = readMessage() ?: continue
                if (type == 0x14) {
                    val v = Amf0.decode(payload)
                    val info = v.getOrNull(3) as? Map<*, *>
                    if (v.firstOrNull() == "onStatus" && info?.get("level") == "error")
                        throw IOException("El servidor cerró la publicación: ${info["code"]} ${info["description"] ?: ""}")
                }
            }
        } catch (e: IOException) { throw e }
    }

    private fun readMessage(): Pair<Int, ByteArray>? {
        val b0 = input.readUnsignedByte(); bytesIn++
        val fmt = b0 ushr 6
        var csid = b0 and 0x3F
        if (csid == 0) { csid = 64 + input.readUnsignedByte(); bytesIn++ }
        else if (csid == 1) { csid = 64 + input.readUnsignedByte() + input.readUnsignedByte() * 256; bytesIn += 2 }
        val st = inState.getOrPut(csid) { ChunkIn() }
        var tsField = 0L
        if (fmt <= 2) { tsField = read24().toLong() }
        if (fmt <= 1) { st.len = read24(); st.type = input.readUnsignedByte(); bytesIn++ }
        if (fmt == 0) { st.sid = Integer.reverseBytes(input.readInt()); bytesIn += 4 }
        if (fmt <= 2 && tsField == 0xFFFFFFL) { tsField = input.readInt().toLong() and 0xFFFFFFFFL; bytesIn += 4 }
        when (fmt) { 0 -> st.ts = tsField; 1, 2 -> { st.delta = tsField; st.ts += tsField } }
        val buf = st.buf ?: ByteArrayOutputStream(st.len).also { st.buf = it }
        val n = minOf(inChunkSize, st.len - buf.size())
        val chunk = ByteArray(n); input.readFully(chunk); bytesIn += n
        buf.write(chunk)
        maybeAck()
        if (buf.size() < st.len) return null
        st.buf = null
        val payload = buf.toByteArray()
        when (st.type) {
            0x01 -> inChunkSize = ((payload[0].toInt() and 0x7F) shl 24) or ((payload[1].toInt() and 0xFF) shl 16) or
                ((payload[2].toInt() and 0xFF) shl 8) or (payload[3].toInt() and 0xFF)
            0x05 -> windowAck = (((payload[0].toLong() and 0xFF) shl 24) or ((payload[1].toLong() and 0xFF) shl 16) or
                ((payload[2].toLong() and 0xFF) shl 8) or (payload[3].toLong() and 0xFF))
            0x04 -> if (payload.size >= 6 && payload[1].toInt() == 6) { // ping → pong
                writeMessage(2, 0x04, 0, 0, byteArrayOf(0, 7) + payload.copyOfRange(2, 6)); output.flush()
            }
        }
        return st.type to payload
    }

    private fun maybeAck() {
        if (bytesIn - lastAck >= windowAck / 2) {
            lastAck = bytesIn
            val v = bytesIn.toInt()
            writeMessage(2, 0x03, 0, 0, byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte()))
            output.flush()
        }
    }

    private fun read24(): Int { val a = input.readUnsignedByte(); val b = input.readUnsignedByte(); val c = input.readUnsignedByte(); bytesIn += 3; return (a shl 16) or (b shl 8) or c }

    private fun describe(args: List<Any?>): String = (args.getOrNull(2) as? Map<*, *>)?.let { "${it["code"]} ${it["description"] ?: ""}" } ?: args.toString()
}

/** Etiquetas FLV de vídeo y audio (cuerpo de los mensajes RTMP tipo 9 y 8). */
object Flv {
    fun avcSequenceHeader(sps: ByteArray, pps: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        o.write(0x17); o.write(0); o.write(0); o.write(0); o.write(0)
        // AVCDecoderConfigurationRecord (ISO 14496-15)
        o.write(1); o.write(sps[1].toInt()); o.write(sps[2].toInt()); o.write(sps[3].toInt())
        o.write(0xFF) // 4 bytes de longitud de NAL
        o.write(0xE1); o.write(sps.size ushr 8); o.write(sps.size and 0xFF); o.write(sps)
        o.write(1); o.write(pps.size ushr 8); o.write(pps.size and 0xFF); o.write(pps)
        return o.toByteArray()
    }

    /** Unidad de acceso Annex B → AVCC (longitud de 4 bytes); se omiten AUD, SPS y PPS (ya van en la cabecera). */
    fun avcNalu(annexB: ByteArray, keyFrame: Boolean): ByteArray {
        val o = ByteArrayOutputStream(annexB.size + 16)
        o.write(if (keyFrame) 0x17 else 0x27); o.write(1); o.write(0); o.write(0); o.write(0)
        for (n in H264.splitAnnexB(annexB)) {
            val t = H264.nalType(n)
            if (t == H264.NAL_AUD || t == H264.NAL_SPS || t == H264.NAL_PPS) continue
            o.write(n.size ushr 24); o.write(n.size ushr 16); o.write(n.size ushr 8); o.write(n.size); o.write(n)
        }
        return o.toByteArray()
    }

    private fun aacFlags(sampleRate: Int, channels: Int): Int {
        // AAC: codec 10, «44 kHz» (para AAC el valor real lo da AudioSpecificConfig), 16 bits, estéreo/mono.
        return 0xA0 or (3 shl 2) or (1 shl 1) or (if (channels >= 2) 1 else 0)
    }

    fun aacSequenceHeader(asc: ByteArray, sampleRate: Int, channels: Int) = byteArrayOf(aacFlags(sampleRate, channels).toByte(), 0) + asc
    fun aacRaw(raw: ByteArray, sampleRate: Int, channels: Int) = byteArrayOf(aacFlags(sampleRate, channels).toByte(), 1) + raw
}
