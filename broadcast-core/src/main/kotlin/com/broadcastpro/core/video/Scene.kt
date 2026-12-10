package com.broadcastpro.core.video

import kotlin.math.roundToInt

/** Esquina donde se coloca la ventana secundaria del PiP. */
enum class PipPosition(val label: String, val arrow: String) {
    TOP_LEFT("Arriba izquierda", "↖"),
    TOP_RIGHT("Arriba derecha", "↗"),
    BOTTOM_RIGHT("Abajo derecha", "↘"),
    BOTTOM_LEFT("Abajo izquierda", "↙");

    /** Siguiente posición en el sentido de las agujas del reloj (botón POSICIÓN). */
    fun next(): PipPosition = values()[(ordinal + 1) % values().size]
}

/**
 * Lo que sale al aire (la «escena»), decidido antes del codificador:
 *  - [standby]: imagen de espera en lugar de las cámaras.
 *  - [program]: fuente principal (0 = Fuente 1 · USB-C, 1 = Fuente 2 · cámara del teléfono).
 *  - [pip]: la otra fuente en una ventana superpuesta en [pipPosition], con [pipSize] = fracción del ancho de la salida.
 * Cambiar la escena no toca el codificador ni las salidas: solo cambia lo que el compositor dibuja en el siguiente fotograma.
 */
data class SceneState(
    val standby: Boolean = false,
    val program: Int = 0,
    val pip: Boolean = false,
    val pipPosition: PipPosition = PipPosition.TOP_RIGHT,
    val pipSize: Float = PipLayout.DEFAULT_SIZE,
) {
    /** Fuente de la ventana secundaria (la que no es la principal). */
    val secondary: Int get() = 1 - program

    /** Intercambia la fuente principal y la secundaria. */
    fun swapped(): SceneState = copy(program = secondary)

    fun withPipSize(size: Float): SceneState = copy(pipSize = PipLayout.clampSize(size))

    fun describe(): String = when {
        standby -> "STANDBY (imagen de espera)"
        pip -> "EN VIVO · Fuente ${program + 1} + PiP Fuente ${secondary + 1} (${pipPosition.label}, ${(pipSize * 100).roundToInt()} %)"
        else -> "EN VIVO · Fuente ${program + 1}"
    }
}

/** Rectángulo en píxeles con el origen arriba a la izquierda (como la pantalla y los mapas de bits). */
data class PixelRect(val x: Int, val y: Int, val width: Int, val height: Int) {
    /** Y con el origen abajo a la izquierda (como glViewport / glScissor). */
    fun glY(frameHeight: Int): Int = frameHeight - y - height
    fun inset(px: Int) = PixelRect(x + px, y + px, width - 2 * px, height - 2 * px)
    fun outset(px: Int) = PixelRect(x - px, y - px, width + 2 * px, height + 2 * px)
}

/** Geometría del PiP y de la imagen de espera (cálculos puros, probados en la JVM). */
object PipLayout {
    const val MIN_SIZE = 0.15f
    const val MAX_SIZE = 0.50f
    const val DEFAULT_SIZE = 0.30f
    /** Paso de los botones TAMAÑO − / +. */
    const val STEP = 0.05f
    /** Margen respecto al borde: 3 % del lado corto de la salida. */
    const val MARGIN = 0.03f

    fun clampSize(size: Float): Float = size.coerceIn(MIN_SIZE, MAX_SIZE)

    /**
     * Ventana secundaria dentro de una salida de [frameW]x[frameH]: misma proporción que la salida (la fuente secundaria se
     * encuadra en ella sin deformar), ancho = [size] × ancho de la salida, pegada a la esquina [pos] con un margen.
     * Sirve igual para la salida horizontal 16:9 que para la vertical 9:16.
     */
    fun pipRect(frameW: Int, frameH: Int, pos: PipPosition, size: Float): PixelRect {
        val s = clampSize(size)
        val w = even(frameW * s)
        val h = even(frameH * s)
        val m = (minOf(frameW, frameH) * MARGIN).roundToInt()
        val x = when (pos) { PipPosition.TOP_LEFT, PipPosition.BOTTOM_LEFT -> m; else -> frameW - m - w }
        val y = when (pos) { PipPosition.TOP_LEFT, PipPosition.TOP_RIGHT -> m; else -> frameH - m - h }
        return PixelRect(x, y, w, h)
    }

    /** Grosor del borde blanco del PiP: 0,4 % del lado corto, al menos 2 px. */
    fun borderPx(frameW: Int, frameH: Int): Int = maxOf(2, (minOf(frameW, frameH) * 0.004f).roundToInt())

    /**
     * Imagen de espera dentro de la salida: se muestra completa, sin recortar ni deformar (bandas negras si la proporción
     * no coincide), centrada. Así un cartel con texto se ve entero también en la salida vertical.
     */
    fun containRect(imgW: Int, imgH: Int, frameW: Int, frameH: Int): PixelRect {
        require(imgW > 0 && imgH > 0 && frameW > 0 && frameH > 0) { "Tamaños no válidos" }
        val k = minOf(frameW.toDouble() / imgW, frameH.toDouble() / imgH)
        val w = (imgW * k).roundToInt().coerceAtMost(frameW)
        val h = (imgH * k).roundToInt().coerceAtMost(frameH)
        return PixelRect((frameW - w) / 2, (frameH - h) / 2, w, h)
    }

    private fun even(v: Float): Int = (v.roundToInt() / 2) * 2
}
