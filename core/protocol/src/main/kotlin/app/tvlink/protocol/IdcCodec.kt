package app.tvlink.protocol

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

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

/**
 * IDC frame format: 16-byte big-endian header (magic, key, packetId, total including header),
 * then the body.
 */
object IdcCodec {
    /** VConn packet ids that only the module-write path may emit; the generic command path refuses them. */
    fun isVConnPacket(packetId: Int): Boolean =
        packetId == IdcConst.ID_VCONN_SYN || packetId == IdcConst.ID_VCONN_DATA || packetId == IdcConst.ID_VCONN_FIN

    data class Frame(
        val packetId: Int,
        val key: Int,
        val body: ByteArray,
    )

    fun encodeFrame(
        packetId: Int,
        key: Int,
        body: ByteArray,
    ): ByteArray {
        val total = IdcConst.HEADER_LEN + body.size
        val out = ByteBuffer.allocate(total)
        out.putInt(IdcConst.MAGIC)
        out.putInt(key)
        out.putInt(packetId)
        out.putInt(total)
        out.put(body)
        return out.array()
    }

    /** Login request with fixed ver=0 plaintext negotiation; the encrypted path stays unreachable. */
    fun encodeLogin(loginType: IdcLoginType): ByteArray {
        val json =
            """{"name":"app.tvlink","app_ver_code":1,"client_type":"Android","dev_name":"TVLink",""" +
                """"login_type":${loginType.ordinal},"login_magic_number":0,""" +
                """"encryption_algorithm_ver":0,"encryption_algorithm_detail":""}"""
        val body = ByteBuffer.allocate(lpStringSize(json))
        body.putLPString(json)
        return encodeFrame(IdcConst.ID_LOGIN_REQ, IdcConst.UNASSIGNED_KEY, body.array())
    }

    internal fun encodeHeartbeatBody(sequence: Int): ByteArray =
        ByteBuffer.allocate(Int.SIZE_BYTES).putInt(sequence).array()

    internal fun decodeHeartbeatSequence(body: ByteArray): Int? =
        if (body.size >= Int.SIZE_BYTES) ByteBuffer.wrap(body).int else null

    /** OpCmd_Key body: big-endian key code then operation (0 click, 1 down, 2 up). */
    fun encodeOpCmdKeyBody(
        keyCode: Int,
        keyOp: Int = IdcConst.KEY_OP_CLICK,
    ): ByteArray {
        val body = ByteBuffer.allocate(8)
        body.putInt(keyCode)
        body.putInt(keyOp)
        return body.array()
    }

    /** VConnSyn body: a single LPString `{"mid":N}` naming the module to open. */
    fun encodeVConnSynBody(moduleId: Int): ByteArray = encodeVConnModuleBody(moduleId)

    /** VConnData body: LPString `{"mid":N}` followed by the raw module payload. */
    fun encodeVConnDataBody(
        moduleId: Int,
        payload: ByteArray,
    ): ByteArray {
        val head = encodeVConnModuleBody(moduleId)
        return head + payload
    }

    /** Module id of a VConnSyn/VConnFin body, or null when the body does not carry one. */
    fun decodeVConnModuleIdBody(body: ByteArray): Int? {
        val buf = ByteBuffer.wrap(body)
        if (!buf.hasRemaining()) return null
        return parseJsonObject(buf.getLPString()).intOrNull("mid")
    }

    /** VConnData body decoded into its target module and payload; truncated bodies throw. */
    fun decodeVConnDataBody(body: ByteArray): VConnData {
        val buf = ByteBuffer.wrap(body)
        val moduleId = parseJsonObject(buf.getLPString()).int("mid")
        val payload = ByteArray(buf.remaining())
        buf.get(payload)
        return VConnData(moduleId, payload)
    }

    /**
     * ModuleAvailability body: one LPString JSON object. `m_name` is split into name and
     * category only when it is a complete JSON object with both string fields; a bare
     * name containing a colon is never split.
     */
    fun decodeModuleAvailability(body: ByteArray): ModuleAvailability {
        val buf = ByteBuffer.wrap(body)
        val fields = parseJsonObject(buf.getLPString())
        val rawName = fields.text("m_name")
        val split = splitModuleName(rawName)
        return ModuleAvailability(
            moduleId = fields.int("m_id"),
            name = split.first,
            category = split.second,
            version = fields.int("m_ver"),
            extProp = fields.text("m_extprop"),
            online = fields.bool("isOnline"),
        )
    }

    /**
     * Cmd_SysProp request body (CmdReqBase): LPString `{"cmdReqID":N}` then LPString
     * `{"is_get_prop":true,"prop_key":K,"prop_val":""}`. This codec only ever reads.
     */
    fun encodeSysPropRequestBody(
        propKey: String,
        cmdReqId: Int,
    ): ByteArray {
        val request = """{"cmdReqID":$cmdReqId}"""
        val params =
            """{"is_get_prop":true,"prop_key":"${jsonEscape(propKey)}","prop_val":""}"""
        val body = ByteBuffer.allocate(lpStringSize(request) + lpStringSize(params))
        body.putLPString(request)
        body.putLPString(params)
        return body.array()
    }

    /** Cmd_SysProp response body: LPString `{"cmdReqID":N}` then LPString properties; no dummy segment. */
    fun decodeSysPropResponseBody(body: ByteArray): SysPropResponse {
        val buf = ByteBuffer.wrap(body)
        val cmdReqId = parseJsonObject(buf.getLPString()).int("cmdReqID").takeIf { it > 0 }
        val fields = parseJsonObject(buf.getLPString())
        return SysPropResponse(
            cmdReqId = cmdReqId,
            propKey = fields.text("prop_key"),
            propValue = fields.text("prop_val"),
        )
    }

    /**
     * Cmd_ScreenShot request body (CmdReqBase): LPString `{"cmdReqID":N}` then LPString
     * resize/compression params. The size is fixed at 1280x720 JPEG quality 90, matching
     * the original client's screenshot request.
     */
    fun encodeScreenshotRequestBody(cmdReqId: Int): ByteArray {
        val request = """{"cmdReqID":$cmdReqId}"""
        val params = """{"resize_ratio":0,"resize_w":1280,"resize_h":720,"compress_quality":90}"""
        val body = ByteBuffer.allocate(lpStringSize(request) + lpStringSize(params))
        body.putLPString(request)
        body.putLPString(params)
        return body.array()
    }

    /**
     * Cmd_LaunchSth body: a single LPString JSON object, the one exception to the
     * CmdReqBase two-string form. Service launches (type 1) carry no version gate.
     */
    fun encodeLaunchSthBody(
        launchType: Int,
        action: String,
        extraStr: String = "",
    ): ByteArray {
        val json =
            """{"launch_type":$launchType,"action":"${jsonEscape(action)}","extra_str":"${jsonEscape(extraStr)}"}"""
        val body = ByteBuffer.allocate(lpStringSize(json))
        body.putLPString(json)
        return body.array()
    }

    /** Cmd_LaunchSth body decoded; truncated bodies throw, like the other LPString readers. */
    fun decodeLaunchSthBody(body: ByteArray): LaunchSthRequest {
        val fields = parseJsonObject(ByteBuffer.wrap(body).getLPString())
        return LaunchSthRequest(
            launchType = fields.int("launch_type"),
            action = fields.text("action"),
            extraStr = fields.text("extra_str"),
        )
    }

    /**
     * Cmd_ScreenShot response body: LPString `{"cmdReqID":N}`, LPString dummy segment
     * (`{"dummy":0}`), then LPBytes carrying the JPEG. Truncated bodies throw, so the
     * caller discards the frame instead of retaining a partial image.
     */
    fun decodeScreenshotResponseBody(body: ByteArray): ScreenshotResponse {
        val buf = ByteBuffer.wrap(body)
        val cmdReqId = parseJsonObject(buf.getLPString()).int("cmdReqID")
        buf.getLPString() // {"dummy":0}
        return ScreenshotResponse(cmdReqId = cmdReqId, jpeg = buf.getLPBytes())
    }

    /** Cmd_ScreenShot response body for the scripted TV; the inverse of the decoder above. */
    fun encodeScreenshotResponseBody(
        cmdReqId: Int,
        jpeg: ByteArray,
    ): ByteArray {
        val head = lpStringSize("""{"cmdReqID":$cmdReqId}""")
        val dummy = lpStringSize("""{"dummy":0}""")
        val body = ByteBuffer.allocate(head + dummy + Int.SIZE_BYTES + jpeg.size)
        body.putLPString("""{"cmdReqID":$cmdReqId}""")
        body.putLPString("""{"dummy":0}""")
        body.putInt(jpeg.size)
        body.put(jpeg)
        return body.array()
    }

    fun decodeLoginResponse(body: ByteArray): LoginResponse {
        val buf = ByteBuffer.wrap(body)
        val ver = buf.int
        val connKey = buf.int
        val udpPort = buf.int
        if (!buf.hasRemaining()) {
            return LoginResponse(ver = ver, connKey = connKey, udpPort = udpPort)
        }
        val fields = parseJsonObject(buf.getLPString())
        val ddhParams = mutableMapOf<String, ByteArray>()
        for (key in fields.stringArray("dev_ddhparamkeys")) {
            ddhParams[key] = buf.getLPBytes()
        }
        return LoginResponse(
            ver = ver,
            connKey = connKey,
            udpPort = udpPort,
            devName = fields.text("dev_name"),
            devModel = fields.text("dev_model"),
            devUuid = fields.text("dev_uuid"),
            devOs = fields.text("dev_os"),
            devOsVer = fields.text("dev_os_ver"),
            ddhParams = ddhParams,
        )
    }

    internal fun decodeProjectionPort(ddhParams: Map<String, ByteArray>): Int? {
        val projection = ddhParams["mediaprojection"] ?: return null
        val port = parseJsonObject(String(projection, Charsets.UTF_8)).text("projectionport").toIntOrNull()
        return port?.takeIf { it in 1..65535 }
    }

    /**
     * Reads one whole frame. Returns null on EOF or loss of sync (magic mismatch, total out of
     * range): after that the frame boundary is unknowable, so the caller must drop the connection.
     * A frame that was read whole but fails body decoding is the caller's to skip, not this reader's.
     */
    class FrameReader(
        input: InputStream,
    ) {
        private val source = DataInputStream(input)

        fun readFrame(): Frame? =
            try {
                val header = ByteArray(IdcConst.HEADER_LEN)
                source.readFully(header)
                val head = ByteBuffer.wrap(header)
                if (head.int != IdcConst.MAGIC) return null
                val key = head.int
                val packetId = head.int
                val total = head.int
                val isTotalInRange = total in IdcConst.HEADER_LEN..IdcConst.MAX_FRAME_BYTES
                if (!isTotalInRange) return null
                val body = ByteArray(total - IdcConst.HEADER_LEN)
                if (body.isNotEmpty()) source.readFully(body)
                Frame(packetId = packetId, key = key, body = body)
            } catch (_: Exception) {
                null
            }
    }

    private fun ByteBuffer.putLPString(value: String) {
        val bytes = value.toByteArray(Charsets.UTF_8)
        putInt(bytes.size)
        put(bytes)
    }

    private fun ByteBuffer.getLPString(): String {
        val length = int
        if (length <= 0) return ""
        require(remaining() >= length) { "LPString length $length exceeds remaining ${remaining()}" }
        val bytes = ByteArray(length)
        get(bytes)
        return String(bytes, Charsets.UTF_8)
    }

    private fun ByteBuffer.getLPBytes(): ByteArray {
        val length = int
        if (length <= 0) return ByteArray(0)
        require(remaining() >= length) { "LPBytes length $length exceeds remaining ${remaining()}" }
        val bytes = ByteArray(length)
        get(bytes)
        return bytes
    }

    private fun encodeVConnModuleBody(moduleId: Int): ByteArray {
        val head = """{"mid":$moduleId}"""
        val body = ByteBuffer.allocate(lpStringSize(head))
        body.putLPString(head)
        return body.array()
    }

    private fun lpStringSize(value: String): Int = 4 + value.toByteArray(Charsets.UTF_8).size

    private val json = Json { isLenient = true }

    /** JSON failure reads as an empty object: a garbled device name must not kill the login. */
    private fun parseJsonObject(text: String): JsonObject =
        try {
            json.parseToJsonElement(text) as? JsonObject ?: JsonObject(emptyMap())
        } catch (_: Exception) {
            JsonObject(emptyMap())
        }

    private fun splitModuleName(rawName: String): Pair<String, String> {
        val fields =
            try {
                json.parseToJsonElement(rawName) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return rawName to ""
        val name = fields["name"] as? JsonPrimitive
        val category = fields["category"] as? JsonPrimitive
        val isCompleteKey = name?.isString == true && category?.isString == true
        return if (isCompleteKey) {
            checkNotNull(name).contentOrNull.orEmpty() to checkNotNull(category).contentOrNull.orEmpty()
        } else {
            rawName to ""
        }
    }

    private fun jsonEscape(value: String): String =
        buildString(value.length + 8) {
            for (char in value) {
                when (char) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (char < ' ') append("\\u%04x".format(Locale.ROOT, char.code)) else append(char)
                }
            }
        }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.int(key: String): Int = intOrNull(key) ?: 0

    private fun JsonObject.intOrNull(key: String): Int? = (this[key] as? JsonPrimitive)?.contentOrNull?.toIntOrNull()

    private fun JsonObject.bool(key: String): Boolean =
        (this[key] as? JsonPrimitive)?.contentOrNull?.toBoolean() ?: false

    private fun JsonObject.stringArray(key: String): List<String> {
        val array = this[key] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }
}
