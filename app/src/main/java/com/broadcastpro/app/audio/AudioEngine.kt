package com.broadcastpro.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import com.broadcastpro.app.settings.AudioInput
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.aac.Aac
import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Captura de audio (AudioRecord) + codificación AAC-LC por MediaCodec.
 *
 * Sincronización A/V: la marca de tiempo de cada bloque se calcula a partir del
 * número de muestras leídas (reloj del propio hardware de audio), anclado al reloj
 * monotónico común mediante AudioRecord.getTimestamp(). Cada 5 s se compara con el
 * reloj común y, si la deriva supera 10 ms, se corrige: así no se acumula desfase
 * aunque el oscilador del micrófono/capturadora no sea exacto.
 */
class AudioEngine(
    private val context: Context,
    private val input: AudioInput,
    private val sampleRate: Int,
    private val channels: Int,
    private val bitrate: Int,
    private val onConfig: (AudioConfig) -> Unit,
    private val onFrame: (EncodedFrame) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile var gain: Float = 1f
    @Volatile var muted: Boolean = false
    /** Nivel de pico y RMS del último bloque, en dBFS (para el vúmetro). */
    @Volatile var peakDb: Float = -90f; private set
    @Volatile var rmsDb: Float = -90f; private set
    @Volatile var deviceName: String = ""; private set
    @Volatile var driftCorrections = 0; private set

    private var record: AudioRecord? = null
    private var codec: MediaCodec? = null
    private var thread: Thread? = null
    @Volatile private var running = false

    companion object {
        const val FRAMES_PER_BLOCK = 1024 // una trama AAC

        fun inputDevices(context: Context): List<AudioDeviceInfo> {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return am.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        }

        fun usbDevice(context: Context): AudioDeviceInfo? = inputDevices(context).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }

        fun describe(d: AudioDeviceInfo): String {
            val type = when (d.type) {
                AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Micrófono integrado"
                AudioDeviceInfo.TYPE_USB_DEVICE -> "USB"
                AudioDeviceInfo.TYPE_USB_HEADSET -> "Auricular USB"
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Micrófono con cable"
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth"
                else -> "Tipo ${d.type}"
            }
            return "$type: ${d.productName}"
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        val channelMask = if (channels == 2) AudioFormat.CHANNEL_IN_STEREO else AudioFormat.CHANNEL_IN_MONO
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) throw IllegalArgumentException("El dispositivo no admite captura a $sampleRate Hz, $channels canal(es)")
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val preferred: AudioDeviceInfo? = when (input) {
            AudioInput.USB -> usbDevice(context) ?: throw IllegalStateException("No hay entrada de audio USB conectada (micrófono o capturadora con audio UAC)")
            AudioInput.BUILTIN_MIC -> inputDevices(context).firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
            AudioInput.NONE -> return
        }
        val unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
        val source = when {
            input == AudioInput.USB && unprocessed -> MediaRecorder.AudioSource.UNPROCESSED
            input == AudioInput.USB -> MediaRecorder.AudioSource.MIC
            else -> MediaRecorder.AudioSource.CAMCORDER
        }
        val bufSize = max(minBuf, FRAMES_PER_BLOCK * channels * 2 * 4)
        val rec = AudioRecord(source, sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT, bufSize)
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            throw IllegalStateException("No se pudo inicializar la captura de audio ($sampleRate Hz, $channels canales)")
        }
        if (preferred != null) rec.preferredDevice = preferred
        deviceName = preferred?.let { describe(it) } ?: "Predeterminado"

        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels)
        fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, FRAMES_PER_BLOCK * channels * 2 * 2)
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        c.start()
        codec = c
        record = rec
        onConfig(AudioConfig(sampleRate, channels, Aac.audioSpecificConfig(sampleRate, channels), bitrate))
        rec.startRecording()
        running = true
        thread = Thread({ loop(rec, c) }, "audio-engine").apply { priority = Thread.MAX_PRIORITY; start() }
        AppLog.i("Audio iniciado: $deviceName, fuente $source, $sampleRate Hz, $channels canal(es), AAC ${bitrate / 1000} kbps")
    }

    private fun loop(rec: AudioRecord, c: MediaCodec) {
        val pcm = ShortArray(FRAMES_PER_BLOCK * channels)
        val bytes = ByteArray(pcm.size * 2)
        val bi = MediaCodec.BufferInfo()
        val ts = AudioTimestamp()
        var framesRead = 0L
        var anchorUs = Long.MIN_VALUE
        var lastCheckNs = 0L
        try {
            while (running) {
                var got = 0
                while (got < pcm.size && running) {
                    val n = rec.read(pcm, got, pcm.size - got)
                    if (n < 0) throw IllegalStateException("AudioRecord.read devolvió $n")
                    got += n
                }
                if (!running) break
                if (anchorUs == Long.MIN_VALUE) {
                    anchorUs = anchorFromTimestamp(rec, ts, framesRead) ?: (System.nanoTime() / 1000 - FRAMES_PER_BLOCK * 1_000_000L / sampleRate)
                }
                val ptsUs = anchorUs + framesRead * 1_000_000L / sampleRate
                // Corrección de deriva frente al reloj común
                val now = System.nanoTime()
                if (now - lastCheckNs > 5_000_000_000L) {
                    lastCheckNs = now
                    anchorFromTimestamp(rec, ts, framesRead)?.let { measured ->
                        val drift = measured - anchorUs
                        if (abs(drift) > 10_000) {
                            anchorUs += drift
                            driftCorrections++
                            AppLog.i("Deriva de audio corregida: ${drift / 1000} ms")
                        }
                    }
                }
                process(pcm)
                var o = 0
                for (s in pcm) { bytes[o++] = s.toByte(); bytes[o++] = (s.toInt() shr 8).toByte() }
                val idx = c.dequeueInputBuffer(20_000)
                if (idx >= 0) {
                    val ib = c.getInputBuffer(idx)!!
                    ib.clear(); ib.put(bytes)
                    c.queueInputBuffer(idx, 0, bytes.size, ptsUs, 0)
                }
                framesRead += FRAMES_PER_BLOCK
                drain(c, bi)
            }
        } catch (e: Exception) {
            if (running) {
                AppLog.e("Fallo en la captura de audio", e)
                onError("Audio: ${e.message}")
            }
        }
    }

    /** Devuelve el instante (reloj común) en que se capturó la muestra 0 según el hardware. */
    private fun anchorFromTimestamp(rec: AudioRecord, ts: AudioTimestamp, framesRead: Long): Long? {
        return try {
            if (rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS) {
                ts.nanoTime / 1000 - ts.framePosition * 1_000_000L / sampleRate
            } else null
        } catch (_: Exception) { null }
    }

    private fun process(pcm: ShortArray) {
        val g = if (muted) 0f else gain
        var peak = 0; var sum = 0.0
        for (i in pcm.indices) {
            var v = (pcm[i] * g).toInt()
            if (v > 32767) v = 32767 else if (v < -32768) v = -32768
            pcm[i] = v.toShort()
            val a = abs(v)
            if (a > peak) peak = a
            sum += v.toDouble() * v
        }
        peakDb = if (peak == 0) -90f else (20 * log10(peak / 32768.0)).toFloat()
        val rms = sqrt(sum / pcm.size)
        rmsDb = if (rms < 1) -90f else (20 * log10(rms / 32768.0)).toFloat()
    }

    private fun drain(c: MediaCodec, bi: MediaCodec.BufferInfo) {
        while (true) {
            val idx = c.dequeueOutputBuffer(bi, 0)
            if (idx < 0) return
            if (bi.size > 0 && bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val ob = c.getOutputBuffer(idx)!!
                ob.position(bi.offset); ob.limit(bi.offset + bi.size)
                val data = ByteArray(bi.size); ob.get(data)
                onFrame(EncodedFrame(MediaKind.AUDIO, data, bi.presentationTimeUs, true))
            }
            c.releaseOutputBuffer(idx, false)
        }
    }

    fun stop() {
        running = false
        try { thread?.join(1500) } catch (_: InterruptedException) {}
        try { record?.stop() } catch (_: Exception) {}
        record?.release(); record = null
        try { codec?.stop() } catch (_: Exception) {}
        codec?.release(); codec = null
        peakDb = -90f; rmsDb = -90f
    }
}
