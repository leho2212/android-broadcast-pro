package com.broadcastpro.app.capture

import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.view.Surface
import com.broadcastpro.app.util.AppLog
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Señal de prueba: barras de color (estilo SMPTE), contador de fotogramas y hora.
 * Sirve para ajustar la entrada en vMix sin cámara y para medir latencia
 * (comparar la hora dibujada con un reloj del PC). Se dibuja con el lienzo acelerado
 * por hardware directamente en las superficies de vista previa y del codificador.
 */
class TestPatternSource(private val inverted: Boolean = false) : VideoSource {
    override val description = if (inverted) "Señal de prueba 2 (barras en orden inverso)" else "Señal de prueba (barras de color)"
    @Volatile private var preview: Surface? = null
    @Volatile private var encoder: Surface? = null
    @Volatile private var running = false
    private var thread: Thread? = null
    private var width = 1280; private var height = 720; private var fps = 30

    /** La segunda señal (Fuente 2 en las pruebas automáticas) lleva las barras en orden inverso: así se distingue en el vídeo. */
    private val bars = intArrayOf(
        Color.rgb(192, 192, 192), Color.rgb(192, 192, 0), Color.rgb(0, 192, 192), Color.rgb(0, 192, 0),
        Color.rgb(192, 0, 192), Color.rgb(192, 0, 0), Color.rgb(0, 0, 192),
    ).let { if (inverted) it.reversedArray() else it }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; typeface = Typeface.MONOSPACE }
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    override fun open(width: Int, height: Int, fps: Int, listener: SourceListener) {
        this.width = width; this.height = height; this.fps = fps
        running = true
        thread = Thread({ loop() }, "test-pattern").apply { start() }
        listener.onSourceStarted("$description ${width}x$height@$fps")
    }

    override fun setSurfaces(preview: Surface?, encoder: Surface?) {
        synchronized(this) {
            this.preview = preview?.takeIf { it.isValid }
            this.encoder = encoder?.takeIf { it.isValid }
        }
    }

    private fun loop() {
        val periodNs = 1_000_000_000L / fps
        var next = System.nanoTime()
        var frame = 0L
        while (running) {
            synchronized(this) {
                for (s in listOfNotNull(preview, encoder)) {
                    try { draw(s, frame) } catch (e: Exception) { AppLog.w("Señal de prueba: no se pudo dibujar (${e.message})") }
                }
            }
            frame++
            next += periodNs
            val sleep = next - System.nanoTime()
            if (sleep > 0) Thread.sleep(sleep / 1_000_000, (sleep % 1_000_000).toInt())
            else next = System.nanoTime()
        }
    }

    private fun draw(s: Surface, frame: Long) {
        if (!s.isValid) return
        val c = s.lockHardwareCanvas()
        try {
            val w = c.width.toFloat(); val h = c.height.toFloat()
            val bw = w / bars.size
            for (i in bars.indices) { paint.color = bars[i]; c.drawRect(i * bw, 0f, (i + 1) * bw, h * 0.67f, paint) }
            paint.color = Color.rgb(16, 16, 16); c.drawRect(0f, h * 0.67f, w, h, paint)
            // Cuadro móvil: permite ver a simple vista si hay saltos de fotogramas.
            val x = (frame % fps) * (w - h * 0.1f) / fps
            paint.color = Color.WHITE; c.drawRect(x, h * 0.70f, x + h * 0.1f, h * 0.80f, paint)
            text.textSize = h * 0.07f
            c.drawText(if (inverted) "FUENTE 2 · PRUEBA" else "ANDROID BROADCAST PRO", w * 0.03f, h * 0.90f, text)
            text.textSize = h * 0.05f
            c.drawText("${clock.format(Date())}  F:$frame  ${width}x$height@$fps", w * 0.03f, h * 0.97f, text)
        } finally {
            s.unlockCanvasAndPost(c)
        }
    }

    override fun close() {
        running = false
        thread?.join(1000)
        thread = null
    }
}
