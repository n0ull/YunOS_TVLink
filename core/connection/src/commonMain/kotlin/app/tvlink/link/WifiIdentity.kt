package app.tvlink.link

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
