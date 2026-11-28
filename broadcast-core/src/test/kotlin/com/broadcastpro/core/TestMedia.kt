package com.broadcastpro.core

import com.broadcastpro.core.aac.Aac
import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.media.VideoConfig
import com.broadcastpro.core.output.StreamHub
import org.junit.Assume
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Material de prueba real: FFmpeg genera un H.264 (libx264, sin B-frames, GOP 30,
 * como el codificador por hardware de Android en modo baja latencia) y un AAC-LC.
 * Las pruebas alimentan el núcleo con esas tramas y usan FFmpeg/FFprobe como receptor.
 */
object TestMedia {
    val dir = File("build/test-media").apply { mkdirs() }
    const val FPS = 30
    const val SECONDS = 8

    fun ffmpegAvailable(): Boolean = try {
        ProcessBuilder("ffmpeg", "-version").redirectErrorStream(true).start().let { it.inputStream.readAllBytes(); it.waitFor() == 0 }
    } catch (_: Exception) { false }

    fun assumeFfmpeg() = Assume.assumeTrue("ffmpeg no instalado: prueba omitida", ffmpegAvailable())

    val h264File: File by lazy {
        val f = File(dir, "video.h264")
        if (!f.exists()) run("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=$FPS",
            "-t", "$SECONDS", "-c:v", "libx264", "-preset", "veryfast", "-profile:v", "high", "-bf", "0", "-g", "$FPS",
            "-pix_fmt", "yuv420p", "-x264-params", "aud=1:repeat-headers=1", "-f", "h264", f.path)
        f
    }

    val aacFile: File by lazy {
        val f = File(dir, "audio.aac")
        if (!f.exists()) run("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "sine=frequency=1000:sample_rate=48000",
            "-ac", "2", "-t", "$SECONDS", "-c:a", "aac", "-b:a", "128k", "-f", "adts", f.path)
        f
    }

    /** Unidades de acceso H.264 (Annex B), separadas por AUD. */
    fun videoAccessUnits(): List<Pair<ByteArray, Boolean>> {
        val nals = H264.splitAnnexB(h264File.readBytes())
        val aus = ArrayList<MutableList<ByteArray>>()
        for (n in nals) {
            if (H264.nalType(n) == H264.NAL_AUD || aus.isEmpty()) aus.add(ArrayList())
            if (H264.nalType(n) != H264.NAL_AUD) aus.last().add(n)
        }
        return aus.filter { it.isNotEmpty() }.map { H264.toAnnexB(it) to H264.containsIdr(it) }
    }

    fun videoConfig(): VideoConfig {
        val nals = H264.splitAnnexB(h264File.readBytes())
        val sps = nals.first { H264.nalType(it) == H264.NAL_SPS }
        val pps = nals.first { H264.nalType(it) == H264.NAL_PPS }
        val (w, h) = H264.parseSpsResolution(sps)
        return VideoConfig(w, h, FPS, sps, pps)
    }

    /** Tramas AAC crudas (sin ADTS). */
    fun audioFrames(): List<ByteArray> {
        val d = aacFile.readBytes()
        val out = ArrayList<ByteArray>()
        var i = 0
        while (i + 7 <= d.size) {
            val len = ((d[i + 3].toInt() and 3) shl 11) or ((d[i + 4].toInt() and 0xFF) shl 3) or ((d[i + 5].toInt() and 0xE0) ushr 5)
            val hdr = if ((d[i + 1].toInt() and 1) == 0) 9 else 7
            out.add(d.copyOfRange(i + hdr, i + len))
            i += len
        }
        return out
    }

    fun audioConfig() = AudioConfig(48000, 2, Aac.audioSpecificConfig(48000, 2))

    /**
     * Entrega todas las tramas al hub en tiempo real (como haría el codificador),
     * con marcas de tiempo en el reloj monotónico común.
     */
    fun feedRealtime(hub: StreamHub, withAudio: Boolean = true) {
        val video = videoAccessUnits()
        val audio = if (withAudio) audioFrames() else emptyList()
        hub.onVideoConfig(videoConfig())
        if (withAudio) hub.onAudioConfig(audioConfig())
        val t0 = System.nanoTime() / 1000 + 50_000
        data class Ev(val pts: Long, val f: EncodedFrame)
        val events = ArrayList<Ev>()
        video.forEachIndexed { i, (d, k) -> val pts = t0 + i * 1_000_000L / FPS; events.add(Ev(pts, EncodedFrame(MediaKind.VIDEO, d, pts, k))) }
        audio.forEachIndexed { i, d -> val pts = t0 + i * 1024L * 1_000_000L / 48000; events.add(Ev(pts, EncodedFrame(MediaKind.AUDIO, d, pts, true))) }
        events.sortBy { it.pts }
        for (e in events) {
            val wait = e.pts - System.nanoTime() / 1000
            if (wait > 0) Thread.sleep(wait / 1000, ((wait % 1000) * 1000).toInt())
            hub.onFrame(e.f)
        }
    }

    fun run(vararg cmd: String, timeoutSec: Long = 60): String {
        val p = ProcessBuilder(*cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val t = Thread { out.append(p.inputStream.bufferedReader().readText()) }.apply { start() }
        if (!p.waitFor(timeoutSec, TimeUnit.SECONDS)) { p.destroyForcibly(); error("Tiempo agotado: ${cmd.joinToString(" ")}") }
        t.join()
        check(p.exitValue() == 0) { "Falló (${p.exitValue()}): ${cmd.joinToString(" ")}\n$out" }
        return out.toString()
    }

    fun start(vararg cmd: String, log: File): Process =
        ProcessBuilder(*cmd).redirectErrorStream(true).redirectOutput(log).start()

    /** Resultado de analizar un archivo recibido con ffprobe. */
    data class Probe(val streams: List<Map<String, String>>, val videoFrames: Int, val audioFrames: Int)

    fun probe(f: File): Probe {
        val s = run("ffprobe", "-v", "error", "-show_entries", "stream=codec_type,codec_name,width,height,sample_rate,channels,start_time,profile", "-of", "compact", f.path)
        val streams = s.lines().filter { it.startsWith("stream|") }.map { l ->
            l.removePrefix("stream|").split("|").associate { kv -> kv.substringBefore("=") to kv.substringAfter("=") }
        }
        fun count(sel: String) = run("ffprobe", "-v", "error", "-select_streams", sel, "-count_packets", "-show_entries", "stream=nb_read_packets", "-of", "csv=p=0", f.path).trim().lines().first().trim().toIntOrNull() ?: 0
        val v = if (streams.any { it["codec_type"] == "video" }) count("v:0") else 0
        val a = if (streams.any { it["codec_type"] == "audio" }) count("a:0") else 0
        return Probe(streams, v, a)
    }

    /** Decodifica el archivo completo y devuelve los errores del decodificador (vacío = sin errores). */
    fun decodeErrors(f: File): String =
        ProcessBuilder("ffmpeg", "-v", "error", "-i", f.path, "-f", "null", "-").redirectErrorStream(true).start()
            .let { val o = it.inputStream.bufferedReader().readText(); it.waitFor(); o.trim() }

    fun freePort(even: Boolean = false): Int {
        if (!even) return java.net.ServerSocket(0).use { it.localPort }
        while (true) {
            val p = 20000 + kotlin.random.Random.nextInt(0, 10000) * 2
            try {
                java.net.DatagramSocket(p).close(); java.net.DatagramSocket(p + 1).close()
                java.net.DatagramSocket(p + 2).close(); java.net.DatagramSocket(p + 3).close()
                return p
            } catch (_: Exception) {}
        }
    }
}
