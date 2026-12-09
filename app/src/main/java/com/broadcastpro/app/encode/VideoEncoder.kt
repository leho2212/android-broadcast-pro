package com.broadcastpro.app.encode

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.media.VideoConfig

/**
 * Codificador H.264 por hardware (MediaCodec, entrada por Surface).
 * - Sin fotogramas B (KEY_MAX_B_FRAMES = 0) para baja latencia y compatibilidad RTP/TS.
 * - CBR si el codificador lo admite (estable para red); si no, VBR.
 * - Baja latencia (KEY_LOW_LATENCY) cuando el códec la anuncia (Android 11+).
 * - Petición de fotograma clave bajo demanda (nuevo cliente RTSP, reconexión SRT).
 */
class VideoEncoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    bitrateBps: Int,
    private val gopFrames: Int,
    private val onConfig: (VideoConfig) -> Unit,
    private val onFrame: (EncodedFrame) -> Unit,
    private val onError: (String) -> Unit,
) {
    lateinit var inputSurface: Surface; private set
    var codecName: String = ""; private set
    var bitrateMode: String = ""; private set
    @Volatile var bitrate: Int = bitrateBps; private set
    @Volatile var framesEncoded = 0L; private set
    private var codec: MediaCodec? = null
    private val thread = HandlerThread("video-encoder").apply { start() }
    private val handler = Handler(thread.looper)
    private val aligner = MediaClock.SourceAligner()
    private var lastKeyRequestNs = 0L
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null

    companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC

        /** Codificadores H.264 disponibles, primero los de hardware. */
        fun encoders(): List<MediaCodecInfo> =
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MIME, true) } }
                .sortedBy { if (isHardware(it)) 0 else 1 }

        fun isHardware(info: MediaCodecInfo): Boolean =
            if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated
            else !info.name.startsWith("OMX.google.") && !info.name.startsWith("c2.android.")

        /** Codificadores simultáneos que anuncia el H.264 por hardware (dos hacen falta para horizontal + vertical). */
        fun maxInstances(): Int = try { encoders().firstOrNull()?.getCapabilitiesForType(MIME)?.maxSupportedInstances ?: 0 } catch (_: Exception) { 0 }

        /** ¿El codificador por hardware admite esta resolución y frecuencia? */
        fun supports(width: Int, height: Int, fps: Int): Boolean {
            val info = encoders().firstOrNull() ?: return false
            val caps = info.getCapabilitiesForType(MIME).videoCapabilities ?: return false
            return try { caps.areSizeAndRateSupported(width, height, fps.toDouble()) } catch (_: Exception) { false }
        }
    }

    fun start() {
        val info = encoders().firstOrNull() ?: throw IllegalStateException("El dispositivo no tiene codificador H.264")
        val caps = info.getCapabilitiesForType(MIME)
        val vcaps = caps.videoCapabilities
        if (!vcaps.areSizeAndRateSupported(width, height, fps.toDouble())) {
            throw IllegalArgumentException("El codificador ${info.name} no admite ${width}x$height a $fps FPS")
        }
        val format = MediaFormat.createVideoFormat(MIME, width, height)
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        format.setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, gopFrames.toFloat() / fps)
        val enc = caps.encoderCapabilities
        bitrateMode = if (enc.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR); "CBR"
        } else {
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR); "VBR"
        }
        // Perfil: High si el codificador lo ofrece en el nivel necesario; si no, Main o Baseline.
        val profiles = caps.profileLevels.map { it.profile }.toSet()
        val profile = when {
            MediaCodecInfo.CodecProfileLevel.AVCProfileHigh in profiles -> MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            MediaCodecInfo.CodecProfileLevel.AVCProfileMain in profiles -> MediaCodecInfo.CodecProfileLevel.AVCProfileMain
            else -> MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline
        }
        format.setInteger(MediaFormat.KEY_PROFILE, profile)
        format.setInteger(MediaFormat.KEY_PRIORITY, 0) // tiempo real
        if (Build.VERSION.SDK_INT >= 29) {
            format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            format.setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
        }
        if (Build.VERSION.SDK_INT >= 30 && caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
        val c = MediaCodec.createByCodecName(info.name)
        codecName = info.name + if (isHardware(info)) " (hardware)" else " (software)"
        val callback = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {}
            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, bi: MediaCodec.BufferInfo) {
                try { handleOutput(codec, index, bi) } catch (e: Exception) { AppLog.e("Salida de vídeo", e) }
            }
            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                AppLog.e("Error del codificador de vídeo (recuperable=${e.isRecoverable}, transitorio=${e.isTransient})", e)
                onError("Error del codificador de vídeo: ${e.diagnosticInfo}")
            }
            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                AppLog.i("Formato de salida del codificador: $format")
                val csd0 = format.getByteBuffer("csd-0"); val csd1 = format.getByteBuffer("csd-1")
                if (csd0 != null && csd1 != null) {
                    val a = ByteArray(csd0.remaining()).also { csd0.duplicate().get(it) }
                    val b = ByteArray(csd1.remaining()).also { csd1.duplicate().get(it) }
                    publishConfig(a + b)
                }
            }
        }
        c.setCallback(callback, handler)
        try {
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (e: Exception) {
            // Algunos codificadores rechazan claves opcionales (perfil, CBR, cabeceras en IDR,
            // baja latencia...). Se reintenta con el formato mínimo obligatorio.
            AppLog.w("configure() rechazó $format; reintento con formato mínimo", e)
            val minimal = MediaFormat.createVideoFormat(MIME, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, maxOf(1, gopFrames / fps))
            }
            bitrateMode = "por defecto"
            c.reset()
            // reset() devuelve el códec al estado inicial y elimina el modo asíncrono:
            // hay que registrar de nuevo el callback antes de configure().
            c.setCallback(callback, handler)
            try {
                c.configure(minimal, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (e2: Exception) {
                c.release()
                throw IllegalStateException("El codificador ${info.name} rechazó ${width}x$height@$fps (${e2.javaClass.simpleName})", e2)
            }
        }
        inputSurface = c.createInputSurface()
        c.start()
        codec = c
        AppLog.i("Codificador $codecName iniciado: ${width}x$height@$fps, ${bitrate / 1000} kbps $bitrateMode, GOP $gopFrames")
    }

    private fun publishConfig(annexB: ByteArray) {
        val (s, p) = H264.findSpsPps(annexB)
        if (s == null || p == null) return
        if (sps != null && s.contentEquals(sps) && p.contentEquals(pps)) return
        sps = s; pps = p
        val (w, h) = try { H264.parseSpsResolution(s) } catch (_: Exception) { width to height }
        onConfig(VideoConfig(w, h, fps, s, p, bitrate))
    }

    private fun handleOutput(c: MediaCodec, index: Int, bi: MediaCodec.BufferInfo) {
        val buf = c.getOutputBuffer(index)
        if (buf != null && bi.size > 0) {
            buf.position(bi.offset); buf.limit(bi.offset + bi.size)
            val data = ByteArray(bi.size)
            buf.get(data)
            if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                publishConfig(data)
            } else {
                val key = bi.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                if (key) H264.findSpsPps(data).let { (s, p) -> if (s != null && p != null) publishConfig(H264.toAnnexB(listOf(s, p))) }
                if (framesEncoded == 0L) AppLog.i("Primera trama codificada (${data.size} bytes, clave=$key)")
                framesEncoded++
                onFrame(EncodedFrame(MediaKind.VIDEO, data, aligner.toCommonUs(bi.presentationTimeUs), key))
            }
        }
        c.releaseOutputBuffer(index, false)
    }

    /** Solicita un IDR (limitado a uno cada 500 ms). */
    fun requestKeyFrame() {
        val now = System.nanoTime()
        if (now - lastKeyRequestNs < 500_000_000L) return
        lastKeyRequestNs = now
        handler.post {
            try { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Exception) {}
        }
    }

    /** Cambia la tasa de bits en caliente (control térmico/red). */
    fun setBitrate(bps: Int) {
        bitrate = bps
        handler.post {
            try {
                codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bps) })
                AppLog.i("Bitrate de vídeo ajustado a ${bps / 1000} kbps")
            } catch (e: Exception) { AppLog.w("No se pudo cambiar el bitrate", e) }
        }
    }

    fun stop() {
        val c = codec
        codec = null
        handler.post {
            try { c?.signalEndOfInputStream() } catch (_: Exception) {}
            try { c?.stop() } catch (_: Exception) {}
            try { c?.release() } catch (_: Exception) {}
            try { if (::inputSurface.isInitialized) inputSurface.release() } catch (_: Exception) {}
        }
        thread.quitSafely()
        try { thread.join(2000) } catch (_: InterruptedException) {}
    }
}
