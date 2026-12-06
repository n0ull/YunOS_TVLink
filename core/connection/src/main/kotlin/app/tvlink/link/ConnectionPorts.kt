package app.tvlink.link

import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IdcConst

/**
 * Wire ports, overridable so loopback test TVs can listen on temporary ports.
 *
 * [sessionEndpoint] maps a selected target to the address actually dialed for its session:
 * DeviceLink owns the selection's route address, which is the target IP in production and
 * may be a loopback alias in tests. Discovery probing does not use it.
 */
data class ConnectionPorts(
    val idc: Int = IdcConst.TCP_PORT,
    val idcDetect: Int = IdcConst.TCP_PORT_DETECT,
    val ib: Int = IbConst.PORT,
    val sessionEndpoint: (targetIp: String, defaultPort: Int) -> Pair<String, Int> =
        { targetIp, defaultPort -> targetIp to defaultPort },
)
