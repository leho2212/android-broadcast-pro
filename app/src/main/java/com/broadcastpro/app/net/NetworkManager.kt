package com.broadcastpro.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.broadcastpro.app.util.AppLog
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** Interfaz de red local utilizable para transmitir. */
data class LocalInterface(
    val name: String,
    val kind: String,
    val ipv4: String,
    val prefixLength: Int,
    val network: Network?,
) {
    val label get() = "$kind · $name · $ipv4/$prefixLength"
}

/** Resultado del diagnóstico de conectividad hacia el equipo con vMix. */
data class Diagnosis(val lines: List<String>, val ok: Boolean)

/**
 * Detección de IP local, selección de interfaz (Wi-Fi, Ethernet por adaptador USB,
 * anclaje USB) y diagnóstico. Todo funciona en red local, sin Internet.
 */
class NetworkManager(private val context: Context) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun interfaces(): List<LocalInterface> {
        val result = ArrayList<LocalInterface>()
        val byName = HashMap<String, Network>()
        val kinds = HashMap<String, String>()
        try {
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                val lp = cm.getLinkProperties(n) ?: continue
                val caps = cm.getNetworkCapabilities(n)
                val ifName = lp.interfaceName ?: continue
                byName[ifName] = n
                kinds[ifName] = when {
                    caps == null -> "Red"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Datos móviles"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                    else -> "Red"
                }
            }
        } catch (e: Exception) { AppLog.w("No se pudieron leer las redes", e) }
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address as? Inet4Address ?: continue
                    val kind = kinds[ni.name] ?: when {
                        ni.name.startsWith("wlan") -> "Wi-Fi"
                        ni.name.startsWith("eth") -> "Ethernet"
                        ni.name.startsWith("rndis") || ni.name.startsWith("usb") -> "USB"
                        ni.name.startsWith("ap") || ni.name.startsWith("swlan") -> "Punto de acceso"
                        else -> "Red"
                    }
                    result.add(LocalInterface(ni.name, kind, a.hostAddress ?: continue, ia.networkPrefixLength.toInt(), byName[ni.name]))
                }
            }
        } catch (e: Exception) { AppLog.w("No se pudieron enumerar las interfaces", e) }
        // Ethernet primero, luego Wi-Fi: prioridad para producciones.
        return result.sortedBy { when (it.kind) { "Ethernet" -> 0; "Wi-Fi" -> 1; "USB" -> 2; else -> 3 } }
    }

    /** Interfaz elegida por el usuario o la mejor disponible. */
    fun select(preferredName: String): LocalInterface? {
        val all = interfaces().filter { it.kind != "Datos móviles" && it.kind != "VPN" }
        return all.firstOrNull { it.name == preferredName } ?: all.firstOrNull()
    }

    /** Crea un socket UDP enlazado a la red elegida (Network.bindSocket). */
    fun udpSocket(iface: LocalInterface?): DatagramSocket {
        val s = DatagramSocket(null as java.net.SocketAddress?)
        s.reuseAddress = true
        s.bind(InetSocketAddress(0))
        val n = iface?.network
        if (n != null) {
            try { n.bindSocket(s) } catch (e: Exception) { AppLog.w("No se pudo enlazar el socket a ${iface.name}", e) }
        }
        return s
    }

    /** Diagnóstico hacia la IP de destino (mismo segmento, alcanzable, latencia). */
    fun diagnose(destination: String, tcpPortToProbe: Int? = null): Diagnosis {
        val lines = ArrayList<String>()
        var ok = true
        val ifs = interfaces()
        if (ifs.isEmpty()) { lines.add("✗ No hay ninguna interfaz de red activa."); return Diagnosis(lines, false) }
        ifs.forEach { lines.add("• Interfaz ${it.label}") }
        val dest = try { InetAddress.getByName(destination) } catch (e: Exception) {
            lines.add("✗ La dirección «$destination» no es válida."); return Diagnosis(lines, false)
        }
        val same = ifs.firstOrNull { sameSubnet(it.ipv4, it.prefixLength, dest.hostAddress ?: "") }
        if (same != null) lines.add("✓ $destination está en la misma subred que ${same.name} (${same.ipv4}/${same.prefixLength}).")
        else lines.add("! $destination no está en la subred de ninguna interfaz local: hará falta un router entre ambos equipos.")
        val t0 = System.nanoTime()
        val reachable = try { dest.isReachable(1500) } catch (_: Exception) { false }
        val ms = (System.nanoTime() - t0) / 1_000_000.0
        if (reachable) lines.add("✓ Responde al eco (ICMP/TCP 7) en %.1f ms (latencia estimada de red).".format(ms))
        else lines.add("! No responde al eco. Windows bloquea ICMP por defecto; esto no impide transmitir, pero conviene revisar el firewall.")
        if (tcpPortToProbe != null) {
            try {
                Socket().use { s ->
                    val t1 = System.nanoTime()
                    s.connect(InetSocketAddress(dest, tcpPortToProbe), 1500)
                    lines.add("✓ Puerto TCP $tcpPortToProbe abierto en $destination (%.1f ms).".format((System.nanoTime() - t1) / 1e6))
                }
            } catch (e: Exception) {
                lines.add("! Puerto TCP $tcpPortToProbe cerrado o filtrado en $destination (${e.javaClass.simpleName}).")
            }
        }
        if (same == null && !reachable) ok = false
        return Diagnosis(lines, ok)
    }

    private fun sameSubnet(a: String, prefix: Int, b: String): Boolean {
        fun toInt(ip: String): Int? = ip.split(".").takeIf { it.size == 4 }?.fold(0) { acc, s -> (acc shl 8) or (s.toIntOrNull() ?: return null) }
        val x = toInt(a) ?: return false
        val y = toInt(b) ?: return false
        val mask = if (prefix == 0) 0 else -1 shl (32 - prefix)
        return (x and mask) == (y and mask)
    }
}
