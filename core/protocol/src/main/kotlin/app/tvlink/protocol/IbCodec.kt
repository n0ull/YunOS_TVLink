package app.tvlink.protocol

import java.io.DataInputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Random
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

object IbConst {
    const val PORT = 3988
    const val MAGIC = 0x11228899
    const val REQ_HELLO = 1
    const val RSP_MASK = 0x10000000
}

data class IbHello(
    val version: String,
    val sessionId: String,
)

/**
 * IB frame format: 20-byte big-endian header (magic, size, type, reserve, checksum) + body.
 *
 * On receive only magic and size are checked. Real TVs send reserve=0/checksum=0 downstream,
 * so validating them would make every real IB channel look corrupt.
 */
object IbCodec {
    const val HEADER_SIZE = 20
    const val MAX_PROBE_BODY_SIZE = 1024

    private val json = Json { isLenient = true }

    fun encodeHello(reserve: Int): ByteArray {
        val frame = ByteBuffer.allocate(HEADER_SIZE)
        frame.putInt(IbConst.MAGIC)
        frame.putInt(0)
        frame.putInt(IbConst.REQ_HELLO)
        frame.putInt(reserve)
        frame.putInt(reserve)
        return frame.array()
    }

    /** Reads one frame as type to body, or null when magic/size are wrong or the stream ends. */
    fun readFrame(input: InputStream): Pair<Int, ByteArray>? =
        try {
            val source = DataInputStream(input)
            val headerBytes = ByteArray(HEADER_SIZE)
            source.readFully(headerBytes)
            val header = ByteBuffer.wrap(headerBytes)
            if (header.int != IbConst.MAGIC) return null
            val bodySize = header.int
            if (bodySize !in 0..MAX_PROBE_BODY_SIZE) return null
            val type = header.int
            val body = ByteArray(bodySize)
            if (body.isNotEmpty()) source.readFully(body)
            type to body
        } catch (_: Exception) {
            null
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

/** Single HELLO probe with no session, reader, writer or keepalive behind it. */
object IbTransport {
    fun probeIbHello(
        host: String,
        port: Int = IbConst.PORT,
        timeoutMs: Int,
        isActive: () -> Boolean = { true },
    ): IbHello? =
        try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.tcpNoDelay = true
                socket.soTimeout = timeoutMs
                val output = socket.getOutputStream()
                output.write(IbCodec.encodeHello(Random().nextInt()))
                output.flush()
                val (type, body) = IbCodec.readFrame(socket.getInputStream()) ?: return null
                val isHelloResponse = type == (IbConst.RSP_MASK or IbConst.REQ_HELLO)
                if (!isHelloResponse || !isActive()) return null
                IbCodec.parseHello(body)
            }
        } catch (_: Exception) {
            null
        }
}
