package com.broadcastpro.app.capture

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.MediaCodec
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.view.Surface
import com.broadcastpro.app.util.AppLog

/** Capacidades reales de una cámara, leídas de CameraCharacteristics. */
data class CameraDescriptor(
    val id: String,
    val facing: Int,
    val label: String,
    /** Tamaños admitidos como salida hacia MediaCodec. */
    val sizes: List<Pair<Int, Int>>,
    val fpsRanges: List<Range<Int>>,
    val zoomRange: Range<Float>,
    val usesZoomRatio: Boolean,
    val activeArray: Rect?,
    val afModes: IntArray,
    val minFocusDistance: Float,
    val aeCompRange: Range<Int>,
    val aeCompStep: Float,
    val awbModes: IntArray,
    val sensorOrientation: Int,
    val hardwareLevel: Int,
) {
    val isFront get() = facing == CameraCharacteristics.LENS_FACING_FRONT
    val isExternal get() = facing == CameraCharacteristics.LENS_FACING_EXTERNAL
    val supportsManualFocus get() = minFocusDistance > 0f
    val supportsAf get() = afModes.any { it != CaptureRequest.CONTROL_AF_MODE_OFF }

    /** FPS exactos que la cámara puede mantener de forma fija (rango [n, n]) o como máximo. */
    fun supportsFps(fps: Int) = fpsRanges.any { it.upper == fps }
}

/** Controles manuales de imagen aplicables en caliente. */
data class CameraControls(
    val zoom: Float = 1f,
    val autoFocus: Boolean = true,
    val focusLocked: Boolean = false,
    /** 0 = infinito .. minFocusDistance (dioptrías). */
    val focusDistance: Float = 0f,
    val exposureCompensation: Int = 0,
    val aeLock: Boolean = false,
    val awbMode: Int = CaptureRequest.CONTROL_AWB_MODE_AUTO,
    val awbLock: Boolean = false,
)

/**
 * Captura con Camera2: cámara trasera, frontal, lentes adicionales expuestas por el
 * fabricante y cámaras externas USB reconocidas por el propio Android (LENS_FACING_EXTERNAL).
 */
class CameraEngine(private val context: Context, val cameraId: String) : VideoSource {
    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    val descriptor: CameraDescriptor = describe(manager, cameraId)
    override val description: String get() = descriptor.label

    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var listener: SourceListener? = null
    private var previewSurface: Surface? = null
    private var encoderSurface: Surface? = null
    private var fpsRange: Range<Int>? = null
    @Volatile var controls = CameraControls(); private set
    @Volatile private var closed = false
    private var sessionGeneration = 0

    companion object {
        fun list(context: Context): List<CameraDescriptor> {
            val m = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return try {
                m.cameraIdList.mapNotNull { id -> try { describe(m, id) } catch (e: Exception) { null } }
            } catch (e: CameraAccessException) {
                AppLog.e("No se pudo listar las cámaras", e); emptyList()
            }
        }

        fun describe(m: CameraManager, id: String): CameraDescriptor {
            val c = m.getCameraCharacteristics(id)
            val facing = c.get(CameraCharacteristics.LENS_FACING) ?: CameraCharacteristics.LENS_FACING_BACK
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(MediaCodec::class.java)?.map { it.width to it.height } ?: emptyList()
            val fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
            val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()
            val zoomRange: Range<Float>
            val usesRatio: Boolean
            if (Build.VERSION.SDK_INT >= 30 && c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null) {
                zoomRange = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)!!
                usesRatio = true
            } else {
                zoomRange = Range(1f, c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f)
                usesRatio = false
            }
            val facingName = when (facing) {
                CameraCharacteristics.LENS_FACING_FRONT -> "Frontal"
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "Externa USB"
                else -> "Trasera"
            }
            val label = buildString {
                append("Cámara $facingName (id $id)")
                if (focal != null) append(" · %.1f mm".format(focal))
            }
            return CameraDescriptor(
                id = id, facing = facing, label = label,
                sizes = sizes.sortedByDescending { it.first * it.second },
                fpsRanges = fps,
                zoomRange = zoomRange, usesZoomRatio = usesRatio,
                activeArray = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE),
                afModes = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf(),
                minFocusDistance = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f,
                aeCompRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0),
                aeCompStep = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f,
                awbModes = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf(CaptureRequest.CONTROL_AWB_MODE_AUTO),
                sensorOrientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0,
                hardwareLevel = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED,
            )
        }
    }

    @SuppressLint("MissingPermission")
    override fun open(width: Int, height: Int, fps: Int, listener: SourceListener) {
        this.listener = listener
        closed = false
        require(descriptor.sizes.contains(width to height)) { "La cámara no admite ${width}x$height" }
        fpsRange = chooseFpsRange(fps) ?: throw IllegalArgumentException("La cámara no admite $fps FPS")
        val t = HandlerThread("camera-$cameraId").apply { start() }
        thread = t
        handler = Handler(t.looper)
        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) { camera.close(); return }
                device = camera
                AppLog.i("Cámara $cameraId abierta (${width}x$height, rango FPS $fpsRange)")
                createSession()
                listener.onSourceStarted(description)
            }
            override fun onDisconnected(camera: CameraDevice) {
                AppLog.w("Cámara $cameraId desconectada (otra aplicación o el sistema la tomó)")
                camera.close(); device = null; session = null
                if (!closed) listener.onSourceDisconnected("Cámara desconectada")
            }
            override fun onError(camera: CameraDevice, error: Int) {
                AppLog.e("Error de cámara $cameraId: código $error")
                camera.close(); device = null; session = null
                if (!closed) listener.onSourceDisconnected("Error de cámara ($error)")
            }
        }, handler)
    }

    private fun chooseFpsRange(fps: Int): Range<Int>? {
        val r = descriptor.fpsRanges
        return r.firstOrNull { it.lower == fps && it.upper == fps }
            ?: r.filter { it.upper == fps }.maxByOrNull { it.lower }
    }

    override fun setSurfaces(preview: Surface?, encoder: Surface?) {
        val h = handler
        previewSurface = preview?.takeIf { it.isValid }
        encoderSurface = encoder?.takeIf { it.isValid }
        if (h == null) return
        h.post { if (device != null) createSession() }
    }

    @Suppress("DEPRECATION")
    private fun createSession() {
        val dev = device ?: return
        try { session?.close() } catch (_: Exception) {}
        session = null
        val targets = listOfNotNull(previewSurface, encoderSurface)
        if (targets.isEmpty()) return
        val generation = ++sessionGeneration
        try {
            dev.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    // Si entretanto se pidió otra sesión (cambio de superficies), esta se descarta.
                    if (closed || generation != sessionGeneration) { s.close(); return }
                    session = s
                    AppLog.i("Sesión de captura activa: vista previa=${previewSurface != null}, codificador=${encoderSurface != null}")
                    applyRequest()
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (generation != sessionGeneration) return
                    AppLog.e("No se pudo configurar la sesión de cámara ${targets.size} superficies")
                    listener?.onSourceError("La cámara rechazó la configuración de salida")
                }
            }, handler)
        } catch (e: Exception) {
            AppLog.e("createCaptureSession falló", e)
            listener?.onSourceError("Error al configurar la cámara: ${e.message}")
        }
    }

    fun updateControls(c: CameraControls) {
        val previous = controls
        controls = c
        handler?.post {
            applyRequest()
            if (c.focusLocked && !previous.focusLocked && c.autoFocus) triggerAfLock()
        }
    }

    private fun applyRequest() {
        val dev = device ?: return
        val s = session ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            previewSurface?.let { b.addTarget(it) }
            encoderSurface?.let { b.addTarget(it) }
            b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            val c = controls
            // Zoom
            if (descriptor.usesZoomRatio && Build.VERSION.SDK_INT >= 30) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, c.zoom.coerceIn(descriptor.zoomRange.lower, descriptor.zoomRange.upper))
            } else descriptor.activeArray?.let { a ->
                val z = c.zoom.coerceIn(1f, descriptor.zoomRange.upper)
                val w = (a.width() / z).toInt(); val h = (a.height() / z).toInt()
                val l = (a.width() - w) / 2; val t = (a.height() - h) / 2
                b.set(CaptureRequest.SCALER_CROP_REGION, Rect(l, t, l + w, t + h))
            }
            // Enfoque
            if (!c.autoFocus && descriptor.supportsManualFocus) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, c.focusDistance.coerceIn(0f, descriptor.minFocusDistance))
            } else if (c.focusLocked && descriptor.afModes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            } else if (descriptor.afModes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            }
            // Exposición
            b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.exposureCompensation.coerceIn(descriptor.aeCompRange.lower, descriptor.aeCompRange.upper))
            b.set(CaptureRequest.CONTROL_AE_LOCK, c.aeLock)
            // Balance de blancos
            if (descriptor.awbModes.contains(c.awbMode)) b.set(CaptureRequest.CONTROL_AWB_MODE, c.awbMode)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, c.awbLock)
            // Estabilización de vídeo si existe (no recorta en modo OFF)
            s.setRepeatingRequest(b.build(), null, handler)
        } catch (e: Exception) {
            AppLog.w("No se pudo aplicar la petición de captura", e)
        }
    }

    /** Bloqueo de enfoque: dispara un barrido AF único y lo mantiene. */
    private fun triggerAfLock() {
        val dev = device ?: return
        val s = session ?: return
        try {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            previewSurface?.let { b.addTarget(it) }
            encoderSurface?.let { b.addTarget(it) }
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
            s.capture(b.build(), null, handler)
        } catch (e: Exception) {
            AppLog.w("No se pudo bloquear el enfoque", e)
        }
    }

    override fun close() {
        closed = true
        val h = handler
        val t = thread
        if (h != null) {
            h.post {
                try { session?.close() } catch (_: Exception) {}
                try { device?.close() } catch (_: Exception) {}
                session = null; device = null
                t?.quitSafely()
            }
        }
        try { t?.join(1500) } catch (_: InterruptedException) {}
        handler = null; thread = null
    }
}
