package app.tvlink.link

/** A TV control lane. DeviceLink owns lane identity; the app only names a lane to retry it. */
enum class Channel { IDC, IB }

/** Connectivity callbacks reduced to the events the app reacts to. SSID may be missing. */
sealed interface NetworkEvent {
    data object WifiLost : NetworkEvent

    data class WifiChanged(
        val ssid: String?,
    ) : NetworkEvent
}
