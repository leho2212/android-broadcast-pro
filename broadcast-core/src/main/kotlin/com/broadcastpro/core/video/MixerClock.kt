package com.broadcastpro.core.video

/**
 * Marcas de tiempo de los fotogramas que el compositor entrega al codificador cuando la imagen puede venir de varias
 * fuentes o de una imagen fija (STANDBY).
 *
 *  - Con una fuente de vídeo al aire se usa la marca de su sensor (ya en reloj monotónico): así se conserva la
 *    sincronía con el audio, que también lleva la hora de captura.
 *  - Sin fotogramas de la fuente (STANDBY, fuente desconectada o reabriéndose) el compositor sigue entregando
 *    fotogramas al ritmo configurado, con la hora actual menos el retardo típico de captura medido; así, al volver a
 *    EN VIVO, las marcas continúan sin saltos.
 *  - Las marcas son siempre estrictamente crecientes (requisito del codificador y de los receptores).
 *
 * Todo en nanosegundos del reloj monotónico. Sin Android: se prueba en la JVM.
 */
class MixerClock(private val periodNs: Long) {
    private var lastOutNs = Long.MIN_VALUE
    /** Retardo medido entre la captura (marca del sensor) y el momento de componer. */
    var captureLatencyNs = 0L; private set
    private var latencyInit = false

    /** Fotograma nuevo de la fuente al aire con marca [sourceNs] (monotónica), compuesto en [nowNs]. */
    fun onSourceFrame(sourceNs: Long, nowNs: Long): Long {
        val src = if (sourceNs <= 0 || sourceNs > nowNs + MAX_FUTURE_NS || nowNs - sourceNs > MAX_LATENCY_NS) nowNs - captureLatencyNs else sourceNs
        val lat = (nowNs - src).coerceIn(0, MAX_LATENCY_NS)
        captureLatencyNs = if (!latencyInit) lat else (captureLatencyNs * 7 + lat) / 8
        latencyInit = true
        return emit(src)
    }

    /** Fotograma sin imagen nueva de una fuente (imagen de espera o repetición), compuesto en [nowNs]. */
    fun onTick(nowNs: Long): Long = emit(nowNs - captureLatencyNs)

    /** true si hace más de 1,5 periodos que no se entrega un fotograma: el compositor debe dibujar uno por su cuenta. */
    fun tickDue(nowNs: Long, lastDrawNs: Long): Boolean = nowNs - lastDrawNs >= periodNs * 3 / 2

    private fun emit(ns: Long): Long {
        val out = if (lastOutNs != Long.MIN_VALUE && ns <= lastOutNs) lastOutNs + MIN_STEP_NS else ns
        lastOutNs = out
        return out
    }

    companion object {
        /** Paso mínimo entre dos marcas (1 µs): MediaCodec trabaja en µs. */
        const val MIN_STEP_NS = 1_000L
        /** Retardo de captura máximo que se considera razonable (más = marca no fiable). */
        const val MAX_LATENCY_NS = 500_000_000L
        const val MAX_FUTURE_NS = 50_000_000L
    }
}
