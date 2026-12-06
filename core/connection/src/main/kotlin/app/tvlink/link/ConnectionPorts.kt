package app.tvlink.link

import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IdcConst

/** Wire ports, overridable so loopback test TVs can listen on temporary ports. */
data class ConnectionPorts(
    val idc: Int = IdcConst.TCP_PORT,
    val idcDetect: Int = IdcConst.TCP_PORT_DETECT,
    val ib: Int = IbConst.PORT,
)
