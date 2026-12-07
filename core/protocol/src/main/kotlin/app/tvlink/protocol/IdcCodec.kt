package app.tvlink.protocol

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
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

    /** OpCmd_Key operations: the fallback path only ever sends click, never down/up pairs. */
    const val KEY_OP_CLICK = 0
    const val KEY_OP_DOWN = 1
    const val KEY_OP_UP = 2
}

/** Login type ordinal goes on the wire; NORMAL and DETECT are the only values this client sends. */
enum class IdcLoginType { UNKNOWN, NORMAL, DETECT, QRCODE }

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

    private fun lpStringSize(value: String): Int = 4 + value.toByteArray(Charsets.UTF_8).size

    private val json = Json { isLenient = true }

    /** JSON failure reads as an empty object: a garbled device name must not kill the login. */
    private fun parseJsonObject(text: String): JsonObject =
        try {
            json.parseToJsonElement(text) as? JsonObject ?: JsonObject(emptyMap())
        } catch (_: Exception) {
            JsonObject(emptyMap())
        }

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.stringArray(key: String): List<String> {
        val array = this[key] as? kotlinx.serialization.json.JsonArray ?: return emptyList()
        return array.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    }
}
