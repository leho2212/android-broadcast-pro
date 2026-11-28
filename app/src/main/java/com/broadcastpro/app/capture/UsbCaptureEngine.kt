package com.broadcastpro.app.capture

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.view.Surface
import com.broadcastpro.app.util.AppLog
import com.herohan.uvcapp.CameraException
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera

/** Dispositivo USB de vídeo detectado. */
data class UsbVideoDevice(val device: UsbDevice) {
    val key: String get() = "%04X:%04X:%s".format(device.vendorId, device.productId, device.serialNumberSafe())
    val label: String get() = buildString {
        append(device.productName ?: "Dispositivo UVC")
        device.manufacturerName?.let { append(" · ").append(it) }
        append(" (%04X:%04X)".format(device.vendorId, device.productId))
    }
}

private fun UsbDevice.serialNumberSafe(): String = try { serialNumber ?: "" } catch (_: SecurityException) { "" }

/** Modo de vídeo que ofrece la capturadora (resolución, FPS y formato). */
data class UvcMode(val width: Int, val height: Int, val fps: List<Int>, val mjpeg: Boolean) {
    override fun toString() = "${width}x$height ${if (mjpeg) "MJPEG" else "YUYV"} ${fps.joinToString("/")} fps"
}

/**
 * Captura desde cámaras y capturadoras HDMI→USB compatibles con UVC mediante USB OTG,
 * usando la biblioteca UVCAndroid (libuvc + libusb, sin root). El vídeo se dibuja por
 * OpenGL directamente en la superficie del codificador y en la de vista previa.
 */
class UsbCaptureEngine(private val context: Context, private val target: UsbVideoDevice) : VideoSource {
    override val description: String get() = "USB: ${target.label}"
    private val main = Handler(Looper.getMainLooper())
    private var helper: CameraHelper? = null
    private var listener: SourceListener? = null
    private var reqW = 1920; private var reqH = 1080; private var reqFps = 30
    private var preview: Surface? = null
    private var encoder: Surface? = null
    private val attached = HashSet<Surface>()
    @Volatile private var closed = false
    @Volatile var modes: List<UvcMode> = emptyList(); private set
    @Volatile var activeMode: String = ""; private set

    companion object {
        /** Lista los dispositivos USB con interfaz de vídeo (clase 14). */
        fun list(context: Context): List<UsbVideoDevice> {
            val um = context.getSystemService(Context.USB_SERVICE) as UsbManager
            return um.deviceList.values.filter { d ->
                d.deviceClass == UsbConstants.USB_CLASS_VIDEO ||
                    (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }
            }.map { UsbVideoDevice(it) }
        }
    }

    private val callback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice) {
            if (closed) return
            if (UsbVideoDevice(device).key == target.key) {
                AppLog.i("Capturadora reconectada: ${target.label}; reabriendo")
                helper?.selectDevice(device)
            }
        }
        override fun onDeviceOpen(device: UsbDevice, isFirstOpen: Boolean) {
            if (closed) return
            helper?.openCamera()
        }
        override fun onCameraOpen(device: UsbDevice) {
            if (closed) return
            val h = helper ?: return
            val sizes = try { h.supportedSizeList ?: emptyList() } catch (e: Exception) { emptyList<Size>() }
            modes = sizes.map { UvcMode(it.width, it.height, it.fpsList ?: listOf(it.fps), it.type == UVCCamera.FRAME_FORMAT_MJPEG) }
                .distinct()
            AppLog.i("Modos UVC de ${target.label}: ${modes.joinToString("; ")}")
            val chosen = chooseSize(sizes)
            if (chosen == null) {
                listener?.onSourceError("La capturadora no ofrece ${reqW}x$reqH. Modos disponibles: ${modes.joinToString(", ")}")
                return
            }
            try {
                h.previewSize = chosen
                h.startPreview()
            } catch (e: Exception) {
                AppLog.e("No se pudo iniciar la vista previa UVC", e)
                listener?.onSourceError("No se pudo iniciar la capturadora: ${e.message}")
                return
            }
            activeMode = "${chosen.width}x${chosen.height}@${chosen.fps} ${if (chosen.type == UVCCamera.FRAME_FORMAT_MJPEG) "MJPEG" else "YUYV"}"
            attached.clear()
            attachSurfaces()
            listener?.onSourceStarted("$description · $activeMode")
        }
        override fun onCameraClose(device: UsbDevice) { attached.clear() }
        override fun onDeviceClose(device: UsbDevice) {}
        override fun onDetach(device: UsbDevice) {
            if (UsbVideoDevice(device).key == target.key && !closed) {
                AppLog.w("Capturadora desconectada: ${target.label}")
                attached.clear()
                listener?.onSourceDisconnected("Capturadora USB desconectada")
            }
        }
        override fun onCancel(device: UsbDevice) {
            if (!closed) listener?.onSourceError("Permiso USB denegado para ${target.label}")
        }
        override fun onError(device: UsbDevice, e: CameraException) {
            AppLog.e("Error UVC (${e.code})", e)
            if (!closed) listener?.onSourceError("Error de la capturadora: $e")
        }
    }

    /** Prefiere MJPEG (permite 1080p/60 por USB 2.0) y la resolución/FPS exactos pedidos. */
    private fun chooseSize(sizes: List<Size>): Size? {
        val same = sizes.filter { it.width == reqW && it.height == reqH }
        val withFps = same.filter { (it.fpsList ?: listOf(it.fps)).contains(reqFps) }
        val pick = withFps.firstOrNull { it.type == UVCCamera.FRAME_FORMAT_MJPEG } ?: withFps.firstOrNull() ?: return null
        val s = pick.clone()
        s.fps = reqFps
        return s
    }

    override fun open(width: Int, height: Int, fps: Int, listener: SourceListener) {
        this.listener = listener
        reqW = width; reqH = height; reqFps = fps
        closed = false
        main.post {
            val h = CameraHelper()
            helper = h
            h.setStateCallback(callback)
            // selectDevice solicita el permiso USB (diálogo del sistema) y abre el dispositivo.
            h.selectDevice(target.device)
        }
    }

    override fun setSurfaces(preview: Surface?, encoder: Surface?) {
        main.post {
            this.preview = preview?.takeIf { it.isValid }
            this.encoder = encoder?.takeIf { it.isValid }
            attachSurfaces()
        }
    }

    private fun attachSurfaces() {
        val h = helper ?: return
        if (!h.isCameraOpened) return
        val wanted = listOfNotNull(preview, encoder).toSet()
        for (s in attached.toList()) if (s !in wanted) { try { h.removeSurface(s) } catch (_: Exception) {}; attached.remove(s) }
        for (s in wanted) if (s !in attached) {
            try { h.addSurface(s, s === encoder); attached.add(s) } catch (e: Exception) { AppLog.w("addSurface UVC falló", e) }
        }
    }

    override fun close() {
        closed = true
        val h = helper
        helper = null
        main.post {
            try { h?.closeCamera() } catch (_: Exception) {}
            try { h?.release() } catch (_: Exception) {}
            AppLog.i("Recursos USB liberados (${target.label})")
        }
    }
}
