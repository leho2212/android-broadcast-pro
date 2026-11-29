package com.broadcastpro.core

import com.broadcastpro.core.output.StreamHub
import com.broadcastpro.core.rtp.RtpUdpOutput
import com.broadcastpro.core.rtsp.RtspServer
import com.broadcastpro.core.ts.TsMuxer
import java.io.File
import java.io.FileOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Pruebas de extremo a extremo: el núcleo transmite y FFmpeg recibe por la red local
 * (127.0.0.1), igual que lo haría vMix (que usa FFmpeg internamente para RTSP/SRT/RTP).
 * Se verifica: códecs, resolución, número de tramas recibidas, decodificación sin
 * errores y diferencia de inicio entre audio y vídeo.
 */
class ProtocolIntegrationTest {
    private val out = File("build/test-results/received").apply { mkdirs() }
    private val totalVideo get() = TestMedia.FPS * TestMedia.SECONDS

    private fun report(name: String, p: TestMedia.Probe, errors: String) {
        println("[$name] streams=${p.streams}")
        println("[$name] vídeo=${p.videoFrames} paquetes, audio=${p.audioFrames} paquetes, errores de decodificación='${errors.take(300)}'")
    }

    private fun startDiff(p: TestMedia.Probe): Double {
        val v = p.streams.first { it["codec_type"] == "video" }["start_time"]!!.toDouble()
        val a = p.streams.first { it["codec_type"] == "audio" }["start_time"]!!.toDouble()
        return abs(v - a)
    }

    @Test fun mpegTsMuxerProducesValidStream() {
        TestMedia.assumeFfmpeg()
        val f = File(out, "muxer.ts")
        FileOutputStream(f).use { fos ->
            val mux = TsMuxer({ d, l -> fos.write(d, 0, l) })
            mux.setVideoConfig(TestMedia.videoConfig()); mux.setAudioConfig(TestMedia.audioConfig())
            val v = TestMedia.videoAccessUnits(); val a = TestMedia.audioFrames()
            val ev = v.mapIndexed { i, (d, k) -> Triple(i * 1_000_000L / TestMedia.FPS, 0, Pair(d, k)) } +
                a.mapIndexed { i, d -> Triple(i * 1024L * 1_000_000L / 48000, 1, Pair(d, true)) }
            for ((pts, kind, pr) in ev.sortedBy { it.first }) {
                if (kind == 0) mux.writeVideo(pr.first, pts + 10_000_000, pr.second) else mux.writeAudio(pr.first, pts + 10_000_000)
            }
            mux.flush()
        }
        assertEquals(0L, f.length() % 188, "el TS debe tener paquetes de 188 bytes")
        val p = TestMedia.probe(f)
        val errors = TestMedia.decodeErrors(f)
        report("MPEG-TS", p, errors)
        assertTrue(p.streams.any { it["codec_name"] == "h264" && it["width"] == "1280" && it["height"] == "720" })
        assertTrue(p.streams.any { it["codec_name"] == "aac" && it["sample_rate"] == "48000" && it["channels"] == "2" })
        assertEquals(totalVideo, p.videoFrames)
        assertEquals(TestMedia.audioFrames().size, p.audioFrames)
        assertEquals("", errors)
        assertTrue(startDiff(p) < 0.05, "desfase inicial A/V ${startDiff(p)} s")
    }

    @Test fun mpegTsStartsWithPsiAndIdrEvenIfAudioArrivesFirst() {
        // Tras conectar/reconectar SRT puede llegar audio antes del primer IDR: no debe salir
        // ningún paquete hasta PAT/PMT + IDR.
        val packets = ArrayList<ByteArray>()
        val mux = TsMuxer({ d, l -> var o = 0; while (o < l) { packets.add(d.copyOfRange(o, o + 188)); o += 188 } })
        mux.setVideoConfig(TestMedia.videoConfig()); mux.setAudioConfig(TestMedia.audioConfig())
        val audio = TestMedia.audioFrames()
        val video = TestMedia.videoAccessUnits()
        mux.writeAudio(audio[0], 0)
        mux.writeVideo(video[1].first, 10_000, video[1].second) // fotograma P
        assertEquals(0, packets.size, "no debe emitirse nada antes del primer IDR")
        mux.writeVideo(video[0].first, 33_000, true)
        mux.writeAudio(audio[1], 40_000)
        fun pid(p: ByteArray) = ((p[1].toInt() and 0x1F) shl 8) or (p[2].toInt() and 0xFF)
        assertEquals(0, pid(packets[0]), "el primer paquete debe ser la PAT")
        assertEquals(TsMuxer.PID_PMT, pid(packets[1]), "el segundo paquete debe ser la PMT")
        assertEquals(TsMuxer.PID_VIDEO, pid(packets[2]), "después debe ir el IDR")
    }

    @Test fun rtpUdpWithSdpReceivedByFfmpeg() {
        TestMedia.assumeFfmpeg()
        val port = TestMedia.freePort(even = true)
        val sink = RtpUdpOutput("127.0.0.1", port)
        val hub = StreamHub {}
        hub.onVideoConfig(TestMedia.videoConfig()); hub.onAudioConfig(TestMedia.audioConfig())
        hub.add(sink)
        val sdp = File(out, "rtp.sdp").apply { writeText(sink.buildSdp("127.0.0.1")!!) }
        println(sdp.readText())
        val rec = File(out, "rtp.mkv"); rec.delete()
        val ff = TestMedia.start("ffmpeg", "-y", "-v", "warning", "-protocol_whitelist", "file,udp,rtp", "-reorder_queue_size", "0",
            "-i", sdp.path, "-c", "copy", "-t", "6", rec.path, log = File(out, "rtp-ffmpeg.log"))
        Thread.sleep(1500)
        TestMedia.feedRealtime(hub)
        ff.waitFor(15, java.util.concurrent.TimeUnit.SECONDS); ff.destroy(); ff.waitFor()
        hub.removeAll()
        println(File(out, "rtp-ffmpeg.log").readText().take(2000))
        val p = TestMedia.probe(rec)
        val errors = TestMedia.decodeErrors(rec)
        report("RTP", p, errors)
        assertTrue(p.streams.any { it["codec_name"] == "h264" && it["width"] == "1280" })
        assertTrue(p.streams.any { it["codec_name"] == "aac" })
        assertTrue(p.videoFrames >= 150, "vídeo recibido: ${p.videoFrames}")
        assertEquals("", errors)
        println("[RTP] desfase inicio A/V = ${startDiff(p)} s; estadísticas emisor = ${sink.stats.snapshot()}")
    }

    private fun rtspTest(transport: String) {
        TestMedia.assumeFfmpeg()
        val port = TestMedia.freePort()
        val server = RtspServer(port = port, path = "live", log = { println("[RTSP] $it") })
        val hub = StreamHub {}
        hub.add(server)
        val rec = File(out, "rtsp-$transport.mkv"); rec.delete()
        val feeder = Thread { TestMedia.feedRealtime(hub) }.apply { start() }
        Thread.sleep(500)
        val ff = TestMedia.start("ffmpeg", "-y", "-v", "warning", "-rtsp_transport", transport,
            "-i", "rtsp://127.0.0.1:$port/live", "-c", "copy", "-t", "5", rec.path, log = File(out, "rtsp-$transport-ffmpeg.log"))
        ff.waitFor(20, java.util.concurrent.TimeUnit.SECONDS); ff.destroy(); ff.waitFor()
        feeder.join()
        val snap = server.stats.snapshot()
        hub.removeAll()
        println(File(out, "rtsp-$transport-ffmpeg.log").readText().take(2000))
        val p = TestMedia.probe(rec)
        val errors = TestMedia.decodeErrors(rec)
        report("RTSP/$transport", p, errors)
        assertTrue(p.streams.any { it["codec_name"] == "h264" && it["width"] == "1280" && it["height"] == "720" })
        assertTrue(p.streams.any { it["codec_name"] == "aac" && it["sample_rate"] == "48000" })
        assertTrue(p.videoFrames >= 120, "vídeo recibido: ${p.videoFrames}")
        assertEquals("", errors)
        println("[RTSP/$transport] desfase inicio A/V = ${startDiff(p)} s; estadísticas = $snap")
        assertTrue(startDiff(p) < 0.2, "desfase inicial A/V ${startDiff(p)} s")
    }

    @Test fun rtspServerOverTcpInterleaved() = rtspTest("tcp")
    @Test fun rtspServerOverUdp() = rtspTest("udp")

    @Test fun rtspRejectsWrongPath() {
        val port = TestMedia.freePort()
        val server = RtspServer(port = port, path = "live")
        val hub = StreamHub {}
        hub.add(server)
        java.net.Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("DESCRIBE rtsp://127.0.0.1:$port/otra RTSP/1.0\r\nCSeq: 2\r\n\r\n".toByteArray())
            val line = s.getInputStream().bufferedReader().readLine()
            assertEquals("RTSP/1.0 404 Not Found", line)
        }
        hub.removeAll()
    }

    @Test fun mpegTsOverUdpChunksAre1316Bytes() {
        TestMedia.assumeFfmpeg()
        // Verifica el tamaño de bloque que usa la salida SRT (7 × 188 = 1316).
        val rx = DatagramSocket(InetSocketAddress("127.0.0.1", 0))
        val tx = DatagramSocket()
        val sizes = ArrayList<Int>()
        val mux = TsMuxer({ d, l -> tx.send(DatagramPacket(d, l, rx.localSocketAddress)) })
        mux.setVideoConfig(TestMedia.videoConfig())
        val (au, key) = TestMedia.videoAccessUnits().first()
        mux.writeVideo(au, 0, key)
        rx.soTimeout = 500
        try { while (true) { val p = DatagramPacket(ByteArray(2000), 2000); rx.receive(p); sizes.add(p.length) } } catch (_: Exception) {}
        assertTrue(sizes.isNotEmpty())
        assertTrue(sizes.dropLast(1).all { it == 1316 }, "bloques: $sizes")
        assertTrue(sizes.all { it % 188 == 0 })
    }
}
