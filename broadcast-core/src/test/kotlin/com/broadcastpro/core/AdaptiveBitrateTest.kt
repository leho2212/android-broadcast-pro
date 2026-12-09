package com.broadcastpro.core

import com.broadcastpro.core.net.AdaptiveBitrate
import com.broadcastpro.core.net.AdaptiveBitrate.Sample
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AdaptiveBitrateTest {
    private val ok = listOf(Sample(backlogMs = 50))

    @Test fun staysAtMaxWhenNetworkIsGood() {
        val a = AdaptiveBitrate(8000)
        for (t in 0..120) assertNull(a.update(t * 1000L, ok))
        assertEquals(8000, a.currentKbps)
    }

    @Test fun dropsFastOnSaturationAndUsesMeasuredThroughput() {
        val a = AdaptiveBitrate(8000)
        val c = a.update(1000, listOf(Sample(backlogMs = 2500, droppedFrames = 12, throughputKbps = 3000)))!!
        assertEquals(2700, c.kbps) // 90 % de lo que la red está aceptando
        assertEquals(AdaptiveBitrate.Health.SEVERE, a.health)
    }

    @Test fun mildCongestionStepsDownAndIsRateLimited() {
        val a = AdaptiveBitrate(8000)
        assertEquals(6400, a.update(1000, listOf(Sample(backlogMs = 800)))!!.kbps)
        assertNull(a.update(2000, listOf(Sample(backlogMs = 800)))) // como mucho cada 2 s
        assertEquals(5120, a.update(3000, listOf(Sample(backlogMs = 800)))!!.kbps)
    }

    @Test fun recoversToMaxWhenNetworkImproves() {
        val a = AdaptiveBitrate(8000)
        a.update(0, listOf(Sample(backlogMs = 3000, droppedFrames = 5)))
        val low = a.currentKbps
        var t = 1000L
        while (a.currentKbps < 8000 && t < 600_000) { a.update(t, ok); t += 1000 }
        assertTrue(low < 8000)
        assertEquals(8000, a.currentKbps)
    }

    @Test fun hysteresisAfterFailedIncrease() {
        val a = AdaptiveBitrate(8000)
        a.update(0, listOf(Sample(backlogMs = 3000, droppedFrames = 1))) // 4800
        var t = 1000L
        while (a.currentKbps == 4800) { a.update(t, ok); t += 1000 } // sube tras 8 s
        val raised = a.currentKbps
        assertTrue(raised > 4800)
        a.update(t, listOf(Sample(backlogMs = 900))); t += 1000 // la subida no aguanta
        assertEquals(16_000, a.holdMs)
        // Durante 60 s no vuelve a pasar del 95 % del nivel que falló.
        val until = t + 55_000
        while (t < until) { a.update(t, ok); t += 1000 }
        assertTrue(a.currentKbps < raised)
    }

    @Test fun neverBelowMinimumAndIgnoresWaitingOutputs() {
        val a = AdaptiveBitrate(4000)
        repeat(30) { a.update(it * 1000L, listOf(Sample(backlogMs = 5000, droppedFrames = 3))) }
        assertEquals(a.minKbps, a.currentKbps)
        assertEquals(AdaptiveBitrate.Health.NEUTRAL, a.classify(listOf(Sample(backlogMs = 0, live = false))))
        assertEquals(AdaptiveBitrate.Health.CONGESTED, a.classify(listOf(Sample(backlogMs = 0, lossRatio = 0.05))))
    }
}
