// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.acceptance

import app.tvlink.app.CaptureAvailability
import app.tvlink.app.CastAction
import app.tvlink.app.MediaKind
import app.tvlink.app.MorePage
import app.tvlink.app.Screen.DevicePicker
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.URL
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

/**
 * S10 投屏 / S11 截屏。
 */
class CastAndScreenshotAcceptanceTest {
    // ------------------------------------------------------------------ S10

    /** S10 投屏：选媒后发送 setmedia 并开始播放。 */
    @Test
    fun `S10 picking media casts it and starts playback`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                env.picker.next = MediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
                app.openTab(Tab.CAST)

                app.pickMedia(MediaKind.VIDEO)

                awaitCondition { host.received.any { it is TvMessage.SetMedia } }
                val setMedia = host.received.filterIsInstance<TvMessage.SetMedia>().single()
                assertEquals("clip.mp4", setMedia.name)
                assertEquals("video", setMedia.mediaType)
                assertTrue(setMedia.url.startsWith("http://"))
                awaitCondition { host.received.contains(TvMessage.CastRequest("/play")) }
            }
        }

    /** S10 投屏：进度乐观显示，电视未跟上时 2.5 秒后回退。 */
    @Test
    fun `S10 seek keeps the target briefly and reverts when the TV does not follow`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                env.picker.next = MediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
                app.openTab(Tab.CAST)
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition {
                    app.state.value.cast.title == "clip.mp4" && host.received.any { it is TvMessage.SetMedia }
                }
                host.playbackPositionMs = 10_000
                host.playbackDurationMs = 120_000

                app.seekTo(60_000)
                awaitConditionWithoutAdvancingTime {
                    host.received.contains(TvMessage.CastRequest("/seek?value=60000"))
                }
                advance(1_000)

                assertEquals(60_000, app.state.value.cast.positionMs)
                assertTrue(host.received.contains(TvMessage.CastRequest("/seek?value=60000")))

                advance(1_500)
                assertEquals(10_000, app.state.value.cast.positionMs)
            }
        }

    /** S10 投屏：播放结束后停止轮询。 */
    @Test
    fun `S10 polling stops when playback completes`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                env.picker.next = MediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
                app.openTab(Tab.CAST)
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition { host.received.any { it is TvMessage.SetMedia } }
                host.playbackState = "completed"
                host.playbackPositionMs = host.playbackDurationMs
                awaitCondition {
                    app.state.value.cast.playState == "completed" &&
                        Files.list(env.cacheDir.resolve("cast")).use { it.count() } == 0L
                }
                val pollsAfterCompletion = host.received.count { it == TvMessage.CastRequest("/playback-info") }

                advance(5_000)

                assertEquals(
                    pollsAfterCompletion,
                    host.received.count { it == TvMessage.CastRequest("/playback-info") },
                )
                // Natural completion also retires the finished copy's cache file.
                val remaining = Files.list(env.cacheDir.resolve("cast")).use { it.count() }
                assertEquals(0, remaining)
            }
        }

    /** S10 投屏：控制通道死亡后下一次操作重建一次，再失败则提示。 */
    @Test
    fun `S10 a dead cast channel is rebuilt once`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                env.picker.next = MediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
                app.openTab(Tab.CAST)
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition {
                    app.state.value.cast.title == "clip.mp4" &&
                        host.received.contains(TvMessage.CastRequest("/play"))
                }
                val connections = host.received.count { it == TvMessage.CastConnectionAttempt }

                host.dropCastConnections()
                app.cast(CastAction.PAUSE)
                awaitCondition {
                    host.received.count { it == TvMessage.CastConnectionAttempt } == connections + 1 &&
                        host.received.contains(TvMessage.CastRequest("/pause")) &&
                        app.state.value.cast.playState == "paused"
                }

                host.dropCastConnections()
                app.cast(CastAction.PAUSE)
                awaitCondition {
                    app.state.value.notices
                        .isNotEmpty()
                }
                assertEquals(connections + 1, host.received.count { it == TvMessage.CastConnectionAttempt })
            }
        }

    /** S10 投屏：POST 已发出但无应答时绝不重放；提示未确认，下次显式操作才重建。 */
    @Test
    fun `S10 an unanswered control POST is never replayed and the next operation rebuilds`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                env.picker.next = MediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
                app.openTab(Tab.CAST)
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition { host.received.any { it is TvMessage.SetMedia } }
                awaitCondition { host.received.contains(TvMessage.CastRequest("/play")) }
                val playsBefore = host.received.count { it == TvMessage.CastRequest("/play") }
                val connectionsBefore = host.received.count { it == TvMessage.CastConnectionAttempt }

                // The TV records the next /play and swallows the answer by closing.
                host.closeCastWithoutResponseTarget = "/play"
                app.cast(CastAction.PLAY)
                awaitCondition {
                    app.state.value.notices
                        .any { it.text.contains("未确认") }
                }

                // Exactly one such POST reached the TV: zero replay, with a notice shown.
                assertEquals(playsBefore + 1, host.received.count { it == TvMessage.CastRequest("/play") })
                assertEquals(
                    connectionsBefore,
                    host.received.count { it == TvMessage.CastConnectionAttempt },
                )

                // Only the next explicit operation rebuilds the channel and succeeds.
                host.closeCastWithoutResponseTarget = null
                app.cast(CastAction.PLAY)
                awaitCondition {
                    host.received.count { it == TvMessage.CastRequest("/play") } == playsBefore + 2
                }
                assertEquals(
                    connectionsBefore + 1,
                    host.received.count { it == TvMessage.CastConnectionAttempt },
                )
            }
        }

    /** S10 投屏：启动时清空缓存目录，投屏结束后删除媒体副本。 */
    @Test
    fun `S10 the cast cache is cleared on start and after casting`() =
        runTest {
            withAcceptanceApp { env, app ->
                val stale = env.cacheDir.resolve("cast").resolve("stale.cache")
                Files.createDirectories(stale.parent)
                Files.writeString(stale, "old")

                val host = connect(app, env, ib = false)
                assertTrue(Files.notExists(stale))

                env.picker.next = MediaSource("clip.mp4", "video/mp4", ByteArray(1024) { it.toByte() })
                app.openTab(Tab.CAST)
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition {
                    app.state.value.cast.title == "clip.mp4" && host.received.any { it is TvMessage.SetMedia }
                }
                app.cast(CastAction.STOP)
                // Stop is a real write on the live channel, not a pre-write rejection.
                awaitCondition {
                    host.received.contains(TvMessage.CastRequest("/stop")) &&
                        Files.list(env.cacheDir.resolve("cast")).use { it.count() } == 0L
                }

                // The same control channel stays usable: the next cast reuses it instead of
                // being refused by a stale generation or forcing a reconnect.
                val connectionsBefore = host.received.count { it == TvMessage.CastConnectionAttempt }
                env.picker.next = MediaSource("again.mp4", "video/mp4", ByteArray(64) { 7 })
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition { host.received.filterIsInstance<TvMessage.SetMedia>().size == 2 }
                assertEquals(connectionsBefore, host.received.count { it == TvMessage.CastConnectionAttempt })
            }
        }

    /** S10 投屏（HTTP 供片）：完整、HEAD、Range、416、404、405、query。 */
    @Test
    fun `S10 the media server implements full, head, range, 416, 404, 405 and query`() =
        runTest {
            withAcceptanceApp { env, app ->
                val media = MediaSource("clip.mp4", "video/mp4", ByteArray(64) { (it + 1).toByte() })
                val url = castAndGetUrl(env, app, media)

                val full = request(url)
                assertEquals(200, full.code)
                assertContentEquals(media.bytes, full.body)
                assertEquals(media.bytes.size.toString(), full.header("Content-Length"))

                val head = request(url, method = "HEAD")
                assertEquals(200, head.code)
                assertEquals(media.bytes.size.toString(), head.header("Content-Length"))
                assertEquals(0, head.body.size)

                val range = request(url, range = "bytes=2-5")
                assertEquals(206, range.code)
                assertEquals("bytes 2-5/${media.bytes.size}", range.header("Content-Range"))
                assertContentEquals(media.bytes.copyOfRange(2, 6), range.body)

                val unsatisfiable = request(url, range = "bytes=999999-")
                assertEquals(416, unsatisfiable.code)
                assertEquals("bytes */${media.bytes.size}", unsatisfiable.header("Content-Range"))

                val query = request("$url?token=1")
                assertEquals(200, query.code)
                assertContentEquals(media.bytes, query.body)

                assertEquals(404, request("$url-does-not-exist").code)
                assertEquals(405, request(url, method = "POST").code)
            }
        }

    /** S10 投屏（HTTP 供片）：只服务已连接电视的源 IP。 */
    @Test
    fun `S10 the media server rejects a different source IP`() =
        runTest {
            withAcceptanceApp { env, app ->
                val url = castAndGetUrl(env, app, MediaSource("clip.mp4", "video/mp4", "hello".toByteArray()))
                val uri = URI(url)
                val raw =
                    Socket().use { socket ->
                        socket.bind(InetSocketAddress("127.0.0.2", 0))
                        socket.connect(InetSocketAddress(uri.host, uri.port))
                        socket.getOutputStream().write(
                            "GET ${uri.path} HTTP/1.1\r\nHost: ${uri.host}\r\nConnection: close\r\n\r\n"
                                .toByteArray(),
                        )
                        socket.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
                    }

                assertTrue(raw.startsWith("HTTP/1.1 403"), raw)
            }
        }

    /** S10 投屏（HTTP 供片）：Content-Type 优先系统提供的 MIME。 */
    @Test
    fun `S10 content type prefers the system MIME`() =
        runTest {
            withAcceptanceApp { env, app ->
                val reply =
                    request(castAndGetUrl(env, app, MediaSource("clip.bin", "video/mp4", "hello".toByteArray())))
                assertEquals("video/mp4", reply.header("Content-Type"))
            }
        }

    /** S10 投屏（HTTP 供片）：系统没有 MIME 时按扩展名推断。 */
    @Test
    fun `S10 content type falls back to the extension`() =
        runTest {
            withAcceptanceApp { env, app ->
                val reply = request(castAndGetUrl(env, app, MediaSource("clip.mp4", null, "hello".toByteArray())))
                assertEquals("video/mp4", reply.header("Content-Type"))
            }
        }

    /**
     * S10 投屏（HTTP 供片）：慢客户端写超时后关连接并归还读取额度，后续请求仍正常。
     * 等待必须按真实时间流逝让服务端写截止触发；虚拟 delay 会提前返回并改变场景。
     */
    @Suppress("SleepInsteadOfDelay")
    @Test
    fun `S10 the media server times out a slow reader and keeps serving`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.castWriteTimeoutMillis = 300
                val media =
                    MediaSource("clip.mp4", "video/mp4", ByteArray(8 * 1024 * 1024) { (it % 251).toByte() })
                val url = castAndGetUrl(env, app, media)
                val uri = URI(url)
                val drained =
                    Socket().use { socket ->
                        socket.receiveBufferSize = 64 * 1024
                        socket.connect(InetSocketAddress(uri.host, uri.port))
                        socket.soTimeout = 10_000
                        val input = socket.getInputStream()
                        socket.getOutputStream().write(
                            "GET ${uri.path} HTTP/1.1\r\nHost: ${uri.host}\r\nConnection: close\r\n\r\n"
                                .toByteArray(Charsets.ISO_8859_1),
                        )
                        // Read only the response headers, then stop reading entirely: the
                        // server blocks on a body write and its write deadline must close it.
                        var tail = ""
                        while (!tail.endsWith("\r\n\r\n")) {
                            val next = input.read()
                            check(next >= 0) { "response headers never arrived" }
                            tail = (tail + next.toChar()).takeLast(4)
                        }
                        Thread.sleep(2_000)
                        var count = 0L
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            count += read
                        }
                        count
                    }

                assertTrue(drained < media.bytes.size, "slow reader drained $drained of ${media.bytes.size}")
                val reply = request(url)
                assertEquals(200, reply.code)
                assertContentEquals(media.bytes, reply.body)
            }
        }

    /** S10 投屏：IPv6 选台后媒体 URL 走 IPv6 地址族，电视回拉成功（异源拒绝见单测说明）。 */
    @Test
    fun `S10 an IPv6 selection casts over IPv6 and the TV pulls media back`() =
        runTest {
            withAcceptanceApp { env, app ->
                val media = MediaSource("clip.mp4", "video/mp4", ByteArray(64) { (it + 3).toByte() })
                val host = connect(app, env, ip = "::1", ib = false)
                env.picker.next = media
                app.openTab(Tab.CAST)
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition { host.received.any { it is TvMessage.SetMedia } }
                val setMedia = host.received.filterIsInstance<TvMessage.SetMedia>().single()
                assertTrue(setMedia.url.startsWith("http://[::1]:"), setMedia.url)

                val pulled = request(setMedia.url)
                assertEquals(200, pulled.code)
                assertContentEquals(media.bytes, pulled.body)

                // A non-TV source cannot be originated over a real socket here: the host
                // has a single IPv6 loopback address, so no second source can reach the
                // server. The mismatch half is verified against the server's source
                // predicate in :application unit tests (MediaHttpServerTest), and the
                // socket-level 403 is covered by the IPv4 acceptance test above. What
                // this run proves over IPv6 is the family-faithful URL and the TV's own
                // pullback (its expanded peer spelling must canonicalize to ::1).
            }
        }

    // ------------------------------------------------------------------ S11

    /** S11 截屏：收到一帧后显示预览并给出摘要。 */
    @Test
    fun `S11 a capture shows the preview and the summary`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                host.queueScreenshot(jpeg(0xFF0000))
                app.openMore(MorePage.SCREENSHOT)

                app.capture()
                awaitCondition {
                    host.received.count { it is TvMessage.ScreenshotRequest } == 1 &&
                        app.state.value.screenshot.received == 1
                }

                assertEquals(1, host.received.count { it is TvMessage.ScreenshotRequest })
                assertNotNull(app.state.value.screenshot.latestId)
                assertEquals(1, app.state.value.screenshot.received)
                assertEquals(1, app.state.value.screenshot.planned)
            }
        }

    /** S11 截屏：连拍 5 帧，帧间隔 300ms。 */
    @Test
    fun `S11 a burst requests five frames with 300 ms gaps`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                repeat(5) { host.queueScreenshot(jpeg(0xFF0000)) }
                app.openMore(MorePage.SCREENSHOT)

                app.capture(burst = true)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it is TvMessage.ScreenshotRequest } == 1
                }
                for (expected in 2..5) {
                    advance(299)
                    assertEquals(expected - 1, host.received.count { it is TvMessage.ScreenshotRequest })
                    advance(1)
                    awaitConditionWithoutAdvancingTime {
                        host.received.count { it is TvMessage.ScreenshotRequest } == expected
                    }
                }
                advance(1_000)
                assertEquals(5, host.received.count { it is TvMessage.ScreenshotRequest })
                awaitCondition { app.state.value.screenshot.received == 5 }
            }
        }

    /** S11 截屏：版本过低时禁用；版本未知时允许尝试并提示。 */
    @Test
    fun `S11 unsupported versions disable capture and unknown versions allow an attempt`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { rcsVersion = 2_100_200_799L }
                app.openMore(MorePage.SCREENSHOT)
                advance(10)

                assertEquals(CaptureAvailability.UNSUPPORTED, app.state.value.screenshot.availability)
                app.capture()
                advance(100)
                assertEquals(0, host.received.count { it is TvMessage.ScreenshotRequest })

                // The version is a login fact: only a fresh IDC session can report a new one.
                app.disconnect()
                connect(app, env, ib = false) { rcsVersion = null }
                app.openMore(MorePage.SCREENSHOT)
                advance(10)

                assertEquals(CaptureAvailability.UNKNOWN, app.state.value.screenshot.availability)
                host.queueScreenshot(jpeg(0x00FF00))
                app.capture()
                awaitCondition { host.received.count { it is TvMessage.ScreenshotRequest } == 1 }
                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("未知") },
                )
            }
        }

    /** S11 截屏：保存当前预览显示的那一帧。 */
    @Test
    fun `S11 saving writes the displayed frame`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                val frame = jpeg(0x0000FF)
                host.queueScreenshot(frame)
                app.openMore(MorePage.SCREENSHOT)
                app.capture()
                awaitCondition { app.state.value.screenshot.displayedId != null }
                val displayedId = assertNotNull(app.state.value.screenshot.displayedId)

                app.saveScreenshot(displayedId)
                awaitCondition { Files.list(env.picturesDir).use { it.count() } == 1L }

                val saved = Files.list(env.picturesDir).use { it.toList() }.single()
                assertContentEquals(frame, Files.readAllBytes(saved))
            }
        }

    /** S11 截屏：预览固定帧与后台最新帧不同时，保存写出固定的预览帧字节。 */
    @Test
    fun `S11 saving the pinned preview writes it instead of the background latest frame`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                val previewFrame = jpeg(0xFF0000)
                host.queueScreenshot(previewFrame)
                app.openMore(MorePage.SCREENSHOT)
                app.capture()
                awaitCondition { app.state.value.screenshot.displayedId != null }
                val displayedId = assertNotNull(app.state.value.screenshot.displayedId)
                assertEquals(displayedId, app.state.value.screenshot.latestId)

                // The host preview displays this frame, pinning it against eviction
                // while a newer capture lands in the background.
                app.displayScreenshot(displayedId)
                val latestFrame = jpeg(0x00FF00)
                host.queueScreenshot(latestFrame)
                app.capture()
                awaitCondition {
                    val latest = app.state.value.screenshot.latestId
                    latest != null && latest != displayedId
                }

                assertEquals(displayedId, app.state.value.screenshot.displayedId)
                val latestId = assertNotNull(app.state.value.screenshot.latestId)
                assertTrue(latestId != displayedId)
                // Old and new image ids coexist: the background frame is readable without leases.
                assertContentEquals(latestFrame, assertNotNull(app.screenshotBytes(latestId)))

                app.saveScreenshot(displayedId)
                awaitCondition { Files.list(env.picturesDir).use { it.count() } == 1L }

                val saved = Files.list(env.picturesDir).use { it.toList() }.single()
                assertContentEquals(previewFrame, Files.readAllBytes(saved))
            }
        }

    /** S11 截屏：取消连拍后不再发请求，并给出结束原因。 */
    @Test
    fun `S11 cancelling a burst stops further requests and reports the reason`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                repeat(5) { host.queueScreenshot(jpeg(0xFF0000)) }
                app.openMore(MorePage.SCREENSHOT)

                app.capture(burst = true)
                awaitConditionWithoutAdvancingTime {
                    host.received.count { it is TvMessage.ScreenshotRequest } == 1
                }

                app.cancelCapture()
                advance(2_000)

                assertEquals(1, host.received.count { it is TvMessage.ScreenshotRequest })
                val screenshot = app.state.value.screenshot
                assertTrue(!screenshot.running)
                val endReason = screenshot.endReason.orEmpty()
                assertTrue(endReason.contains("取消"))
            }
        }

    /** C2 设备页离线保存：断开后保留的截屏仍可经产品入口直接保存。 */
    @Test
    fun `S11 a received screenshot stays saveable after disconnect`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                val frame = jpeg(0x0000FF)
                host.queueScreenshot(frame)
                app.openMore(MorePage.SCREENSHOT)
                app.capture()
                awaitCondition { app.state.value.screenshot.latestId != null }
                val displayedId =
                    assertNotNull(app.state.value.screenshot.displayedId ?: app.state.value.screenshot.latestId)

                app.disconnect()
                advance(100)
                assertEquals(DevicePicker, app.state.value.screen)
                assertNotNull(app.state.value.screenshot.latestId)

                app.saveScreenshot(displayedId)
                advance(1_000)
                val saved = Files.list(env.picturesDir).use { it.toList() }.single()
                assertContentEquals(frame, Files.readAllBytes(saved))
            }
        }

    /** C2 截屏额度：两组在途可同时发起（activeGroups=2），第三组被拒。 */
    @Test
    fun `S11 two capture groups run together and the third is busy`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                repeat(2) { host.queueScreenshot(jpeg(0xFF0000)) }
                app.openMore(MorePage.SCREENSHOT)

                app.capture()
                app.capture()
                assertEquals(2, app.state.value.screenshot.activeGroups)

                app.capture()
                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("截取正忙") },
                )

                awaitCondition {
                    host.received.count { it is TvMessage.ScreenshotRequest } == 2 &&
                        app.state.value.screenshot.latestId != null
                }
            }
        }

    // ------------------------------------------------------------------ helpers

    private suspend fun kotlinx.coroutines.test.TestScope.castAndGetUrl(
        env: AcceptanceEnvironment,
        app: TvLinkApp,
        media: MediaSource,
    ): String {
        val host = connect(app, env, ib = false)
        env.picker.next = media
        app.openTab(Tab.CAST)
        app.pickMedia(MediaKind.VIDEO)
        awaitCondition { host.received.any { it is TvMessage.SetMedia } }
        return host.received
            .filterIsInstance<TvMessage.SetMedia>()
            .last()
            .url
    }

    /**
     * Static JPEG sample: a minimal JFIF header whose payload byte identifies the
     * "color", bracketed by SOI/EOI markers so the harness marker check accepts it.
     * Tests compare saved bytes verbatim, so distinct samples stay distinct.
     */
    private fun jpeg(color: Int): ByteArray {
        val marker =
            when (color) {
                0xFF0000 -> 0x11
                0x00FF00 -> 0x22
                else -> 0x33
            }
        return byteArrayOf(
            0xFF.toByte(),
            0xD8.toByte(),
            0xFF.toByte(),
            0xE0.toByte(),
            0x00,
            0x10,
            'J'.code.toByte(),
            'F'.code.toByte(),
            'I'.code.toByte(),
            'F'.code.toByte(),
            0x00,
            marker.toByte(),
            0xFF.toByte(),
            0xD9.toByte(),
        )
    }

    private data class HttpReply(
        val code: Int,
        val headers: Map<String, List<String>>,
        val body: ByteArray,
    ) {
        fun header(name: String): String? =
            headers.entries
                .firstOrNull { it.key.equals(name, ignoreCase = true) }
                ?.value
                ?.single()
    }

    private fun request(
        url: String,
        method: String = "GET",
        range: String? = null,
    ): HttpReply {
        val connection = URL(url).openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.connectTimeout = 5_000
        connection.readTimeout = 5_000
        range?.let { connection.setRequestProperty("Range", it) }
        val code = connection.responseCode
        val headers = connection.headerFields.mapNotNull { (key, value) -> key?.let { it to value } }.toMap()
        val stream = if (code >= 400) connection.errorStream else connection.inputStream
        val body = if (method == "HEAD" || stream == null) ByteArray(0) else stream.use { it.readBytes() }
        connection.disconnect()
        return HttpReply(code, headers, body)
    }
}
