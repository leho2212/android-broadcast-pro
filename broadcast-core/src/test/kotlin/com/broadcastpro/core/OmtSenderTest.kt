package com.broadcastpro.core

import com.broadcastpro.core.omt.Fpa1
import com.broadcastpro.core.omt.OmtFrameWriter
import com.broadcastpro.core.omt.OmtMetadata
import com.broadcastpro.core.omt.OmtQuality
import com.broadcastpro.core.omt.OmtSender
import com.broadcastpro.core.omt.omtFullName
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Emisor OMT en Kotlin.
 * - Pruebas de formato: cabeceras y cadenas de control según PROTOCOL.md y libomtnet.
 * - Prueba de integración REAL: el receptor es la biblioteca oficial libomtnet + libvmx (ci/omt-tool, .NET 8).
 *   Se omite si no está OMT_TOOL (la CI la prepara con ci/build_omt_tool.sh).
 */
class OmtSenderTest {
    @Test
    fun cabeceraDeVideoSegunProtocolo() {
        val h = OmtFrameWriter.videoHeaders(12345L, 1000, 0, 1920, 1080, 30000, 1001, 16f / 9, 0, 709)
        assertEquals(48, h.size)
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(1, b.get().toInt())            // versión
        assertEquals(2, b.get().toInt())            // vídeo
        assertEquals(12345L, b.getLong())           // marca de tiempo (100 ns)
        assertEquals(0, b.getShort().toInt())       // metadatos por fotograma
        assertEquals(32 + 1000, b.getInt())         // DataLength incluye la cabecera extendida
        assertEquals(0x31584D56, b.getInt())        // 'VMX1'
        assertEquals(1920, b.getInt()); assertEquals(1080, b.getInt())
        assertEquals(30000, b.getInt()); assertEquals(1001, b.getInt())
        assertEquals(16f / 9, b.getFloat()); assertEquals(0, b.getInt()); assertEquals(709, b.getInt())
    }

    @Test
    fun cabeceraDeAudioYFpa1() {
        val pcm = ShortArray(960 * 2) { i -> if (i % 2 == 0) 16384 else 0 } // canal 1 con señal, canal 2 en silencio
        val p = Fpa1.fromPcm16Interleaved(pcm, pcm.size, 2)
        assertEquals(1, p.activeChannels)
        assertEquals(960, p.samplesPerChannel)
        assertEquals(960 * 4, p.length)            // solo se envía el canal con señal
        assertEquals(0.5f, ByteBuffer.wrap(p.data).order(ByteOrder.LITTLE_ENDIAN).getFloat(0))
        val h = ByteBuffer.wrap(OmtFrameWriter.audioHeaders(0, p.length, 48000, 960, 2, 1)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(4, h.get(1).toInt())
        assertEquals(24 + p.length, h.getInt(12))
        assertEquals(0x31415046, h.getInt(16))     // 'FPA1'
    }

    @Test
    fun cadenasDeControlExactas() {
        assertEquals("<OMTSubscribe Video=\"true\" />", OmtMetadata.SUBSCRIBE_VIDEO)
        assertEquals("<OMTTally Preview=\"false\" Program==\"true\" />", OmtMetadata.TALLY_PROGRAM)
        assertEquals(OmtQuality.HIGH, OmtMetadata.parseSuggestedQuality("<OMTSettings Quality=\"High\" />"))
        assertEquals("PIXEL-8 (Cámara 1)", omtFullName("PIXEL-8", "Cámara 1"))
        assertTrue(omtFullName("EQUIPO", "x".repeat(100)).length <= 63)
    }

    @Test
    fun suscripcionYTallyConUnReceptorTcp() {
        val s = OmtSender(16400, 16600)
        try {
            java.net.Socket("127.0.0.1", s.port).use { sock ->
                sock.getOutputStream().write(OmtFrameWriter.metadata(OmtMetadata.SUBSCRIBE_VIDEO))
                sock.getOutputStream().write(OmtFrameWriter.metadata(OmtMetadata.TALLY_PROGRAM + "\u0000")) // con nulo final
                val deadline = System.currentTimeMillis() + 3000
                while ((s.videoReceivers == 0 || !s.tally.program) && System.currentTimeMillis() < deadline) Thread.sleep(20)
                assertEquals(1, s.videoReceivers)
                assertTrue(s.tally.program)
                // Al conectar, el emisor envía el tally actual (trama de metadatos).
                val inp = DataInputStream(sock.getInputStream())
                val head = ByteArray(16); inp.readFully(head)
                assertEquals(1, head[1].toInt())
            }
        } finally { s.close() }
    }

    @Test
    fun receptorOficialLibomtnetRecibeVideoYAudio() {
        val tool = System.getenv("OMT_TOOL")?.let { File(it) }?.takeIf { File(it, "OmtTool.dll").exists() }
        if (tool == null) { println("OMITIDA: OMT_TOOL no definido (receptor oficial no preparado)"); return }
        val sample = File.createTempFile("bars", ".vmx")
        run(tool, listOf("encode", "1280", "720", "30", sample.path), 60)
        val (vmx, preview) = DataInputStream(sample.inputStream().buffered()).use { d ->
            val len = Integer.reverseBytes(d.readInt()); val prev = Integer.reverseBytes(d.readInt())
            ByteArray(len).also { d.readFully(it) } to prev
        }
        val sender = OmtSender(16400, 16600, log = { println(it) })
        sender.setSenderInfo("Android Broadcast Pro", "Android Broadcast Pro", "prueba")
        // El tally se combina sobre las conexiones abiertas: se anota mientras el receptor está conectado.
        val tallyProgram = java.util.concurrent.atomic.AtomicBoolean(false)
        sender.onChanged = { if (sender.tally.program) tallyProgram.set(true) }
        val proc = ProcessBuilder("dotnet", File(tool, "OmtTool.dll").path, "receive", "omt://127.0.0.1:${sender.port}", "6",
            "1006,360", "90,360").directory(tool).redirectErrorStream(true).start()
        // 30 fps de vídeo y audio 48 kHz estéreo (tono de 1 kHz a −6 dBFS) durante 7 s, con marcas de tiempo comunes.
        val t0 = System.nanoTime()
        var v = 0; var aSamples = 0L
        val spc = 1600
        while (System.nanoTime() - t0 < 7_000_000_000L) {
            val ts = v * 10_000_000L / 30
            sender.sendVideo(vmx, vmx.size, preview, 1280, 720, 30, 1, ts)
            v++
            while (aSamples * 30 < v.toLong() * 48000) {
                val pcm = ShortArray(spc * 2) { i -> (sin(2 * PI * 1000 * (aSamples + i / 2) / 48000) * 16384).toInt().toShort() }
                sender.sendAudio(Fpa1.fromPcm16Interleaved(pcm, pcm.size, 2), 48000, 2, aSamples * 10_000_000L / 48000)
                aSamples += spc
            }
            val next = t0 + v * 1_000_000_000L / 30
            while (System.nanoTime() < next) Thread.sleep(1)
        }
        val out = proc.inputStream.bufferedReader().readText()
        proc.waitFor(20, TimeUnit.SECONDS)
        sender.close()
        println(out)
        val r = Regex("OMT_RESULT video=(\\d+) (\\d+)x(\\d+).*audio=(\\d+) sr=(\\d+) canales=(\\d+) pico_audio=([0-9.]+)").find(out)
            ?: error("El receptor oficial no devolvió resultado:\n$out")
        val (video, w, h, audio, sr, ch, peak) = r.destructured
        assertTrue(video.toInt() >= 120, "fotogramas de vídeo recibidos: $video")
        assertEquals("1280", w); assertEquals("720", h)
        assertTrue(audio.toInt() >= 100, "bloques de audio recibidos: $audio")
        assertEquals("48000", sr); assertEquals("2", ch)
        assertTrue(peak.toDouble() in 0.4..0.6, "pico de audio $peak (esperado ≈ 0,5)")
        val red = Regex("OMT_COLOR 1006,360 RGB=(\\d+),(\\d+),(\\d+)").find(out)!!.destructured.toList().map { it.toInt() }
        assertTrue(red[0] > 150 && red[1] < 60 && red[2] < 60, "barra roja decodificada RGB=$red")
        val gray = Regex("OMT_COLOR 90,360 RGB=(\\d+),(\\d+),(\\d+)").find(out)!!.destructured.toList().map { it.toInt() }
        assertTrue(gray.all { it in 170..215 }, "barra gris decodificada RGB=$gray")
        assertTrue(out.contains("OMTInfo"), "el receptor debe recibir la información del emisor")
        assertTrue(tallyProgram.get(), "el emisor debe recibir el tally de programa del receptor")
    }

    private fun run(tool: File, args: List<String>, timeoutS: Long): String {
        val p = ProcessBuilder(listOf("dotnet", File(tool, "OmtTool.dll").path) + args).directory(tool).redirectErrorStream(true).start()
        val o = p.inputStream.bufferedReader().readText()
        check(p.waitFor(timeoutS, TimeUnit.SECONDS) && p.exitValue() == 0) { "OmtTool ${args.first()} falló:\n$o" }
        println(o.trim())
        return o
    }
}
