package com.broadcastpro.app.output

import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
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
 */
abstract class DecodingSink(name: String, maxQueuedFrames: Int = 90) : BaseSink(name, maxQueuedFrames) {
    /** NDI/OMT dependen de la CPU del teléfono, no del bitrate H.264: no cuentan para la calidad automática. */
    override val networkAdaptive: Boolean get() = false
    private var videoDec: MediaCodec? = null
    private var audioDec: MediaCodec? = null
    private val info = MediaCodec.BufferInfo()
    @Volatile private var reconfigure = false
    /** Nombre del decodificador de vídeo en uso (para el registro y las estadísticas). */
    @Volatile var videoDecoderName: String? = null; private set

    /** Fotograma decodificado. [img] solo es válido durante la llamada. */
    protected abstract fun onVideoImage(img: Image, ptsUs: Long)
    /** PCM de 16 bits entrelazado decodificado. */
    protected abstract fun onPcm(buf: ByteBuffer, offset: Int, size: Int, sampleRate: Int, channels: Int, ptsUs: Long)
    /** Se llama en el hilo de envío tras cada fotograma o en reposo (para sondear receptores, etc.). */
    protected open fun onTick() {}

    override fun onConfigChanged() { reconfigure = true }
    override fun onIdle() = onTick()

    override fun send(frame: EncodedFrame) {
        if (reconfigure) { releaseDecoders(); reconfigure = false }
        when (frame.kind) {
            MediaKind.VIDEO -> decodeVideo(frame)
            MediaKind.AUDIO -> decodeAudio(frame)
        }
        onTick()
    }

    override fun onStop() { releaseDecoders() }

    private fun decodeVideo(f: EncodedFrame) {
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
                videoDecoderName = it.name
                AppLog.i("$name: decodificador ${it.name} ${cfg.width}x${cfg.height}")
            }
        }
        feed(dec, f)
        while (true) {
            val idx = dec.dequeueOutputBuffer(info, 0)
            if (idx < 0) break
            val img = dec.getOutputImage(idx)
            try {
                if (img != null && info.size > 0) onVideoImage(img, info.presentationTimeUs)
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
        feed(dec, f)
        while (true) {
            val idx = dec.dequeueOutputBuffer(info, 0)
            if (idx < 0) break
            val buf = dec.getOutputBuffer(idx)
            try {
                if (buf != null && info.size > 0) onPcm(buf, info.offset, info.size, cfg.sampleRate, cfg.channels, info.presentationTimeUs)
            } finally { dec.releaseOutputBuffer(idx, false) }
        }
    }

    private fun feed(dec: MediaCodec, f: EncodedFrame) {
        val idx = dec.dequeueInputBuffer(10_000)
        if (idx < 0) { stats.framesDropped.incrementAndGet(); return }
        val buf = dec.getInputBuffer(idx) ?: return
        buf.clear(); buf.put(f.data)
        dec.queueInputBuffer(idx, 0, f.data.size, f.ptsUs, 0)
    }

    protected fun releaseDecoders() {
        for (d in listOf(videoDec, audioDec)) try { d?.stop(); d?.release() } catch (_: Exception) {}
        videoDec = null; audioDec = null
    }
}
