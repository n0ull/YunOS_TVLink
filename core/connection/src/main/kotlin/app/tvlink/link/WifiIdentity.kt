package app.tvlink.link

/** Observed Wi-Fi route identity: local address, prefix and SSID, each possibly unknown yet. */
data class WifiIdentity(
    val address: String? = null,
    val prefixLength: Int? = null,
    val ssid: String? = null,
)

/**
 * Turns raw connectivity callbacks into route-change events.
 *
 * Repeated capability updates for the same Wi-Fi network carry the same identity and are
 * not a route change, so they must not invalidate an in-flight scan. Only a different
 * identity, or losing the network entirely, produces an event.
 */
class WifiIdentityTracker {
    private var currentIdentity: WifiIdentity? = null

    fun onAvailable(identity: WifiIdentity): NetworkEvent? {
        if (identity == currentIdentity) return null
        currentIdentity = identity
        return NetworkEvent.WifiChanged(ssid = identity.ssid)
    }

    fun onLost(): NetworkEvent? {
        if (currentIdentity == null) return null
        currentIdentity = null
        return NetworkEvent.WifiLost
    }

    fun current(): WifiIdentity? = currentIdentity
}
