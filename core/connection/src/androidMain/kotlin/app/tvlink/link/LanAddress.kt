package app.tvlink.link

import java.net.Inet4Address
import java.net.NetworkInterface

object LanAddress {
    /** Prefer the Wi-Fi interface address when several site-local IPv4 addresses exist. */
    fun local(): Inet4Address? {
        val interfaces =
            runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return null
        var fallback: Inet4Address? = null
        for (networkInterface in interfaces) {
            if (!networkInterface.isUp || networkInterface.isLoopback) continue
            for (address in networkInterface.inetAddresses) {
                if (address !is Inet4Address || !address.isSiteLocalAddress) continue
                if (networkInterface.name.startsWith("wlan")) return address
                if (fallback == null) fallback = address
            }
        }
        return fallback
    }

    /**
     * Hosts to probe, centred on this device. Long arithmetic because a /0 shift overflows Int;
     * /31 and /32 keep every address (RFC 3021 point-to-point links have no broadcast).
     */
    fun probeHosts(
        address: Inet4Address,
        prefixLength: Int,
        limit: Int,
    ): List<String> {
        require(prefixLength in 0..32) { "prefixLength must be in 0..32" }
        val self = address.address.fold(0L) { number, octet -> (number shl 8) or (octet.toLong() and 0xFF) }
        val subnetSize = 1L shl (32 - prefixLength)
        val subnetStart = self / subnetSize * subnetSize
        val reservedAddresses = if (prefixLength < 31) 1 else 0
        val firstHost = subnetStart + reservedAddresses
        val lastHost = subnetStart + subnetSize - 1 - reservedAddresses
        val windowSize = minOf(lastHost - firstHost + 1, limit + 1L)
        val windowStart = (self - windowSize / 2).coerceIn(firstHost, lastHost - windowSize + 1)
        return (windowStart until windowStart + windowSize)
            .asSequence()
            .filter { it != self }
            .take(limit)
            .map(::ipv4Text)
            .toList()
    }

    private fun ipv4Text(address: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { shift -> ((address shr shift) and 0xFF).toString() }
}
