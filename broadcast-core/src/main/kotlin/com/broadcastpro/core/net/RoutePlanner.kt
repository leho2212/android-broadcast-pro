package com.broadcastpro.core.net

/** Tipo de enlace de red del teléfono. */
enum class LinkKind(val label: String) {
    ETHERNET("Ethernet"),
    WIFI("Wi-Fi"),
    USB("USB"),
    HOTSPOT("Punto de acceso"),
    CELLULAR("Datos móviles"),
    VPN("VPN"),
    OTHER("Red");

    /** Enlaces por los que otro equipo de la producción puede llegar al teléfono. */
    val reachableFromLan get() = this != CELLULAR
}

/** Interfaz de red con dirección IPv4. */
data class LinkInfo(val name: String, val kind: LinkKind, val ipv4: String, val prefixLength: Int) {
    val label get() = "${kind.label} · $name · $ipv4/$prefixLength"
}

/** Sentido de la conexión respecto al teléfono. */
enum class Direction {
    /** El teléfono envía hacia una IP de destino (SRT Caller, SRT Rendezvous, RTP/UDP). */
    OUTBOUND,
    /** El receptor se conecta al teléfono (servidor RTSP, SRT Listener). */
    INBOUND,
}

/**
 * Ruta elegida para una salida.
 * [bindTo] = interfaz a la que se enlaza el socket; `null` = ruta del sistema (tabla de rutas de Android,
 * que incluye las rutas de una VPN activa). [error] solo se rellena cuando no hay ninguna red.
 */
data class RoutePlan(
    val bindTo: LinkInfo?,
    val description: String,
    val advertisedIp: String?,
    val warnings: List<String>,
    val error: String?,
)

/**
 * Decide por qué red sale cada transmisión y qué avisos mostrar. Lógica pura (sin Android) para poder probarla.
 *
 * Reglas:
 * - Salida (OUTBOUND): interfaz elegida por el usuario → interfaz en la misma subred que el destino → ruta del
 *   sistema. Los datos móviles y la VPN son válidos. Si el destino es una IP privada y solo hay datos móviles
 *   (sin VPN ni red local), se avisa de que no será alcanzable, pero no se bloquea.
 * - Entrada (INBOUND): se anuncia la IP de una red local o VPN. Si solo hay datos móviles se avisa de que vMix
 *   normalmente no podrá conectarse (NAT/CGNAT del operador), pero no se bloquea.
 */
object RoutePlanner {

    fun plan(
        links: List<LinkInfo>,
        preferredName: String?,
        destination: String?,
        direction: Direction,
        defaultLink: LinkInfo? = null,
    ): RoutePlan {
        if (links.isEmpty()) {
            return RoutePlan(null, "sin red", null, emptyList(),
                "No hay ninguna red activa (Wi-Fi, Ethernet, datos móviles ni VPN).")
        }
        val warnings = ArrayList<String>()
        val preferred = preferredName?.takeIf { it.isNotBlank() }?.let { n -> links.firstOrNull { it.name == n } }
        if (!preferredName.isNullOrBlank() && preferred == null) {
            warnings.add("La interfaz elegida en Configuración ($preferredName) no está activa; se usa la ruta automática.")
        }
        val hasVpn = links.any { it.kind == LinkKind.VPN }
        val onlyCellular = links.all { it.kind == LinkKind.CELLULAR }

        return when (direction) {
            Direction.OUTBOUND -> {
                val dest = destination?.trim().orEmpty()
                val subnetMatch = links.firstOrNull { sameSubnet(it.ipv4, it.prefixLength, dest) }
                val bind = preferred ?: subnetMatch
                val via = bind ?: defaultLink
                val desc = when {
                    bind != null -> bind.label
                    via != null -> "Automática (sistema) · ${via.label}"
                    else -> "Automática (sistema)"
                }
                if (isPrivate(dest) && subnetMatch == null && !hasVpn) {
                    val cellularOnlyRoute = onlyCellular || bind?.kind == LinkKind.CELLULAR
                    if (cellularOnlyRoute) {
                        warnings.add("El destino $dest es una IP privada y el teléfono sale por datos móviles: " +
                            "no será alcanzable salvo que use una VPN (WireGuard, Tailscale, ZeroTier…) o la IP pública " +
                            "del equipo de vMix con el puerto redirigido en su router.")
                    }
                }
                RoutePlan(bind, desc, (bind ?: via)?.ipv4, warnings, null)
            }
            Direction.INBOUND -> {
                val lan = links.filter { it.kind.reachableFromLan }
                val chosen = preferred ?: lan.firstOrNull() ?: links.first()
                if (chosen.kind == LinkKind.CELLULAR) {
                    warnings.add("Solo hay datos móviles: vMix normalmente no podrá conectarse al teléfono porque el " +
                        "operador usa NAT (CGNAT). Use Wi-Fi o Ethernet, una VPN, o cambie a SRT Caller.")
                }
                RoutePlan(chosen, chosen.label, chosen.ipv4, warnings, null)
            }
        }
    }

    /** RFC 1918 (10/8, 172.16/12, 192.168/16) y CGNAT (100.64/10): no enrutables por Internet. */
    fun isPrivate(ip: String): Boolean {
        val b = octets(ip) ?: return false
        return b[0] == 10 ||
            (b[0] == 172 && b[1] in 16..31) ||
            (b[0] == 192 && b[1] == 168) ||
            (b[0] == 100 && b[1] in 64..127)
    }

    fun sameSubnet(a: String, prefix: Int, b: String): Boolean {
        val x = toInt(a) ?: return false
        val y = toInt(b) ?: return false
        if (prefix !in 1..32) return false
        val mask = -1 shl (32 - prefix)
        return (x and mask) == (y and mask)
    }

    private fun octets(ip: String): List<Int>? {
        val p = ip.trim().split(".")
        if (p.size != 4) return null
        val v = p.map { it.toIntOrNull() ?: return null }
        return if (v.all { it in 0..255 }) v else null
    }

    private fun toInt(ip: String): Int? = octets(ip)?.fold(0) { acc, o -> (acc shl 8) or o }
}
