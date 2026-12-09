package com.broadcastpro.core

import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.media.EncodedFrame
import com.broadcastpro.core.media.MediaKind
import com.broadcastpro.core.media.VideoConfig
import com.broadcastpro.core.net.AdaptiveBitrate
import com.broadcastpro.core.output.SinkState
import com.broadcastpro.core.output.StreamHub
import com.broadcastpro.core.rtmp.RtmpOutput
import com.broadcastpro.core.rtmp.RtmpTarget
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Calidad automática de extremo a extremo con una red real limitada: RtmpOutput publica en FFmpeg a través de un proxy
 * TCP que limita la subida a 800 kbps durante 12 s y después deja pasar todo. El «codificador» simulado genera el
 * tamaño de fotograma que corresponde al bitrate que decide [AdaptiveBitrate] (H.264 real + relleno NAL 12).
 * Se exige que baje con la red limitada, que vuelva a subir cuando la red mejora y que la publicación no se corte.
 */
class AdaptiveBitrateRtmpTest {
    private val out = File("build/test-results/received").apply { mkdirs() }

    /** Proxy con la subida limitada a [kbps] durante [limitedMs] (búferes pequeños, como una red móvil real). */
    private fun throttleProxy(dest: Int, kbps: Int, limitedMs: Long): Int {
        val server = ServerSocket(0)
        Thread {
            server.use { ss ->
                val c = ss.accept().apply { receiveBufferSize = 16 * 1024 }
                val u = Socket("127.0.0.1", dest)
                val t0 = System.currentTimeMillis()
                val up = Thread {
                    val buf = ByteArray(2048)
                    try {
                        val i = c.getInputStream(); val o = u.getOutputStream()
                        while (true) {
                            val n = i.read(buf); if (n < 0) break
                            o.write(buf, 0, n)
                            if (System.currentTimeMillis() - t0 < limitedMs) Thread.sleep(n * 8L / kbps.coerceAtLeast(1))
                        }
                    } catch (_: Exception) {}
                    try { u.shutdownOutput() } catch (_: Exception) {}
                }.apply { isDaemon = true; start() }
                try { u.getInputStream().copyTo(c.getOutputStream()) } catch (_: Exception) {}
                up.join(); c.close(); u.close()
            }
        }.apply { isDaemon = true; start() }
        return server.localPort
    }

    @Test fun lowersOnSlowNetworkAndRecovers() {
        TestMedia.assumeFfmpeg()
        // Vídeo base muy comprimido (≈ 150 kbps); el resto del bitrate se rellena con NAL de relleno.
        val src = File(TestMedia.dir, "abr-base.h264")
        if (!src.exists()) TestMedia.run("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=size=320x180:rate=30",
            "-t", "8", "-c:v", "libx264", "-preset", "veryfast", "-b:v", "120k", "-bf", "0", "-g", "30",
            "-pix_fmt", "yuv420p", "-x264-params", "aud=1:repeat-headers=1", "-f", "h264", src.path)
        val nals = H264.splitAnnexB(src.readBytes())
        val aus = ArrayList<MutableList<ByteArray>>()
        for (n in nals) {
            if (H264.nalType(n) == H264.NAL_AUD || aus.isEmpty()) aus.add(ArrayList())
            if (H264.nalType(n) != H264.NAL_AUD) aus.last().add(n)
        }
        val frames = aus.filter { it.isNotEmpty() }.map { H264.toAnnexB(it) to H264.containsIdr(it) }
        val sps = nals.first { H264.nalType(it) == H264.NAL_SPS }; val pps = nals.first { H264.nalType(it) == H264.NAL_PPS }
        val (w, h) = H264.parseSpsResolution(sps)

        val port = TestMedia.freePort()
        val rec = File(out, "rtmp-abr.flv"); rec.delete()
        val ff = TestMedia.start("ffmpeg", "-y", "-v", "info", "-listen", "1", "-i", "rtmp://127.0.0.1:$port/live2/abr",
            "-c", "copy", rec.path, log = File(out, "rtmp-abr-ffmpeg.log"))
        Thread.sleep(1500)
        val limitedMs = 12_000L
        val proxy = throttleProxy(port, 800, limitedMs)
        val sink = RtmpOutput("Prueba calidad automática", RtmpTarget("rtmp://127.0.0.1:$proxy/live2", "abr"),
            socketFactory = { Socket().apply { sendBufferSize = 16 * 1024 } }, log = { println(it) })
        val hub = StreamHub {}
        hub.onVideoConfig(VideoConfig(w, h, 30, sps, pps))
        hub.add(sink)
        val t0 = System.currentTimeMillis()
        while (sink.state != SinkState.LIVE && System.currentTimeMillis() - t0 < 8000) Thread.sleep(50)
        assertEquals(SinkState.LIVE, sink.state)

        val abr = AdaptiveBitrate(maxKbps = 3000)
        val history = ArrayList<String>()
        var minKbps = abr.currentKbps
        var raisedAfterLimit = false
        var prevDropped = 0L; var prevRec = 0L
        val start = System.currentTimeMillis()
        val ptsStart = System.nanoTime() / 1000
        var i = 0
        var nextTick = start + 1000
        while (System.currentTimeMillis() - start < 32_000) {
            val (d, key) = frames[i % frames.size]
            // Tamaño de fotograma según el bitrate actual (más grande en los fotogramas clave, como un codificador real).
            val target = abr.currentKbps * 1000 / 8 / 30 * (if (key) 3 else 1)
            val pad = (target - d.size).coerceAtLeast(0)
            val data = if (pad > 8) d + byteArrayOf(0, 0, 0, 1, 0x0C) + ByteArray(pad) { 0xFF.toByte() } + byteArrayOf(0x80.toByte()) else d
            val pts = ptsStart + i * 1_000_000L / 30
            hub.onFrame(EncodedFrame(MediaKind.VIDEO, data, pts, key))
            i++
            val now = System.currentTimeMillis()
            if (now >= nextTick) {
                nextTick += 1000
                val s = sink.stats.snapshot()
                val sample = AdaptiveBitrate.Sample(backlogMs = s.backlogMs, droppedFrames = s.framesDropped - prevDropped,
                    reconnects = s.reconnects - prevRec, throughputKbps = s.bitrateBps / 1000, live = sink.state == SinkState.LIVE)
                prevDropped = s.framesDropped; prevRec = s.reconnects
                val ch = abr.update(now, listOf(sample))
                val line = "t=%2d s  %s  retraso=%d ms  caudal=%d kbps  descartes=%d → %d kbps%s".format((now - start) / 1000, abr.health,
                    s.backlogMs, s.bitrateBps / 1000, sample.droppedFrames, abr.currentKbps, ch?.let { " (${it.reason})" } ?: "")
                println(line); history.add(line)
                minKbps = minOf(minKbps, abr.currentKbps)
                if (now - start > limitedMs && ch != null && ch.kbps > minKbps) raisedAfterLimit = true
            }
            val wait = (start + i * 1000L / 30) - System.currentTimeMillis()
            if (wait > 0) Thread.sleep(wait)
        }
        val endState = sink.state
        val reconnects = sink.stats.reconnects.get()
        hub.removeAll()
        ff.waitFor(15, TimeUnit.SECONDS); ff.destroy(); ff.waitFor()
        val p = TestMedia.probe(rec)
        println("[CALIDAD AUTO] mínimo=$minKbps kbps, final=${abr.currentKbps} kbps, reconexiones=$reconnects, vídeo recibido=${p.videoFrames}")
        assertTrue(minKbps <= 1000, "no bajó con la red limitada a 800 kbps (mínimo $minKbps kbps)")
        assertTrue(raisedAfterLimit, "no volvió a subir al quitar el límite")
        assertEquals(SinkState.LIVE, endState, "la publicación se cortó")
        assertEquals(0L, reconnects, "hubo reconexiones")
        assertTrue(p.videoFrames > 30 * 20, "vídeo recibido: ${p.videoFrames}")
    }
}
