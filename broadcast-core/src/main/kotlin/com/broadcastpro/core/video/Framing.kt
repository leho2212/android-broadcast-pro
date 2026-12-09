package com.broadcastpro.core.video

import kotlin.math.abs
import kotlin.math.roundToInt

/** Orientación de una salida de vídeo: horizontal 16:9 (YouTube, Facebook) o vertical 9:16 (TikTok, Instagram). */
enum class VideoOrientation(val label: String) {
    LANDSCAPE("Horizontal 16:9"),
    PORTRAIT("Vertical 9:16"),
}

/**
 * Encuadre de una salida a partir de la imagen de la fuente: se rellena toda la salida conservando la proporción
 * (sin deformar) y se recorta lo que sobra, centrado. Es la forma de sacar un 9:16 de una cámara en horizontal.
 * Todo son cálculos puros (sin Android) para poder probarlos en la JVM.
 */
object Framing {
    /**
     * Fracción de la imagen de origen que se usa en cada eje (1 = todo el eje) para llenar [dstW]x[dstH]
     * sin deformar. Ej.: origen 1920x1080 → salida 1080x1920: se usa el 31,6 % central del ancho y todo el alto.
     */
    fun cropScale(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Pair<Float, Float> {
        require(srcW > 0 && srcH > 0 && dstW > 0 && dstH > 0) { "Tamaños no válidos" }
        val src = srcW.toDouble() / srcH
        val dst = dstW.toDouble() / dstH
        return if (dst < src) (dst / src).toFloat() to 1f else 1f to (src / dst).toFloat()
    }

    /**
     * Matriz 4x4 (orden de columnas, como OpenGL) que lleva la coordenada de textura de la salida (0..1) a la zona
     * central recortada de la imagen de origen: u' = 0,5 + (u − 0,5)·sx; v' = 0,5 + (v − 0,5)·sy.
     */
    fun cropMatrix(sx: Float, sy: Float): FloatArray = floatArrayOf(
        sx, 0f, 0f, 0f,
        0f, sy, 0f, 0f,
        0f, 0f, 1f, 0f,
        0.5f - 0.5f * sx, 0.5f - 0.5f * sy, 0f, 1f,
    )

    /** Producto a·b de matrices 4x4 en orden de columnas (equivale a android.opengl.Matrix.multiplyMM). */
    fun multiply(a: FloatArray, b: FloatArray): FloatArray {
        val r = FloatArray(16)
        for (c in 0 until 4) for (row in 0 until 4) {
            var s = 0f
            for (k in 0 until 4) s += a[k * 4 + row] * b[c * 4 + k]
            r[c * 4 + row] = s
        }
        return r
    }

    /** true si la matriz de textura gira la imagen 90° o 270° (intercambia los ejes), como hace la cámara con su giro. */
    fun swapsAxes(texMatrix: FloatArray): Boolean = abs(texMatrix[0]) < abs(texMatrix[4])

    /** Proporción ancho/alto de la imagen que se ve tras aplicar (o no) el giro de la fuente. */
    fun contentAspect(srcW: Int, srcH: Int, rotated90: Boolean): Pair<Int, Int> = if (rotated90) srcH to srcW else srcW to srcH

    /** Tamaños verticales 9:16 que se ofrecen (los que piden TikTok e Instagram). */
    val PORTRAIT_SIZES = listOf(720 to 1280, 1080 to 1920)

    /**
     * Bitrate de la salida vertical proporcional a sus píxeles respecto a la horizontal, para que la calidad percibida
     * sea parecida (720x1280 con 1080p a 8000 kbps → ≈ 3550 kbps). Nunca por encima del horizontal ni por debajo de 1500.
     */
    fun scaledBitrateKbps(baseKbps: Int, baseW: Int, baseH: Int, w: Int, h: Int): Int {
        val k = (w.toLong() * h).toDouble() / (baseW.toLong() * baseH)
        return (baseKbps * k).roundToInt().coerceIn(minOf(1500, baseKbps), baseKbps)
    }

    /** Ampliación que sufre la zona recortada al llevarla a la salida (> 1 = se pierde nitidez). */
    fun upscale(srcW: Int, srcH: Int, dstW: Int, dstH: Int): Float {
        val (sx, sy) = cropScale(srcW, srcH, dstW, dstH)
        return maxOf(dstW / (srcW * sx), dstH / (srcH * sy))
    }
}
