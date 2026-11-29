package com.broadcastpro.core

import com.broadcastpro.core.media.AudioConfig
import com.broadcastpro.core.media.VideoConfig
import com.broadcastpro.core.ts.TsMuxer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Tras conectar o reconectar, el flujo TS debe empezar por PAT/PMT y un IDR, nunca por audio o vídeo no clave. */
class TsMuxerStartTest {
    private val sps = byteArrayOf(0x67, 0x64, 0x00, 0x1F, 0xAC.toByte(), 0x2B)
    private val pps = byteArrayOf(0x68, 0xEE.toByte(), 0x3C, 0x80.toByte())
    private val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x88.toByte(), 1, 2, 3)
    private val pFrame = byteArrayOf(0, 0, 0, 1, 0x41, 0x9A.toByte(), 1, 2, 3)

    private fun pids(bytes: List<ByteArray>): List<Int> = bytes.flatMap { c ->
        (0 until c.size / 188).map { i -> ((c[i * 188 + 1].toInt() and 0x1F) shl 8) or (c[i * 188 + 2].toInt() and 0xFF) }
    }

    @Test fun `no emite audio ni P antes del primer IDR, tambien tras reset`() {
        val out = ArrayList<ByteArray>()
        val mux = TsMuxer({ d, l -> out.add(d.copyOf(l)) })
        mux.setVideoConfig(VideoConfig(1280, 720, 30, sps, pps, 4_000_000))
        mux.setAudioConfig(AudioConfig(48000, 2, byteArrayOf(0x11, 0x90.toByte()), 128_000))
        repeat(2) { round ->
            out.clear()
            mux.writeAudio(ByteArray(20), 1_000L)
            mux.writeVideo(pFrame, 2_000L, false)
            assertTrue(out.isEmpty(), "ronda $round: se emitieron datos antes del IDR")
            mux.writeVideo(idr, 33_000L, true)
            mux.writeAudio(ByteArray(20), 34_000L)
            val p = pids(out)
            assertEquals(0, p.first(), "ronda $round: el primer paquete debe ser la PAT")
            assertEquals(TsMuxer.PID_PMT, p[1])
            assertTrue(p.indexOf(TsMuxer.PID_VIDEO) < p.indexOf(TsMuxer.PID_AUDIO))
            mux.reset()
        }
    }
}
