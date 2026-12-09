package app.tvlink.app

import app.tvlink.protocol.IpAddresses
import java.net.ConnectException
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
    fun scopedIpv6BindKeepsTheZoneForBindingButNotForTheAdvertisedUrl() {
        val bytes = "scoped-payload".toByteArray(Charsets.UTF_8)
        val created = MediaHttpServer(writeTimeoutMillis = 500)
        server = created
        val scopedEndpoint = IpAddresses.endpointHost(scopedLoopback())
        assertTrue(scopedEndpoint.contains('%'), scopedEndpoint)

        check(created.start(scopedEndpoint, "::1")) { "scoped server did not bind" }
        created.register("video-test", "video/mp4", bytes.size.toLong()) { BytesReader(bytes) }

        // The TV-facing URL is canonical: no phone-local interface name ever leaks into it.
        assertTrue(created.baseUrl.startsWith("http://[::1]:"), created.baseUrl)
        assertFalse(created.baseUrl.contains('%'), created.baseUrl)
        val response =
            rawRequest(
                created.port,
                "GET /video-test HTTP/1.1\r\nHost: [::1]\r\nConnection: close\r\n\r\n",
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

    /**
     * A stop/shutdown landing between the generation check and the bind install must
     * reject the late bind: the binding worker closes its own socket, and no listener
     * appears after the seal.
     */
    @Test
    fun shutdownDuringBindBarrierLeavesNoLateListener() {
        val created = MediaHttpServer(writeTimeoutMillis = 500)
        server = created
        val boundEntered = CountDownLatch(1)
        val releaseBind = CountDownLatch(1)
        val boundPort = AtomicInteger(0)
        created.beforeBindInstall = { port ->
            boundPort.set(port)
            boundEntered.countDown()
            check(releaseBind.await(5, TimeUnit.SECONDS)) { "test never released the bind barrier" }
        }
        val startResult = AtomicReference<Boolean?>()
        val starter =
            Thread({ startResult.set(created.start("127.0.0.1", "127.0.0.1")) }, "media-bind-worker").apply {
                isDaemon = true
                start()
            }
        assertTrue(boundEntered.await(5, TimeUnit.SECONDS))
        // The bind succeeded but its install is parked: shutdown wins the race now.
        created.shutdown()
        releaseBind.countDown()
        starter.join(5_000)
        assertFalse(starter.isAlive)

        assertEquals(false, startResult.get())
        assertFalse(created.isRunning)
        assertEquals(0, created.port)
        assertEquals("", created.baseUrl)
        assertFailsWith<ConnectException> {
            Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", boundPort.get()), 1_000)
            }
        }
        assertTrue(created.awaitStopped(5_000))
        assertEquals(0, created.unsettledHandlers)
        // Sealed for good: a later start can never bind again.
        assertFalse(created.start("127.0.0.1", "127.0.0.1"))
    }

    /**
     * Every accepted socket is tracked even before its headers arrive: stop closes them
     * all (including queued ones) and returns the full 8-client quota to a restarted
     * server (stop is not terminal — only shutdown seals).
     */
    @Test
    fun stopClosesAcceptedUnreadConnectionsAndReturnsAllClientSlots() {
        val bytes = "after-restart".toByteArray(Charsets.UTF_8)
        val created = startServer(bytes)

        val partials =
            (1..MediaHttpServer.MAX_READERS).map { _ ->
                Socket().apply {
                    connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), created.port))
                    soTimeout = 5_000
                    // Request line only: the handler stays blocked reading headers.
                    getOutputStream().write("GET /video-test HTTP/1.1\r\n".toByteArray(Charsets.ISO_8859_1))
                    getOutputStream().flush()
                }
            }
        try {
            // Wait for the 8 real accepted connections (not the double-counted
            // unsettled aggregate) to be tracked before probing the 9th.
            awaitAcceptedClients(created, MediaHttpServer.MAX_READERS)
            // The 9th client exceeds the quota and is refused at admit time.
            val ninth =
                Socket().apply {
                    connect(InetSocketAddress(InetAddress.getByName("127.0.0.1"), created.port))
                    soTimeout = 5_000
                    getOutputStream().write("GET /video-test HTTP/1.1\r\nHost: x\r\n\r\n".toByteArray())
                    getOutputStream().flush()
                }
            try {
                assertTrue(isClosedByPeer(ninth))
            } finally {
                ninth.close()
            }

            created.stop()
            for (partial in partials) {
                assertTrue(isClosedByPeer(partial))
            }
            assertTrue(created.awaitStopped(5_000))

            // Slots fully returned: the same instance binds and serves again.
            check(created.start("127.0.0.1", "127.0.0.1")) { "server did not restart after stop" }
            created.register("video-test", "video/mp4", bytes.size.toLong()) { BytesReader(bytes) }
            val response =
                rawRequest(created.port, "GET /video-test HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
            assertTrue(response.endsWith("after-restart"), response)
        } finally {
            partials.forEach { runCatching { it.close() } }
        }
    }

    /** A peer close surfaces as EOF, or as a reset when it closes with unread data. */
    private fun isClosedByPeer(socket: Socket): Boolean =
        try {
            socket.getInputStream().read() == -1
        } catch (_: java.net.SocketException) {
            true
        }

    private fun awaitAcceptedClients(
        mediaServer: MediaHttpServer,
        expected: Int,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (mediaServer.acceptedClientCount != expected) {
            check(System.nanoTime() < deadline) {
                "acceptedClientCount stayed at ${mediaServer.acceptedClientCount}, expected $expected"
            }
            Thread.sleep(10)
        }
    }

    /**
     * `stopIfCurrent(token)` stops only the listener installed under that token: a
     * stale token (its listener already replaced) must not kill the current listener
     * or clear the registry entries registered on it.
     */
    @Test
    fun stopIfCurrentOnlyStopsItsOwnListenerGeneration() {
        val bytes = "token-payload".toByteArray(Charsets.UTF_8)
        val created = MediaHttpServer(writeTimeoutMillis = 500)
        server = created

        val firstToken =
            checkNotNull(created.startWithToken("127.0.0.1", "127.0.0.1")) { "first bind failed" }
        val secondToken =
            checkNotNull(created.startWithToken("127.0.0.1", "127.0.0.1")) { "second bind failed" }
        assertTrue(secondToken != firstToken)
        created.register("video-test", "video/mp4", bytes.size.toLong()) { BytesReader(bytes) }
        val urlBefore = created.baseUrl

        // The stale first generation tries to reject its own (already replaced) bind.
        created.stopIfCurrent(firstToken)
        assertTrue(created.isRunning)
        assertEquals(urlBefore, created.baseUrl)
        val response =
            rawRequest(created.port, "GET /video-test HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        assertTrue(response.endsWith("token-payload"), response)

        // The current token stops exactly its listener.
        created.stopIfCurrent(secondToken)
        assertFalse(created.isRunning)
        assertEquals("", created.baseUrl)
        assertTrue(created.awaitStopped(5_000))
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
