package app.tvlink.protocol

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
    const val ID_LOGIN_RESP = 10100
    const val ID_HEARTBEAT = 10200
    const val ID_OPCMD_KEY = 10500
    const val ID_MODULE_AVAILABILITY = 20000
    const val ID_VCONN_DATA = 20100
    const val ID_VCONN_SYN = 20200
    const val ID_VCONN_FIN = 20300
    const val ID_CMD_PACKAGE_INFO_REQ = 20500
    const val ID_CMD_PACKAGE_INFO_RESP = 20600
    const val ID_CMD_SYSPROP_REQ = 21100
    const val ID_CMD_SYSPROP_RESP = 21200
    const val ID_CMD_SCREENSHOT_REQ = 20900
    const val ID_CMD_SCREENSHOT_RESP = 21000
    const val ID_CMD_LAUNCH_STH = 20400

    /** Largest payload one VConn data frame may carry; larger payloads are never written. */
    const val MAX_VCONN_PAYLOAD_BYTES = 65_536

    /** OpCmd_Key operation: the fallback path only ever sends click. */
    const val KEY_OP_CLICK = 0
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

data class PackageInfoResponse(
    val cmdReqId: Int,
    val packageName: String,
    val existed: Boolean,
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
        val frame = ByteArray(total)
        frame.writeIntBE(0, IdcConst.MAGIC)
        frame.writeIntBE(4, key)
        frame.writeIntBE(8, packetId)
        frame.writeIntBE(12, total)
        body.copyInto(frame, IdcConst.HEADER_LEN)
        return frame
    }

    /** An invalid header loses the boundary. A malformed body can be skipped after reading the whole frame. */
    internal fun readFrame(readFully: (ByteArray) -> Unit): Frame? {
        val header = ByteArray(IdcConst.HEADER_LEN)
        readFully(header)
        if (header.readIntBE(0) != IdcConst.MAGIC) return null
        val total = header.readIntBE(12)
        if (total !in IdcConst.HEADER_LEN..IdcConst.MAX_FRAME_BYTES) return null
        val body = ByteArray(total - IdcConst.HEADER_LEN)
        if (body.isNotEmpty()) readFully(body)
        return Frame(packetId = header.readIntBE(8), key = header.readIntBE(4), body = body)
    }

    /** Login request with fixed ver=0 plaintext negotiation; the encrypted path stays unreachable. */
    fun encodeLogin(loginType: IdcLoginType): ByteArray {
        val json =
            """{"name":"app.tvlink","app_ver_code":1,"client_type":"Android","dev_name":"TVLink",""" +
                """"login_type":${loginType.ordinal},"login_magic_number":0,""" +
                """"encryption_algorithm_ver":0,"encryption_algorithm_detail":""}"""
        return encodeFrame(IdcConst.ID_LOGIN_REQ, IdcConst.UNASSIGNED_KEY, lengthPrefixed(json.encodeToByteArray()))
    }

    internal fun encodeHeartbeatBody(sequence: Int): ByteArray =
        ByteArray(Int.SIZE_BYTES).also { it.writeIntBE(0, sequence) }

    internal fun decodeHeartbeatSequence(body: ByteArray): Int? =
        if (body.size >= Int.SIZE_BYTES) body.readIntBE(0) else null

    /** OpCmd_Key body: big-endian key code then operation (0 click, 1 down, 2 up). */
    fun encodeOpCmdKeyBody(
        keyCode: Int,
        keyOp: Int = IdcConst.KEY_OP_CLICK,
    ): ByteArray {
        val body = ByteArray(8)
        body.writeIntBE(0, keyCode)
        body.writeIntBE(4, keyOp)
        return body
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
        val buf = BodyReader(body)
        if (!buf.hasRemaining()) return null
        return parseJsonObject(buf.getLPString()).intOrNull("mid")
    }

    /** VConnData body decoded into its target module and payload; truncated bodies throw. */
    fun decodeVConnDataBody(body: ByteArray): VConnData {
        val buf = BodyReader(body)
        val moduleId = parseJsonObject(buf.getLPString()).int("mid")
        return VConnData(moduleId, buf.remainingBytes())
    }

    /**
     * ModuleAvailability body: one LPString JSON object. `m_name` is split into name and
     * category only when it is a complete JSON object with both string fields; a bare
     * name containing a colon is never split.
     */
    fun decodeModuleAvailability(body: ByteArray): ModuleAvailability {
        val buf = BodyReader(body)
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

    fun encodePackageInfoRequestBody(
        packageName: String,
        cmdReqId: Int,
    ): ByteArray =
        lengthPrefixed(
            """{"cmdReqID":$cmdReqId}""".encodeToByteArray(),
            """{"pkg":${JsonPrimitive(packageName)}}""".encodeToByteArray(),
        )

    fun decodePackageInfoResponseBody(body: ByteArray): PackageInfoResponse {
        val buf = BodyReader(body)
        val header = parseJsonObject(buf.getLPString())
        val fields = parseJsonObject(buf.getLPString())
        return PackageInfoResponse(header.int("cmdReqID"), fields.text("pkg"), fields.bool("existed"))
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
            """{"is_get_prop":true,"prop_key":${JsonPrimitive(propKey)},"prop_val":""}"""
        return lengthPrefixed(request.encodeToByteArray(), params.encodeToByteArray())
    }

    /** Cmd_SysProp response body: LPString `{"cmdReqID":N}` then LPString properties; no dummy segment. */
    fun decodeSysPropResponseBody(body: ByteArray): SysPropResponse {
        val buf = BodyReader(body)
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
        return lengthPrefixed(request.encodeToByteArray(), params.encodeToByteArray())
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
            """{"launch_type":$launchType,"action":${JsonPrimitive(action)},"extra_str":${JsonPrimitive(extraStr)}}"""
        return lengthPrefixed(json.encodeToByteArray())
    }

    /** Cmd_LaunchSth body decoded; truncated bodies throw, like the other LPString readers. */
    fun decodeLaunchSthBody(body: ByteArray): LaunchSthRequest {
        val fields = parseJsonObject(BodyReader(body).getLPString())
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
        val buf = BodyReader(body)
        val cmdReqId = parseJsonObject(buf.getLPString()).int("cmdReqID")
        buf.getLPString() // {"dummy":0}
        return ScreenshotResponse(cmdReqId = cmdReqId, jpeg = buf.getLPBytes())
    }

    /** Cmd_ScreenShot response body for the scripted TV; the inverse of the decoder above. */
    fun encodeScreenshotResponseBody(
        cmdReqId: Int,
        jpeg: ByteArray,
    ): ByteArray {
        val head = """{"cmdReqID":$cmdReqId}""".encodeToByteArray()
        val dummy = """{"dummy":0}""".encodeToByteArray()
        return lengthPrefixed(head, dummy, jpeg)
    }

    fun decodeLoginResponse(body: ByteArray): LoginResponse {
        val buf = BodyReader(body)
        val ver = buf.readInt()
        val connKey = buf.readInt()
        val udpPort = buf.readInt()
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
        val port = parseJsonObject(projection.decodeToString()).text("projectionport").toIntOrNull()
        return port?.takeIf { it in 1..65535 }
    }

    private fun encodeVConnModuleBody(moduleId: Int): ByteArray =
        lengthPrefixed("""{"mid":$moduleId}""".encodeToByteArray())

    private fun lengthPrefixed(vararg fields: ByteArray): ByteArray {
        val body = ByteArray(fields.sumOf { Int.SIZE_BYTES + it.size })
        var offset = 0
        for (field in fields) {
            body.writeIntBE(offset, field.size)
            offset += Int.SIZE_BYTES
            field.copyInto(body, offset)
            offset += field.size
        }
        return body
    }

    private class BodyReader(
        private val body: ByteArray,
    ) {
        private var offset = 0

        fun hasRemaining(): Boolean = offset < body.size

        fun remainingBytes(): ByteArray = body.copyOfRange(offset, body.size)

        fun readInt(): Int {
            val value = body.readIntBE(offset)
            offset += Int.SIZE_BYTES
            return value
        }

        fun getLPString(): String = getLPBytes().decodeToString()

        fun getLPBytes(): ByteArray {
            val length = readInt()
            if (length <= 0) return ByteArray(0)
            val remaining = body.size - offset
            require(length <= remaining) { "Field length $length exceeds remaining $remaining" }
            val start = offset
            offset += length
            return body.copyOfRange(start, offset)
        }
    }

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
