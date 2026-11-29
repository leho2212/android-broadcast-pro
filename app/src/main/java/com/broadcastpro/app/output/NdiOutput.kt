package com.broadcastpro.app.output

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import com.broadcastpro.app.BuildConfig
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.output.BaseSink
import com.broadcastpro.core.output.SinkState
import java.nio.ByteBuffer

/**
 * Llamadas al puente nativo `libabp_ndi.so` (app/src/main/cpp/abp_ndi.cpp), enlazado con el NDI SDK para Android.
 * NDI® es una marca registrada de Vizrt NDI AB (https://ndi.video).
 */
object NdiNative {
    @JvmStatic external fun nInit(): Boolean
    @JvmStatic external fun nVersion(): String
    @JvmStatic external fun nSenderCreate(name: String): Long
    @JvmStatic external fun nSenderDestroy(handle: Long)
    @JvmStatic external fun nSourceName(handle: Long): String
    @JvmStatic external fun nConnections(handle: Long): Int
    @JvmStatic external fun nSendVideo(
        handle: Long, w: Int, h: Int, y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer,
        uvStride: Int, uvPixelStride: Int, frN: Int, frD: Int, timecode: Long,
    ): Boolean
    @JvmStatic external fun nSendAudio(handle: Long, buf: ByteBuffer, offset: Int, bytes: Int, sampleRate: Int, channels: Int, timecode: Long): Boolean
    @JvmStatic external fun nFind(timeoutMs: Int): Array<String>
    @JvmStatic external fun nReceiveProbe(nameContains: String, findTimeoutMs: Int, captureMs: Int): String
}

/** Disponibilidad real de NDI: el APK debe haberse compilado con el SDK y la biblioteca debe cargar e inicializar. */
object NdiSupport {
    const val TRADEMARK = "NDI® es una marca registrada de Vizrt NDI AB. https://ndi.video"

    val isAvailable: Boolean by lazy {
        if (!BuildConfig.NDI_ENABLED) return@lazy false
        try {
            System.loadLibrary("ndi")
            System.loadLibrary("abp_ndi")
            val ok = NdiNative.nInit()
            if (ok) AppLog.i("NDI inicializado: ${NdiNative.nVersion()}") else AppLog.w("NDIlib_initialize() devolvió false (CPU no compatible)")
            ok
        } catch (t: Throwable) {
            AppLog.w("No se pudo cargar la biblioteca NDI", t)
            false
        }
    }

    val version: String get() = if (isAvailable) NdiNative.nVersion() else "—"

    val UNAVAILABLE_REASON: String
        get() = if (!BuildConfig.NDI_ENABLED)
            "NDI no está disponible en esta compilación (el APK se generó sin el NDI SDK; ver docs/GUIA_NDI.md)."
        else "NDI no se pudo inicializar en este dispositivo (ver el registro de errores)."

    /**
     * En Android, el descubrimiento de NDI usa el servicio mDNS del sistema (NsdManager), que debe estar
     * referenciado mientras se usa NDI; el bloqueo multicast permite recibir anuncios mDNS por Wi-Fi.
     */
    private var nsd: NsdManager? = null
    private var multicast: WifiManager.MulticastLock? = null

    @Synchronized fun acquireDiscovery(ctx: Context) {
        if (nsd == null) nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
        if (multicast == null) {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicast = wm.createMulticastLock("abp-ndi").apply { setReferenceCounted(false); acquire() }
        }
    }

    @Synchronized fun releaseDiscovery() {
        try { multicast?.release() } catch (_: Exception) {}
        multicast = null
    }

    /**
     * Autoprueba sin cámara ni vMix: crea un emisor NDI temporal que envía una imagen gris 1280x720 y silencio, y un
     * receptor NDI real en el mismo teléfono se conecta a él por la pila de red. Bloquea varios segundos.
     */
    fun selfTest(ctx: Context): String {
        if (!isAvailable) return "FALLO: $UNAVAILABLE_REASON"
        acquireDiscovery(ctx)
        val name = "ABP Autoprueba"
        val h = NdiNative.nSenderCreate(name)
        if (h == 0L) return "FALLO: no se pudo crear el emisor de prueba"
        val w = 1280; val hh = 720
        val y = ByteBuffer.allocateDirect(w * hh).apply { while (hasRemaining()) put(0x80.toByte()); rewind() }
        val u = ByteBuffer.allocateDirect(w * hh / 4).apply { while (hasRemaining()) put(0x80.toByte()); rewind() }
        val v = ByteBuffer.allocateDirect(w * hh / 4).apply { while (hasRemaining()) put(0x80.toByte()); rewind() }
        val pcm = ByteBuffer.allocateDirect(1600 * 2 * 2) // 1/30 s de silencio estéreo a 48 kHz
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val t = Thread {
            var n = 0L
            while (running.get()) {
                val tc = n * 333_333L
                NdiNative.nSendVideo(h, w, hh, y, w, u, v, w / 2, 1, 30000, 1000, tc)
                NdiNative.nSendAudio(h, pcm, 0, pcm.capacity(), 48000, 2, tc)
                n++
                try { Thread.sleep(33) } catch (_: InterruptedException) { break }
            }
        }.apply { isDaemon = true; start() }
        return try {
            NdiNative.nReceiveProbe(name, 15000, 3000)
        } finally {
            running.set(false); t.interrupt(); t.join(1000)
            NdiNative.nSenderDestroy(h)
        }
    }

    /** Fuentes NDI visibles en la red («nombre|dirección»). Bloquea durante [timeoutMs]. */
    fun find(ctx: Context, timeoutMs: Int = 3000): List<Pair<String, String>> {
        if (!isAvailable) return emptyList()
        acquireDiscovery(ctx)
        return NdiNative.nFind(timeoutMs).map { e -> e.substringBefore('|') to e.substringAfter('|', "") }
    }
}

/**
 * Salida NDI (High Bandwidth, SDK estándar).
 *
 * El NDI SDK estándar solo acepta vídeo y audio sin comprimir; la app ya produce H.264 + AAC con el codificador por
 * hardware y los reparte a todas las salidas. Esta salida los decodifica con MediaCodec (decodificador por hardware)
 * a YUV 4:2:0 y PCM, y la biblioteca NDI los vuelve a comprimir con su códec. Así NDI funciona con cualquier fuente
 * (cámara, USB, señal de prueba) sin cambiar la captura. Coste: un decodificador más y la compresión NDI en la CPU.
 */
class NdiOutput(private val context: Context, private val sourceName: String, private val fps: Int) : BaseSink("NDI") {
    private var sender = 0L
    private var videoDec: MediaCodec? = null
    private var audioDec: MediaCodec? = null
    private var lastPollNs = 0L
    @Volatile var publishedName: String = sourceName; private set
    private val info = MediaCodec.BufferInfo()

    override fun onStart() {
        if (!NdiSupport.isAvailable) throw IllegalStateException(NdiSupport.UNAVAILABLE_REASON)
        NdiSupport.acquireDiscovery(context)
        sender = NdiNative.nSenderCreate(sourceName)
        if (sender == 0L) throw IllegalStateException("No se pudo crear el emisor NDI «$sourceName».")
        publishedName = NdiNative.nSourceName(sender).ifEmpty { sourceName }
        AppLog.i("NDI: emisor creado como «$publishedName»")
        setState(SinkState.WAITING_FOR_RECEIVER, "Anunciado en la red como «$publishedName»")
    }

    override fun onStop() {
        releaseDecoders()
        if (sender != 0L) { NdiNative.nSenderDestroy(sender); sender = 0L }
    }

    override fun onConfigChanged() {
        // Se recrea el decodificador correspondiente en el hilo de envío al llegar el siguiente fotograma.
        reconfigure = true
    }
    @Volatile private var reconfigure = false

    override fun describeEndpoint(): String = "NDI «$publishedName» · receptores ${stats.clients.coerceAtLeast(0)}"

    override fun onIdle() = pollConnections()

    override fun send(frame: EncodedFrame) {
        if (reconfigure) { releaseDecoders(); reconfigure = false }
        when (frame.kind) {
            MediaKind.VIDEO -> sendVideo(frame)
            MediaKind.AUDIO -> sendAudio(frame)
        }
        pollConnections()
    }

    private fun pollConnections() {
        val now = System.nanoTime()
        if (sender == 0L || now - lastPollNs < 1_000_000_000L) return
        lastPollNs = now
        val n = NdiNative.nConnections(sender)
        stats.clients = n
        if (n > 0) setState(SinkState.LIVE, if (state != SinkState.LIVE) "$n receptor(es) NDI conectado(s)" else null)
        else if (state == SinkState.LIVE) setState(SinkState.WAITING_FOR_RECEIVER, "Sin receptores NDI conectados")
    }

    private fun sendVideo(f: EncodedFrame) {
        val cfg = videoConfig ?: return
        val dec = videoDec ?: run {
            if (!f.isKeyFrame) return
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, cfg.width, cfg.height).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(H264.START_CODE + cfg.sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(H264.START_CODE + cfg.pps))
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).also {
                it.configure(fmt, null, null, 0); it.start(); videoDec = it
                AppLog.i("NDI: decodificador ${it.name} ${cfg.width}x${cfg.height}")
            }
        }
        feed(dec, f)
        while (true) {
            val idx = dec.dequeueOutputBuffer(info, 0)
            if (idx < 0) break
            val img = dec.getOutputImage(idx)
            if (img != null && info.size > 0) {
                val p = img.planes
                val ok = NdiNative.nSendVideo(
                    sender, img.width, img.height, p[0].buffer, p[0].rowStride, p[1].buffer, p[2].buffer,
                    p[1].rowStride, p[1].pixelStride, fps * 1000, 1000, info.presentationTimeUs * 10,
                )
                if (ok) stats.onPacket(img.width * img.height * 3 / 2)
            }
            img?.close()
            dec.releaseOutputBuffer(idx, false)
        }
    }

    private fun sendAudio(f: EncodedFrame) {
        val cfg = audioConfig ?: return
        val dec = audioDec ?: run {
            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, cfg.sampleRate, cfg.channels).apply {
                setByteBuffer("csd-0", ByteBuffer.wrap(cfg.audioSpecificConfig))
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
            }
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).also {
                it.configure(fmt, null, null, 0); it.start(); audioDec = it
            }
        }
        feed(dec, f)
        while (true) {
            val idx = dec.dequeueOutputBuffer(info, 0)
            if (idx < 0) break
            val buf = dec.getOutputBuffer(idx)
            if (buf != null && info.size > 0) {
                NdiNative.nSendAudio(sender, buf, info.offset, info.size, cfg.sampleRate, cfg.channels, info.presentationTimeUs * 10)
            }
            dec.releaseOutputBuffer(idx, false)
        }
    }

    private fun feed(dec: MediaCodec, f: EncodedFrame) {
        val idx = dec.dequeueInputBuffer(10_000)
        if (idx < 0) { stats.framesDropped.incrementAndGet(); return }
        val buf = dec.getInputBuffer(idx) ?: return
        buf.clear(); buf.put(f.data)
        dec.queueInputBuffer(idx, 0, f.data.size, f.ptsUs, 0)
    }

    private fun releaseDecoders() {
        for (d in listOf(videoDec, audioDec)) try { d?.stop(); d?.release() } catch (_: Exception) {}
        videoDec = null; audioDec = null
    }
}
