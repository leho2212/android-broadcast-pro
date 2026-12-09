package com.broadcastpro.core

import com.broadcastpro.core.video.Framing
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FramingTest {
    private fun apply(m: FloatArray, u: Float, v: Float) = (m[0] * u + m[4] * v + m[12]) to (m[1] * u + m[5] * v + m[13])

    @Test fun verticalFromLandscapeCropsCenterWidth() {
        val (sx, sy) = Framing.cropScale(1920, 1080, 1080, 1920)
        assertEquals(0.3164f, sx, 0.001f)
        assertEquals(1f, sy)
        // Bordes de la salida → zona central del origen (sin deformar: 0,316 · 1920 / 1080 = 9/16).
        val m = Framing.cropMatrix(sx, sy)
        val (u0, v0) = apply(m, 0f, 0f); val (u1, v1) = apply(m, 1f, 1f)
        assertEquals(0.3418f, u0, 0.001f); assertEquals(0.6582f, u1, 0.001f)
        assertEquals(0f, v0); assertEquals(1f, v1)
        assertEquals(9.0 / 16, ((u1 - u0) * 1920 / ((v1 - v0) * 1080)).toDouble(), 0.002)
    }

    @Test fun sameAspectUsesWholeImage() {
        assertEquals(1f to 1f, Framing.cropScale(1920, 1080, 1280, 720))
        assertEquals(1f to 1f, Framing.cropScale(1080, 1920, 720, 1280))
    }

    @Test fun landscapeFromPortraitCropsCenterHeight() {
        val (sx, sy) = Framing.cropScale(1080, 1920, 1920, 1080)
        assertEquals(1f, sx); assertEquals(0.3164f, sy, 0.001f)
    }

    @Test fun multiplyComposesFlipAndCrop() {
        val flip = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)
        val m = Framing.multiply(flip, Framing.cropMatrix(0.5f, 1f))
        val (u, v) = apply(m, 0f, 0f)
        assertEquals(0.25f, u); assertEquals(1f, v)
        val (u2, v2) = apply(m, 1f, 1f)
        assertEquals(0.75f, u2); assertEquals(0f, v2)
    }

    @Test fun detectsCameraRotation() {
        // Giro de 90° típico de la cámara trasera (sensor a 90°), con inversión vertical.
        val rot90 = floatArrayOf(0f, -1f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)
        assertTrue(Framing.swapsAxes(rot90))
        assertFalse(Framing.swapsAxes(floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 0f, 0f, 0f, 1f, 0f, 0f, 1f, 0f, 1f)))
        assertEquals(1080 to 1920, Framing.contentAspect(1920, 1080, true))
    }

    @Test fun bitrateAndUpscale() {
        assertEquals(3556, Framing.scaledBitrateKbps(8000, 1920, 1080, 720, 1280))
        assertEquals(8000, Framing.scaledBitrateKbps(8000, 1920, 1080, 1080, 1920))
        // Con una fuente 4K el recorte vertical 1080x1920 no pierde nitidez; con 1080p sí (≈ 1,78×).
        assertTrue(Framing.upscale(3840, 2160, 1080, 1920) <= 1f)
        assertEquals(1.778f, Framing.upscale(1920, 1080, 1080, 1920), 0.01f)
        assertEquals(1.185f, Framing.upscale(1920, 1080, 720, 1280), 0.01f)
    }
}
