package app.tvlink.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Scripted loopback cast TV: records control requests and answers per its mode fields. */
internal class ScriptedCastServer : AutoCloseable {
    data class RecordedRequest(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: String,
    )

    enum class SetMediaMode { ACCEPTED, REJECTED, CLOSE_NO_RESPONSE, CODE_999 }

    private val serverSocket = ServerSocket(0)
    val port: Int = serverSocket.localPort
    private val running = AtomicBoolean(true)
    private val sockets = mutableSetOf<Socket>()
    private val acceptThread =
        Thread({ serve() }, "scripted-cast-tv").apply {
            isDaemon = true
            start()
        }

    val requests = CopyOnWriteArrayList<RecordedRequest>()
    val connections = AtomicInteger(0)

    /** Sessions currently open, and the high-water mark: dual control sessions show as 2. */
    val activeConnections = AtomicInteger(0)

    val maxActiveConnections = AtomicInteger(0)

    @Volatile
    var setMediaMode: SetMediaMode = SetMediaMode.ACCEPTED

    @Volatile
    var playbackPositionMs: Long = 0

    @Volatile
    var playbackDurationMs: Long = 120_000

    @Volatile
    var playbackVolume: Int? = 10

    @Volatile
    var followVolumeWrites = true

    @Volatile
    var playbackRate: Int = 1

    @Volatile
    var playbackState: String = "playing"

    /** When set, every response is these raw bytes (malformed-framing tests). */
    @Volatile
    var rawResponse: ByteArray? = null

    @Volatile
    var closeAfterRaw: Boolean = false

    /** After the first response on a connection, push this raw /event and capture its ack. */
    @Volatile
    var eventAfterFirstRequest: ByteArray? = null

    /** Path prefix whose request is recorded, then the connection closes with no response. */
    @Volatile
    var closeWithoutResponseTarget: String? = null

    /** Optional gate held before answering `/play`, to pin the window after `/setmedia`. */
    @Volatile
    var playResponseGate: CountDownLatch? = null

    @Volatile
    var mediaResponseGate: CountDownLatch? = null

    val eventAckLatch = CountDownLatch(1)

    @Volatile
    var eventAckLine: String? = null

    fun playbackInfoCount(): Int = requests.count { it.target.startsWith("/playback-info") }

    fun setMediaCount(): Int = requests.count { it.target == "/setmedia" }

    override fun close() {
        if (running.compareAndSet(true, false)) {
            runCatching { serverSocket.close() }
            synchronized(sockets) { sockets.toList() }.forEach { runCatching { it.close() } }
            acceptThread.interrupt()
        }
    }

    private fun serve() {
        while (running.get()) {
            val socket =
                try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    return
                }
            connections.incrementAndGet()
            maxActiveConnections.accumulateAndGet(activeConnections.incrementAndGet()) { current, next ->
                maxOf(current, next)
            }
            synchronized(sockets) { sockets += socket }
            Thread({
                try {
                    handle(socket)
                } catch (_: Exception) {
                    // Client went away.
                } finally {
                    activeConnections.decrementAndGet()
                    synchronized(sockets) { sockets.remove(socket) }
                    runCatching { socket.close() }
                }
            }, "scripted-cast-io").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handle(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.ISO_8859_1))
        val output = socket.outputStream
        var isFirstOnConnection = true
        while (true) {
            val recorded = readRequest(reader)
            val keepGoing =
                recorded != null &&
                    run {
                        requests += recorded
                        dispatch(output, reader, recorded, isFirstOnConnection)
                    }
            isFirstOnConnection = false
            if (!keepGoing) break
        }
    }

    private fun readRequest(reader: BufferedReader): RecordedRequest? {
        var requestLine = reader.readLine() ?: return null
        while (requestLine.isBlank()) {
            requestLine = reader.readLine() ?: return null
        }
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val (headers, contentLength) = readHeaders(reader) ?: return null
        return RecordedRequest(parts[0], parts[1], headers, readBody(reader, contentLength))
    }

    private fun readHeaders(reader: BufferedReader): Pair<Map<String, String>, Int>? {
        val headers = mutableMapOf<String, String>()
        var contentLength = 0
        while (true) {
            val line = reader.readLine() ?: return null
            if (line.isEmpty()) return headers to contentLength
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[key] = value
            if (key == "content-length") contentLength = value.toIntOrNull() ?: 0
        }
    }

    /** Writes the scripted response; false means this connection must close now. */
    private fun dispatch(
        output: java.io.OutputStream,
        reader: BufferedReader,
        recorded: RecordedRequest,
        isFirstOnConnection: Boolean,
    ): Boolean {
        val raw = rawResponse
        if (raw != null) {
            output.write(raw)
            output.flush()
            return !closeAfterRaw
        }
        if (recorded.target == "/setmedia" && setMediaMode == SetMediaMode.CLOSE_NO_RESPONSE) return false
        if (closeWithoutResponseTarget != null &&
            recorded.target.substringBefore('?') == closeWithoutResponseTarget
        ) {
            return false
        }
        val (code, responseBody) = respond(recorded)
        val bodyBytes = responseBody.toByteArray(Charsets.UTF_8)
        output.write(
            "HTTP/1.1 $code\r\nContent-Length: ${bodyBytes.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1) +
                bodyBytes,
        )
        output.flush()
        if (isFirstOnConnection) pushEvent(output, reader)
        return true
    }

    private fun pushEvent(
        output: java.io.OutputStream,
        reader: BufferedReader,
    ) {
        val event = eventAfterFirstRequest ?: return
        output.write(event)
        output.flush()
        eventAckLine = reader.readLine()
        eventAckLatch.countDown()
    }

    private fun respond(recorded: RecordedRequest): Pair<Int, String> =
        when (recorded.target.substringBefore('?')) {
            "/setmedia" -> {
                mediaResponseGate?.await(10, TimeUnit.SECONDS)
                when (setMediaMode) {
                    SetMediaMode.ACCEPTED -> 200 to "{}"
                    SetMediaMode.REJECTED -> 500 to "{}"
                    SetMediaMode.CODE_999 -> 999 to "{}"
                    SetMediaMode.CLOSE_NO_RESPONSE -> 200 to "{}"
                }
            }

            "/playback-info" -> {
                200 to """{"name":"clip","duration":"$playbackDurationMs","position":"$playbackPositionMs",""" +
                    """"volume":$playbackVolume,"rate":$playbackRate,"state":"$playbackState"}"""
            }

            "/server-info" -> {
                200 to """{"features":"127","protocol_vers":"1.0","server_vers":"3.2.0",""" +
                    """"server_code":"2100302020","display_name":"TV"}"""
            }

            "/play" -> {
                playResponseGate?.await(10, TimeUnit.SECONDS)
                200 to "{}"
            }

            "/volume" -> {
                recorded.target
                    .substringAfter("value=", "")
                    .toIntOrNull()
                    ?.let { if (followVolumeWrites) playbackVolume = it }
                200 to "{}"
            }

            else -> {
                200 to "{}"
            }
        }

    private fun readBody(
        reader: BufferedReader,
        contentLength: Int,
    ): String {
        if (contentLength <= 0) return ""
        val chars = CharArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val count = reader.read(chars, read, contentLength - read)
            if (count < 0) break
            read += count
        }
        return String(String(chars, 0, read).toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
    }
}

class CastControllerTest {
    private fun connectedController(server: ScriptedCastServer): CastController {
        val controller = SocketCastController("127.0.0.1", server.port)
        check(controller.connect(3_000)) { "controller did not connect" }
        return controller
    }

    @Test
    fun setMediaAcceptedSendsYunosHeadersAndJsonBody() {
        ScriptedCastServer().use { server ->
            val controller = connectedController(server)
            try {
                val reply =
                    controller.setMedia(
                        type = "video",
                        url = "http://127.0.0.1:8192/video-1",
                        title = "clip.mp4",
                        thumbnail = null,
                    ) { true }
                assertEquals(CastController.Reply.ACCEPTED, reply)
                val recorded = server.requests.single { it.target == "/setmedia" }
                assertEquals("POST", recorded.method)
                assertEquals("video", recorded.headers["yunos-mediatype"])
                assertTrue(recorded.headers["yunos-session-id"].orEmpty().isNotBlank())
                assertTrue("\"content_url\":\"http://127.0.0.1:8192/video-1\"" in recorded.body, recorded.body)
                assertTrue("\"content_name\":\"clip.mp4\"" in recorded.body, recorded.body)
                assertTrue("\"exclusive\":true" in recorded.body, recorded.body)
                assertTrue("\"start_position\":0" in recorded.body, recorded.body)
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun setMediaClassifiesRejectedClosedAndOddCodes() {
        ScriptedCastServer().use { server ->
            server.setMediaMode = ScriptedCastServer.SetMediaMode.REJECTED
            connectedController(server).use { controller ->
                assertEquals(
                    CastController.Reply.REJECTED,
                    controller.setMedia("audio", "http://x/a", "a.mp3", null) { true },
                )
            }
        }
        ScriptedCastServer().use { server ->
            server.setMediaMode = ScriptedCastServer.SetMediaMode.CLOSE_NO_RESPONSE
            connectedController(server).use { controller ->
                assertEquals(
                    CastController.Reply.UNCERTAIN,
                    controller.setMedia("audio", "http://x/a", "a.mp3", null) { true },
                )
            }
        }
        ScriptedCastServer().use { server ->
            server.setMediaMode = ScriptedCastServer.SetMediaMode.CODE_999
            connectedController(server).use { controller ->
                assertEquals(
                    CastController.Reply.UNCERTAIN,
                    controller.setMedia("image", "http://x/i", "i.jpg", null) { true },
                )
            }
        }
    }

    @Test
    fun ordinaryControlDistinguishesNotSentRejectedAndUncertain() {
        // NOT_SENT: the owner revoked write permission before any byte went out.
        ScriptedCastServer().use { server ->
            val controller = connectedController(server)
            try {
                controller.permitsWrite = { false }
                assertEquals(CastController.Reply.NOT_SENT, controller.pause())
                assertTrue(server.requests.none { it.target == "/pause" })
            } finally {
                controller.disconnect()
            }
        }
        // REJECTED: the TV answered with a well-formed non-200 status.
        ScriptedCastServer().use { server ->
            server.rawResponse =
                "HTTP/1.1 500 Nope\r\nContent-Length: 2\r\n\r\n{}".toByteArray(Charsets.ISO_8859_1)
            val controller = connectedController(server)
            try {
                assertEquals(CastController.Reply.REJECTED, controller.pause())
                assertTrue(controller.isConnected)
            } finally {
                controller.disconnect()
            }
        }
        // UNCERTAIN: the request was recorded but the answer never came.
        ScriptedCastServer().use { server ->
            server.closeWithoutResponseTarget = "/play"
            val controller = connectedController(server)
            try {
                assertEquals(CastController.Reply.UNCERTAIN, controller.play())
                assertEquals(1, server.requests.count { it.target == "/play" })
                assertFalse(controller.isConnected)
            } finally {
                controller.disconnect()
            }
        }
    }

    private fun CastController.use(block: (CastController) -> Unit) {
        try {
            block(this)
        } finally {
            disconnect()
        }
    }

    @Test
    fun setMediaNotSentWhenWritesAreNotPermitted() {
        ScriptedCastServer().use { server ->
            val controller = connectedController(server)
            try {
                controller.permitsWrite = { false }
                assertEquals(
                    CastController.Reply.NOT_SENT,
                    controller.setMedia("video", "http://x/v", "v.mp4", null) { true },
                )
                assertEquals(0, server.setMediaCount())
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun rateAndVolumeGoOnTheWireAsIntegers() {
        ScriptedCastServer().use { server ->
            val controller = connectedController(server)
            try {
                assertEquals(CastController.Reply.ACCEPTED, controller.setRate(2))
                assertEquals(CastController.Reply.ACCEPTED, controller.setVolume(30))
                assertEquals(CastController.Reply.ACCEPTED, controller.seek(60_000))
                val targets = server.requests.map { it.target }
                assertTrue("/rate?value=2" in targets, targets.toString())
                assertTrue("/volume?value=30" in targets, targets.toString())
                assertTrue("/seek?value=60000" in targets, targets.toString())
                assertTrue(targets.none { it.contains('.') && it.startsWith("/rate") }, targets.toString())
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun playbackInfoAndServerInfoAreParsed() {
        ScriptedCastServer().use { server ->
            server.playbackPositionMs = 42_000
            server.playbackDurationMs = 120_000
            val controller = connectedController(server)
            try {
                val info = assertNotNull(controller.playbackInfo())
                assertEquals(42_000, info.position)
                assertEquals(120_000, info.duration)
                assertEquals(10, info.volume)
                assertEquals("playing", info.state)
                val serverInfo = assertNotNull(controller.serverInfo())
                assertEquals("3.2.0", serverInfo.serverVers)
                assertEquals("1.0", serverInfo.protocolVers)
                assertEquals("TV", serverInfo.displayName)
                assertEquals("127", serverInfo.features)
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun conflictingContentLengthDuplicatesKillTheChannel() {
        ScriptedCastServer().use { server ->
            server.rawResponse =
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\n{}".toByteArray(Charsets.ISO_8859_1)
            val controller = connectedController(server)
            try {
                assertEquals(CastController.Reply.UNCERTAIN, controller.play())
                awaitDisconnected(controller)
                assertFalse(controller.isConnected)
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun anOverlongResponseLineKillsTheChannel() {
        ScriptedCastServer().use { server ->
            server.rawResponse =
                ("HTTP/1.1 200 OK" + "x".repeat(16 * 1024) + "\r\nContent-Length: 0\r\n\r\n")
                    .toByteArray(Charsets.ISO_8859_1)
            server.closeAfterRaw = true
            val controller = connectedController(server)
            try {
                assertEquals(CastController.Reply.UNCERTAIN, controller.play())
                awaitDisconnected(controller)
                assertFalse(controller.isConnected)
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun shortBodyKillsTheChannel() {
        ScriptedCastServer().use { server ->
            server.rawResponse = "HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nabc".toByteArray(Charsets.ISO_8859_1)
            server.closeAfterRaw = true
            val controller = connectedController(server)
            try {
                assertEquals(CastController.Reply.UNCERTAIN, controller.play())
                awaitDisconnected(controller)
                assertFalse(controller.isConnected)
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun rawUtf8ServerInfoDisplayNameIsDecodedWithoutMojibake() {
        ScriptedCastServer().use { server ->
            val bodyBytes =
                """{"server_vers":"3.2.0","protocol_vers":"1.0","display_name":"客厅电视","features":"127"}"""
                    .toByteArray(Charsets.UTF_8)
            val headBytes =
                "HTTP/1.1 200 OK\r\nContent-Length: ${bodyBytes.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1)
            server.rawResponse = headBytes + bodyBytes
            val controller = connectedController(server)
            try {
                val serverInfo = assertNotNull(controller.serverInfo())
                assertEquals("客厅电视", serverInfo.displayName)
                assertEquals("3.2.0", serverInfo.serverVers)
            } finally {
                controller.disconnect()
            }
        }
    }

    @Test
    fun overlongBodyAcceptsStatusAndClosesTheChannel() {
        ScriptedCastServer().use { server ->
            val body = "a".repeat(70_000)
            server.rawResponse =
                "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray(Charsets.ISO_8859_1)
            val controller = connectedController(server)
            try {
                assertEquals(CastController.Reply.ACCEPTED, controller.play())
                awaitDisconnected(controller)
                assertFalse(controller.isConnected)
            } finally {
                controller.disconnect()
            }
        }
    }

    private fun awaitDisconnected(controller: CastController) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (controller.isConnected && System.nanoTime() < deadline) Thread.sleep(10)
    }

    @Test
    fun tvEventIsDispatchedAndAckedWith200() {
        ScriptedCastServer().use { server ->
            server.eventAfterFirstRequest =
                "POST /event?state=playing&position=1234&duration=9999&volume=7 HTTP/1.1\r\nContent-Length: 0\r\n\r\n"
                    .toByteArray(Charsets.ISO_8859_1)
            val controller = connectedController(server)
            try {
                val events = CopyOnWriteArrayList<List<Any>>()
                controller.onEvent = { state, duration, position, volume, rate ->
                    events += listOf(state, duration, position, volume, rate)
                }
                assertNotNull(controller.serverInfo())
                assertTrue(server.eventAckLatch.await(5, TimeUnit.SECONDS))
                assertTrue(server.eventAckLine.orEmpty().startsWith("HTTP/1.1 200"), server.eventAckLine.orEmpty())
                assertEquals(listOf("playing", 9999L, 1234L, 7, 0), events.single())
            } finally {
                controller.disconnect()
            }
        }
    }
}
