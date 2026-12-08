package app.tvlink.link

import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IdcConst

/**
 * Wire ports, overridable so loopback test TVs can listen on temporary ports.
 *
 * [sessionEndpoint] maps a selected target to the address actually dialed for its session:
 * DeviceLink owns the selection's route address, which is the target IP in production and
 * may be a loopback alias in tests. Discovery probing does not use it.
 *
 * [castPort] and [castPortFor] override the cast control port without touching the dialed
 * host: a loopback acceptance run selects `127.0.0.1` or `::1` directly and injects only
 * the scripted TV's cast port. [castPortFor] is consulted with the logical target IP first
 * (test doubles resolve it dynamically); the static [castPort] is the fallback.
 */
data class ConnectionPorts(
    val idc: Int = IdcConst.TCP_PORT,
    val idcDetect: Int = IdcConst.TCP_PORT_DETECT,
    val ib: Int = IbConst.PORT,
    val sessionEndpoint: (targetIp: String, defaultPort: Int) -> Pair<String, Int> =
        { targetIp, defaultPort -> targetIp to defaultPort },
    val castPort: Int? = null,
    val castPortFor: (targetIp: String) -> Int? = { castPort },
)
