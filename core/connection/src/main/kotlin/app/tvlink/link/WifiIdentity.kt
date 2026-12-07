package app.tvlink.link

import java.net.Inet4Address

/** Observed Wi-Fi route identity: local address, prefix and SSID, each possibly unknown yet. */
data class WifiIdentity(
    val address: String? = null,
    val prefixLength: Int? = null,
    val ssid: String? = null,
)

/**
 * Raw Wi-Fi observations supplied by the platform (Host).
 *
 * [networkId] is the platform's stable identity for one network. A different id is a
 * different network even when address and prefix repeat and the SSID is missing, so a
 * handover must be detected from the id, not from the identity fields alone.
 */
sealed interface WifiObservation {
    val networkId: String

    /** The network is available with the reported identity snapshot; fields may still be unknown. */
    data class Available(
        override val networkId: String,
        val identity: WifiIdentity = WifiIdentity(),
    ) : WifiObservation {
        init {
            require(networkId.isNotBlank()) { "networkId must not be blank" }
        }
    }

    /** The network was lost. */
    data class Lost(
        override val networkId: String,
    ) : WifiObservation {
        init {
            require(networkId.isNotBlank()) { "networkId must not be blank" }
        }
    }
}

/**
 * DeviceLink's single valid Wi-Fi identity.
 *
 * Merges repeated observations for the same network, keeps live networks in first-seen
 * order, and reports a route invalidation exactly once per change (a new network, a known
 * address/prefix/SSID change on the current network, or losing the current network).
 * Observations from a superseded network never replace the current one, and observations
 * from a network already reported lost are discarded, so late callbacks from an old
 * network cannot resurrect it.
 *
 * The first observation, and the first observation after the current network was lost
 * (which already invalidated), only establish the current identity.
 */
internal class WifiIdentityTracker {
    private val lock = Any()

    /** Live networks by first-seen order; removed only when reported lost. */
    private val links = linkedMapOf<String, WifiIdentity>()

    /** Networks already reported lost; their late observations are discarded. */
    private val lostNetworkIds = mutableSetOf<String>()

    private var currentNetworkId: String? = null

    /**
     * Merges one platform observation.
     *
     * @return true exactly once for a route change the caller must invalidate; false for
     * duplicates, establishment, fill-in of unknown fields, and discarded late observations.
     */
    fun onObservation(observation: WifiObservation): Boolean =
        synchronized(lock) {
            when (observation) {
                is WifiObservation.Available -> onAvailableLocked(observation)
                is WifiObservation.Lost -> onLostLocked(observation.networkId)
            }
        }

    fun current(): WifiIdentity? =
        synchronized(lock) {
            currentNetworkId?.let { links[it] }
        }

    internal fun currentNetworkId(): String? = synchronized(lock) { currentNetworkId }

    private fun onAvailableLocked(observation: WifiObservation.Available): Boolean {
        val networkId = observation.networkId
        if (networkId in lostNetworkIds) return false
        val previousIdentity = links[networkId]
        val mergedIdentity =
            if (previousIdentity == null) {
                observation.identity
            } else {
                merge(previousIdentity, observation.identity)
            }
        links[networkId] = mergedIdentity
        return when {
            currentNetworkId == null -> {
                currentNetworkId = networkId
                false
            }

            networkId == currentNetworkId -> {
                checkNotNull(previousIdentity)
                isRouteChange(previousIdentity, mergedIdentity)
            }

            previousIdentity == null -> {
                // A newly seen network replaces the current one, even if its address and
                // prefix repeat the old network's and its SSID is missing.
                currentNetworkId = networkId
                true
            }

            else -> {
                false
            }
        }
    }

    private fun onLostLocked(networkId: String): Boolean {
        lostNetworkIds += networkId
        links.remove(networkId)
        if (networkId != currentNetworkId) return false
        // Fall back to the newest network still live, or none until the next observation.
        currentNetworkId = links.keys.lastOrNull()
        return true
    }

    /** Non-null fields win, except a missing SSID never overwrites a known one. */
    private fun merge(
        current: WifiIdentity,
        update: WifiIdentity,
    ): WifiIdentity =
        WifiIdentity(
            address = update.address ?: current.address,
            prefixLength = update.prefixLength ?: current.prefixLength,
            ssid = update.ssid ?: current.ssid,
        )

    /** A change between two known values is a route change; filling in an unknown is not. */
    private fun isRouteChange(
        previous: WifiIdentity,
        merged: WifiIdentity,
    ): Boolean {
        if (isKnownChange(previous.address, merged.address)) return true
        if (isKnownChange(previous.prefixLength, merged.prefixLength)) return true
        if (isKnownChange(previous.ssid, merged.ssid)) return true
        return false
    }

    private fun <T> isKnownChange(
        previous: T?,
        merged: T?,
    ): Boolean = previous != null && merged != null && previous != merged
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
