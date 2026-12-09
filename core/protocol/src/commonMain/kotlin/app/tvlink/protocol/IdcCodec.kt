package app.tvlink.protocol

/** IDC wire constants. Port split matters: discovery only sees DETECT, sessions use TCP_PORT. */
object IdcConst {
    const val TCP_PORT = 13510
    const val TCP_PORT_DETECT = 13511
    const val MAGIC = 130311
    const val UNASSIGNED_KEY = -130324
    const val HEADER_LEN = 16
    const val MAX_FRAME_BYTES = 1024 * 1024

    const val ID_LOGIN_REQ = 10000
    const val ID_LOGIN_ENCRYPTION_RESP = 10090
    const val ID_LOGIN_RESP = 10100
    const val ID_HEARTBEAT = 10200
    const val ID_OPCMD_KEY = 10500
    const val ID_MODULE_AVAILABILITY = 20000
    const val ID_VCONN_DATA = 20100
    const val ID_VCONN_SYN = 20200
    const val ID_VCONN_FIN = 20300
    const val ID_CMD_SYSPROP_REQ = 21100
    const val ID_CMD_SYSPROP_RESP = 21200
    const val ID_CMD_SCREENSHOT_REQ = 20900
    const val ID_CMD_SCREENSHOT_RESP = 21000
    const val ID_CMD_LAUNCH_STH = 20400

    /** Largest payload one VConn data frame may carry; larger payloads are never written. */
    const val MAX_VCONN_PAYLOAD_BYTES = 65_536

    /** OpCmd_Key operations: the fallback path only ever sends click, never down/up pairs. */
    const val KEY_OP_CLICK = 0
    const val KEY_OP_DOWN = 1
    const val KEY_OP_UP = 2
}

/**
 * One decoded Cmd_LaunchSth request. [launchType] is the wire ordinal (0 activity,
 * 1 service, 2 activity under a newer form); [extraStr] is an intent data string on
 * the TV side, never a package name to launch directly.
 */
data class LaunchSthRequest(
    val launchType: Int,
    val action: String,
    val extraStr: String = "",
)

/** Login type ordinal goes on the wire; NORMAL and DETECT are the only values this client sends. */
enum class IdcLoginType { UNKNOWN, NORMAL, DETECT, QRCODE }

/**
 * One module broadcast. [name] and [category] are already split when the wire `m_name`
 * was a complete `{"name","category"}` object; a bare name (colon included) stays whole.
 */
data class ModuleAvailability(
    val moduleId: Int,
    val name: String,
    val category: String = "",
    val version: Int = 0,
    val extProp: String = "",
    val online: Boolean,
)

/** One decoded VConn data payload for [moduleId]; packet framing has already been removed. */
class VConnData(
    val moduleId: Int,
    val payload: ByteArray,
)

/** One decoded screenshot response; [jpeg] is the TV's JPEG payload for [cmdReqId]. */
class ScreenshotResponse(
    val cmdReqId: Int,
    val jpeg: ByteArray,
)

/** Decoded system-property response; [cmdReqId] is null when the reply carries no positive id. */
data class SysPropResponse(
    val cmdReqId: Int?,
    val propKey: String,
    val propValue: String,
)

data class LoginResponse(
    val ver: Int = 0,
    val connKey: Int = 0,
    val udpPort: Int = 0,
    val devName: String = "",
    val devModel: String = "",
    val devUuid: String = "",
    val devOs: String = "",
    val devOsVer: String = "",
    val ddhParams: Map<String, ByteArray> = emptyMap(),
)
