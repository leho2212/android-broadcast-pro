package com.broadcastpro.core

import com.broadcastpro.core.output.SinkState
import com.broadcastpro.core.output.StreamHub
import com.broadcastpro.core.rtmp.Amf0
import com.broadcastpro.core.rtmp.RtmpOutput
import com.broadcastpro.core.rtmp.RtmpTarget
import java.io.File
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RTMP y RTMPS reales contra FFmpeg en modo servidor (`-listen 1`), que hace de plataforma de destino.
 * Comprueba códecs, resolución, número de tramas y decodificación sin errores.
 */
class RtmpIntegrationTest {
    private val out = File("build/test-results/received").apply { mkdirs() }

    /**
     * FFmpeg recibe RTMP sin cifrar. Para RTMPS ([tls] no nulo) se interpone un terminador TLS en Java, como el
     * frontal TLS de una plataforma: el cliente habla RTMPS y FFmpeg recibe el RTMP descifrado.
     */
    private fun publishTo(scheme: String, tls: SSLContext?, ssl: javax.net.ssl.SSLSocketFactory?): File {
        val port = TestMedia.freePort()
        val rec = File(out, "rtmp-$scheme.flv"); rec.delete()
        val log = File(out, "rtmp-$scheme-ffmpeg.log")
        val ff = TestMedia.start("ffmpeg", "-y", "-v", "info", "-listen", "1", "-i", "rtmp://127.0.0.1:$port/live2/clave-secreta",
            "-c", "copy", rec.path, log = log)
        Thread.sleep(1500)
        var clientPort = port
        if (tls != null) {
            val server = tls.serverSocketFactory.createServerSocket(0)
            clientPort = server.localPort
            Thread {
                server.use { ss ->
                    val c = ss.accept()
                    val u = java.net.Socket("127.0.0.1", port)
                    val a = Thread { try { c.getInputStream().copyTo(u.getOutputStream()) } catch (_: Exception) {}; try { u.shutdownOutput() } catch (_: Exception) {} }.apply { start() }
                    try { u.getInputStream().copyTo(c.getOutputStream()) } catch (_: Exception) {}
                    a.join(); c.close(); u.close()
                }
            }.apply { isDaemon = true; start() }
        }
        val sink = RtmpOutput("YouTube (prueba)", RtmpTarget("$scheme://127.0.0.1:$clientPort/live2", "clave-secreta"),
            log = { println(it) }, sslFactory = ssl)
        val hub = StreamHub {}
        hub.onVideoConfig(TestMedia.videoConfig()); hub.onAudioConfig(TestMedia.audioConfig())
        hub.add(sink)
        val t0 = System.currentTimeMillis()
        while (sink.state != SinkState.LIVE && System.currentTimeMillis() - t0 < 8000) Thread.sleep(50)
        assertEquals(SinkState.LIVE, sink.state, "la salida no llegó a publicar")
        TestMedia.feedRealtime(hub)
        Thread.sleep(500)
        val state = sink.state
        hub.removeAll()
        ff.waitFor(15, TimeUnit.SECONDS); ff.destroy(); ff.waitFor()
        println(log.readText().takeLast(1500))
        assertEquals(SinkState.STOPPED, sink.state)
        println("Estado antes de parar: $state; reconexiones=${sink.stats.reconnects.get()}")
        return rec
    }

    private fun check(rec: File, name: String) {
        val p = TestMedia.probe(rec)
        val errors = TestMedia.decodeErrors(rec)
        println("[$name] ${p.streams} vídeo=${p.videoFrames} audio=${p.audioFrames} errores='${errors.take(300)}'")
        assertTrue(p.streams.any { it["codec_name"] == "h264" && it["width"] == "1280" && it["height"] == "720" })
        assertTrue(p.streams.any { it["codec_name"] == "aac" && it["sample_rate"] == "48000" && it["channels"] == "2" })
        // La salida empieza en el primer IDR tras conectar: como mucho se pierde el primer GOP (1 s).
        assertTrue(p.videoFrames >= TestMedia.FPS * (TestMedia.SECONDS - 1), "vídeo recibido: ${p.videoFrames}")
        assertTrue(p.audioFrames >= TestMedia.audioFrames().size * (TestMedia.SECONDS - 1) / TestMedia.SECONDS, "audio recibido: ${p.audioFrames}")
        assertEquals("", errors)
    }

    @Test fun rtmpPublishReceivedByFfmpeg() {
        TestMedia.assumeFfmpeg()
        check(publishTo("rtmp", null, null), "RTMP")
    }

    @Test fun rtmpsPublishReceivedByFfmpeg() {
        TestMedia.assumeFfmpeg()
        val key = File(out, "tls.key"); val crt = File(out, "tls.crt")
        val p12 = File(out, "tls.p12")
        TestMedia.run("openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", key.path, "-out", crt.path,
            "-days", "1", "-subj", "/CN=127.0.0.1", "-addext", "subjectAltName=IP:127.0.0.1")
        TestMedia.run("openssl", "pkcs12", "-export", "-in", crt.path, "-inkey", key.path, "-out", p12.path, "-passout", "pass:prueba")
        val serverKs = KeyStore.getInstance("PKCS12").apply { load(p12.inputStream(), "prueba".toCharArray()) }
        val kmf = javax.net.ssl.KeyManagerFactory.getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm()).apply { init(serverKs, "prueba".toCharArray()) }
        val serverCtx = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        // El cliente confía solo en este certificado (en el teléfono se usa la validación normal del sistema).
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null); setCertificateEntry("prueba", CertificateFactory.getInstance("X.509").generateCertificate(crt.inputStream()))
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        check(publishTo("rtmps", serverCtx, ctx.socketFactory), "RTMPS")
    }

    @Test fun targetParsingAndValidation() {
        val yt = RtmpTarget("rtmp://a.rtmp.youtube.com/live2", "k")
        assertEquals("live2", yt.app); assertEquals(1935, yt.port); assertEquals("rtmp://a.rtmp.youtube.com/live2", yt.tcUrl)
        val fb = RtmpTarget("rtmps://live-api-s.facebook.com:443/rtmp/", "k")
        assertEquals("rtmp", fb.app); assertEquals(443, fb.port); assertTrue(fb.secure)
        assertNull(RtmpTarget.validate("rtmps://live-api-s.facebook.com:443/rtmp/", "abc"))
        assertNotNull(RtmpTarget.validate("http://x/y", "abc"))
        assertNotNull(RtmpTarget.validate("rtmp://x", "abc"))
        assertNotNull(RtmpTarget.validate("rtmp://x/live", ""))
        assertTrue(!yt.safeDescription.contains("k@"))
    }

    @Test fun amf0RoundTrip() {
        val v = Amf0.decode(Amf0.encode("_result", 1.0, mapOf("fmsVer" to "FMS/3"), mapOf("code" to "NetConnection.Connect.Success", "level" to "status")))
        assertEquals("_result", v[0]); assertEquals(1.0, v[1])
        assertEquals("NetConnection.Connect.Success", (v[3] as Map<*, *>)["code"])
    }
}
