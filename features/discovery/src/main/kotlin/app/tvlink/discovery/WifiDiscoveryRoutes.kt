package app.tvlink.discovery

/** Consumes serialized Wi-Fi reports. The platform supplies a stable identity until each network is lost. */
class WifiDiscoveryRoutes<NetworkId : Any>(
    private val update: (DiscoveryNetworkUpdate) -> Unit,
) {
    private class WifiLink {
        var ssid: String? = null
        var subnet: DiscoverySubnet? = null
    }

    private val links = linkedMapOf<NetworkId, WifiLink>()
    private var current: NetworkId? = null

    fun available(network: NetworkId) {
        if (network in links) return
        links[network] = WifiLink()
        if (current != null) return
        current = network
        publish()
    }

    fun capabilities(
        network: NetworkId,
        ssid: String?,
    ) {
        val link = links[network] ?: return
        if (ssid == null) return
        val currentSsid = links[current]?.ssid
        link.ssid = ssid
        val isDifferentSsid = currentSsid != null && currentSsid != ssid
        if (!isDifferentSsid) return
        // Only a newly available network may replace a live one. Older callbacks can arrive until onLost.
        if (network != current && network != links.keys.last()) return
        current = network
        publish(isInvalidated = true)
    }

    fun linkProperties(
        network: NetworkId,
        subnet: DiscoverySubnet?,
    ) {
        val link = links[network] ?: return
        if (link.subnet == subnet) return
        link.subnet = subnet
        if (network == current) publish()
    }

    fun lost(network: NetworkId) {
        links.remove(network)
        if (network != current) return
        current = links.keys.lastOrNull()
        publish(isInvalidated = true)
    }

    private fun publish(isInvalidated: Boolean = false) {
        update(
            DiscoveryNetworkUpdate(
                hasWifi = current != null,
                subnet = links[current]?.subnet,
                isWifiInvalidated = isInvalidated,
            ),
        )
    }
}
