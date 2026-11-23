package app.tvlink.discovery

import java.net.Inet4Address

fun interface DiscoveryNetwork {
    fun observe(update: (DiscoveryNetworkUpdate) -> Unit): AutoCloseable?
}

data class DiscoveryNetworkUpdate(
    val hasWifi: Boolean = false,
    val subnet: DiscoverySubnet? = null,
    val isWifiInvalidated: Boolean = false,
)

data class DiscoverySubnet(
    val address: Inet4Address,
    val prefixLength: Int,
) {
    init {
        require(prefixLength in 0..32)
    }

    fun probeHosts(limit: Int): Sequence<String> {
        val self = address.address.fold(0L) { number, octet -> (number shl 8) or (octet.toLong() and 0xff) }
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
    }

    private fun ipv4Text(address: Long): String =
        listOf(24, 16, 8, 0).joinToString(".") { shift -> ((address shr shift) and 0xff).toString() }
}
