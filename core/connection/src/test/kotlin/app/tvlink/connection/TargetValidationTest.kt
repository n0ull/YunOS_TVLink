package app.tvlink.connection

import app.tvlink.device.DeviceTarget
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TargetValidationTest {
    @Test
    fun acceptsBoundedLiteralAddressesAndRejectsDnsOrMalformedAddresses() {
        listOf("127.0.0.1", "192.168.1.255", "::1", "fe80::1%wlan0", "::ffff:192.168.1.2")
            .forEach { assertTrue(isValidTarget(DeviceTarget(it)), it) }
        listOf("tv.local", "1.2.3", "256.1.2.3", "1.2.3.-1", ":::1", "1::2::3", "fe80::1%", "x".repeat(129))
            .forEach { assertFalse(isValidTarget(DeviceTarget(it)), it) }
    }

    @Test
    fun utf8LimitsApplyBeforeOwnershipOrWorkerCreation() {
        assertTrue(isValidTarget(DeviceTarget("127.0.0.1", name = "中".repeat(85))))
        assertFalse(isValidTarget(DeviceTarget("127.0.0.1", name = "中".repeat(86))))
        assertFalse(isValidTarget(DeviceTarget("127.0.0.1", name = "\uD800")))
        assertFalse(isValidTarget(DeviceTarget("127.0.0.1", projectionPort = 65536)))
    }
}
