package com.broadcastpro.core

import com.broadcastpro.core.video.MixerClock
import com.broadcastpro.core.video.PipLayout
import com.broadcastpro.core.video.PipPosition
import com.broadcastpro.core.video.PixelRect
import com.broadcastpro.core.video.SceneState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SceneTest {
    @Test fun pipEnCadaEsquinaHorizontal() {
        // 1280x720, 30 %: 384x216, margen 3 % de 720 = 22 px
        assertEquals(PixelRect(874, 22, 384, 216), PipLayout.pipRect(1280, 720, PipPosition.TOP_RIGHT, 0.30f))
        assertEquals(PixelRect(22, 22, 384, 216), PipLayout.pipRect(1280, 720, PipPosition.TOP_LEFT, 0.30f))
        assertEquals(PixelRect(22, 482, 384, 216), PipLayout.pipRect(1280, 720, PipPosition.BOTTOM_LEFT, 0.30f))
        assertEquals(PixelRect(874, 482, 384, 216), PipLayout.pipRect(1280, 720, PipPosition.BOTTOM_RIGHT, 0.30f))
    }

    @Test fun pipVerticalConservaLaProporcionDeLaSalida() {
        val r = PipLayout.pipRect(720, 1280, PipPosition.BOTTOM_RIGHT, 0.40f)
        assertEquals(288, r.width); assertEquals(512, r.height)
        assertEquals(720 - 22 - 288, r.x); assertEquals(1280 - 22 - 512, r.y)
        assertEquals(22, r.glY(1280)) // abajo a la derecha → y de OpenGL = margen
    }

    @Test fun tamanoLimitado() {
        assertEquals(PipLayout.MIN_SIZE, PipLayout.clampSize(0.01f))
        assertEquals(PipLayout.MAX_SIZE, PipLayout.clampSize(0.9f))
        assertEquals(0.5f, SceneState().withPipSize(0.7f).pipSize)
        val big = PipLayout.pipRect(1920, 1080, PipPosition.TOP_LEFT, 0.5f)
        assertTrue(big.x + big.width <= 1920 && big.y + big.height <= 1080)
    }

    @Test fun posicionesEnCiclo() {
        var p = PipPosition.TOP_LEFT
        val seen = mutableSetOf<PipPosition>()
        repeat(4) { seen += p; p = p.next() }
        assertEquals(PipPosition.values().toSet(), seen)
        assertEquals(PipPosition.TOP_LEFT, p)
    }

    @Test fun intercambioDeFuentes() {
        val s = SceneState(program = 0, pip = true)
        assertEquals(1, s.secondary)
        assertEquals(1, s.swapped().program)
        assertEquals(0, s.swapped().secondary)
        assertTrue(s.swapped().pip)
    }

    @Test fun imagenDeEsperaCompletaSinDeformar() {
        assertEquals(PixelRect(0, 0, 1280, 720), PipLayout.containRect(1920, 1080, 1280, 720))
        // Imagen 16:9 en salida vertical 9:16: ocupa todo el ancho, centrada, con bandas arriba y abajo.
        val r = PipLayout.containRect(1920, 1080, 720, 1280)
        assertEquals(720, r.width); assertEquals(405, r.height); assertEquals(0, r.x); assertEquals((1280 - 405) / 2, r.y)
        // Imagen cuadrada en 16:9: bandas a los lados.
        val q = PipLayout.containRect(1000, 1000, 1280, 720)
        assertEquals(PixelRect(280, 0, 720, 720), q)
    }

    @Test fun relojSinSaltosEntreStandbyYEnVivo() {
        val period = 33_333_333L
        val c = MixerClock(period)
        var now = 10_000_000_000L
        val out = mutableListOf<Long>()
        // En vivo: marcas del sensor 40 ms antes de componer.
        repeat(30) { out += c.onSourceFrame(now - 40_000_000L, now); now += period }
        assertTrue(c.captureLatencyNs in 39_000_000L..41_000_000L)
        // STANDBY: el compositor entrega fotogramas por su cuenta.
        repeat(30) { out += c.onTick(now); now += period }
        // Vuelta a EN VIVO.
        repeat(30) { out += c.onSourceFrame(now - 40_000_000L, now); now += period }
        for (i in 1 until out.size) {
            val d = out[i] - out[i - 1]
            assertTrue(d > 0, "marca no creciente en $i")
            assertTrue(d in period - 2_000_000L..period + 2_000_000L, "salto de ${d / 1e6} ms en $i")
        }
    }

    @Test fun relojMarcasNuncaRepetidas() {
        val c = MixerClock(33_333_333L)
        val a = c.onSourceFrame(1_000_000_000L, 1_000_000_000L)
        val b = c.onSourceFrame(1_000_000_000L, 1_000_000_000L) // misma marca (fotograma repetido)
        val t = c.onTick(1_000_000_000L)
        assertTrue(b > a && t > b)
        // Marca de origen inválida (0): se usa la hora actual.
        val z = c.onSourceFrame(0, 2_000_000_000L)
        assertTrue(z > t && z <= 2_000_000_000L)
    }

    @Test fun relojPideFotogramaSinImagenNueva() {
        val c = MixerClock(33_333_333L)
        assertFalse(c.tickDue(1_030_000_000L, 1_000_000_000L))
        assertTrue(c.tickDue(1_050_000_000L, 1_000_000_000L))
    }
}
