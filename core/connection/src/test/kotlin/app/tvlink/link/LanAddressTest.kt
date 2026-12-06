package app.tvlink.link

import java.net.Inet4Address
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LanAddressTest {
    private fun address(text: String): Inet4Address = Inet4Address.getByName(text) as Inet4Address

    @Test
    fun probeHostsExcludesSelfOnA24() {
        val hosts = LanAddress.probeHosts(address("192.168.1.50"), prefixLength = 24, limit = 254)
        assertEquals(253, hosts.size)
        assertFalse("192.168.1.50" in hosts)
        assertTrue(hosts.all { it.startsWith("192.168.1.") })
    }

    @Test
    fun probeHostsKeepsBothEndsOnA31() {
        val hosts = LanAddress.probeHosts(address("10.0.0.1"), prefixLength = 31, limit = 10)
        assertEquals(listOf("10.0.0.0"), hosts)
    }

    @Test
    fun probeHostsIsEmptyOnA32() {
        val hosts = LanAddress.probeHosts(address("10.0.0.1"), prefixLength = 32, limit = 10)
        assertEquals(emptyList(), hosts)
    }

    @Test
    fun probeHostsDoesNotOverflowOnA0() {
        val hosts = LanAddress.probeHosts(address("1.2.3.4"), prefixLength = 0, limit = 5)
        assertEquals(5, hosts.size)
        assertTrue("1.2.3.4" !in hosts)
    }

    @Test
    fun probeHostsCentresTheWindowOnTheLocalAddress() {
        val hosts = LanAddress.probeHosts(address("192.168.1.200"), prefixLength = 24, limit = 10).toSet()
        val expectedWindow = (195..205).map { "192.168.1.$it" }.toSet() - "192.168.1.200"
        assertEquals(expectedWindow.size, hosts.size)
        assertTrue(hosts.all { it in expectedWindow })
    }
}
