package app.tvlink.link

enum class DiscoveredSource { MDNS, SCAN, IB_SCAN }

/** A probe result with no scan identity yet; [Discovery] stamps the current scan onto it. */
data class RawCandidate(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val mac: String = "",
    val uuid: String = "",
    val projectionPort: Int = 0,
    val source: DiscoveredSource,
    val ibVersion: String = "",
    /** Identity of the sender for mDNS reports (packet source IP); blank for direct probes. */
    val originKey: String = "",
)

data class DiscoveredDevice(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val mac: String = "",
    val uuid: String = "",
    val projectionPort: Int = 0,
    val source: DiscoveredSource,
    val ibVersion: String = "",
    /** Scan generation this card belongs to; a card from an older scan must not connect. */
    val scanId: Long = 0,
)

fun interface DiscoveryHandle {
    fun stop()

    /** Waits up to [timeoutMs] for started workers to actually exit; false means still running. */
    fun awaitStopped(timeoutMs: Long): Boolean = true
}

/**
 * One controllable discovery run. Production uses real mDNS/subnet sockets;
 * tests substitute a scripted source implementing this same interface.
 */
interface DiscoveryInput {
    fun start(
        onCandidate: (RawCandidate) -> Unit,
        onMdnsFailed: () -> Unit,
        onFinished: () -> Unit,
    ): DiscoveryHandle
}
