package app.tvlink.protocol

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
    const val HEADER_SIZE = 20
    const val MAX_PROBE_BODY_SIZE = 1024
    const val MAX_FRAME_BODY_SIZE = 1024 * 1024

    private const val MAX_BATCH_FRAMES = 32
    private const val MAX_FRAME_BODY_BYTES = 4096
    private const val MAX_BATCH_BYTES = 65_536
    private val batchTypes = setOf(IbConst.PROTO_MOUSE, IbConst.PROTO_JOYSTICK, IbConst.REQ_CHANGETYPE)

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
     * Axis numbers are the wire domains (left X/Y = 0/1, right X/Y = 2/5). This is the pure
     * wire quantization: each value is clamped to -1..1 (NaN is rejected) and mapped linearly
     * onto 0..255 around the 128 centre. The 0.10 stick deadband is a UI/Remote input semantic
     * and is applied by Remote before a frame reaches this codec, never here.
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
        return ((clamped + 1) * 255 / 2).roundToInt()
    }

    /** Freeze and validate the entire batch before it can occupy a queue slot. */
    internal fun encodeBatch(commands: List<IbCommand>): List<Frame>? {
        val snapshot = commands.toList()
        if (snapshot.size !in 1..MAX_BATCH_FRAMES) return null
        var totalBytes = 0
        val frames = ArrayList<Frame>(snapshot.size)
        for (command in snapshot) {
            if (command.type !in batchTypes) return null
            val bytes = command.body.encodeToByteArray()
            if (bytes.size > MAX_FRAME_BODY_BYTES) return null
            totalBytes += bytes.size
            if (totalBytes > MAX_BATCH_BYTES) return null
            frames += Frame(command.type, bytes)
        }
        return frames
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
        val frame = ByteArray(HEADER_SIZE + body.size)
        frame.writeIntBE(0, IbConst.MAGIC)
        frame.writeIntBE(4, body.size)
        frame.writeIntBE(8, type)
        frame.writeIntBE(12, reserve)
        frame.writeIntBE(16, (body.size + reserve) xor helloId)
        body.copyInto(frame, HEADER_SIZE)
        return frame
    }

    internal fun readFrame(
        maxBodySize: Int,
        readFully: (ByteArray) -> Unit,
    ): Frame? {
        val header = ByteArray(HEADER_SIZE)
        readFully(header)
        if (header.readIntBE(0) != IbConst.MAGIC) return null
        val bodySize = header.readIntBE(4)
        if (bodySize !in 0..maxBodySize) return null
        val body = ByteArray(bodySize)
        if (body.isNotEmpty()) readFully(body)
        return Frame(type = header.readIntBE(8), body = body)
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
        val text = bodyBytes.decodeToString().trimEnd('\u0000')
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
