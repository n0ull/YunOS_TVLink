package app.tvlink.link

import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IdcConst

/**
 * Wire ports, overridable so loopback test TVs can listen on temporary ports.
 *
 * The dialed host is always the selected target; only the port may be overridden.
 * [idcPortFor] and [ibPortFor] resolve a per-target port first (loopback acceptance
 * runs select `127.0.0.1`/`::1` directly and distinguish several scripted TVs on the
 * same loopback address by their ports); the static [idc]/[ib] are the fallback.
 * Discovery probing does not use the per-target overrides.
 *
 * [castPort] and [castPortFor] override the cast control port the same way.
 */
data class ConnectionPorts(
    val idc: Int = IdcConst.TCP_PORT,
    val idcDetect: Int = IdcConst.TCP_PORT_DETECT,
    val ib: Int = IbConst.PORT,
    val idcPortFor: (targetIp: String) -> Int? = { null },
    val ibPortFor: (targetIp: String) -> Int? = { null },
    val castPort: Int? = null,
    val castPortFor: (targetIp: String) -> Int? = { castPort },
)
