package app.tvlink.protocol

object IbConst {
    const val PORT = 3988
    const val MAGIC = 0x11228899
    const val REQ_KEEPALIVE = 0
    const val REQ_HELLO = 1
    const val REQ_MODULEINFO = 8
    const val PROTO_G_SENSOR = 257
    const val PROTO_GYRO_SENSOR = 260
    const val PROTO_MOUSE = 263
    const val REQ_CHANGETYPE = 280
    const val PROTO_JOYSTICK = 296
    const val CHANGETYPE_DEFAULT = 32
    const val CHANGETYPE_JOYSTICK = 1
    const val EV_KEY = 1
    const val EV_REL = 2
    const val BTN_LEFT = 272
    const val RSP_MASK = 0x10000000
    const val PROTO_CURRENTAPP = 274
}

data class IbHello(
    val version: String,
    val sessionId: String,
)

/**
 * One IB batch entry: a frame type plus its text body, encoded as UTF-8 on the wire.
 *
 * The raw constructor is internal to Protocol: callers outside this module build commands
 * through the typed factories on [IbCodec] instead of splicing frame bodies themselves.
 */
@ConsistentCopyVisibility
data class IbCommand internal constructor(
    val type: Int,
    val body: String,
)
