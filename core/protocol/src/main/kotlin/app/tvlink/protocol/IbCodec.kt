package app.tvlink.protocol

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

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

/**
 * IB frame format: 20-byte big-endian header (magic, size, type, reserve, checksum) + body.
 *
 * On receive only magic and size are checked. Real TVs send reserve=0/checksum=0 downstream,
 * so validating them would make every real IB channel look corrupt.
 */
object IbCodec {
    const val AXIS_CENTER = 128
    const val AXIS_DEADBAND = 0.10f
    const val HEADER_SIZE = 20
    const val MAX_PROBE_BODY_SIZE = 1024
    const val MAX_FRAME_BODY_SIZE = 1024 * 1024

    private val json = Json { isLenient = true }

    data class Frame(
        val type: Int,
        val body: ByteArray,
    )

    fun encodeHello(reserve: Int): ByteArray = encodeFrame(IbConst.REQ_HELLO, ByteArray(0), reserve, helloId = 0)

    /** Typed factory for one IB key-down body (`[1,<code>,0,0,1]`). */
    fun keyDownCommand(keyCode: Int): IbCommand = IbCommand(IbConst.PROTO_MOUSE, "[1,$keyCode,0,0,1]")

    /** Typed factory for one IB key-up body (`[1,<code>,0,0,0]`). */
    fun keyUpCommand(keyCode: Int): IbCommand = IbCommand(IbConst.PROTO_MOUSE, "[1,$keyCode,0,0,0]")

    /** Typed factory for one CHANGETYPE body (`[<mode>]`). */
    fun changeTypeCommand(mode: Int): IbCommand = IbCommand(IbConst.REQ_CHANGETYPE, "[$mode]")

    /** Typed factory for one relative mouse-move body (`[2,0,<dx>,<dy>,0]`); no normalization. */
    fun mouseMoveCommand(
        dx: Int,
        dy: Int,
    ): IbCommand = IbCommand(IbConst.PROTO_MOUSE, "[${IbConst.EV_REL},0,$dx,$dy,0]")

    /**
     * Typed factory for one joystick axes frame.
     *
     * Axis numbers are the wire domains (left X/Y = 0/1, right X/Y = 2/5). Each normalized
     * value in -1..1 maps onto 0..255 around the 128 centre; magnitudes inside the 0.10
     * deadband collapse to the centre exactly as the original client did.
     */
    fun joystickCommand(
        leftX: Float,
        leftY: Float,
        rightX: Float,
        rightY: Float,
    ): IbCommand {
        val axes =
            listOf(
                0 to axisToWire(leftX),
                1 to axisToWire(leftY),
                2 to axisToWire(rightX),
                5 to axisToWire(rightY),
            )
        val body = axes.joinToString(",", "[", "]") { (axis, value) -> """{"axis":$axis,"value":$value}""" }
        return IbCommand(IbConst.PROTO_JOYSTICK, body)
    }

    /** True when every axis lands on the wire centre, i.e. the TV would see a neutral stick. */
    fun areAxesNeutral(
        leftX: Float,
        leftY: Float,
        rightX: Float,
        rightY: Float,
    ): Boolean = listOf(leftX, leftY, rightX, rightY).all { axisToWire(it) == AXIS_CENTER }

    private fun axisToWire(value: Float): Int {
        require(!value.isNaN()) { "Joystick axis must not be NaN" }
        val clamped = value.coerceIn(-1f, 1f)
        return if (abs(clamped) < AXIS_DEADBAND) AXIS_CENTER else ((clamped + 1) * 255 / 2).roundToInt()
    }

    /**
     * Encodes one upstream frame. The checksum folds the signed session id in as-is: a negative
     * sid still participates verbatim, so it must never be parsed as unsigned.
     */
    fun encodeFrame(
        type: Int,
        body: ByteArray,
        reserve: Int,
        helloId: Int,
    ): ByteArray {
        val frame = ByteBuffer.allocate(HEADER_SIZE + body.size)
        frame.putInt(IbConst.MAGIC)
        frame.putInt(body.size)
        frame.putInt(type)
        frame.putInt(reserve)
        frame.putInt((body.size + reserve) xor helloId)
        frame.put(body)
        return frame.array()
    }

    /** Reads one frame as type to body, or null when magic/size are wrong or the stream ends. */
    fun readFrame(input: InputStream): Pair<Int, ByteArray>? {
        val frame = FrameReader(input, MAX_PROBE_BODY_SIZE).readFrame() ?: return null
        return frame.type to frame.body
    }

    /**
     * Sequential frame reader for one socket. Only magic and body size are checked on receive:
     * real TVs send reserve=0/checksum=0 downstream, so validating them would kill every real
     * IB channel. A null frame means EOF or a lost boundary; the caller drops the session.
     */
    class FrameReader(
        input: InputStream,
        private val maxBodySize: Int = MAX_FRAME_BODY_SIZE,
    ) {
        private val source = DataInputStream(input)

        fun readFrame(): Frame? =
            try {
                val headerBytes = ByteArray(HEADER_SIZE)
                source.readFully(headerBytes)
                val header = ByteBuffer.wrap(headerBytes)
                if (header.int != IbConst.MAGIC) return null
                val bodySize = header.int
                val isBodySizeInRange = bodySize in 0..maxBodySize
                if (!isBodySizeInRange) return null
                val type = header.int
                val body = ByteArray(bodySize)
                if (body.isNotEmpty()) source.readFully(body)
                Frame(type = type, body = body)
            } catch (_: Exception) {
                null
            }
    }

    /**
     * Parses a HELLO version into its integer domain: "3.29" to 329, "3.2" to 302, "3" to 300.
     * Blank or unparseable versions stay unknown (null) instead of collapsing to 0, so callers
     * cannot mistake "version unknown" for "version below every threshold".
     */
    fun parseVer(version: String): Int? {
        if (version.isBlank()) return null
        val parts = version.split('.')
        val isPartCountValid = parts.size in 1..2
        if (!isPartCountValid) return null
        if (parts.last().isEmpty()) return null
        val major = parts.first().toIntOrNull() ?: return null
        // Minor is a version component, so "3.2" is 302 (below a 3.13 gate), not 320.
        // A present but unparseable minor stays unknown instead of being guessed as 0.
        val minorPart = parts.getOrNull(1)
        val minor =
            if (minorPart == null) {
                0
            } else {
                minorPart.padStart(2, '0').take(2).toIntOrNull() ?: return null
            }
        val isMajorInRange = major >= 0 && major <= (Int.MAX_VALUE - minor) / 100
        if (!isMajorInRange) return null
        return major * 100 + minor
    }

    /** sid must parse as a signed integer; a negative sid still feeds the upstream checksum as-is. */
    fun parseHello(bodyBytes: ByteArray): IbHello? {
        val text = String(bodyBytes, Charsets.UTF_8).trimEnd('\u0000')
        val fields =
            try {
                json.parseToJsonElement(text) as? JsonObject
            } catch (_: Exception) {
                null
            } ?: return null
        val sessionId = (fields["sid"] as? JsonPrimitive)?.intOrNull ?: return null
        val version = (fields["ver"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return IbHello(version = version, sessionId = sessionId.toString())
    }
}
