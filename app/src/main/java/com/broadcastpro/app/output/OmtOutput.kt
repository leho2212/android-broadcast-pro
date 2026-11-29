package com.broadcastpro.app.output

import android.content.Context
import android.media.Image
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.omt.Fpa1
import com.broadcastpro.core.omt.OmtConstants
import com.broadcastpro.core.omt.OmtQuality
import com.broadcastpro.core.omt.OmtSender
import com.broadcastpro.core.omt.omtFullName
import com.broadcastpro.core.output.SinkState
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Salida OMT (Open Media Transport).
 *
 * H.264 + AAC del StreamHub → MediaCodec (DecodingSink) → YUV 4:2:0 → libvmx (VMX1) → emisor OMT en Kotlin
 * (broadcast-core/omt) → receptores (vMix: Add Input → NDI / OMT). Audio: AAC → PCM → FPA1 (float planar).
 * Se anuncia por DNS-SD como «EQUIPO (Fuente)._omt._tcp.local» con NsdManager.
 *
 * Solo se codifica VMX cuando hay al menos un receptor suscrito al vídeo, para no gastar CPU ni batería.
 */
class OmtOutput(
    private val context: Context,
    private val deviceName: String,
    private val sourceName: String,
    private val quality: OmtQuality,
    private val fps: Int,
) : DecodingSink("OMT") {
    private var sender: OmtSender? = null
    private var registration: OmtSupport.Registration? = null
    private var encoder = 0L
    private var encW = 0; private var encH = 0; private var encProfile = 0
    private var scratch = ByteArray(0)
    private val preview = IntArray(1)
    private var pcm = ShortArray(0)
    private var fpa = ByteArray(0)
    private var lastPollNs = 0L
    private var lastBytes = 0L
    private var lastDropped = 0L
    private var encodeNsTotal = 0L
    private var encodeCount = 0L

    @Volatile var publishedName: String = omtFullName(deviceName, sourceName); private set
    @Volatile var port: Int = -1; private set
    /** Calidad VMX en uso (si es DEFAULT, la que sugieren los receptores). */
    @Volatile var activeQuality: OmtQuality = quality; private set
    @Volatile var receivers: Int = 0; private set
    @Volatile var tallyText: String = ""; private set
    @Volatile var avgEncodeMs: Double = 0.0; private set
    /** Fotogramas VMX entregados a los receptores (no cuenta los descartados por cola llena). */
    val videoFramesSent: Long get() = sender?.videoFramesSent?.get() ?: 0L

    override fun onStart() {
        if (!OmtSupport.isAvailable) throw IllegalStateException(OmtSupport.UNAVAILABLE_REASON)
        val s = OmtSender(log = { AppLog.i(it) })
        s.setSenderInfo("Android Broadcast Pro", "Android Broadcast Pro", com.broadcastpro.app.BuildConfig.VERSION_NAME)
        sender = s
        port = s.port
        registration = OmtSupport.register(context, publishedName, s.port) { r ->
            r.registeredName?.let { publishedName = it }
            r.error?.let { setState(SinkState.WAITING_FOR_RECEIVER, "$it. Conecte vMix a omt://<IP del teléfono>:${s.port}") }
        }
        setState(SinkState.WAITING_FOR_RECEIVER, "Anunciado como «$publishedName» (puerto TCP ${s.port})")
    }

    override fun onStop() {
        super.onStop()
        registration?.close(); registration = null
        sender?.close(); sender = null
        if (encoder != 0L) { OmtNative.nDestroy(encoder); encoder = 0L }
    }

    override fun describeEndpoint(): String =
        "OMT «$publishedName» · puerto $port · calidad ${activeQuality.label} · receptores $receivers"

    override fun onVideoImage(img: Image, ptsUs: Long) {
        val s = sender ?: return
        if (s.videoReceivers == 0) return
        // Si la CPU no da abasto, se codifican solo los fotogramas recientes: se pierde fluidez pero la latencia no crece.
        if (latestVideoPtsUs - ptsUs > MAX_LAG_US) { stats.framesDropped.incrementAndGet(); lagSkipped++; return }
        val q = if (quality == OmtQuality.DEFAULT) s.suggestedQuality else quality
        activeQuality = q
        val profile = q.vmxProfile
        if (encoder == 0L || encW != img.width || encH != img.height || encProfile != profile) {
            if (encoder != 0L) OmtNative.nDestroy(encoder)
            encoder = OmtNative.nCreate(img.width, img.height, profile, 709)
            if (encoder == 0L) throw IllegalStateException("libvmx no pudo crear el codificador ${img.width}x${img.height}")
            encW = img.width; encH = img.height; encProfile = profile
            scratch = ByteArray(minOf(OmtConstants.VIDEO_MAX_SIZE, img.width * img.height * 4))
            AppLog.i("OMT: codificador VMX ${img.width}x${img.height} calidad ${q.label} (perfil $profile, ${OmtNative.nThreads(encoder)} hilos)")
        }
        val p = img.planes
        val t0 = System.nanoTime()
        val len = OmtNative.nEncodeYuv420(encoder, p[0].buffer, p[0].rowStride, p[1].buffer, p[2].buffer,
            p[1].rowStride, p[1].pixelStride, scratch, preview)
        encodeNsTotal += System.nanoTime() - t0; encodeCount++
        if (len <= 0) { stats.sendErrors.incrementAndGet(); return }
        s.sendVideo(scratch.copyOf(len), len, preview[0].coerceIn(0, len), img.width, img.height, fps, 1, ptsUs * 10)
    }

    override fun onPcm(buf: ByteBuffer, offset: Int, size: Int, sampleRate: Int, channels: Int, ptsUs: Long) {
        val s = sender ?: return
        if (s.audioReceivers == 0) return
        val n = size / 2
        if (pcm.size < n) pcm = ShortArray(n)
        buf.duplicate().order(ByteOrder.nativeOrder()).apply { position(offset); limit(offset + size) }.asShortBuffer().get(pcm, 0, n)
        if (fpa.size < n * 4) fpa = ByteArray(n * 4)
        s.sendAudio(Fpa1.fromPcm16Interleaved(pcm, n, channels, fpa), sampleRate, channels, ptsUs * 10)
    }

    override fun onTick() {
        val s = sender ?: return
        // Bytes en cada llamada (el bitrate de las estadísticas se mide entre instantáneas de ≥ 0,5 s).
        val b = s.bytesSent.get(); if (b != lastBytes) { stats.onPacket((b - lastBytes).toInt()); lastBytes = b }
        val now = System.nanoTime()
        if (now - lastPollNs < 1_000_000_000L) return
        lastPollNs = now
        val d = s.framesDropped.get(); stats.framesDropped.addAndGet(d - lastDropped); lastDropped = d
        if (encodeCount > 0) { avgEncodeMs = encodeNsTotal / 1e6 / encodeCount; encodeNsTotal = 0; encodeCount = 0 }
        if (lagSkipped > 0) { AppLog.w("OMT: $lagSkipped fotograma(s) sin codificar en 1 s por retraso > ${MAX_LAG_US / 1000} ms (CPU insuficiente)"); lagSkipped = 0 }
        val r = s.videoReceivers
        receivers = r
        stats.clients = r
        val t = s.tally
        tallyText = when { t.program && t.preview -> "PGM+PVW"; t.program -> "PGM"; t.preview -> "PVW"; else -> "" }
        if (r > 0) {
            val msg = "$r receptor(es) OMT · calidad ${activeQuality.label}" + (if (tallyText.isNotEmpty()) " · tally $tallyText" else "")
            setState(SinkState.LIVE, if (state != SinkState.LIVE || msg != lastMsg) msg.also { lastMsg = it } else null)
        } else if (state == SinkState.LIVE) {
            lastMsg = null
            setState(SinkState.WAITING_FOR_RECEIVER, "Sin receptores OMT conectados")
        }
    }
    private var lastMsg: String? = null
    private var lagSkipped = 0L

    private companion object { const val MAX_LAG_US = 150_000L }
}
