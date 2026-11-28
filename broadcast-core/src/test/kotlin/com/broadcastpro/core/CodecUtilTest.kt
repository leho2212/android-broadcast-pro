package com.broadcastpro.core

import com.broadcastpro.core.aac.Aac
import com.broadcastpro.core.h264.H264
import com.broadcastpro.core.ts.Crc32Mpeg
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class CodecUtilTest {
    @Test fun splitAnnexBWithMixedStartCodes() {
        val d = byteArrayOf(0, 0, 0, 1, 0x67, 1, 2, 0, 0, 1, 0x68, 3, 0, 0, 0, 1, 0x65, 9, 9)
        val nals = H264.splitAnnexB(d)
        assertEquals(3, nals.size)
        assertEquals(listOf(7, 8, 5), nals.map { H264.nalType(it) })
        assertContentEquals(byteArrayOf(0x67, 1, 2), nals[0])
    }

    @Test fun audioSpecificConfigAacLc48kStereo() {
        // 48 kHz estéreo AAC-LC = 0x11 0x90 (valor de referencia conocido)
        assertContentEquals(byteArrayOf(0x11, 0x90.toByte()), Aac.audioSpecificConfig(48000, 2))
        assertEquals(48000 to 2, Aac.parseAudioSpecificConfig(byteArrayOf(0x11, 0x90.toByte())))
        assertContentEquals(byteArrayOf(0x12, 0x10), Aac.audioSpecificConfig(44100, 2))
    }

    @Test fun adtsHeaderMatchesFfmpeg() {
        TestMedia.assumeFfmpeg()
        val d = TestMedia.aacFile.readBytes()
        val len = ((d[3].toInt() and 3) shl 11) or ((d[4].toInt() and 0xFF) shl 3) or ((d[5].toInt() and 0xE0) ushr 5)
        val ours = Aac.adtsHeader(len - 7, 48000, 2)
        // Se comparan los campos fijos y la longitud (FFmpeg puede variar el buffer fullness).
        assertContentEquals(d.copyOfRange(0, 5), ours.copyOfRange(0, 5))
    }

    @Test fun crc32MpegKnownVector() {
        // CRC-32/MPEG-2 de "123456789" = 0x0376E6E7
        assertEquals(0x0376E6E7, Crc32Mpeg.compute("123456789".toByteArray(), 0, 9))
    }

    @Test fun spsResolutionFromRealStream() {
        TestMedia.assumeFfmpeg()
        val cfg = TestMedia.videoConfig()
        assertEquals(1280, cfg.width)
        assertEquals(720, cfg.height)
        assertEquals("64001F", H264.profileLevelId(cfg.sps)) // High, nivel 3.1
    }
}
