package app.tvlink.app

import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaHttpServerTest {
    private var server: MediaHttpServer? = null

    @AfterTest
    fun stopServer() {
        server?.shutdown()
        server = null
    }

    private class BytesReader(
        private val bytes: ByteArray,
    ) : CastCacheReader {
        private var position = 0L

        override val size: Long = bytes.size.toLong()

        override fun readAt(
            position: Long,
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (position >= bytes.size) return -1
            val count = minOf(length.toLong(), bytes.size - position).toInt()
            bytes.copyInto(
                buffer,
                destinationOffset = offset,
                startIndex = position.toInt(),
                endIndex =
                    position.toInt() + count,
            )
            return count
        }

        override fun close() = Unit
    }

    private fun startServer(
        bytes: ByteArray,
        localHost: String = "127.0.0.1",
        allowedClientIp: String? = "127.0.0.1",
    ): MediaHttpServer {
        val created = MediaHttpServer(writeTimeoutMillis = 500)
        server = created
        check(created.start(localHost, allowedClientIp)) { "server did not bind" }
        created.register("video-test", "video/mp4", bytes.size.toLong()) { BytesReader(bytes) }
        return created
    }

    private fun rawRequest(
        port: Int,
        request: String,
        host: String = "127.0.0.1",
    ): String =
        Socket().use { socket ->
            socket.connect(InetSocketAddress(InetAddress.getByName(host), port))
            socket.soTimeout = 5_000
            socket.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
            String(socket.getInputStream().readBytes(), Charsets.ISO_8859_1)
        }

    @Test
    fun sourcePredicateCanonicalizesIpv6SpellingsAndRejectsOthers() {
        assertTrue(MediaHttpServer.isAllowedSource(InetAddress.getByName("::1"), "::1"))
        assertTrue(MediaHttpServer.isAllowedSource(InetAddress.getByName("0:0:0:0:0:0:0:1"), "::1"))
        assertFalse(MediaHttpServer.isAllowedSource(InetAddress.getByName("::2"), "::1"))
        assertFalse(MediaHttpServer.isAllowedSource(InetAddress.getByName("127.0.0.2"), "127.0.0.1"))
        assertTrue(MediaHttpServer.isAllowedSource(InetAddress.getByName("127.0.0.1"), null))
    }

    @Test
    fun ipv6ServerBindsIpv6AndServesTheLoopsBackTv() {
        val bytes = "ipv6-payload".toByteArray(Charsets.UTF_8)
        val created = startServer(bytes, localHost = "::1", allowedClientIp = "::1")
        assertTrue(created.baseUrl.startsWith("http://[::1]:"), created.baseUrl)
        val response =
            rawRequest(
                created.port,
                "GET /video-test HTTP/1.1\r\nHost: [::1]\r\nConnection: close\r\n\r\n",
                host = "::1",
            )
        assertTrue(response.startsWith("HTTP/1.1 200"), response)
        assertTrue(response.endsWith("ipv6-payload"), response)
    }

    /** B4: sealing an entry refuses new reads and closes every socket already admitted. */
    @Test
    fun sealingAnEntryRefusesNewReadsAndClosesInFlightSockets() {
        val bytes = ByteArray(8 * 1024 * 1024) { (it % 251).toByte() }
        val created = startServer(bytes)
        // A long write deadline isolates the seal as the only thing that can close the
        // in-flight connection: a write-timeout close would make this test vacuous.
        created.writeTimeoutMillis = 60_000
        val socket = Socket()
        try {
            socket.receiveBufferSize = 64 * 1024
            socket.connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), created.port))
            socket.soTimeout = 15_000
            socket.getOutputStream().write(
                "GET /video-test HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                    .toByteArray(Charsets.ISO_8859_1),
            )
            val input = socket.getInputStream()
            // Reading through the headers proves the handler was admitted and is pumping.
            var headerTail = ""
            while (!headerTail.endsWith("\r\n\r\n")) {
                val next = input.read()
                check(next >= 0) { "response headers never arrived" }
                headerTail = (headerTail + next.toChar()).takeLast(4)
            }

            created.unregister("video-test")

            val rejected =
                rawRequest(created.port, "GET /video-test HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            assertTrue(rejected.startsWith("HTTP/1.1 404"), rejected)

            var drained = 0L
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                drained += read
            }
            assertTrue(drained < bytes.size, "retired entry still served $drained of ${bytes.size} bytes")
        } finally {
            socket.close()
        }
    }

    @Test
    fun headRangeAndUnsatisfiableRangeCarryExactHeaders() {
        val bytes = ByteArray(64) { it.toByte() }
        val created = startServer(bytes)
        val head =
            rawRequest(created.port, "HEAD /video-test HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertTrue(head.startsWith("HTTP/1.1 200"), head)
        assertTrue("Content-Length: 64" in head, head)

        val range =
            rawRequest(
                created.port,
                "GET /video-test HTTP/1.1\r\nHost: x\r\nRange: bytes=2-5\r\nConnection: close\r\n\r\n",
            )
        assertTrue(range.startsWith("HTTP/1.1 206"), range)
        assertTrue("Content-Range: bytes 2-5/64" in range, range)

        val unsatisfiable =
            rawRequest(
                created.port,
                "GET /video-test HTTP/1.1\r\nHost: x\r\nRange: bytes=-0\r\nConnection: close\r\n\r\n",
            )
        assertTrue(unsatisfiable.startsWith("HTTP/1.1 416"), unsatisfiable)
        assertTrue("Content-Range: bytes */64" in unsatisfiable, unsatisfiable)

        val suffix =
            rawRequest(
                created.port,
                "GET /video-test HTTP/1.1\r\nHost: x\r\nRange: bytes=-4\r\nConnection: close\r\n\r\n",
            )
        assertTrue(suffix.startsWith("HTTP/1.1 206"), suffix)
        assertTrue("Content-Range: bytes 60-63/64" in suffix, suffix)
        assertEquals(
            405,
            rawRequest(
                created.port,
                "POST /video-test HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n",
            ).split(' ')[1].toInt(),
        )
        assertEquals(404, rawRequest(created.port, "GET /missing HTTP/1.1\r\nHost: x\r\n\r\n").split(' ')[1].toInt())
    }
}
