package app.tvlink.cast

import app.tvlink.device.ChannelPhase
import app.tvlink.device.ChannelStatus
import app.tvlink.device.DeviceTarget
import app.tvlink.device.SelectionSnapshot
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel

/**
 * 投屏通道死亡自愈回归(用户真机报告:FLAC 投屏失败后,后续音频全部失败、偶尔成功)。
 * 旧行为:TV 杀会话/半开后,channel 判死但 CastFeature 永不重建——awaitChannel 不看 state,
 * 死通道被照常返回,setMedia 每次必败,直到重启/重连 IDC(=「偶尔成功」)。
 * 死通道仍可在新动作前恢复。已到对端但丢失应答的 setMedia 保留不确定结果。
 * 测试 scope 直接用 Dispatchers.IO（无 DI 框架），故抑制 InjectDispatcher。
 */
@Suppress("InjectDispatcher")
class CastFeatureHealTest {
    private class FakeCastServer(
        private val isFirstSetMediaReplyLost: Boolean = false,
    ) {
        val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val connCount = AtomicInteger(0)
        val connections = LinkedBlockingQueue<Int>()
        val setMediaCount = AtomicInteger(0)
        val volumeCount = AtomicInteger(0)
        val mediaUrls = LinkedBlockingQueue<URI>()
        val firstSetMediaSeen = CountDownLatch(1)
        val playSeen = CountDownLatch(1)

        @Volatile
        private var currentSock: Socket? = null

        fun selection(id: Long = 1) =
            SelectionSnapshot(id, DeviceTarget("127.0.0.1", projectionPort = server.localPort))

        fun start() {
            thread(isDaemon = true) {
                while (true) {
                    val s =
                        try {
                            server.accept()
                        } catch (_: Exception) {
                            return@thread
                        }
                    currentSock = s
                    connections.add(connCount.incrementAndGet())
                    thread(isDaemon = true) { runCatching { s.use(::serve) } }
                }
            }
        }

        fun killCurrent() {
            runCatching { currentSock?.close() }
        }

        private data class Request(
            val line: String,
            val body: String,
        )

        private fun readRequest(reader: BufferedReader): Request? {
            var line = reader.readLine() ?: return null
            while (line.isBlank()) line = reader.readLine() ?: return null
            var contentLen = 0
            while (true) {
                val h = reader.readLine()
                if (h.isNullOrEmpty()) break
                if (h.lowercase().startsWith("content-length:")) {
                    contentLen = h.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            if (contentLen !in 0..64 * 1024) return null
            val body = CharArray(contentLen)
            var offset = 0
            while (offset < body.size) {
                val count = reader.read(body, offset, body.size - offset)
                if (count < 0) return null
                offset += count
            }
            return Request(line, String(body))
        }

        private fun serve(s: Socket) {
            val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
            val out = s.getOutputStream()
            while (true) {
                val request = readRequest(reader) ?: return
                if (request.line.startsWith("POST /setmedia")) {
                    val url = request.body.substringAfter("\"content_url\":\"").substringBefore('"')
                    mediaUrls.add(URI(url))
                    val isFirst = setMediaCount.incrementAndGet() == 1
                    if (isFirst) firstSetMediaSeen.countDown()
                    if (isFirst && isFirstSetMediaReplyLost) return
                }
                if (request.line.startsWith("POST /play")) playSeen.countDown()
                if (request.line.startsWith("POST /volume?")) volumeCount.incrementAndGet()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
        }

        fun stop() {
            server.close()
            killCurrent()
        }
    }

    private class QueuedIo : Executor {
        private val pending = LinkedBlockingQueue<Runnable>()
        val dispatcher = asCoroutineDispatcher()

        override fun execute(command: Runnable) {
            pending.add(command)
        }

        fun next(): Runnable = assertNotNull(pending.poll(3, TimeUnit.SECONDS), "expected a Cast I/O job")

        fun runConnection(feature: CastFeature) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            do {
                assertTrue(System.nanoTime() < deadline, "control channel did not settle")
                next().run()
            } while (!feature.isChannelAlive)
        }

        fun assertIdle() = assertTrue(pending.isEmpty(), "unexpected Cast I/O job")
    }

    @Test
    fun lostSetMediaResponseDoesNotReplayTheRequest() {
        val fake = FakeCastServer(isFirstSetMediaReplyLost = true)
        fake.start()
        val notices = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val feat = CastFeature(scope, mediaHost = { "127.0.0.1" }) { notices.add(it) }
        val f = File.createTempFile("cast-heal", ".png").apply { writeBytes(ByteArray(16)) }
        try {
            feat.onSelectionChanged(fake.selection())
            var waited = 0L
            while (
                (
                    feat.state.value.ui !is CastUiState.Ready ||
                        feat.state.value.mediaServerUrl
                            .isEmpty()
                ) &&
                waited < 5_000
            ) {
                Thread.sleep(50)
                waited += 50
            }
            assertTrue(feat.state.value.ui is CastUiState.Ready, "channel never became ready")
            assertTrue(
                feat.state.value.mediaServerUrl
                    .isNotEmpty(),
                "media server never became ready",
            )
            assertEquals(1, fake.connCount.get(), "expected exactly one connection")

            feat.file(PreparedCastMedia(f, "t.png"), "image", 1)

            assertTrue(
                fake.firstSetMediaSeen.await(5, TimeUnit.SECONDS),
                "first setmedia never reached the original live channel",
            )
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (notices.none { it.contains("未确认") } && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue(notices.any { it.contains("未确认") })
            assertTrue(!fake.playSeen.await(250, TimeUnit.MILLISECONDS))
            assertEquals(1, fake.setMediaCount.get())
            assertEquals(1, fake.connCount.get())
        } finally {
            f.delete()
            feat.destroy()
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun ibProgressCannotRestartAFailedCastConnectionButForegroundRecoveryCan() {
        val fake = FakeCastServer()
        fake.start()
        val io = QueuedIo()
        val scope = CoroutineScope(SupervisorJob())
        val feature = CastFeature(scope, ioDispatcher = io.dispatcher, mediaHost = { null }) { }
        val selected = fake.selection().copy(ib = ChannelStatus(phase = ChannelPhase.READY))
        try {
            feature.onSelectionChanged(selected)
            io.runConnection(feature)
            assertEquals(1, fake.connections.poll(2, TimeUnit.SECONDS))
            fake.killCurrent()
            awaitChannelClosed(feature)
            feature.onSelectionChanged(selected.copy(ib = ChannelStatus(phase = ChannelPhase.WAITING_TO_RETRY)))
            io.assertIdle()
            feature.ensureAlive(selected)
            io.runConnection(feature)
            assertEquals(2, fake.connections.poll(2, TimeUnit.SECONDS))
        } finally {
            feature.destroy()
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun staleForegroundRecoveryCannotDialThePreviousSelection() {
        val firstPeer = FakeCastServer().apply { start() }
        val nextPeer = FakeCastServer().apply { start() }
        val captured = firstPeer.selection()
        val replacement = nextPeer.selection(id = 2)
        val permittedSelection = AtomicLong(captured.selectionId)
        val io = QueuedIo()
        val scope = CoroutineScope(SupervisorJob())
        val feature =
            CastFeature(
                scope,
                permitsTarget = { it == permittedSelection.get() },
                ioDispatcher = io.dispatcher,
                mediaHost = { "127.0.0.1" },
            ) {}
        val file = File.createTempFile("cast-selection", ".png").apply { writeText("old media") }
        try {
            feature.onSelectionChanged(captured)
            io.runConnection(feature)
            feature.file(PreparedCastMedia(file), "image", captured.selectionId)
            io.next().run()
            val oldUrl = assertNotNull(firstPeer.mediaUrls.poll(2, TimeUnit.SECONDS))
            assertEquals("old media", fetch(oldUrl))

            feature.volumeTo(25, captured.selectionId)
            val oldControl = io.next()
            permittedSelection.set(replacement.selectionId)
            assertTrue(feature.isChannelAlive)
            oldControl.run()
            feature.volumeTo(30, captured.selectionId)
            io.assertIdle()
            assertEquals(null, fetch(oldUrl))

            firstPeer.killCurrent()
            awaitChannelClosed(feature)
            feature.ensureAlive(captured)
            io.assertIdle()

            feature.onSelectionChanged(replacement)
            io.runConnection(feature)
            assertEquals(1, nextPeer.connections.poll(2, TimeUnit.SECONDS))
            nextPeer.killCurrent()
            awaitChannelClosed(feature)

            feature.ensureAlive(captured)
            feature.onSelectionChanged(captured)
            io.assertIdle()

            feature.ensureAlive(replacement)
            io.runConnection(feature)
            assertEquals(2, nextPeer.connections.poll(2, TimeUnit.SECONDS))
            assertEquals(1, firstPeer.connCount.get())
            assertEquals(0, firstPeer.volumeCount.get())
            assertEquals(0, nextPeer.volumeCount.get())

            feature.volumeTo(35, replacement.selectionId)
            io.next().run()
            assertEquals(1, nextPeer.volumeCount.get())
        } finally {
            feature.destroy()
            scope.cancel()
            firstPeer.stop()
            nextPeer.stop()
            file.delete()
        }
    }

    @Test
    fun foregroundRecoveryKeepsTheReconciledPortForTheSameSelection() {
        val firstPeer = FakeCastServer().apply { start() }
        val updatedPeer = FakeCastServer().apply { start() }
        val captured = firstPeer.selection()
        val updated = updatedPeer.selection()
        val io = QueuedIo()
        val scope = CoroutineScope(SupervisorJob())
        val feature = CastFeature(scope, ioDispatcher = io.dispatcher, mediaHost = { "127.0.0.1" }) {}
        try {
            feature.onSelectionChanged(captured)
            io.runConnection(feature)
            feature.onSelectionChanged(updated)
            io.runConnection(feature)
            assertEquals(1, updatedPeer.connections.poll(2, TimeUnit.SECONDS))
            updatedPeer.killCurrent()
            awaitChannelClosed(feature)

            feature.ensureAlive(captured)
            io.assertIdle()

            feature.ensureAlive(updated)
            io.runConnection(feature)
            assertEquals(2, updatedPeer.connections.poll(2, TimeUnit.SECONDS))
            assertEquals(1, firstPeer.connCount.get())
        } finally {
            feature.destroy()
            scope.cancel()
            firstPeer.stop()
            updatedPeer.stop()
        }
    }

    @Test
    fun disconnectedTargetDoesNotHealOnFileCast() {
        val fake = FakeCastServer()
        fake.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rejected = CountDownLatch(1)
        val feat =
            CastFeature(scope, mediaHost = { "127.0.0.1" }) { notice ->
                if (notice.contains("未就绪")) rejected.countDown()
            }
        val file = File.createTempFile("cast-revoked", ".png").apply { writeBytes(ByteArray(16)) }
        try {
            feat.onSelectionChanged(fake.selection())
            var waited = 0L
            while (feat.state.value.ui !is CastUiState.Ready && waited < 5_000) {
                Thread.sleep(50)
                waited += 50
            }
            assertTrue(feat.state.value.ui is CastUiState.Ready)
            assertEquals(1, fake.connCount.get())

            fake.killCurrent()
            feat.onSelectionChanged(SelectionSnapshot(selectionId = 2))
            feat.file(PreparedCastMedia(file, "revoked.png"), "image", 1)
            assertTrue(rejected.await(5, TimeUnit.SECONDS), "revoked cast did not finish as not-ready")

            assertEquals(1, fake.connCount.get(), "revoked target healed a Cast channel")
            assertTrue(feat.state.value.ui is CastUiState.Unavailable)
        } finally {
            file.delete()
            feat.destroy()
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun leavingTheVisitWhileDialingReleasesThePickedFile() {
        val fake = FakeCastServer()
        fake.start()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val visitActive = AtomicBoolean(true)
        val observedVisit = CountDownLatch(2)
        val feature =
            CastFeature(
                scope,
                permitsVisit = {
                    val isActive = visitActive.get()
                    observedVisit.countDown()
                    isActive
                },
                mediaHost = { "127.0.0.1" },
            ) {}
        val isDialing = CountDownLatch(1)
        val allowPublication = CountDownLatch(1)
        val released = CountDownLatch(1)
        val file = File.createTempFile("cast-visit", ".png")
        feature.beforeControllerPublication = {
            isDialing.countDown()
            allowPublication.await(5, TimeUnit.SECONDS)
        }
        try {
            feature.onSelectionChanged(fake.selection())
            assertTrue(isDialing.await(3, TimeUnit.SECONDS))
            val media =
                PreparedCastMedia(file) {
                    released.countDown()
                    true
                }
            feature.file(media, "image", expectedSelectionId = 1, visitId = 1)
            assertTrue(observedVisit.await(2, TimeUnit.SECONDS))
            visitActive.set(false)
            assertTrue(released.await(2, TimeUnit.SECONDS), "the abandoned visit kept the preparation while dialing")
            assertEquals(0, fake.setMediaCount.get())
        } finally {
            allowPublication.countDown()
            feature.destroy()
            scope.cancel()
            fake.stop()
            file.delete()
        }
    }

    @Test
    fun delayedCleanupAndRecoveryKeepTheNewConnection() {
        val fake = FakeCastServer()
        fake.start()
        val io = QueuedIo()
        val scope = CoroutineScope(SupervisorJob())
        val feature = CastFeature(scope, ioDispatcher = io.dispatcher, mediaHost = { "127.0.0.1" }) {}
        val selected = fake.selection()
        try {
            feature.onSelectionChanged(selected)
            io.runConnection(feature)
            fake.killCurrent()
            awaitChannelClosed(feature)
            feature.ensureAlive(selected)
            val oldRecovery = io.next()
            feature.onSelectionChanged(SelectionSnapshot(selectionId = 2))
            val oldCleanup = io.next()
            feature.onSelectionChanged(fake.selection(id = 3))
            io.runConnection(feature)
            val newUrl = feature.state.value.mediaServerUrl
            assertTrue(newUrl.isNotEmpty())

            oldCleanup.run()
            oldRecovery.run()

            assertEquals(newUrl, feature.state.value.mediaServerUrl)
            assertTrue(feature.isChannelAlive)
            assertEquals(2, fake.connCount.get())
        } finally {
            feature.destroy()
            scope.cancel()
            fake.stop()
        }
    }

    @Test
    fun acknowledgedReplacementRetiresThePreviousMediaUrl() {
        val fake = FakeCastServer()
        fake.start()
        val io = QueuedIo()
        val scope = CoroutineScope(SupervisorJob())
        val feature = CastFeature(scope, ioDispatcher = io.dispatcher, mediaHost = { "127.0.0.1" }) {}
        val first = File.createTempFile("cast-first", ".png").apply { writeText("first media") }
        val second = File.createTempFile("cast-replacement", ".png").apply { writeText("second media") }
        try {
            feature.onSelectionChanged(fake.selection())
            io.next().run()

            val original = PreparedCastMedia(first)
            feature.file(original, "image", expectedSelectionId = 1)
            io.next().run()
            val firstUrl = assertNotNull(fake.mediaUrls.poll(2, TimeUnit.SECONDS))
            assertEquals("first media", fetch(firstUrl))

            feature.file(PreparedCastMedia(second), "image", expectedSelectionId = 1)
            io.next().run()
            val secondUrl = assertNotNull(fake.mediaUrls.poll(2, TimeUnit.SECONDS))

            assertEquals("second media", fetch(secondUrl))
            assertEquals(null, fetch(firstUrl))
            assertTrue(original.isReleased)
        } finally {
            feature.destroy()
            scope.cancel()
            fake.stop()
            first.delete()
            second.delete()
        }
    }

    @Test
    fun wifiLossRevokesCastReadsAndRecoveryBeforeTheViewArrives() {
        val fake = FakeCastServer()
        fake.start()
        val io = QueuedIo()
        val scope = CoroutineScope(SupervisorJob())
        val hasOriginalRoute = AtomicBoolean(true)
        val selected = fake.selection()
        val feature =
            CastFeature(
                scope,
                permitsTarget = { it != selected.selectionId || hasOriginalRoute.get() },
                ioDispatcher = io.dispatcher,
                mediaHost = { "127.0.0.1" },
            ) {}
        val file = File.createTempFile("cast-route", ".png").apply { writeText("media from the original route") }
        try {
            feature.onSelectionChanged(selected)
            io.runConnection(feature)
            val media = PreparedCastMedia(file)
            feature.file(media, "image", expectedSelectionId = selected.selectionId)
            io.next().run()
            val oldUrl = assertNotNull(fake.mediaUrls.poll(2, TimeUnit.SECONDS))
            assertEquals("media from the original route", fetch(oldUrl))

            hasOriginalRoute.set(false)
            assertEquals(null, fetch(oldUrl))
            fake.killCurrent()
            awaitChannelClosed(feature)
            feature.ensureAlive(selected)
            io.assertIdle()

            feature.onSelectionChanged(SelectionSnapshot(selectionId = selected.selectionId + 1, target = null))
            assertEquals(CastUiState.Unavailable, feature.state.value.ui)
            io.next().run()
            assertEquals("", feature.state.value.mediaServerUrl)
            assertTrue(media.isReleased)

            feature.onSelectionChanged(fake.selection(id = 3))
            io.runConnection(feature)
            assertEquals(2, fake.connCount.get())
        } finally {
            feature.destroy()
            scope.cancel()
            fake.stop()
            file.delete()
        }
    }

    @Test
    fun reselectingWithoutALanAddressClearsThePreviousMediaUrl() {
        val fake = FakeCastServer()
        fake.start()
        val io = QueuedIo()
        val scope = CoroutineScope(SupervisorJob())
        var host: String? = "127.0.0.1"
        val notices = mutableListOf<String>()
        val feature = CastFeature(scope, ioDispatcher = io.dispatcher, mediaHost = { host }) { notices.add(it) }
        val file = File.createTempFile("cast-no-lan", ".png")
        try {
            feature.onSelectionChanged(fake.selection())
            io.runConnection(feature)
            assertTrue(
                feature.state.value.mediaServerUrl
                    .isNotEmpty(),
            )

            host = null
            feature.onSelectionChanged(fake.selection(id = 2))
            io.runConnection(feature)
            assertEquals("", feature.state.value.mediaServerUrl)

            val media = PreparedCastMedia(file)
            feature.file(media, "image", expectedSelectionId = 2)
            io.next().run()

            assertEquals(listOf("媒体服务未就绪"), notices)
            assertEquals(0, fake.setMediaCount.get())
            assertTrue(media.isReleased)
        } finally {
            feature.destroy()
            scope.cancel()
            fake.stop()
            file.delete()
        }
    }

    private fun awaitChannelClosed(feature: CastFeature) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (feature.isChannelAlive && System.nanoTime() < deadline) Thread.sleep(5)
        assertFalse(feature.isChannelAlive, "Cast did not observe the dead control channel")
    }

    private fun fetch(url: URI): String? =
        Socket(url.host, url.port).use { socket ->
            socket.soTimeout = 3_000
            socket.getOutputStream().write("GET ${url.rawPath} HTTP/1.1\r\n\r\n".toByteArray(Charsets.US_ASCII))
            val response = socket.getInputStream().bufferedReader(Charsets.US_ASCII).readText()
            if (response.isEmpty()) return null
            assertTrue(response.startsWith("HTTP/1.1 200"), response)
            response.substringAfter("\r\n\r\n")
        }
}
