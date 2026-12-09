package com.broadcastpro.core.net

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Calidad automática: ajusta el bitrate de vídeo a lo que la red deja enviar, para que la transmisión no se corte,
 * y vuelve a subirlo en cuanto la red lo permite (prioriza siempre la mejor calidad posible).
 *
 * Señales (una muestra por salida de red y por segundo):
 * - retraso de envío (vídeo codificado que aún no ha salido: la red no da abasto),
 * - fotogramas descartados por congestión, pérdidas SRT y reconexiones,
 * - caudal medido de la salida (para bajar directamente a lo que la red está aceptando).
 *
 * Reglas:
 * - Congestión grave (descartes, retraso > 1,5 s, pérdidas > 10 %, reconexión): baja al 60 % (o al caudal medido).
 * - Congestión (retraso > 600 ms o pérdidas > 3 %): baja al 80 %, como mucho una vez cada 2 s.
 * - Red sana (retraso < 250 ms, sin descartes, pérdidas < 1 %) durante [holdMs] (6 s): sube un 10 % (como mínimo el 8 %
 *   del máximo, para recuperar pronto la mejor calidad) hasta el
 *   máximo configurado. Si una subida provoca congestión, se vuelve al nivel anterior, ese bitrate queda como techo
 *   durante 60 s y la espera antes de volver a subir se duplica (histéresis, hasta 2 min); tras 60 s estable en el máximo vuelve a la espera inicial.
 * Nunca baja de [minKbps] ni sube de [maxKbps]. Sin Android: se prueba en la JVM.
 */
class AdaptiveBitrate(
    val maxKbps: Int,
    val minKbps: Int = max(500, (maxKbps * 0.15).roundToInt()).coerceAtMost(maxKbps),
    private val baseHoldMs: Long = 6_000,
) {
    /** Estado de una salida de red en este segundo (los contadores son incrementos desde la muestra anterior). */
    data class Sample(
        val backlogMs: Long,
        val droppedFrames: Long = 0,
        /** Pérdidas / paquetes enviados en este intervalo (−1 = desconocido). */
        val lossRatio: Double = -1.0,
        val reconnects: Long = 0,
        /** Caudal real enviado en kbps (0 = desconocido). */
        val throughputKbps: Long = 0,
        /** La salida está enviando (LIVE). Las que esperan conexión no cuentan como «sanas». */
        val live: Boolean = true,
    )

    enum class Health { HEALTHY, NEUTRAL, CONGESTED, SEVERE }

    data class Change(val kbps: Int, val reason: String)

    var currentKbps: Int = maxKbps; private set
    var health: Health = Health.NEUTRAL; private set
    var holdMs: Long = baseHoldMs; private set
    private var lastChangeMs = Long.MIN_VALUE / 2
    private var lastIncreaseMs = Long.MIN_VALUE / 2
    private var healthySinceMs = -1L
    private var ceilingKbps = Int.MAX_VALUE
    private var ceilingUntilMs = Long.MIN_VALUE
    private var atMaxSinceMs = -1L
    private var beforeIncreaseKbps = maxKbps

    /** Clasifica el peor estado de todas las salidas. */
    fun classify(samples: List<Sample>): Health {
        if (samples.isEmpty()) return Health.NEUTRAL
        var h = Health.HEALTHY
        for (s in samples) {
            val sh = when {
                s.droppedFrames > 0 || s.backlogMs > 1500 || s.lossRatio > 0.10 || s.reconnects > 0 -> Health.SEVERE
                s.backlogMs > 600 || s.lossRatio > 0.03 -> Health.CONGESTED
                !s.live -> Health.NEUTRAL
                s.backlogMs < 250 && s.lossRatio < 0.01 -> Health.HEALTHY
                else -> Health.NEUTRAL
            }
            if (sh.ordinal > h.ordinal) h = sh
        }
        return h
    }

    /** Procesa las muestras de este instante; devuelve el cambio de bitrate si lo hay. */
    fun update(nowMs: Long, samples: List<Sample>): Change? {
        health = classify(samples)
        if (nowMs > ceilingUntilMs) ceilingKbps = Int.MAX_VALUE
        when (health) {
            Health.SEVERE, Health.CONGESTED -> {
                healthySinceMs = -1; atMaxSinceMs = -1
                val severe = health == Health.SEVERE
                // Si la congestión llega poco después de una subida, ese nivel no aguanta: techo + más espera.
                if (nowMs - lastIncreaseMs < 15_000) {
                    ceilingKbps = currentKbps
                    ceilingUntilMs = nowMs + 60_000
                    holdMs = min(holdMs * 2, 120_000)
                    lastIncreaseMs = Long.MIN_VALUE / 2
                    // Vuelve en el acto al nivel anterior, que sí aguantaba (sin esperar al límite de 2 s).
                    if (!severe && beforeIncreaseKbps < currentKbps) return apply(nowMs, beforeIncreaseKbps, "la subida no aguantó")
                }
                if (!severe && nowMs - lastChangeMs < 2_000) return null
                if (severe && nowMs - lastChangeMs < 1_000) return null
                var target = (currentKbps * if (severe) 0.6 else 0.8).roundToInt()
                val measured = samples.filter { it.throughputKbps > 0 && (it.backlogMs > 600 || it.droppedFrames > 0) }
                    .minOfOrNull { it.throughputKbps }
                if (measured != null) target = min(target, (measured * 0.9).roundToInt())
                target = target.coerceIn(minKbps, maxKbps)
                if (target >= currentKbps) return null
                return apply(nowMs, target, if (severe) "red saturada" else "red lenta")
            }
            Health.HEALTHY -> {
                if (healthySinceMs < 0) healthySinceMs = nowMs
                if (currentKbps >= maxKbps) {
                    if (atMaxSinceMs < 0) atMaxSinceMs = nowMs
                    if (nowMs - atMaxSinceMs >= 60_000) holdMs = baseHoldMs
                    return null
                }
                if (nowMs - healthySinceMs < holdMs || nowMs - lastChangeMs < holdMs) return null
                val limit = if (ceilingKbps == Int.MAX_VALUE) maxKbps else min(maxKbps, (ceilingKbps * 0.95).roundToInt())
                val target = min(limit, max(currentKbps + max(250, (maxKbps * 0.08).roundToInt()), (currentKbps * 1.10).roundToInt())).coerceIn(minKbps, maxKbps)
                if (target <= currentKbps) return null
                lastIncreaseMs = nowMs
                beforeIncreaseKbps = currentKbps
                healthySinceMs = nowMs
                return apply(nowMs, target, "red estable")
            }
            Health.NEUTRAL -> { healthySinceMs = -1; return null }
        }
    }

    private fun apply(nowMs: Long, kbps: Int, reason: String): Change {
        currentKbps = kbps
        lastChangeMs = nowMs
        return Change(kbps, reason)
    }

    /** Fracción del máximo que se está usando (1 = máxima calidad). */
    val factor: Double get() = currentKbps.toDouble() / maxKbps
}
