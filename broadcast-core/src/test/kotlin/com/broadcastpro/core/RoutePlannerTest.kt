package com.broadcastpro.core

import com.broadcastpro.core.net.Direction
import com.broadcastpro.core.net.LinkInfo
import com.broadcastpro.core.net.LinkKind
import com.broadcastpro.core.net.RoutePlanner
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RoutePlannerTest {
    private val cell = LinkInfo("rmnet_data0", LinkKind.CELLULAR, "100.71.20.5", 30)
    private val wifi = LinkInfo("wlan0", LinkKind.WIFI, "192.168.1.40", 24)
    private val vpn = LinkInfo("tun0", LinkKind.VPN, "10.10.10.7", 24)

    @Test fun `solo datos moviles y destino publico - permitido sin avisos`() {
        val p = RoutePlanner.plan(listOf(cell), "", "190.25.3.10", Direction.OUTBOUND, defaultLink = cell)
        assertNull(p.error)
        assertTrue(p.warnings.isEmpty(), p.warnings.toString())
        assertNull(p.bindTo) // ruta del sistema
        assertTrue(p.description.contains("Datos móviles"))
    }

    @Test fun `solo datos moviles y destino privado - permitido con aviso`() {
        val p = RoutePlanner.plan(listOf(cell), "", "10.10.10.2", Direction.OUTBOUND, defaultLink = cell)
        assertNull(p.error)
        assertEquals(1, p.warnings.size)
        assertTrue(p.warnings[0].contains("IP privada"))
    }

    @Test fun `datos moviles con VPN en la subred del destino - enlaza a la VPN sin avisos`() {
        val p = RoutePlanner.plan(listOf(cell, vpn), "", "10.10.10.2", Direction.OUTBOUND, defaultLink = vpn)
        assertNull(p.error)
        assertEquals("tun0", p.bindTo?.name)
        assertTrue(p.warnings.isEmpty(), p.warnings.toString())
    }

    @Test fun `datos moviles con VPN que enruta otra subred - ruta del sistema sin aviso`() {
        val p = RoutePlanner.plan(listOf(cell, vpn), "", "172.20.0.9", Direction.OUTBOUND, defaultLink = vpn)
        assertNull(p.bindTo)
        assertTrue(p.warnings.isEmpty())
    }

    @Test fun `wifi en la misma subred - enlaza a wifi`() {
        val p = RoutePlanner.plan(listOf(cell, wifi), "", "192.168.1.20", Direction.OUTBOUND)
        assertEquals("wlan0", p.bindTo?.name)
        assertTrue(p.warnings.isEmpty())
    }

    @Test fun `interfaz preferida se respeta y la ausente avisa`() {
        val p = RoutePlanner.plan(listOf(cell, wifi), "rmnet_data0", "190.25.3.10", Direction.OUTBOUND)
        assertEquals("rmnet_data0", p.bindTo?.name)
        val q = RoutePlanner.plan(listOf(cell), "wlan0", "190.25.3.10", Direction.OUTBOUND, defaultLink = cell)
        assertNull(q.bindTo)
        assertTrue(q.warnings.any { it.contains("wlan0") })
        assertNull(q.error)
    }

    @Test fun `entrada con solo datos moviles - permitido con aviso de CGNAT`() {
        val p = RoutePlanner.plan(listOf(cell), "", null, Direction.INBOUND)
        assertNull(p.error)
        assertEquals("100.71.20.5", p.advertisedIp)
        assertTrue(p.warnings.single().contains("CGNAT"))
    }

    @Test fun `entrada prefiere red local o VPN`() {
        assertEquals("wlan0", RoutePlanner.plan(listOf(cell, wifi), "", null, Direction.INBOUND).bindTo?.name)
        val v = RoutePlanner.plan(listOf(cell, vpn), "", null, Direction.INBOUND)
        assertEquals("tun0", v.bindTo?.name)
        assertTrue(v.warnings.isEmpty())
    }

    @Test fun `sin ninguna red - error`() {
        assertNotNull(RoutePlanner.plan(emptyList(), "", "10.0.0.1", Direction.OUTBOUND).error)
    }

    @Test fun `clasificacion de IP privadas`() {
        listOf("10.10.10.2", "172.16.0.1", "172.31.255.1", "192.168.0.5", "100.64.0.1").forEach { assertTrue(RoutePlanner.isPrivate(it), it) }
        listOf("8.8.8.8", "172.32.0.1", "190.25.3.10", "nombre.local", "").forEach { assertFalse(RoutePlanner.isPrivate(it), it) }
        assertTrue(RoutePlanner.sameSubnet("10.10.10.7", 24, "10.10.10.2"))
        assertFalse(RoutePlanner.sameSubnet("10.10.10.7", 24, "10.10.11.2"))
    }
}
