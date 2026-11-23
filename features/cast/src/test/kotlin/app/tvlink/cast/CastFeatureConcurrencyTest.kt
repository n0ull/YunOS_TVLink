package app.tvlink.cast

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
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class CastFeatureConcurrencyTest {
    private class FakeCastPeer {
        val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
        val mediaUrls = LinkedBlockingQueue<URI>()
        val thumbnailUrls = LinkedBlockingQueue<URI>()
        val pauseReceived = CountDownLatch(1)
        val releasePause = CountDownLatch(1)
        val stopReceived = CountDownLatch(1)
        var isPauseHeld = false

        fun selection(id: Long = 1) =
            SelectionSnapshot(id, DeviceTarget("127.0.0.1", projectionPort = server.localPort))

        fun start() {
            thread(isDaemon = true) {
                while (!server.isClosed) {
                    val sock =
                        try {
                            server.accept()
                        } catch (_: Exception) {
                            return@thread
                        }
                    thread(isDaemon = true) { runCatching { sock.use(::serve) } }
                }
            }
        }

        private fun serve(sock: Socket) {
            val reader = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.ISO_8859_1))
            val out = sock.getOutputStream()
            while (true) {
                val request = readRequest(reader) ?: return
                if (request.first.startsWith("POST /setmedia")) {
                    val body = request.second
                    mediaUrls.add(URI(body.substringAfter("\"content_url\":\"").substringBefore('"')))
                    if (body.contains("\"thumbnail_url\":\"")) {
                        thumbnailUrls.add(URI(body.substringAfter("\"thumbnail_url\":\"").substringBefore('"')))
                    }
                }
                if (request.first.startsWith("POST /pause") && isPauseHeld) {
                    pauseReceived.countDown()
                    releasePause.await(5, TimeUnit.SECONDS)
                }
                if (request.first.startsWith("POST /stop")) stopReceived.countDown()
                out.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                out.flush()
            }
        }

        private fun readRequest(reader: BufferedReader): Pair<String, String>? {
            var line = reader.readLine() ?: return null
            while (line.isBlank()) line = reader.readLine() ?: return null
            var len = 0
            while (true) {
                val header = reader.readLine()
                if (header.isNullOrEmpty()) break
                if (header.lowercase().startsWith("content-length:")) {
                    len = header.substringAfter(':').trim().toIntOrNull() ?: 0
                }
            }
            val chars = CharArray(len)
            var offset = 0
            while (offset < len) {
                val n = reader.read(chars, offset, len - offset)
                if (n < 0) return null
                offset += n
            }
            return line to String(chars)
        }

        fun stop() {
            releasePause.countDown()
            runCatching { server.close() }
        }
    }

    @Test
    fun pickCanReserveWhileControlChannelIsDialing() {
        val peer = FakeCastPeer().apply { start() }
        val notices = CopyOnWriteArrayList<String>()
        val dialing = CountDownLatch(1)
        val releaseDial = CountDownLatch(1)
        Executors.newCachedThreadPool().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val feature = CastFeature(scope, ioDispatcher = dispatcher, mediaHost = { "127.0.0.1" }) { notices.add(it) }
            feature.beforeControllerPublication = {
                dialing.countDown()
                assertTrue(releaseDial.await(5, TimeUnit.SECONDS))
            }
            try {
                feature.onSelectionChanged(peer.selection())
                assertTrue(dialing.await(3, TimeUnit.SECONDS))

                feature.pick(CastPicker.Kind.VIDEO, selectionId = 1, visitId = 1)

                val request = assertNotNull(feature.picker.launchRequest)
                assertEquals(CastPicker.Kind.VIDEO, request.kind)
                assertTrue(notices.isEmpty(), "pick failed with notices while dialing: $notices")
            } finally {
                releaseDial.countDown()
                feature.destroy()
                runBlocking { withTimeout(3_000) { feature.awaitStopped() } }
                scope.cancel()
                peer.stop()
            }
        }
    }

    @Test
    fun stopRetiresMediaAndSendsStopWhileAnotherControlIsInFlight() {
        val peer =
            FakeCastPeer().apply {
                isPauseHeld = true
                start()
            }
        val notices = CopyOnWriteArrayList<String>()
        val file = File.createTempFile("cast-stop", ".mp4").apply { writeText("video bytes") }
        Executors.newCachedThreadPool().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val feature = CastFeature(scope, ioDispatcher = dispatcher, mediaHost = { "127.0.0.1" }) { notices.add(it) }
            try {
                feature.onSelectionChanged(peer.selection())
                awaitUntil {
                    feature.isChannelAlive &&
                        feature.state.value.mediaServerUrl
                            .isNotEmpty()
                }

                val media = PreparedCastMedia(file)
                feature.file(media, "video", expectedSelectionId = 1)
                val url = assertNotNull(peer.mediaUrls.poll(3, TimeUnit.SECONDS))
                awaitUntil { !feature.isPreparing }
                assertEquals("video bytes", fetch(url))

                feature.pause(1)
                assertTrue(peer.pauseReceived.await(3, TimeUnit.SECONDS))

                feature.stop(1)
                awaitUntil { media.isReleased }
                assertNull(fetch(url))
                assertTrue(notices.none { it.contains("尚未结算") }, "unexpected busy notice: $notices")

                peer.releasePause.countDown()
                assertTrue(peer.stopReceived.await(3, TimeUnit.SECONDS))
            } finally {
                peer.releasePause.countDown()
                feature.destroy()
                runBlocking { withTimeout(3_000) { feature.awaitStopped() } }
                scope.cancel()
                peer.stop()
                file.delete()
            }
        }
    }

    @Test
    fun audioCastRegistersAttachedCoverAndRetiresBothOnReplacement() {
        val peer = FakeCastPeer().apply { start() }
        val audioFile = File.createTempFile("cast-audio", ".mp3").apply { writeText("audio bytes") }
        val coverFile = File.createTempFile("cast-cover", ".jpg").apply { writeText("cover bytes") }
        val secondAudio = File.createTempFile("cast-audio-next", ".mp3").apply { writeText("next audio") }
        Executors.newCachedThreadPool().asCoroutineDispatcher().use { dispatcher ->
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val feature = CastFeature(scope, ioDispatcher = dispatcher, mediaHost = { "127.0.0.1" }) {}
            try {
                feature.onSelectionChanged(peer.selection())
                awaitUntil {
                    feature.isChannelAlive &&
                        feature.state.value.mediaServerUrl
                            .isNotEmpty()
                }

                val cover = PreparedCastMedia(coverFile, "cover.jpg")
                val original = PreparedCastMedia(audioFile, "song.mp3", cover = cover)
                feature.file(original, "audio", expectedSelectionId = 1)

                val firstMediaUrl = assertNotNull(peer.mediaUrls.poll(3, TimeUnit.SECONDS))
                val firstCoverUrl = assertNotNull(peer.thumbnailUrls.poll(3, TimeUnit.SECONDS))
                awaitUntil { !feature.isPreparing }
                assertEquals("audio bytes", fetch(firstMediaUrl))
                assertEquals("cover bytes", fetch(firstCoverUrl))

                feature.file(PreparedCastMedia(secondAudio, "next.mp3"), "audio", expectedSelectionId = 1)
                val secondMediaUrl = assertNotNull(peer.mediaUrls.poll(3, TimeUnit.SECONDS))
                awaitUntil { original.isReleased }

                assertEquals("next audio", fetch(secondMediaUrl))
                assertNull(fetch(firstMediaUrl))
                assertNull(fetch(firstCoverUrl))
                assertTrue(cover.isReleased)
            } finally {
                feature.destroy()
                runBlocking { withTimeout(3_000) { feature.awaitStopped() } }
                scope.cancel()
                peer.stop()
                audioFile.delete()
                coverFile.delete()
                secondAudio.delete()
            }
        }
    }

    private fun awaitUntil(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (predicate()) return
            Thread.sleep(10)
        }
        error("condition not met within timeout")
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
