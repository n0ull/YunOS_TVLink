package app.tvlink.app

import app.tvlink.protocol.IpAddresses
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaHttpServerTest {
    private var server: MediaHttpServer? = null
    private lateinit var mediaId: String

    @AfterTest
    fun stopServer() {
        server?.shutdown()
        server = null
    }

    private class BytesReader(
        private val bytes: ByteArray,
    ) : CastCacheReader {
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
        mediaId = created.register("video", "video/mp4", bytes.size.toLong(), onDrained = {}) { BytesReader(bytes) }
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
    fun scopedIpv6BindKeepsTheZoneForBindingButNotForTheAdvertisedUrl() {
        val bytes = "scoped-payload".toByteArray(Charsets.UTF_8)
        val created = MediaHttpServer(writeTimeoutMillis = 500)
        server = created
        val scopedEndpoint = IpAddresses.endpointHost(scopedLoopback())
        assertTrue(scopedEndpoint.contains('%'), scopedEndpoint)

        check(created.start(scopedEndpoint, "::1")) { "scoped server did not bind" }
        mediaId = created.register("video", "video/mp4", bytes.size.toLong(), onDrained = {}) { BytesReader(bytes) }

        // The TV-facing URL is canonical: no phone-local interface name ever leaks into it.
        assertTrue(created.baseUrl.startsWith("http://[::1]:"), created.baseUrl)
        assertFalse(created.baseUrl.contains('%'), created.baseUrl)
        val response =
            rawRequest(
                created.port,
                "GET /$mediaId HTTP/1.1\r\nHost: [::1]\r\nConnection: close\r\n\r\n",
                host = "::1",
            )
        assertTrue(response.startsWith("HTTP/1.1 200"), response)
        assertTrue(response.endsWith("scoped-payload"), response)
    }

    /** `::1` scoped to the loopback interface, so the bind form carries a `%zone`. */
    private fun scopedLoopback(): Inet6Address {
        val addressBytes = ByteArray(16).also { it[15] = 1 }
        val interfaces = NetworkInterface.getNetworkInterfaces().toList()
        // The loopback interface first: ::1 only binds under the loopback scope.
        val ordered = interfaces.filter { runCatching { it.isLoopback }.getOrDefault(false) } + interfaces
        for (networkInterface in ordered) {
            val candidate =
                runCatching { Inet6Address.getByAddress("::1", addressBytes, networkInterface) }.getOrNull()
            if (candidate != null && IpAddresses.endpointHost(candidate).contains('%')) return candidate
        }
        error("no interface-scoped IPv6 loopback address could be constructed")
    }

    @Test
    fun stopClosesAcceptedUnreadConnectionsAndAllowsRestart() {
        val bytes = "after-restart".toByteArray(Charsets.UTF_8)
        val created = startServer(bytes)

        val partials =
            (1..MediaHttpServer.MAX_READERS).map { _ ->
                Socket().apply {
                    connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), created.port))
                    soTimeout = 5_000
                    getOutputStream().write("GET /$mediaId HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                    getOutputStream().flush()
                }
            }
        try {
            Thread.sleep(150)
            created.stop()
            for (partial in partials) {
                assertTrue(isClosedByPeer(partial))
            }
            check(created.start("127.0.0.1", "127.0.0.1")) { "server did not restart after stop" }
            mediaId = created.register("video", "video/mp4", bytes.size.toLong(), onDrained = {}) { BytesReader(bytes) }
            val response =
                rawRequest(created.port, "GET /$mediaId HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            assertTrue(response.endsWith("after-restart"), response)
        } finally {
            partials.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun shutdownPreventsFutureStarts() {
        val created = MediaHttpServer(writeTimeoutMillis = 500)
        server = created
        assertTrue(created.start("127.0.0.1", "127.0.0.1"))
        created.shutdown()
        assertFalse(created.isRunning)
        assertEquals(0, created.port)
        assertEquals("", created.baseUrl)
        assertFalse(created.start("127.0.0.1", "127.0.0.1"))
    }

    private fun isClosedByPeer(socket: Socket): Boolean =
        try {
            socket.getInputStream().read() == -1
        } catch (_: java.net.SocketException) {
            true
        }

    @Test
    fun ipv6ServerBindsIpv6AndServesTheLoopsBackTv() {
        val bytes = "ipv6-payload".toByteArray(Charsets.UTF_8)
        val created = startServer(bytes, localHost = "::1", allowedClientIp = "::1")
        assertTrue(created.baseUrl.startsWith("http://[::1]:"), created.baseUrl)
        val response =
            rawRequest(
                created.port,
                "GET /$mediaId HTTP/1.1\r\nHost: [::1]\r\nConnection: close\r\n\r\n",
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
                "GET /$mediaId HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                    .toByteArray(Charsets.ISO_8859_1),
            )
            val input = socket.getInputStream()
            // Reading through the headers proves the handler was admitted and is pumping.
            val headers = StringBuilder()
            while (!headers.endsWith("\r\n\r\n")) {
                val next = input.read()
                check(next >= 0) { "response headers never arrived" }
                headers.append(next.toChar())
            }
            assertTrue(headers.startsWith("HTTP/1.1 200"), headers.toString())

            created.unregister(mediaId)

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

        // Let the old connection reach EOF before opening a new one on the same listener.
        val rejected = rawRequest(created.port, "GET /$mediaId HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertTrue(rejected.startsWith("HTTP/1.1 404"), rejected)
    }

    @Test
    fun unregisterRejectsNewReadsWhileTheOldReaderIsStillInUse() {
        val created = MediaHttpServer()
        server = created
        assertTrue(created.start("127.0.0.1", "127.0.0.1"))
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val id =
            created.register("video", "video/mp4", 1, onDrained = { drained.countDown() }) {
                object : CastCacheReader {
                    override val size = 1L

                    override fun readAt(
                        position: Long,
                        buffer: ByteArray,
                        offset: Int,
                        length: Int,
                    ): Int {
                        reading.countDown()
                        release.await(15, TimeUnit.SECONDS)
                        return -1
                    }

                    override fun close() = Unit
                }
            }
        val request = "GET /$id HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
        try {
            Socket("127.0.0.1", created.port).use { socket ->
                socket.soTimeout = 5_000
                socket.getOutputStream().write(request.toByteArray(Charsets.ISO_8859_1))
                assertTrue(reading.await(5, TimeUnit.SECONDS), "first GET never reached the cache reader")
                created.unregister(id)
                val response = socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                assertTrue(response.startsWith("HTTP/1.1 200"), response)
            }
            // The TCP connection is closed, but the cache read still owns its lease.
            val rejected = rawRequest(created.port, request)
            assertTrue(rejected.startsWith("HTTP/1.1 404"), rejected)
            assertEquals(1L, drained.count, "media was released during an active read")
        } finally {
            release.countDown()
        }
        assertTrue(drained.await(5, TimeUnit.SECONDS), "last reader did not release the media")
    }

    @Test
    fun headRangeAndUnsatisfiableRangeCarryExactHeaders() {
        val bytes = ByteArray(64) { it.toByte() }
        val created = startServer(bytes)
        val head =
            rawRequest(created.port, "HEAD /$mediaId HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertTrue(head.startsWith("HTTP/1.1 200"), head)
        assertTrue("Content-Length: 64" in head, head)

        val range =
            rawRequest(
                created.port,
                "GET /$mediaId HTTP/1.1\r\nHost: x\r\nRange: bytes=2-5\r\nConnection: close\r\n\r\n",
            )
        assertTrue(range.startsWith("HTTP/1.1 206"), range)
        assertTrue("Content-Range: bytes 2-5/64" in range, range)

        val unsatisfiable =
            rawRequest(
                created.port,
                "GET /$mediaId HTTP/1.1\r\nHost: x\r\nRange: bytes=-0\r\nConnection: close\r\n\r\n",
            )
        assertTrue(unsatisfiable.startsWith("HTTP/1.1 416"), unsatisfiable)
        assertTrue("Content-Range: bytes */64" in unsatisfiable, unsatisfiable)

        val suffix =
            rawRequest(
                created.port,
                "GET /$mediaId HTTP/1.1\r\nHost: x\r\nRange: bytes=-4\r\nConnection: close\r\n\r\n",
            )
        assertTrue(suffix.startsWith("HTTP/1.1 206"), suffix)
        assertTrue("Content-Range: bytes 60-63/64" in suffix, suffix)
        assertEquals(
            405,
            rawRequest(
                created.port,
                "POST /$mediaId HTTP/1.1\r\nHost: x\r\nContent-Length: 0\r\n\r\n",
            ).split(' ')[1].toInt(),
        )
        assertEquals(404, rawRequest(created.port, "GET /missing HTTP/1.1\r\nHost: x\r\n\r\n").split(' ')[1].toInt())
    }
}
