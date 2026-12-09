package app.tvlink.protocol

import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IpAddressesTest {
    @Test
    fun ipv6SpellingsCanonicalizeToTheCompressedForm() {
        assertEquals("::1", IpAddresses.canonicalLiteral("0:0:0:0:0:0:0:1"))
        assertEquals("::1", IpAddresses.canonicalLiteral("::1"))
        assertEquals("::1", IpAddresses.canonicalLiteral("0:0:0:0:0:0:0:1%lo0"))
        assertEquals("2001:db8::1", IpAddresses.canonicalLiteral("2001:0DB8:0000:0000:0000:0000:0000:0001"))
        assertEquals("::", IpAddresses.canonicalLiteral("0:0:0:0:0:0:0:0"))
        assertEquals("fe80::1", IpAddresses.canonicalLiteral("fe80:0:0:0:0:0:0:1"))
        assertEquals("::ffff:102:304", IpAddresses.canonicalLiteral("::ffff:1.2.3.4"))
    }

    @Test
    fun endpointFormsKeepTheZoneWhileCanonicalFormsStripIt() {
        // Dial/bind endpoints keep the interface scope; comparison/URL forms never do
        // (the TV cannot resolve a phone-local interface name such as %wlan0).
        assertEquals("fe80::1%wlan0", IpAddresses.endpointLiteral("fe80:0:0:0:0:0:0:1%wlan0"))
        assertEquals("fe80::1", IpAddresses.canonicalLiteral("fe80:0:0:0:0:0:0:1%wlan0"))
        assertEquals("::1", IpAddresses.endpointLiteral("::1"))
        assertEquals("192.168.1.20", IpAddresses.endpointLiteral("192.168.1.20"))
    }

    @Test
    fun endpointHostPreservesAScopedInet6AddressZone() {
        val scoped = scopedLinkLocal()
        val endpoint = IpAddresses.endpointHost(scoped)
        assertEquals("fe80::1", IpAddresses.canonical(scoped))
        assertTrue(endpoint.startsWith("fe80::1%"), endpoint)
        assertTrue(endpoint.substringAfter('%').isNotEmpty(), endpoint)
    }

    /** A link-local address bound to some real interface, so the JDK carries its scope. */
    private fun scopedLinkLocal(): Inet6Address {
        val interfaces = NetworkInterface.getNetworkInterfaces().toList()
        check(interfaces.isNotEmpty()) { "no network interface to scope an address with" }
        val addressBytes =
            ByteArray(16).also {
                it[0] = 0xFE.toByte()
                it[1] = 0x80.toByte()
                it[15] = 1
            }
        for (networkInterface in interfaces) {
            val candidate =
                runCatching { Inet6Address.getByAddress("fe80::1", addressBytes, networkInterface) }.getOrNull()
            if (candidate != null) return candidate
        }
        error("no scoped IPv6 address could be constructed")
    }

    @Test
    fun ipv4LeadingZerosAreRemoved() {
        assertEquals("127.0.0.1", IpAddresses.canonicalLiteral("127.000.0.1"))
        assertEquals("192.168.1.20", IpAddresses.canonical(InetAddress.getByName("192.168.1.20")))
        assertTrue(IpAddresses.isIpv6Literal("::1"))
        assertTrue(!IpAddresses.isIpv6Literal("127.0.0.1"))
    }

    @Test
    fun ipLiteralValidationAcceptsIpv4Ipv6AndRejectsHostnames() {
        assertTrue(IpLiterals.isIpLiteral("192.168.1.20"))
        assertTrue(IpLiterals.isIpLiteral("0.0.0.0"))
        assertTrue(IpLiterals.isIpLiteral("255.255.255.255"))
        assertTrue(IpLiterals.isIpLiteral("::1"))
        assertTrue(IpLiterals.isIpLiteral("fe80::1"))
        assertTrue(IpLiterals.isIpLiteral("fe80::1%wlan0"))
        assertTrue(IpLiterals.isIpLiteral("2001:db8::1"))

        assertFalse(IpLiterals.isIpLiteral(""))
        assertFalse(IpLiterals.isIpLiteral("living-room-tv.local"))
        assertFalse(IpLiterals.isIpLiteral("tv"))
        assertFalse(IpLiterals.isIpLiteral("192.168.1"))
        assertFalse(IpLiterals.isIpLiteral("192.168.1.256"))
        assertFalse(IpLiterals.isIpLiteral("192.168.1.-1"))
        assertFalse(IpLiterals.isIpLiteral("192.168.1.20 "))
        assertFalse(IpLiterals.isIpLiteral("::ffff:999.1.1.1"))
        assertFalse(IpLiterals.isIpLiteral("fe80::1%"))
        assertFalse(IpLiterals.isIpLiteral(":192.168.1.20"))
    }
}
