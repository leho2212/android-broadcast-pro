package com.broadcastpro.app.output

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.output.BaseSink
import java.nio.ByteBuffer

/**
 * Base de las salidas que necesitan vídeo y audio SIN comprimir (NDI y OMT).
 *
 * Reciben del StreamHub el mismo H.264 + AAC que las demás salidas (una sola codificación) y lo decodifican con
 * MediaCodec (decodificador por hardware cuando el teléfono lo tiene) a YUV 4:2:0 y PCM de 16 bits. Cada salida
 * tiene sus propios decodificadores y su propio hilo (BaseSink), así que nunca frena a las demás.
 *
 * Latencia acotada:
 * - El fotograma decodificado se recoge en cuanto sale del decodificador (espera corta tras cada entrada y sondeo
 *   en cada trama de audio y en reposo), en lugar de esperar a que llegue el fotograma siguiente.
 * - Se pide al decodificador el modo de baja latencia (estándar de Android 11+ y extensiones de Qualcomm y Exynos).
 * - Si la salida no da abasto (p. ej. la compresión NDI/VMX en la CPU), los fotogramas con más de [maxLagUs] de
 *   retraso respecto al codificador se decodifican (para no romper las referencias H.264) pero no se envían:
 *   se pierde fluidez, nunca se acumula retraso.
 * - Si el decodificador no acepta entrada, no se tira un fotograma P suelto (corrompería la imagen hasta el
 *   siguiente IDR): se vacía su salida, se reintenta y, si sigue lleno, se resincroniza en un fotograma clave.
 */
abstract class DecodingSink(
    name: String,
    maxQueuedFrames: Int = 90,
    private val maxLagUs: Long = 150_000L,
) : BaseSink(name, maxQueuedFrames) {
    private var videoDec: MediaCodec? = null
    private var audioDec: MediaCodec? = null
    private val vInfo = MediaCodec.BufferInfo()
    private val aInfo = MediaCodec.BufferInfo()
    @Volatile private var reconfigure = false
    /** Fotogramas de vídeo entregados al decodificador y aún no recogidos. */
    private var pendingVideo = 0
    /**
     * true mientras el decodificador entregue cada fotograma poco después de recibirlo (lo normal en hardware con
     * baja latencia). Algunos (p. ej. el de software del emulador) retienen el fotograma hasta recibir el siguiente:
     * con ellos esperar solo resta tiempo al envío, así que tras [MAX_WAIT_MISSES] esperas vacías se deja de esperar.
     */
    private var promptDecoder = true
    private var waitMisses = 0
    /** Fotogramas entregados al decodificador actual (los primeros son de arranque y no cuentan como esperas vacías). */
    private var fedFrames = 0L
    private var lagSkipped = 0L
    private var lastLagLogNs = 0L
    /** Nombre del decodificador de vídeo en uso (para el registro y las estadísticas). */
    @Volatile var videoDecoderName: String? = null; private set

    /** Fotograma decodificado. [img] solo es válido durante la llamada. */
    protected abstract fun onVideoImage(img: Image, ptsUs: Long)
    /** PCM de 16 bits entrelazado decodificado. */
    protected abstract fun onPcm(buf: ByteBuffer, offset: Int, size: Int, sampleRate: Int, channels: Int, ptsUs: Long)
    /** Se llama en el hilo de envío tras cada fotograma o en reposo (para sondear receptores, etc.). */
    protected open fun onTick() {}

    override fun onConfigChanged() { reconfigure = true }
    override fun onIdle() { drainVideo(0); logLag(); onTick() }
    /** Con fotogramas dentro del decodificador se sondea a menudo para no retenerlos. */
    override fun idlePollMs(): Long = if (pendingVideo > 0 && promptDecoder) 5 else 200

    override fun send(frame: EncodedFrame) {
        if (reconfigure) { releaseDecoders(); reconfigure = false }
        when (frame.kind) {
            MediaKind.VIDEO -> decodeVideo(frame)
            MediaKind.AUDIO -> { decodeAudio(frame); drainVideo(0) }
        }
        logLag()
        onTick()
    }

    override fun onStop() { releaseDecoders() }

    private fun createVideoDecoder(w: Int, h: Int, sps: ByteArray, pps: ByteArray): MediaCodec {
        fun format(vendorKeys: Boolean, codecName: String) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(H264.START_CODE + sps))
            setByteBuffer("csd-1", ByteBuffer.wrap(H264.START_CODE + pps))
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // tiempo real
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            if (vendorKeys) {
                val n = codecName.lowercase()
                // Extensiones de fabricante para que el decodificador entregue cada fotograma sin retenerlo.
                if (n.startsWith("c2.qti") || n.startsWith("omx.qcom")) {
                    setInteger("vendor.qti-ext-dec-low-latency.enable", 1)
                    setInteger("vendor.qti-ext-dec-picture-order.enable", 1)
                }
                if (n.startsWith("c2.exynos") || n.startsWith("omx.exynos")) setInteger("vendor.rtc-ext-dec-low-latency.enable", 1)
            }
        }
        val dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        try {
            dec.configure(format(true, dec.name), null, null, 0)
        } catch (e: Exception) {
            AppLog.w("$name: el decodificador ${dec.name} rechazó las claves de baja latencia; se usa el formato básico", e)
            dec.reset()
            dec.configure(format(false, dec.name), null, null, 0)
        }
        dec.start()
        return dec
    }

    private fun decodeVideo(f: EncodedFrame) {
        val cfg = videoConfig ?: return
        val dec = videoDec ?: run {
            if (!f.isKeyFrame) return
            createVideoDecoder(cfg.width, cfg.height, cfg.sps, cfg.pps).also {
                videoDec = it; pendingVideo = 0; promptDecoder = true; waitMisses = 0; fedFrames = 0
                videoDecoderName = it.name
                AppLog.i("$name: decodificador ${it.name} ${cfg.width}x${cfg.height}")
            }
        }
        if (!feed(dec, f) { drainVideo(0) }) {
            // Sin entrada libre: no se puede saltar un fotograma P sin corromper los siguientes.
            stats.framesDropped.incrementAndGet()
            AppLog.w("$name: decodificador saturado; resincronizando en el siguiente fotograma clave")
            releaseVideoDecoder()
            resyncOnKeyFrame()
            return
        }
        pendingVideo++
        // Se vuelve a probar de vez en cuando: la retención puede ser solo pasajera (arranque, CPU cargada).
        if (++fedFrames % REPROBE_FRAMES == 0L && !promptDecoder) { promptDecoder = true; waitMisses = 0 }
        // Espera corta a que salga el fotograma recién entregado (normalmente unos pocos ms en hardware).
        drainVideo(FIRST_OUTPUT_WAIT_US)
    }

    /** Recoge los fotogramas decodificados disponibles; espera hasta [firstTimeoutUs] por el primero. */
    private fun drainVideo(firstTimeoutUs: Long) {
        val dec = videoDec ?: return
        var timeout = if (pendingVideo > 0 && promptDecoder) firstTimeoutUs else 0L
        while (true) {
            val idx = try { dec.dequeueOutputBuffer(vInfo, timeout) } catch (e: IllegalStateException) { return }
            if (timeout > 0) {
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (fedFrames > WARMUP_FRAMES && ++waitMisses >= MAX_WAIT_MISSES) {
                        promptDecoder = false
                        if (fedFrames < REPROBE_FRAMES) AppLog.i("$name: el decodificador ${dec.name} retiene fotogramas; se recogen sin esperar")
                    }
                } else waitMisses = 0
            }
            timeout = 0L
            if (idx < 0) break
            if (pendingVideo > 0) pendingVideo--
            val pts = vInfo.presentationTimeUs
            val stale = latestVideoPtsUs != Long.MIN_VALUE && latestVideoPtsUs - pts > maxLagUs
            if (stale || vInfo.size <= 0) {
                if (stale) { stats.framesDropped.incrementAndGet(); lagSkipped++ }
                dec.releaseOutputBuffer(idx, false)
                continue
            }
            val img = dec.getOutputImage(idx)
            try {
                if (img != null) onVideoImage(img, pts)
            } finally {
                img?.close()
                dec.releaseOutputBuffer(idx, false)
            }
        }
    }

    private fun decodeAudio(f: EncodedFrame) {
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
        if (!feed(dec, f) { drainAudio(dec, cfg.sampleRate, cfg.channels) }) { stats.framesDropped.incrementAndGet(); return }
        drainAudio(dec, cfg.sampleRate, cfg.channels)
    }

    private fun drainAudio(dec: MediaCodec, sampleRate: Int, channels: Int) {
        while (true) {
            val idx = dec.dequeueOutputBuffer(aInfo, 0)
            if (idx < 0) break
            val buf = dec.getOutputBuffer(idx)
            try {
                if (buf != null && aInfo.size > 0) onPcm(buf, aInfo.offset, aInfo.size, sampleRate, channels, aInfo.presentationTimeUs)
            } finally { dec.releaseOutputBuffer(idx, false) }
        }
    }

    /** Entrega [f] al decodificador; si no hay entrada libre vacía su salida ([drain]) y reintenta (≤ 40 ms). */
    private inline fun feed(dec: MediaCodec, f: EncodedFrame, drain: () -> Unit): Boolean {
        var idx = dec.dequeueInputBuffer(0)
        var tries = 0
        while (idx < 0 && tries < 8) {
            drain()
            idx = dec.dequeueInputBuffer(5_000)
            tries++
        }
        if (idx < 0) return false
        val buf = dec.getInputBuffer(idx) ?: return false
        buf.clear(); buf.put(f.data)
        dec.queueInputBuffer(idx, 0, f.data.size, f.ptsUs, 0)
        return true
    }

    private fun logLag() {
        val now = System.nanoTime()
        if (now - lastLagLogNs < 1_000_000_000L) return
        lastLagLogNs = now
        if (lagSkipped > 0) {
            AppLog.w("$name: $lagSkipped fotograma(s) sin enviar en 1 s por retraso > ${maxLagUs / 1000} ms (la salida no da abasto)")
            lagSkipped = 0
        }
    }

    private fun releaseVideoDecoder() {
        try { videoDec?.stop(); videoDec?.release() } catch (_: Exception) {}
        videoDec = null; pendingVideo = 0
    }

    protected fun releaseDecoders() {
        for (d in listOf(videoDec, audioDec)) try { d?.stop(); d?.release() } catch (_: Exception) {}
        videoDec = null; audioDec = null; pendingVideo = 0
    }

    private companion object {
        /** Espera máxima por el fotograma recién entregado (el resto del intervalo queda para el envío). */
        const val FIRST_OUTPUT_WAIT_US = 12_000L
        const val MAX_WAIT_MISSES = 5
        const val WARMUP_FRAMES = 30L
        const val REPROBE_FRAMES = 150L
    }
}
