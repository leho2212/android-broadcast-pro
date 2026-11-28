package com.broadcastpro.app.encode

import android.os.SystemClock
import kotlin.math.abs

/**
 * Reloj común de audio y vídeo: microsegundos de CLOCK_MONOTONIC (System.nanoTime).
 *
 * Las marcas de tiempo del vídeo vienen del sensor de la cámara, que según el
 * fabricante usan CLOCK_MONOTONIC o CLOCK_BOOTTIME (SENSOR_INFO_TIMESTAMP_SOURCE).
 * La primera trama decide qué reloj usa la fuente y se convierte al monotónico,
 * de modo que audio y vídeo quedan en la misma base y no se desfasan.
 */
object MediaClock {
    fun nowUs(): Long = System.nanoTime() / 1000

    class SourceAligner {
        private var offsetUs: Long? = null

        fun toCommonUs(sourceUs: Long): Long {
            val off = offsetUs ?: run {
                val mono = System.nanoTime() / 1000
                val boot = SystemClock.elapsedRealtimeNanos() / 1000
                val o = if (abs(sourceUs - mono) <= abs(sourceUs - boot)) 0L else mono - boot
                offsetUs = o
                o
            }
            return sourceUs + off
        }

        fun reset() { offsetUs = null }
    }
}
