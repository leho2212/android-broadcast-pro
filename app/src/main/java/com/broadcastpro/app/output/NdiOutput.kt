package com.broadcastpro.app.output

/**
 * NDI no está incluido en esta compilación.
 *
 * El SDK oficial de NDI para Android (Vizrt) se distribuye bajo licencia propia y
 * requiere descargarlo aceptando sus términos, compilar un puente JNI con el NDK y,
 * como mínimo, enviar vídeo sin comprimir (NDI High Bandwidth) que debe convertirse
 * desde el formato de la cámara. Por decisión del cliente la versión 1.0 se entrega
 * sin NDI. La interfaz muestra el protocolo como «no disponible» y no permite
 * seleccionarlo: no hay ninguna simulación.
 *
 * Ver docs/GUIA_NDI.md para el procedimiento de integración futura.
 */
object NdiSupport {
    /** true solo si la biblioteca nativa del SDK de NDI está empaquetada y carga correctamente. */
    val isAvailable: Boolean by lazy {
        try {
            System.loadLibrary("ndi")
            System.loadLibrary("abp_ndi")
            true
        } catch (_: Throwable) {
            false
        }
    }

    const val UNAVAILABLE_REASON = "NDI no está disponible en esta compilación (requiere el SDK de NDI para Android; ver docs/GUIA_NDI.md)."
}
