package app.tvlink.protocol

import java.net.ServerSocket
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class IbProbeTest {
    @Test
    fun probeIbHelloReturnsSignedSidAndVersion() {
        ServerSocket(0).use { server ->
            val thread =
                Thread({ serveHello(server) }, "ib-loopback-tv").apply {
                    isDaemon = true
                    start()
                }
            val hello =
                IbTransport.probeIbHello(
                    host = "127.0.0.1",
                    port = server.localPort,
                    timeoutMs = 3000,
                )
            thread.join(3000)
            assertEquals(IbHello(version = "3.29", sessionId = "-310"), hello)
        }
    }

    @Test
    fun parseVerUsesTheIntegerVersionDomain() {
        assertEquals(329, IbCodec.parseVer("3.29"))
        assertEquals(302, IbCodec.parseVer("3.2"))
        assertEquals(300, IbCodec.parseVer("3"))
        assertEquals(null, IbCodec.parseVer(""))
        assertEquals(null, IbCodec.parseVer("3.x"))
        assertEquals(null, IbCodec.parseVer("3.29.1"))
    }

    @Test
    fun encodeFrameFoldsTheSignedSidIntoTheChecksum() {
        val body = "[1,103,0,0,1]".toByteArray(Charsets.UTF_8)
        val frame = IbCodec.encodeFrame(IbConst.PROTO_MOUSE, body, reserve = 100, helloId = -310)
        val header = ByteBuffer.wrap(frame)
        assertEquals(IbConst.MAGIC, header.int)
        assertEquals(body.size, header.int)
        assertEquals(IbConst.PROTO_MOUSE, header.int)
        assertEquals(100, header.int)
        assertEquals((body.size + 100) xor -310, header.int)
    }

    @Test
    fun parseHelloRequiresAnIntegerSid() {
        assertNull(IbCodec.parseHello("""{"ver":"3.29"}""".toByteArray()))
        assertNull(IbCodec.parseHello("""{"sid":310.5,"ver":"3.29"}""".toByteArray()))
        assertNull(IbCodec.parseHello("not json".toByteArray()))
    }

    /** Loopback TV built by hand: reads one HELLO request header, answers one HELLO response. */
    private fun serveHello(server: ServerSocket) {
        try {
            server.accept().use { socket ->
                val requestHeader = ByteArray(IbCodec.HEADER_SIZE)
                var read = 0
                val input = socket.getInputStream()
                while (read < requestHeader.size) {
                    val count = input.read(requestHeader, read, requestHeader.size - read)
                    if (count < 0) return
                    read += count
                }
                val request = ByteBuffer.wrap(requestHeader)
                check(request.int == IbConst.MAGIC) { "bad magic in HELLO request" }
                val body = """{"sid":-310,"ver":"3.29"}""".toByteArray(Charsets.UTF_8)
                val response = ByteBuffer.allocate(IbCodec.HEADER_SIZE + body.size)
                response.putInt(IbConst.MAGIC)
                response.putInt(body.size)
                response.putInt(IbConst.RSP_MASK or IbConst.REQ_HELLO)
                response.putInt(0) // reserve: real TVs send 0 downstream
                response.putInt(0) // checksum: likewise unchecked on receive
                response.put(body)
                socket.getOutputStream().write(response.array())
                socket.getOutputStream().flush()
            }
        } catch (_: Exception) {
            // Client going away mid-probe is an expected way for this loop to end.
        }
    }
}
