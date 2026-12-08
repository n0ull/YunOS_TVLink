package app.tvlink.protocol

import java.net.InetAddress
import kotlin.test.Test
import kotlin.test.assertEquals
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
    fun ipv4LeadingZerosAreRemoved() {
        assertEquals("127.0.0.1", IpAddresses.canonicalLiteral("127.000.0.1"))
        assertEquals("192.168.1.20", IpAddresses.canonical(InetAddress.getByName("192.168.1.20")))
        assertTrue(IpAddresses.isIpv6Literal("::1"))
        assertTrue(!IpAddresses.isIpv6Literal("127.0.0.1"))
    }
}
