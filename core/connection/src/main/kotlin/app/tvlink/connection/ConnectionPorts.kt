package app.tvlink.connection

import app.tvlink.proto.ib.IbConst
import app.tvlink.proto.idc.IdcConst

data class ConnectionPorts(
    val idc: Int = IdcConst.TCP_PORT,
    val ib: Int = IbConst.PORT,
)
