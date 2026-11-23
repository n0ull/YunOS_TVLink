package app.tvlink.cast

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Loopback fake TV: after play(), the poller must fetch GET /playback-info and surface
 * state/duration/position via onEvent (real firmware pushes no POST /event).
 */
class CastControllerTest {
    private companion object {
        /** 超大 body 字符数（超 CastController 的 64KB 保留上限）。 */
        const val OVERSIZED_BODY_CHARS = 100_000
    }

    private val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))

    @AfterTest
    fun tearDown() {
        server.close()
    }

    @Test
    fun tcpConnectFailureClosesTheUninstalledSocket() {
        val candidate =
            object : Socket() {
                override fun connect(
                    endpoint: SocketAddress,
                    timeout: Int,
                ): Unit = throw IOException("TCP connection failed")
            }
        val controller = CastController("127.0.0.1", server.localPort) { candidate }

        candidate.use {
            assertFalse(controller.connect())
            assertTrue(it.isClosed, "failed TCP connect left its socket open")
            assertEquals(CastController.State.DISCONNECTED, controller.state)
        }
    }

    @Test
    fun streamSetupFailureClosesTheConnectedSocket() {
        val candidate =
            object : Socket() {
                override fun getOutputStream(): OutputStream = throw IOException("output stream setup failed")
            }
        val controller = CastController("127.0.0.1", server.localPort) { candidate }

        candidate.use {
            assertFalse(controller.connect())
            assertTrue(it.isClosed, "failed stream setup left its socket open")
            assertEquals(CastController.State.DISCONNECTED, controller.state)
        }
    }

    private data class CapturedRequest(
        val startLine: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class PlaybackEvent(
        val state: CastPlayState,
        val duration: Long,
        val position: Long,
        val volume: Int,
        val rate: Int,
    )

    private fun readRequest(reader: BufferedReader): CapturedRequest? {
        var startLine = reader.readLine() ?: return null
        while (startLine.isBlank()) {
            startLine = reader.readLine() ?: return null
        }
        val headers = linkedMapOf<String, String>()
        while (true) {
            val line = reader.readLine()
            if (line.isNullOrEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).lowercase()] = line.substring(colon + 1).trim()
        }
        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val chars = CharArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val count = reader.read(chars, offset, contentLength - offset)
            if (count < 0) break
            offset += count
        }
        return CapturedRequest(startLine, headers, String(chars, 0, offset))
    }

    private fun serveFakeTv(
        sock: Socket,
        firstResponse: String? = null,
    ) {
        val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
        val out = sock.getOutputStream()
        var responseOverride = firstResponse
        while (true) {
            val request = readRequest(reader) ?: return
            val body =
                if (request.startLine.startsWith("GET /playback-info")) {
                    """{"position":"12","duration":"34","state":"playing","rate":"2","volume":"7","name":"x"}"""
                } else {
                    ""
                }
            val response = responseOverride ?: "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body"
            responseOverride = null
            out.write(response.toByteArray(Charsets.ISO_8859_1))
            out.flush()
        }
    }

    @Test
    fun equalContentLengthsPreserveTheResponseBodyAndChannel() {
        val body = """{"display_name":"Loopback TV"}"""
        val length = body.length
        val headers = "Content-Length: $length\r\ncontent-length:\t0$length, $length"
        withControlResponse(headers, body) { controller ->
            assertEquals("Loopback TV", controller.serverInfo()?.displayName)
            assertTrue(controller.pause())
        }
    }

    @Test
    fun lfTerminatedResponseKeepsTheControlChannelUsable() {
        withFakeTv(
            serve = { serveFakeTv(it, firstResponse = "HTTP/1.1 200 OK\nContent-Length: 0\n\n") },
        ) { controller ->
            assertTrue(controller.pause())
            assertTrue(controller.volume(7))
        }
    }

    @Test
    fun conflictingContentLengthLinesLeaveSetMediaUnconfirmed() {
        assertUnconfirmedContentLength("Content-Length: 5\r\ncontent-length: 0")
    }

    @Test
    fun conflictingContentLengthsOnOneLineLeaveSetMediaUnconfirmed() {
        assertUnconfirmedContentLength("Content-Length: 5, 0")
    }

    @Test
    fun validContentLengthDoesNotMaskAnEarlierInvalidValue() {
        assertUnconfirmedContentLength("Content-Length: +0\r\ncontent-length: 0")
    }

    @Test
    fun incompleteResponseHeadersLeaveSetMediaUnconfirmed() {
        assertTruncatedResponseUnconfirmed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n")
    }

    @Test
    fun incompleteResponseHeaderTerminatorLeavesSetMediaUnconfirmed() {
        assertTruncatedResponseUnconfirmed("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r")
    }

    private fun assertTruncatedResponseUnconfirmed(response: String) {
        withFakeTv(
            serve = { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                assertNotNull(readRequest(reader))
                val out = socket.getOutputStream()
                out.write(response.toByteArray(Charsets.ISO_8859_1))
                out.flush()
                socket.shutdownOutput()
                assertEquals(-1, reader.read())
            },
            verify = ::assertSetMediaUnconfirmed,
        )
    }

    private fun assertUnconfirmedContentLength(headers: String) =
        withControlResponse(headers, verify = ::assertSetMediaUnconfirmed)

    private fun assertSetMediaUnconfirmed(controller: CastController) {
        val start = System.nanoTime()
        val reply = controller.setMediaResult("image", "http://127.0.0.1/image.png", "image.png")
        assertEquals(CastController.MediaReply.UNKNOWN, reply)
        assertEquals(CastController.State.DISCONNECTED, controller.state)
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(3), "request waited for a timeout")
    }

    private fun withControlResponse(
        headers: String,
        body: String = "",
        verify: (CastController) -> Unit,
    ) {
        val response = "HTTP/1.1 200 OK\r\n$headers\r\n\r\n$body"
        withFakeTv({ serveFakeTv(it, firstResponse = response) }, verify)
    }

    private fun withFakeTv(
        serve: (Socket) -> Unit,
        verify: (CastController) -> Unit,
    ) {
        val peer = FutureTask { server.accept().use(serve) }
        thread(isDaemon = true, block = peer::run)
        val controller = CastController("127.0.0.1", server.localPort)
        try {
            assertTrue(controller.connect(), "connect failed")
            verify(controller)
        } finally {
            controller.disconnect()
        }
        peer.get(3, TimeUnit.SECONDS)
    }

    @Test
    fun pollingDeliversPlaybackState() {
        thread(isDaemon = true) {
            runCatching { server.accept().use { serveFakeTv(it) } }
        }

        val cc = CastController("127.0.0.1", server.localPort)
        assertTrue(cc.connect(), "connect failed")
        var got: PlaybackEvent? = null
        val latch = CountDownLatch(1)
        cc.onEvent = { st, dur, pos, volume, rate ->
            got = PlaybackEvent(st, dur, pos, volume, rate)
            latch.countDown()
        }
        assertTrue(cc.play(), "play() failed")
        assertTrue(latch.await(4, TimeUnit.SECONDS), "no playback-info poll event")
        val g = assertNotNull(got)
        assertEquals(CastPlayState.PLAYING, g.state)
        assertEquals(34L, g.duration)
        assertEquals(12L, g.position)
        assertEquals(7, g.volume)
        assertEquals(2, g.rate)
        cc.disconnect()
    }

    /**
     * 超大 content-length（>64KB 保留上限）回归：body 被完整消耗（流同步）使本次响应干净交付，
     * 随后通道按「超限即对端异常」关闭——后续请求立即失败而非 10s 超时挂起。
     */
    @Test
    fun oversizedBodyDeliveredThenChannelCloses() {
        withControlResponse("Content-Length: $OVERSIZED_BODY_CHARS", "x".repeat(OVERSIZED_BODY_CHARS)) { controller ->
            assertTrue(controller.pause(), "oversized-body request failed")
            runBlocking { withTimeout(3_000) { controller.awaitStopped() } }
            assertEquals(CastController.State.DISCONNECTED, controller.state)
            assertFalse(controller.play(), "channel should reject requests after oversized body")
        }
    }

    /**
     * 短 body EOF 回归：对端声明 Content-Length=100 只发 5 字节即断流——
     * 帧已损坏，交付截断体会污染解析；reader 须判帧错误并关通道（而非按截断 body 交付）。
     */
    @Test
    fun shortBodyEofClosesChannel() {
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                    val out = sock.getOutputStream()
                    readRequest(reader)
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    out.write("short".toByteArray(Charsets.ISO_8859_1))
                    out.flush()
                }
            }
        }
        val cc = CastController("127.0.0.1", server.localPort)
        assertTrue(cc.connect(), "connect failed")
        // 后台发请求（其响应永不到达，10s poll 超时由守护线程承担）
        thread(isDaemon = true) { cc.pause() }
        var waited = 0L
        while (cc.state != CastController.State.DISCONNECTED && waited < 3_000) {
            Thread.sleep(50)
            waited += 50
        }
        assertEquals(CastController.State.DISCONNECTED, cc.state)
        cc.disconnect()
    }

    @Test
    fun negativeContentLengthLeavesSetMediaUnconfirmed() {
        assertUnconfirmedContentLength("Content-Length: -1")
    }

    @Test
    fun contentLengthBeyondIntRangeLeavesSetMediaUnconfirmed() {
        assertUnconfirmedContentLength("Content-Length: 99999999999")
    }

    /** 对端杀会话不回响应（TV 双会话归属错乱时杀旧通道的真实行为,2026-07-25 实证）：
     *  旧实现 poll 干等 10s 且 state 停留 CONNECTED——通道半死,后续请求全部同方式失败。
     *  修复后:reader EOF → disconnect 释放在途 poll,请求快速 false 且状态落 DISCONNECTED。 */
    @Test
    fun peerSessionKillFailsFastAndMarksDead() {
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    // 读一个请求后沉默关闭(不响应)——模拟 TV 杀掉旧会话
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                    readRequest(reader)
                }
            }
        }
        val cc = CastController("127.0.0.1", server.localPort)
        assertTrue(cc.connect(), "connect failed")
        val start = System.currentTimeMillis()
        assertTrue(!cc.pause(), "request to killed session must fail")
        val elapsed = System.currentTimeMillis() - start
        assertTrue(elapsed < 3_000, "request hung ${elapsed}ms — in-flight poll not released on disconnect")
        assertEquals(CastController.State.DISCONNECTED, cc.state, "channel must be marked dead after failure")
        cc.disconnect()
    }

    @Test
    fun requestWireFormatsMatchDocumentedProtocol() {
        val requests = ArrayBlockingQueue<CapturedRequest>(6)
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
                    val out = sock.getOutputStream()
                    repeat(6) {
                        val request = readRequest(reader) ?: return@use
                        requests.put(request)
                        out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                    }
                }
            }
        }
        val cc = CastController("127.0.0.1", server.localPort)
        assertTrue(cc.connect(), "connect failed")
        assertTrue(
            cc.setMedia(
                type = "video",
                url = "http://127.0.0.1:8192/video-item-1",
                title = "Movie",
                thumbnail = "http://127.0.0.1:8192/thumb.jpg",
                startPosition = 1_234,
            ),
        )
        assertTrue(cc.pause())
        assertTrue(cc.seek(5_678))
        assertTrue(cc.volume(7))
        assertTrue(cc.rate(2))
        assertTrue(cc.play()) // Start polling last so it cannot interleave with the captured requests.

        val captured = List(6) { assertNotNull(requests.poll(3, TimeUnit.SECONDS), "missing request $it") }
        assertEquals(
            listOf(
                "POST /setmedia HTTP/1.1",
                "POST /pause HTTP/1.1",
                "POST /seek?value=5678 HTTP/1.1",
                "POST /volume?value=7 HTTP/1.1",
                "POST /rate?value=2 HTTP/1.1",
                "POST /play HTTP/1.1",
            ),
            captured.map { it.startLine },
        )
        val media = captured.first()
        val mediaBody =
            """{"content_url":"http://127.0.0.1:8192/video-item-1","content_name":"Movie",""" +
                """"thumbnail_url":"http://127.0.0.1:8192/thumb.jpg","exclusive":true,"start_position":1234}"""
        assertEquals(mediaBody, media.body)
        assertEquals("video", media.headers["yunos-mediatype"])
        assertEquals("tvlink", media.headers["yunos-device-id"])
        assertTrue(!media.headers["yunos-session-id"].isNullOrBlank(), "missing yunos-session-id")
        assertEquals(mediaBody.toByteArray(Charsets.UTF_8).size, media.headers["content-length"]?.toInt())
        cc.disconnect()
    }

    /**
     * 背靠背请求回归：requestRaw 先武装 waitingResp 再写（reader 不会丢弃响应）；
     * 任何响应丢失都表现为 10s poll 超时后的 false，故总耗时须远小于超时。
     */
    @Test
    fun backToBackRequestsLoseNoResponses() {
        thread(isDaemon = true) {
            runCatching { server.accept().use { serveFakeTv(it) } }
        }
        val cc = CastController("127.0.0.1", server.localPort)
        assertTrue(cc.connect(), "connect failed")
        val start = System.currentTimeMillis()
        assertTrue(cc.play(), "play() failed")
        assertTrue(cc.pause(), "pause() failed")
        assertTrue(cc.seek(1_000), "seek() failed")
        assertTrue(cc.volume(5), "volume() failed")
        assertTrue(cc.rate(2), "rate() failed")
        val elapsed = System.currentTimeMillis() - start
        assertTrue(elapsed < 8_000, "requests took ${elapsed}ms — possible lost response (10s timeout path)")
        cc.disconnect()
    }
}
