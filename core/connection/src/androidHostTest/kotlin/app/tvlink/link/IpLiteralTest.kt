package app.tvlink.link

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IpLiteralTest {
    @Test
    fun acceptsIpv4AndIpv6Literals() {
        assertTrue(isIpLiteral("192.168.1.20"))
        assertTrue(isIpLiteral("0.0.0.0"))
        assertTrue(isIpLiteral("255.255.255.255"))
        assertTrue(isIpLiteral("::1"))
        assertTrue(isIpLiteral("fe80::1"))
        assertTrue(isIpLiteral("fe80::1%wlan0"))
        assertTrue(isIpLiteral("2001:db8::1"))
    }

    @Test
    fun rejectsHostnamesEmptyAndMalformedAddresses() {
        assertFalse(isIpLiteral(""))
        assertFalse(isIpLiteral("living-room-tv.local"))
        assertFalse(isIpLiteral("tv"))
        assertFalse(isIpLiteral("192.168.1"))
        assertFalse(isIpLiteral("192.168.1.256"))
        assertFalse(isIpLiteral("192.168.1.-1"))
        assertFalse(isIpLiteral("192.168.1.20 "))
        assertFalse(isIpLiteral("::ffff:999.1.1.1"))
        assertFalse(isIpLiteral("fe80::1%"))
        assertFalse(isIpLiteral(":192.168.1.20"))
    }
}
