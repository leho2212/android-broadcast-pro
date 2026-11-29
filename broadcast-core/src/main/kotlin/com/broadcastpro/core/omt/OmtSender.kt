package com.broadcastpro.core.omt

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Emisor OMT (equivalente a OMTSend de libomtnet).
 *
 * - Escucha por TCP en el primer puerto libre entre 6400 y 6600.
 * - Cada receptor abre una o varias conexiones (vídeo + metadatos, audio) y se suscribe con mensajes XML.
 * - Cada conexión tiene su propia cola y su hilo de escritura: una conexión lenta descarta sus tramas
 *   (como OMTChannel cuando no quedan búferes libres) sin frenar a las demás ni al codificador.
 * - Atiende los mensajes de tally, vista previa (solo la parte de previsualización del VMX) y calidad sugerida.
 *
 * El anuncio en la red (DNS-SD `_omt._tcp`) lo hace la plataforma (en Android, NsdManager) con el puerto de [port].
 */
class OmtSender(
    private val portStart: Int = OmtConstants.PORT_START,
    private val portEnd: Int = OmtConstants.PORT_END,
    private val videoQueue: Int = 3,
    private val audioQueue: Int = 16,
    private val log: (String) -> Unit = {},
) {
    private val server: ServerSocket
    val port: Int
    private val channels = CopyOnWriteArrayList<Channel>()
    @Volatile private var closed = false
    @Volatile private var senderInfoXml: String? = null
    @Volatile private var lastTally = OmtTally(false, false)
    private val acceptThread: Thread

    val bytesSent = AtomicLong()
    val videoFramesSent = AtomicLong()
    val audioFramesSent = AtomicLong()
    val framesDropped = AtomicLong()
    /** Aviso cuando cambian las conexiones o el tally (desde hilos de red). */
    @Volatile var onChanged: (() -> Unit)? = null

    init {
        var s: ServerSocket? = null
        var bound = -1
        for (p in portStart..portEnd) {
            try {
                s = ServerSocket().apply { reuseAddress = false; bind(InetSocketAddress(p), 5) }
                bound = p; break
            } catch (e: IOException) {
                s?.close(); s = null
                if (p == portEnd) throw IOException("No hay ningún puerto TCP libre entre $portStart y $portEnd", e)
            }
        }
        server = s!!
        port = bound
        acceptThread = Thread({ acceptLoop() }, "omt-accept").apply { isDaemon = true; start() }
        log("OMT: escuchando en el puerto TCP $port")
    }

    /** Conexiones abiertas (cada receptor suele abrir dos: vídeo y audio). */
    val connections: Int get() = channels.size
    /** Receptores suscritos al vídeo. */
    val videoReceivers: Int get() = channels.count { it.video }
    val audioReceivers: Int get() = channels.count { it.audio }

    /** Calidad que piden los receptores de vídeo (la mayor), para el modo DEFAULT. */
    val suggestedQuality: OmtQuality
        get() = channels.filter { it.video }.map { it.suggested }.maxByOrNull { it.value } ?: OmtQuality.DEFAULT

    /** Tally combinado de todos los receptores (como OMTSend.GetTallyInternal). */
    val tally: OmtTally
        get() = OmtTally(channels.any { it.tally.preview }, channels.any { it.tally.program })

    fun setSenderInfo(productName: String, manufacturer: String, version: String) {
        val x = OmtMetadata.senderInfo(productName, manufacturer, version)
        senderInfoXml = x
        channels.filter { it.metadata }.forEach { it.offer(Packet.metadata(x)) }
    }

    /**
     * Envía un fotograma VMX1 ya codificado. [previewLength] es la parte inicial del VMX que basta para la vista
     * previa (VMX_GetEncodedPreviewLength): a los receptores en modo vista previa solo se les envía esa parte.
     * [timestamp] en unidades de 100 ns.
     */
    fun sendVideo(
        vmx: ByteArray, length: Int, previewLength: Int, width: Int, height: Int, frameRateN: Int, frameRateD: Int,
        timestamp: Long, flags: Int = OmtVideoFlags.NONE, colorSpace: Int = 709,
    ): Int {
        if (closed || length <= 0) return 0
        val aspect = width.toFloat() / height
        val full = OmtFrameWriter.videoHeaders(timestamp, length, 0, width, height, frameRateN, frameRateD, aspect, flags, colorSpace)
        val prev = OmtFrameWriter.videoHeaders(timestamp, previewLength, 0, width, height, frameRateN, frameRateD, aspect,
            flags or OmtVideoFlags.PREVIEW, colorSpace)
        val p = Packet(OmtFrameType.VIDEO, full, prev, vmx, length, previewLength)
        var n = 0
        for (c in channels) if (c.video && c.offer(p)) n++
        if (n > 0) videoFramesSent.incrementAndGet()
        return n
    }

    /** Envía audio FPA1 (float planar). [timestamp] en unidades de 100 ns. */
    fun sendAudio(a: Fpa1.Packed, sampleRate: Int, channelsCount: Int, timestamp: Long): Int {
        if (closed) return 0
        val h = OmtFrameWriter.audioHeaders(timestamp, a.length, sampleRate, a.samplesPerChannel, channelsCount, a.activeChannels)
        val data = a.data.copyOf(a.length)
        val p = Packet(OmtFrameType.AUDIO, h, h, data, a.length, a.length)
        var n = 0
        for (c in channels) if (c.audio && c.offer(p)) n++
        if (n > 0) audioFramesSent.incrementAndGet()
        return n
    }

    fun close() {
        if (closed) return
        closed = true
        try { server.close() } catch (_: IOException) {}
        for (c in channels) c.close()
        channels.clear()
        try { acceptThread.join(1000) } catch (_: InterruptedException) {}
        log("OMT: emisor cerrado")
    }

    private fun acceptLoop() {
        while (!closed) {
            val s = try { server.accept() } catch (e: IOException) { if (closed) break else continue }
            try {
                val c = Channel(s)
                channels.add(c)
                // Al conectar, OMTSend envía la información del emisor y el tally actual.
                senderInfoXml?.let { c.offer(Packet.metadata(it)) }
                c.offer(Packet.metadata(OmtMetadata.tally(lastTally)))
                c.start()
                log("OMT: conexión de ${s.remoteSocketAddress}")
                onChanged?.invoke()
            } catch (e: Exception) {
                log("OMT: no se pudo aceptar la conexión: ${e.message}")
                try { s.close() } catch (_: IOException) {}
            }
        }
    }

    private fun remove(c: Channel) {
        if (channels.remove(c)) {
            log("OMT: desconexión de ${c.remote}")
            onChanged?.invoke()
        }
    }

    /** Trama lista para enviar: la carga útil se comparte entre conexiones. */
    private class Packet(
        val type: Int, val headers: ByteArray, val previewHeaders: ByteArray,
        val payload: ByteArray, val length: Int, val previewLength: Int,
    ) {
        companion object {
            fun metadata(xml: String): Packet {
                val f = OmtFrameWriter.metadata(xml)
                return Packet(OmtFrameType.METADATA, f, f, ByteArray(0), 0, 0)
            }
        }
    }

    private inner class Channel(private val socket: Socket) {
        val remote = socket.remoteSocketAddress.toString()
        @Volatile var video = false
        @Volatile var audio = false
        @Volatile var metadata = false
        @Volatile var preview = false
        @Volatile var suggested = OmtQuality.DEFAULT
        @Volatile var tally = OmtTally(false, false)
        @Volatile private var open = true
        private val avQueue = ArrayBlockingQueue<Packet>(maxOf(videoQueue, 1) + maxOf(audioQueue, 1))
        private var queuedVideo = java.util.concurrent.atomic.AtomicInteger()
        private val metaQueue = ArrayBlockingQueue<Packet>(64)
        private val out = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)
        private val lock = Object()
        private lateinit var reader: Thread
        private lateinit var writer: Thread

        init {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            socket.sendBufferSize = maxOf(socket.sendBufferSize, OmtConstants.NETWORK_SEND_BUFFER * 16)
        }

        fun start() {
            reader = Thread({ readLoop() }, "omt-rx").apply { isDaemon = true; start() }
            writer = Thread({ writeLoop() }, "omt-tx").apply { isDaemon = true; start() }
        }

        fun offer(p: Packet): Boolean {
            if (!open) return false
            val ok = if (p.type == OmtFrameType.METADATA) metaQueue.offer(p) else {
                if (p.type == OmtFrameType.VIDEO && queuedVideo.get() >= videoQueue) false
                else avQueue.offer(p).also { if (it && p.type == OmtFrameType.VIDEO) queuedVideo.incrementAndGet() }
            }
            if (!ok) framesDropped.incrementAndGet() else synchronized(lock) { lock.notify() }
            return ok
        }

        private fun writeLoop() {
            try {
                while (open && !closed) {
                    val p = metaQueue.poll() ?: avQueue.poll() ?: run {
                        synchronized(lock) { if (metaQueue.isEmpty() && avQueue.isEmpty()) lock.wait(200) }
                        null
                    } ?: continue
                    if (p.type == OmtFrameType.VIDEO) queuedVideo.decrementAndGet()
                    val usePreview = preview && p.type == OmtFrameType.VIDEO
                    val h = if (usePreview) p.previewHeaders else p.headers
                    val len = if (usePreview) p.previewLength else p.length
                    if (h.size + len > OmtConstants.VIDEO_MAX_SIZE) { framesDropped.incrementAndGet(); continue }
                    out.write(h)
                    if (len > 0) out.write(p.payload, 0, len)
                    if (metaQueue.isEmpty() && avQueue.isEmpty()) out.flush()
                    bytesSent.addAndGet((h.size + len).toLong())
                }
            } catch (_: InterruptedException) {
            } catch (e: IOException) {
                if (open && !closed) log("OMT: error de envío a $remote: ${e.message}")
            } finally { close(); remove(this) }
        }

        private fun readLoop() {
            val inp = DataInputStream(socket.getInputStream().buffered())
            val head = ByteArray(OmtConstants.HEADER_LENGTH)
            try {
                while (open && !closed) {
                    inp.readFully(head)
                    val b = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
                    val version = b.get().toInt()
                    val type = b.get().toInt()
                    b.getLong(); b.getShort()
                    val dataLength = b.getInt()
                    if (version != OmtConstants.VERSION || type !in setOf(OmtFrameType.METADATA, OmtFrameType.VIDEO, OmtFrameType.AUDIO) ||
                        dataLength < 0 || dataLength > OmtConstants.VIDEO_MAX_SIZE) {
                        log("OMT: trama no válida de $remote (versión $version, tipo $type); se cierra la conexión")
                        break
                    }
                    val data = ByteArray(dataLength)
                    inp.readFully(data)
                    // PROTOCOL.md indica XML terminado en nulo; libomtnet lo envía sin él: se aceptan ambas formas.
                    if (type == OmtFrameType.METADATA) process(String(data, Charsets.UTF_8).trimEnd('\u0000'))
                }
            } catch (_: EOFException) {
            } catch (e: IOException) {
                if (open && !closed) log("OMT: conexión cerrada por $remote: ${e.message}")
            } finally { close(); remove(this) }
        }

        /** Igual que OMTChannel.ProcessMetadata (comparación exacta de las cadenas de control). */
        private fun process(x: String) {
            when {
                x == OmtMetadata.SUBSCRIBE_VIDEO -> { video = true; changed() }
                x == OmtMetadata.SUBSCRIBE_AUDIO -> { audio = true; changed() }
                x == OmtMetadata.SUBSCRIBE_METADATA -> metadata = true
                x == OmtMetadata.TALLY_PREVIEWPROGRAM -> updateTally(OmtTally(true, true))
                x == OmtMetadata.TALLY_PROGRAM -> updateTally(OmtTally(false, true))
                x == OmtMetadata.TALLY_PREVIEW -> updateTally(OmtTally(true, false))
                x == OmtMetadata.TALLY_NONE -> updateTally(OmtTally(false, false))
                x == OmtMetadata.PREVIEW_ON -> preview = true
                x == OmtMetadata.PREVIEW_OFF -> preview = false
                x.startsWith(OmtMetadata.SUGGESTED_QUALITY_PREFIX) -> { suggested = OmtMetadata.parseSuggestedQuality(x) ?: OmtQuality.DEFAULT; changed() }
                else -> {} // otros metadatos del receptor: no se usan en el emisor
            }
        }

        private fun updateTally(t: OmtTally) {
            if (t != tally) { tally = t; lastTally = this@OmtSender.tally; changed() }
        }

        private fun changed() = onChanged?.invoke()

        fun close() {
            if (!open) return
            open = false
            try { socket.close() } catch (_: IOException) {}
            synchronized(lock) { lock.notifyAll() }
        }
    }
}
