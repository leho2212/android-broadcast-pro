package com.broadcastpro.app.capture

import android.view.Surface

/** Eventos de una fuente de vídeo hacia el motor. */
interface SourceListener {
    fun onSourceStarted(description: String)
    /** La fuente se desconectó (cámara en uso por otra app, capturadora desenchufada...). */
    fun onSourceDisconnected(reason: String)
    fun onSourceError(message: String)
}

/**
 * Fuente de vídeo (Camera2 o USB UVC). Entrega fotogramas directamente a superficies:
 * la de vista previa y la de entrada del codificador H.264, por lo que ambas fuentes
 * comparten exactamente el mismo motor de codificación y transmisión.
 */
interface VideoSource {
    val description: String
    /** Abre la fuente con la resolución y FPS pedidos. */
    fun open(width: Int, height: Int, fps: Int, listener: SourceListener)
    /** Cambia las superficies de salida (cualquiera puede ser null). */
    fun setSurfaces(preview: Surface?, encoder: Surface?)
    fun close()
}
