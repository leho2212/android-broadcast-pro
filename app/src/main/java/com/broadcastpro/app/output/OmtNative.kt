package com.broadcastpro.app.output

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.omt.OmtConstants
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Llamadas al puente nativo `libabp_omt.so` (app/src/main/cpp/abp_omt.cpp) con libvmx (MIT). */
object OmtNative {
    @JvmStatic external fun nCreate(width: Int, height: Int, profile: Int, colorSpace: Int): Long
    @JvmStatic external fun nDestroy(handle: Long)
    @JvmStatic external fun nThreads(handle: Long): Int
    @JvmStatic external fun nQuality(handle: Long): Int
    @JvmStatic external fun nEncodeYuv420(
        handle: Long, y: ByteBuffer, yStride: Int, u: ByteBuffer, v: ByteBuffer, uvStride: Int, uvPixelStride: Int,
        out: ByteArray, previewOut: IntArray,
    ): Int
}

/** Disponibilidad de OMT y anuncio/descubrimiento DNS-SD (`_omt._tcp`) con el servicio mDNS de Android. */
object OmtSupport {
    /** OMT necesita libvmx, que existe para arm64-v8a y x86_64 (no para ARM de 32 bits). */
    val isAvailable: Boolean by lazy {
        val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: ""
        if (abi != "arm64-v8a" && abi != "x86_64") false
        else if (abi == "x86_64" && !x86HasLzcnt()) { AppLog.w("OMT: la CPU x86_64 no tiene LZCNT, que necesita libvmx"); false }
        else try { System.loadLibrary("abp_omt"); true } catch (e: Throwable) { AppLog.w("OMT: no se pudo cargar libabp_omt", e); false }
    }

    /**
     * libvmx para x86_64 usa LZCNT (en Linux, la marca «abm»): sin ella, la instrucción se ejecutaría como BSR y daría
     * resultados erróneos. TZCNT (BMI1) solo se usa con valores distintos de cero, donde equivale a BSF, así que no se
     * exige (el emulador de Android oculta «bmi1» aunque la CPU anfitriona la tenga).
     */
    private fun x86HasLzcnt(): Boolean = try {
        val flags = java.io.File("/proc/cpuinfo").readLines().firstOrNull { it.startsWith("flags") }?.split(' ', '\t').orEmpty()
        if ("bmi1" !in flags) AppLog.w("OMT: la CPU no anuncia BMI1; libvmx usa TZCNT solo con valores no nulos (equivale a BSF)")
        "abm" in flags
    } catch (_: Exception) { false }

    val UNAVAILABLE_REASON: String
        get() = "OMT no está disponible en este teléfono: el códec VMX (libvmx) solo existe para procesadores de 64 bits " +
            "(arm64-v8a). ABI de este dispositivo: ${Build.SUPPORTED_ABIS.joinToString()}."

    /** Nombre de equipo por defecto para «EQUIPO (Fuente)». */
    fun defaultDeviceName(ctx: Context): String {
        val n = try { android.provider.Settings.Global.getString(ctx.contentResolver, "device_name") } catch (_: Exception) { null }
        return (n?.takeIf { it.isNotBlank() } ?: Build.MODEL ?: "ANDROID").uppercase().replace(Regex("[()]"), "").trim()
    }

    private var multicast: WifiManager.MulticastLock? = null
    @Synchronized private fun lockMulticast(ctx: Context) {
        if (multicast == null) {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicast = wm?.createMulticastLock("abp-omt")?.apply { setReferenceCounted(false); acquire() }
        }
    }
    @Synchronized private fun unlockMulticast() { try { multicast?.release() } catch (_: Exception) {}; multicast = null }

    /** Registro DNS-SD de un emisor. [close] lo retira de la red. */
    class Registration internal constructor(private val nsd: NsdManager, private val listener: NsdManager.RegistrationListener) {
        @Volatile var registeredName: String? = null; internal set
        @Volatile var error: String? = null; internal set
        fun close() {
            try { nsd.unregisterService(listener) } catch (_: Exception) {}
            unlockMulticast()
        }
    }

    /**
     * Anuncia «[fullName]._omt._tcp.local» en el [port] TCP (PROTOCOL.md, apartado DNS-SD). Si el nombre ya existe en la
     * red, Android añade un sufijo; [Registration.registeredName] da el nombre definitivo.
     */
    fun register(ctx: Context, fullName: String, port: Int, onResult: (Registration) -> Unit = {}): Registration {
        lockMulticast(ctx)
        val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
        lateinit var reg: Registration
        val l = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                reg.registeredName = info.serviceName
                AppLog.i("OMT: anunciado por DNS-SD como «${info.serviceName}» (${OmtConstants.SERVICE_TYPE}, puerto $port)")
                onResult(reg)
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) {
                reg.error = "Android no pudo anunciar la fuente OMT por DNS-SD (código $code)"
                AppLog.w(reg.error!!)
                onResult(reg)
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) { AppLog.i("OMT: anuncio DNS-SD retirado") }
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) { AppLog.w("OMT: no se pudo retirar el anuncio ($code)") }
        }
        reg = Registration(nsd, l)
        val info = NsdServiceInfo().apply { serviceName = fullName; serviceType = OmtConstants.SERVICE_TYPE; setPort(port) }
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, l)
        return reg
    }

    /**
     * Busca fuentes OMT en la red por DNS-SD (la misma consulta mDNS que hacen vMix y libomt).
     * Devuelve los nombres «EQUIPO (Fuente)» vistos en [timeoutMs].
     */
    fun discover(ctx: Context, timeoutMs: Long = 5000): List<String> {
        lockMulticast(ctx)
        val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
        val found = java.util.Collections.synchronizedSet(LinkedHashSet<String>())
        val started = CountDownLatch(1)
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(t: String) { started.countDown() }
            override fun onDiscoveryStopped(t: String) {}
            override fun onServiceFound(info: NsdServiceInfo) { found.add(info.serviceName) }
            override fun onServiceLost(info: NsdServiceInfo) {}
            override fun onStartDiscoveryFailed(t: String, code: Int) { AppLog.w("OMT: búsqueda DNS-SD fallida ($code)"); started.countDown() }
            override fun onStopDiscoveryFailed(t: String, code: Int) {}
        }
        Handler(Looper.getMainLooper()).post { nsd.discoverServices(OmtConstants.SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
        started.await(3, TimeUnit.SECONDS)
        Thread.sleep(timeoutMs)
        try { nsd.stopServiceDiscovery(l) } catch (_: Exception) {}
        return found.toList()
    }
}
