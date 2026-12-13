package app.tvlink.link

import java.net.Inet4Address

fun createDiscovery(
    discoveryInput: DiscoveryInput?,
    ports: ConnectionPorts = ConnectionPorts(),
): Discovery {
    val tracker = WifiIdentityTracker()
    return Discovery(discoveryInput ?: productionDiscoveryInput(tracker, ports), tracker)
}

/**
 * Production discovery assembled by DeviceLink from its own Wi-Fi identity.
 *
 * The subnet sweep uses the tracker's current address and prefix; without a known
 * identity it falls back to the local LAN address for mDNS and skips the sweep while
 * the prefix is unknown, instead of guessing a subnet.
 */
internal fun productionDiscoveryInput(
    tracker: WifiIdentityTracker,
    ports: ConnectionPorts,
): SocketDiscovery =
    SocketDiscovery(
        ports = ports,
        localAddress = { tracker.current().toLocalLanAddress() },
        prefixLength = { tracker.current()?.prefixLength },
    )

private fun WifiIdentity?.toLocalLanAddress(): Inet4Address? {
    val address =
        this?.address?.let { text ->
            runCatching { Inet4Address.getByName(text) as? Inet4Address }.getOrNull()
        }
    return address ?: LanAddress.local()
}
