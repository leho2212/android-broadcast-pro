package com.broadcastpro.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.broadcastpro.app.util.AppLog
import com.broadcastpro.core.net.Direction
import com.broadcastpro.core.net.LinkInfo
import com.broadcastpro.core.net.LinkKind
import com.broadcastpro.core.net.RoutePlan
import com.broadcastpro.core.net.RoutePlanner
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket

/** Interfaz de red utilizable para transmitir (Wi-Fi, Ethernet, USB, datos móviles o VPN). */
data class LocalInterface(
    val name: String,
    val kind: LinkKind,
    val ipv4: String,
    val prefixLength: Int,
    val network: Network?,
) {
    val label get() = "${kind.label} · $name · $ipv4/$prefixLength"
    fun toLink() = LinkInfo(name, kind, ipv4, prefixLength)
}

/** Ruta calculada para una salida, con la interfaz Android correspondiente (para enlazar sockets). */
data class Route(val plan: RoutePlan, val iface: LocalInterface?)

/** Resultado del diagnóstico de conectividad hacia el equipo con vMix. */
data class Diagnosis(val lines: List<String>, val ok: Boolean)

/**
 * Detección de IP local, selección de interfaz (Wi-Fi, Ethernet por adaptador USB, anclaje USB,
 * datos móviles, VPN) y diagnóstico.
 */
class NetworkManager(private val context: Context) {
    private val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    fun interfaces(): List<LocalInterface> {
        val result = ArrayList<LocalInterface>()
        val byName = HashMap<String, Network>()
        val kinds = HashMap<String, LinkKind>()
        try {
            @Suppress("DEPRECATION")
            for (n in cm.allNetworks) {
                val lp = cm.getLinkProperties(n) ?: continue
                val caps = cm.getNetworkCapabilities(n)
                val ifName = lp.interfaceName ?: continue
                byName[ifName] = n
                kinds[ifName] = when {
                    caps == null -> LinkKind.OTHER
                    // VPN primero: una VPN sobre datos móviles también declara el transporte subyacente.
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> LinkKind.VPN
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> LinkKind.ETHERNET
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> LinkKind.WIFI
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> LinkKind.CELLULAR
                    else -> LinkKind.OTHER
                }
            }
        } catch (e: Exception) { AppLog.w("No se pudieron leer las redes", e) }
        try {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) {
                    val a = ia.address as? Inet4Address ?: continue
                    val kind = kinds[ni.name] ?: kindFromName(ni.name)
                    result.add(LocalInterface(ni.name, kind, a.hostAddress ?: continue, ia.networkPrefixLength.toInt(), byName[ni.name]))
                }
            }
        } catch (e: Exception) { AppLog.w("No se pudieron enumerar las interfaces", e) }
        // Ethernet primero, luego Wi-Fi, USB, VPN y por último datos móviles.
        return result.sortedBy {
            when (it.kind) {
                LinkKind.ETHERNET -> 0; LinkKind.WIFI -> 1; LinkKind.USB -> 2; LinkKind.HOTSPOT -> 3
                LinkKind.VPN -> 4; LinkKind.OTHER -> 5; LinkKind.CELLULAR -> 6
            }
        }
    }

    private fun kindFromName(n: String): LinkKind = when {
        n.startsWith("wlan") -> LinkKind.WIFI
        n.startsWith("eth") -> LinkKind.ETHERNET
        n.startsWith("rndis") || n.startsWith("usb") || n.startsWith("ncm") -> LinkKind.USB
        n.startsWith("ap") || n.startsWith("swlan") -> LinkKind.HOTSPOT
        n.startsWith("rmnet") || n.startsWith("ccmni") || n.startsWith("pdp") || n.startsWith("seth") -> LinkKind.CELLULAR
        n.startsWith("tun") || n.startsWith("ppp") || n.startsWith("wg") || n.startsWith("ipsec") -> LinkKind.VPN
        else -> LinkKind.OTHER
    }

    /** Interfaz de la red predeterminada del sistema (la que usa Android para salir). */
    fun defaultInterface(all: List<LocalInterface> = interfaces()): LocalInterface? {
        val name = try { cm.activeNetwork?.let { cm.getLinkProperties(it)?.interfaceName } } catch (_: Exception) { null }
        return all.firstOrNull { it.name == name } ?: all.firstOrNull()
    }

    /**
     * Calcula la ruta de una salida. Admite datos móviles y VPN; solo devuelve error si no hay ninguna red.
     * [destination] = IP de vMix para salidas (SRT Caller/Rendezvous, RTP); `null` para servidores (RTSP, SRT Listener).
     */
    fun route(preferredName: String, destination: String?, direction: Direction): Route {
        val all = interfaces()
        val plan = RoutePlanner.plan(all.map { it.toLink() }, preferredName, destination, direction, defaultInterface(all)?.toLink())
        return Route(plan, plan.bindTo?.let { b -> all.firstOrNull { it.name == b.name } })
    }

    /** Fija la red de todo el proceso (también afecta a los sockets nativos de libsrt). `null` la libera. */
    fun bindProcessTo(iface: LocalInterface?) {
        try { cm.bindProcessToNetwork(iface?.network) } catch (e: Exception) { AppLog.w("No se pudo fijar la red del proceso", e) }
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
        else if (RoutePlanner.isPrivate(dest.hostAddress ?: "") && ifs.all { it.kind == LinkKind.CELLULAR })
            lines.add("✗ $destination es una IP privada y solo hay datos móviles: no es alcanzable sin VPN o IP pública.")
        else lines.add("! $destination no está en la subred de ninguna interfaz: se usará la ruta del sistema (router, VPN o Internet).")
        defaultInterface(ifs)?.let { lines.add("• Red predeterminada del sistema: ${it.label}") }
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

    private fun sameSubnet(a: String, prefix: Int, b: String) = RoutePlanner.sameSubnet(a, prefix, b)
}
