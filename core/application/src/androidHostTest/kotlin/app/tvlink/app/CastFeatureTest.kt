package app.tvlink.app

import app.tvlink.link.EffectiveRoute
import app.tvlink.protocol.IpAddresses
import java.io.IOException
import java.net.Inet6Address
import java.net.NetworkInterface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

@Suppress("LargeClass") // 确定性回归用例与共享夹具同居，随每波次增长。
class CastFeatureTest {
    private class FakePicker : MediaPicker {
        @Volatile
        var next: MediaSource? = null

        @Volatile
        var calls = 0

        override suspend fun pick(kind: MediaKind): MediaSource? {
            calls++
            return next
        }
    }

    private class BlockingSource(
        private val blockOpen: Boolean,
        val entered: CountDownLatch = CountDownLatch(1),
        val release: CompletableFuture<Unit> = CompletableFuture(),
    ) : MediaSource {
        override val displayName = "clip.mp4"
        override val mimeType = "video/mp4"
        val closed = AtomicBoolean()

        private fun block() {
            entered.countDown()
            release.get(15, TimeUnit.SECONDS)
        }

        override fun open(): MediaInput {
            if (blockOpen) block()
            return object : MediaInput {
                override val size = 15L

                override fun readAt(
                    position: Long,
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    entered.countDown()
                    // A provider may complete a blocking read even after the worker was interrupted.
                    release.join()
                    "blocked-payload".encodeToByteArray().copyInto(buffer, offset)
                    return 15
                }

                override fun close() = closed.set(true)
            }
        }
    }

    private var scope: CoroutineScope? = null
    private var server: ScriptedCastServer? = null
    private var feature: CastFeature? = null
    private val notices = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() {
        val currentFeature = feature
        if (currentFeature != null) {
            runCatching {
                control.turn { currentFeature.close() }
            }
        }
        scope?.cancel()
        server?.close()
        feature = null
        scope = null
        server = null
    }

    private val control = ControlLoop()

    /**
     * Builds a feature on a real IO scope, without selecting a route yet.
     * Real-socket fixture: the scope must run on a real IO pool, not a test dispatcher.
     */
    @Suppress("InjectDispatcher")
    private fun createFeature(
        scriptedServer: ScriptedCastServer,
        picker: MediaPicker,
    ): CastFeature {
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = realScope
        server = scriptedServer
        val created =
            CastFeature(
                scope = realScope,
                clock = SystemMonotonicClock,
                control = control,
                mediaServer = MediaHttpServer(),
                newController = ::SocketCastController,
                picker = picker,
                ports = ConnectionPorts(castPort = scriptedServer.port),
                writeTimeoutMillis = { 500L },
                notify = { text -> notices += text },
            )
        feature = created
        return created
    }

    @Suppress("LongParameterList") // Test-only route builder; every field is overridable per case.
    private fun selectRoute(
        cast: CastFeature,
        selectionId: Long = 1,
        idcSessionId: Long = 1,
        targetIp: String = "127.0.0.1",
        localHost: String = "127.0.0.1",
        localBindHost: String = localHost,
        remoteHost: String = "127.0.0.1",
        remoteDialHost: String = remoteHost,
        projectionPort: Int = 0,
        isIpv6: Boolean = false,
        route: EffectiveRoute? =
            EffectiveRoute(
                selectionId = selectionId,
                idcSessionId = idcSessionId,
                targetIp = targetIp,
                localHost = localHost,
                remoteHost = remoteHost,
                isIpv6 = isIpv6,
                projectionPort = projectionPort,
                localBindHost = localBindHost,
                remoteDialHost = remoteDialHost,
            ),
    ) {
        control.turn {
            cast.onSelectionState(
                selectionId = selectionId,
                route = route,
            )
        }
    }

    private fun newFeature(
        scriptedServer: ScriptedCastServer,
        picker: FakePicker,
    ): CastFeature {
        val created = createFeature(scriptedServer, picker)
        selectRoute(created)
        awaitCondition { created.view.mediaServerUrl != null }
        return created
    }

    private fun awaitCondition(
        timeoutMillis: Long = 10_000,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + timeoutMillis * 1_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) {
                "condition not met within ${timeoutMillis}ms " +
                    "(view=${feature?.view}, notices=$notices, " +
                    "conns=${server?.connections?.get()}, reqs=${server?.requests?.map { it.target }})"
            }
            Thread.sleep(10)
        }
    }

    @Test
    fun uncertainSetMediaOccupiesTheSlotUntilStop() {
        val scripted = ScriptedCastServer()
        scripted.setMediaMode = ScriptedCastServer.SetMediaMode.CLOSE_NO_RESPONSE
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { notices.any { it.contains("未确认") } }
        assertEquals(1, scripted.setMediaCount())

        picker.next = BytesMediaSource("other.mp4", "video/mp4", "world".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        Thread.sleep(400)
        assertEquals(1, picker.calls)
        assertEquals(1, scripted.setMediaCount())
        assertTrue(notices.any { it.contains("繁忙") }, notices.toString())

        scripted.setMediaMode = ScriptedCastServer.SetMediaMode.ACCEPTED
        control.turn { cast.cast(CastAction.STOP, 1) }
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "other.mp4" }
        assertEquals(2, scripted.setMediaCount())
    }

    @Test
    fun cancellationDuringOpenReleasesTheLateFileAndFreesTheSlot() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val slow = BlockingSource(blockOpen = true)
        picker.next = slow
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        assertTrue(slow.entered.await(5, TimeUnit.SECONDS))
        control.turn { cast.cancelPreparation() }
        assertFalse(cast.view.preparing)
        picker.next = BytesMediaSource("new.mp4", "video/mp4", "hello".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        slow.release.complete(Unit)
        awaitCondition { slow.closed.get() && cast.view.title == "new.mp4" }
        assertEquals(1, scripted.setMediaCount())
    }

    /** B1: stop must reach the TV, and the same channel must stay usable for the next pick. */
    @Test
    fun stopWritesStopToTheTvAndTheChannelIsReused() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        assertEquals(1, scripted.connections.get())

        control.turn { cast.cast(CastAction.STOP, 1) }
        awaitCondition { scripted.requests.any { it.target == "/stop" } }

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "second.mp4" }
        assertEquals(2, scripted.setMediaCount())
        assertEquals(1, scripted.connections.get())
        assertTrue(notices.none { it.contains("停止结果未确认") }, notices.toString())
    }

    @Test
    fun oldVolumeReportsCannotOverwriteTheLatestTargetAndZeroIsValid() {
        val scripted = ScriptedCastServer().apply { followVolumeWrites = false }
        val cast = startVolumeTest(scripted)
        control.turn { cast.setVolume(70, 1) }
        awaitCondition { scripted.requests.any { it.target == "/volume?value=70" } }
        control.turn { cast.setVolume(100, 1) }
        assertEquals(100, cast.view.volume)
        awaitCondition { scripted.requests.any { it.target == "/volume?value=100" } }
        scripted.playbackVolume = 70
        scripted.playbackPositionMs = 1_234
        awaitCondition { cast.view.positionMs == 1_234L }
        assertTrue(cast.view.volumePending)
        assertEquals(100, cast.view.volume)
        scripted.playbackVolume = 100
        awaitCondition { !cast.view.volumePending }
        assertEquals(100, cast.view.volume)
        assertEquals(null, cast.view.volumeHint)

        scripted.followVolumeWrites = true
        control.turn { cast.setVolume(0, 1) }
        awaitCondition { !cast.view.volumePending && cast.view.volume == 0 }
        assertEquals(null, cast.view.volumeHint)
        control.turn { cast.setVolume(101, 1) }
        assertEquals(0, cast.view.volume)
        assertFalse(cast.view.volumePending)
        assertTrue(notices.any { "0 到 100" in it })
    }

    @Test
    fun unconfirmedVolumeFallsBackToLatestValidReport() {
        val scripted = ScriptedCastServer().apply { followVolumeWrites = false }
        val cast = startVolumeTest(scripted)
        control.turn { cast.setVolume(55, 1) }
        scripted.playbackVolume = 48
        awaitCondition { !cast.view.volumePending }
        assertEquals(48, cast.view.volume)
        assertTrue(
            cast.view.volumeHint
                .orEmpty()
                .contains("48"),
        )
    }

    @Test
    fun absentVolumeDoesNotReadAsZeroOrConfirmTheCommand() {
        val scripted = ScriptedCastServer().apply { followVolumeWrites = false }
        val cast = startVolumeTest(scripted)
        scripted.playbackVolume = null
        scripted.playbackPositionMs = 234
        awaitCondition { cast.view.positionMs == 234L }
        assertEquals(10, cast.view.volume)
        control.turn { cast.setVolume(0, 1) }
        awaitCondition { !cast.view.volumePending }
        assertEquals(10, cast.view.volume)
        assertTrue(
            cast.view.volumeHint
                .orEmpty()
                .contains("未确认"),
        )
    }

    private fun startVolumeTest(scripted: ScriptedCastServer): CastFeature {
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", byteArrayOf(1))
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.volume == 10 }
        return cast
    }

    /** B2: a selection change mid-seek must clear the optimistic target for the new medium. */
    @Test
    fun aSelectionChangeClearsThePendingSeekSoNewMediaUpdatesImmediately() {
        val scripted = ScriptedCastServer()
        scripted.playbackPositionMs = 10_000
        val picker = FakePicker()
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        awaitCondition { cast.view.positionMs == 10_000L }
        control.turn { cast.seekTo(60_000, 1) }
        assertEquals(60_000, cast.view.positionMs)
        control.turn { cast.setVolume(25, 1) }
        awaitCondition { cast.view.volume == 25 }

        scripted.playbackPositionMs = 77_000
        selectRoute(cast, selectionId = 2, idcSessionId = 2, targetIp = "127.0.0.2")
        assertEquals(null, cast.view.volume)
        assertFalse(cast.view.volumePending)

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 2) }
        awaitCondition { cast.view.title == "second.mp4" }
        awaitCondition(timeoutMillis = 5_000) { cast.view.positionMs == 77_000L }
    }

    @Test
    fun failedCoverOpenClosesTheMainFileAndPreservesTheCurrentCast() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val original = BytesMediaSource("original.mp4", "video/mp4", byteArrayOf(1))
        picker.next = original
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.playState == "playing" }
        val broken =
            object : MediaSource by original {
                override fun open(): MediaInput = throw IOException("access revoked")
            }
        val replacement = BytesMediaSource("song.mp3", "audio/mpeg", byteArrayOf(2), broken)
        picker.next = replacement
        control.turn { cast.pickMedia(MediaKind.AUDIO, 1) }
        awaitCondition { replacement.closed.get() && !cast.view.preparing }
        assertTrue(notices.any { it.contains("无法打开") })
        assertFalse(original.closed.get())
        assertEquals("original.mp4", cast.view.title)
        assertEquals(1, scripted.setMediaCount())
    }

    @Test
    fun seekKeepsTheOptimisticTargetBrieflyThenRevertsToTheTvPosition() {
        val scripted = ScriptedCastServer()
        scripted.playbackPositionMs = 10_000
        scripted.playbackDurationMs = 120_000
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        awaitCondition { cast.view.positionMs == 10_000L }

        control.turn { cast.seekTo(60_000, 1) }
        assertEquals(60_000, cast.view.positionMs)
        awaitCondition { scripted.requests.any { it.target == "/seek?value=60000" } }
        assertEquals(60_000, cast.view.positionMs)

        awaitCondition(timeoutMillis = 6_000) { cast.view.positionMs == 10_000L }
    }

    @Test
    fun pollingStopsWhenPlaybackCompletes() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        awaitCondition { scripted.playbackInfoCount() > 0 }

        scripted.playbackState = "completed"
        scripted.playbackPositionMs = scripted.playbackDurationMs
        awaitCondition { cast.view.playState == "completed" }
        val pollsAtCompletion = scripted.playbackInfoCount()
        Thread.sleep(2_200)
        assertEquals(pollsAtCompletion, scripted.playbackInfoCount())
    }

    @Test
    fun rejectedReplacementKeepsPollingThePreviousFile() {
        val scripted = ScriptedCastServer()
        val file = BytesMediaSource("first.mp4", "video/mp4", byteArrayOf(1))
        val picker = FakePicker().apply { next = file }
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.playState == "playing" }
        scripted.setMediaMode = ScriptedCastServer.SetMediaMode.REJECTED
        val next = BytesMediaSource("second.mp4", "video/mp4", byteArrayOf(2))
        picker.next = next
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { next.closed.get() && !cast.view.preparing }
        assertEquals("first.mp4", cast.view.title)
        assertFalse(file.closed.get())
        scripted.playbackState = "completed"
        awaitCondition { file.closed.get() && cast.view.playState == "completed" }
    }

    @Test
    fun uncertainReplacementDoesNotShowPreviousTitleOrProgress() {
        val scripted = ScriptedCastServer()
        scripted.playbackPositionMs = 7000
        val picker = FakePicker().apply { next = BytesMediaSource("first.mp4", "video/mp4", byteArrayOf(1)) }
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.positionMs == 7000L }
        scripted.setMediaMode = ScriptedCastServer.SetMediaMode.CLOSE_NO_RESPONSE
        picker.next = BytesMediaSource("new.mp3", "audio/mpeg", byteArrayOf(2))
        control.turn { cast.pickMedia(MediaKind.AUDIO, 1) }
        awaitCondition { cast.view.mediaUnconfirmed }
        assertEquals(null, cast.view.title)
        assertEquals(null, cast.view.playState)
        assertEquals(0L, cast.view.positionMs)
    }

    @Test
    fun stopRevokesTheUrlBeforeSetMediaResponds() {
        val scripted = ScriptedCastServer()
        val gate = CountDownLatch(1)
        scripted.mediaResponseGate = gate
        val file = BytesMediaSource("clip.mp4", "video/mp4", byteArrayOf(1))
        val cast = newFeature(scripted, FakePicker().apply { next = file })
        try {
            control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
            awaitCondition { scripted.setMediaCount() == 1 }
            val uri = mediaUri(scripted)
            control.turn { cast.cast(CastAction.STOP, 1) }
            java.net.Socket(uri.host, uri.port).use { socket ->
                socket.soTimeout = 5000
                socket.getOutputStream().write("GET ${uri.path} HTTP/1.1\r\nHost: x\r\n\r\n".encodeToByteArray())
                val response = socket.getInputStream().readBytes().decodeToString()
                assertTrue(response.startsWith("HTTP/1.1 404"), response)
            }
            awaitCondition { file.closed.get() }
        } finally {
            gate.countDown()
        }
    }

    @Test
    fun acceptedReplacementReleasesThePreviousFile() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val original = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        picker.next = original
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        assertFalse(original.closed.get())

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "second.mp4" }
        awaitCondition { original.closed.get() }
    }

    /**
     * Regression for CI flake: once `/setmedia` settles, preparation is finished even if the
     * initial `/play` round-trip is still in flight, so an immediate replacement must not be
     * rejected as busy or emit a spurious play-unconfirmed notice for the superseded media.
     */
    @Test
    fun replacementRightAfterSetMediaSucceedsWhileInitialPlayIsStillInFlight() {
        val scripted = ScriptedCastServer()
        val playGate = CountDownLatch(1)
        scripted.playResponseGate = playGate
        val picker = FakePicker()
        val original = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        picker.next = original
        val cast = newFeature(scripted, picker)

        try {
            control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
            awaitCondition { cast.view.title == "first.mp4" }
            assertFalse(cast.view.canCancelPreparation, "preparation stayed open after setMedia settled")
            assertFalse(cast.view.preparing)

            scripted.playResponseGate = null
            picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
            control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
            awaitCondition(timeoutMillis = 3_000) { cast.view.title == "second.mp4" }
            awaitCondition { original.closed.get() }
            assertTrue(notices.none { it.contains("繁忙") }, notices.toString())
            assertTrue(notices.none { it.contains("播放结果未确认") }, notices.toString())
        } finally {
            playGate.countDown()
        }
    }

    @Test
    fun appCancellationDoesNotLoseCleanupWhenTheLastReadFinishesLater() {
        val scripted = ScriptedCastServer()
        val source = BlockingSource(blockOpen = false)
        val picker = FakePicker().apply { next = source }
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        val uri = mediaUri(scripted)
        try {
            java.net.Socket(uri.host, uri.port).use { client ->
                client.getOutputStream().write("GET ${uri.path} HTTP/1.1\r\nHost: x\r\n\r\n".encodeToByteArray())
                assertTrue(source.entered.await(5, TimeUnit.SECONDS))
                control.turn { cast.close() }
                checkNotNull(scope).cancel()
                assertFalse(source.closed.get())
            }
        } finally {
            source.release.complete(Unit)
        }
        awaitCondition { source.closed.get() }
    }

    private fun mediaUri(scripted: ScriptedCastServer): java.net.URI {
        val body = scripted.requests.single { it.target == "/setmedia" }.body
        return java.net.URI(checkNotNull(Regex(""""content_url":"([^"]+)"""").find(body)).groupValues[1])
    }

    @Test
    fun closeReleasesBothMediaAndCover() {
        val scripted = ScriptedCastServer()
        val cover = BytesMediaSource("art.jpg", "image/jpeg", byteArrayOf(1))
        val file = BytesMediaSource("song.mp3", "audio/mpeg", byteArrayOf(2), cover)
        val picker = FakePicker().apply { next = file }
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.AUDIO, 1) }
        awaitCondition { cast.view.title == "song.mp3" }
        assertFalse(cover.closed.get())
        control.turn { cast.close() }
        awaitCondition { file.closed.get() && cover.closed.get() }
    }

    /**
     * Same-selection IDC reconnect with a changed cast port is a new endpoint: the old
     * control channel and media retire, and a fresh channel is built for the new route.
     * A later disconnect (route null) revokes the route entirely.
     */
    @Test
    fun sameSelectionEndpointChangeRetiresTheOldChannelAndRoute() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val original = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        picker.next = original
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        assertEquals(1, scripted.connections.get())

        // Same selection, new IDC session, only the reported cast port changed.
        selectRoute(cast, idcSessionId = 2, projectionPort = 13521)
        awaitCondition { cast.view.title == null }
        awaitCondition { scripted.connections.get() == 2 }
        awaitCondition { original.closed.get() }
        // The old channel retires and only the new route's channel stays active.
        awaitCondition { scripted.activeConnections.get() == 1 }

        // Disconnect (route gone) revokes the route: picks are refused until reselection.
        selectRoute(cast, selectionId = 2, idcSessionId = 0, route = null)
        assertEquals(null, cast.view.mediaServerUrl)
        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 2) }
        assertTrue(notices.any { it.contains("不可用") }, notices.toString())
    }

    /**
     * An uncertain ordinary POST (recorded by the TV, never answered) is never replayed:
     * the TV sees exactly one such POST, the user is told, and only the next explicit
     * operation (within the heal budget) rebuilds and succeeds.
     */
    @Test
    fun uncertainControlPostIsNeverReplayedAndTheNextExplicitOperationRebuilds() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        awaitCondition { scripted.requests.any { it.target == "/play" } }
        val playsAfterActivation = scripted.requests.count { it.target == "/play" }

        scripted.closeWithoutResponseTarget = "/play"
        control.turn { cast.cast(CastAction.PLAY, 1) }
        awaitCondition { notices.any { it.contains("投屏控制结果未确认") } }
        Thread.sleep(500)
        // Exactly one swallowed POST: no reconnect-and-resend happened behind it.
        assertEquals(playsAfterActivation + 1, scripted.requests.count { it.target == "/play" })
        assertEquals(1, scripted.connections.get())

        scripted.closeWithoutResponseTarget = null
        control.turn { cast.cast(CastAction.PLAY, 1) }
        awaitCondition { scripted.requests.count { it.target == "/play" } == playsAfterActivation + 2 }
        assertEquals(2, scripted.connections.get())
    }

    /** Replacing an active medium retires the old control channel and builds a clean replacement. */
    @Test
    fun replacingActiveMediaRetiresTheOldChannelAndBuildsANewOne() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        assertEquals(1, scripted.connections.get())

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "second.mp4" }
        // A clean second control session carries the replacement setmedia…
        assertEquals(2, scripted.connections.get())
        // …and the first session is gone.
        awaitCondition { scripted.activeConnections.get() == 1 }
    }

    /** Natural completion stops polling AND retires the finished file. */
    @Test
    fun naturalCompletionReleasesTheFinishedFile() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val original = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        picker.next = original
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        assertFalse(original.closed.get())

        scripted.playbackState = "completed"
        awaitCondition { cast.view.playState == "completed" }
        awaitCondition { original.closed.get() }
    }

    @Test
    fun largeFileIsNotReadUntilTheTvRequestsARange() {
        val scripted = ScriptedCastServer()
        val start = 3_000_000_000L
        val positions = CopyOnWriteArrayList<Long>()
        val file =
            object : MediaSource {
                override val displayName = "large.mp4"
                override val mimeType = "video/mp4"

                override fun open(): MediaInput =
                    object : MediaInput {
                        override val size = start + 4

                        override fun readAt(
                            position: Long,
                            buffer: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int {
                            positions += position
                            if (position != start || length != 4) return -1
                            "tail".encodeToByteArray().copyInto(buffer, offset)
                            return 4
                        }

                        override fun close() = Unit
                    }
            }
        val cast = newFeature(scripted, FakePicker().apply { next = file })
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "large.mp4" }
        assertTrue(positions.isEmpty())
        val uri = mediaUri(scripted)
        java.net.Socket(uri.host, uri.port).use { socket ->
            socket.soTimeout = 5000
            val request = "GET ${uri.path} HTTP/1.1\r\nHost: x\r\nRange: bytes=$start-\r\n\r\n"
            socket.getOutputStream().write(request.encodeToByteArray())
            val reply = socket.getInputStream().readBytes().decodeToString()
            assertTrue(reply.startsWith("HTTP/1.1 206") && reply.endsWith("tail"), reply)
        }
        assertEquals(listOf(start), positions.toList())
    }

    @Test
    fun unsupportedFileNeverReachesTheTvAndAllowsReselection() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val file = BytesMediaSource("new.mp4", "video/mp4", byteArrayOf(1))
        picker.next =
            object : MediaSource by file {
                override fun open(): MediaInput? = null
            }
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { !cast.view.preparing && notices.any { "直接读取" in it } }
        assertEquals(0, scripted.setMediaCount())
        picker.next = file
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "new.mp4" }
    }

    @Test
    fun stopDuringABlockedReadDoesNotBlockTheTurnAndRefusesTheRead() {
        val scripted = ScriptedCastServer()
        val source = BlockingSource(blockOpen = false)
        val picker = FakePicker().apply { next = source }
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        val uri = mediaUri(scripted)

        val client = java.net.Socket()
        client.connect(java.net.InetSocketAddress(uri.host, uri.port))
        client.soTimeout = 5_000
        client.getOutputStream().write(
            "GET ${uri.path} HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
        )
        client.getOutputStream().flush()
        assertTrue(source.entered.await(5, TimeUnit.SECONDS))

        // STOP lands in a turn while a file read is parked: it must return immediately.
        val stopThread =
            Thread({ control.turn { cast.cast(CastAction.STOP, 1) } }, "cast-stop-turn").apply {
                isDaemon = true
                start()
            }
        stopThread.join(2_000)
        assertFalse(stopThread.isAlive, "the control turn blocked on a file read")
        assertFalse(source.closed.get())

        source.release.complete(Unit)
        val response =
            try {
                String(client.getInputStream().readBytes(), Charsets.ISO_8859_1)
            } finally {
                client.close()
            }
        // The sealed entry refused the read: no payload bytes reached the client.
        assertFalse(response.contains("blocked-payload"), response)
        awaitCondition { source.closed.get() }
    }

    /** An audio cover over the 16 MiB budget is Cast's rejection (with notice), not a silent drop. */
    @Test
    fun anOversizedAudioCoverIsRejectedByCastWithANoticeAndFreesTheSlot() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next =
            BytesMediaSource(
                displayName = "song.mp3",
                mimeType = "audio/mpeg",
                bytes = "song".toByteArray(),
                cover =
                    BytesMediaSource(
                        displayName = "cover.jpg",
                        mimeType = "image/jpeg",
                        bytes = ByteArray(17 * 1024 * 1024) { 7 },
                    ),
            )
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.AUDIO, 1) }
        awaitCondition { notices.any { it.contains("封面超过 16 MiB") } }
        assertEquals(0, scripted.setMediaCount())
        awaitCondition { !cast.view.canCancelPreparation }

        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
    }

    /** `::1` scoped to the loopback interface, as an endpoint (dial/bind) string. */
    private fun scopedLoopbackEndpoint(): String {
        val addressBytes = ByteArray(16).also { it[15] = 1 }
        val interfaces = NetworkInterface.getNetworkInterfaces().toList()
        val ordered = interfaces.filter { runCatching { it.isLoopback }.getOrDefault(false) } + interfaces
        for (networkInterface in ordered) {
            val candidate =
                runCatching { Inet6Address.getByAddress("::1", addressBytes, networkInterface) }.getOrNull()
            if (candidate != null) {
                val endpoint = IpAddresses.endpointHost(candidate)
                if (endpoint.contains('%')) return endpoint
            }
        }
        error("no interface-scoped IPv6 loopback address could be constructed")
    }

    /** Only the IPv6 bind scope changes (canonical hosts identical): still a new endpoint. */
    @Test
    fun anIpv6ScopeOnlyChangeRetiresAndRebuildsTheCastSession() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val cast = createFeature(scripted, picker)
        val scoped = scopedLoopbackEndpoint()

        selectRoute(
            cast,
            targetIp = "::1",
            localHost = "::1",
            localBindHost = scoped,
            remoteHost = "::1",
            remoteDialHost = "::1",
            isIpv6 = true,
        )
        awaitCondition { cast.view.mediaServerUrl != null }
        val original = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        picker.next = original
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        assertEquals(1, scripted.connections.get())

        // Same canonical hosts, same selection: only `%zone` on the bind host differs.
        selectRoute(
            cast,
            idcSessionId = 2,
            targetIp = "::1",
            localHost = "::1",
            localBindHost = "::1",
            remoteHost = "::1",
            remoteDialHost = "::1",
            isIpv6 = true,
        )
        awaitCondition { cast.view.title == null }
        awaitCondition { scripted.connections.get() == 2 }
        awaitCondition { original.closed.get() }

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "second.mp4" }
    }
}
