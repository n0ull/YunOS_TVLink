package app.tvlink.app

import app.tvlink.link.EffectiveRoute
import app.tvlink.protocol.IpAddresses
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.nio.file.Files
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

    /** Source whose reads dribble, so preparation stays in flight long enough to cancel. */
    private class SlowMediaSource(
        private val bytes: ByteArray,
    ) : MediaSource {
        override val displayName: String = "slow.mp4"
        override val mimeType: String? = "video/mp4"
        override val totalBytes: Long = bytes.size.toLong()

        override fun open(): MediaInput =
            object : MediaInput {
                private val stream = ByteArrayInputStream(bytes)

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    Thread.sleep(25)
                    return stream.read(buffer, offset, length)
                }

                override fun close() = stream.close()
            }
    }

    /** Cache wrapper whose startup clear blocks until released, holding `cacheReady` open. */
    private class BlockingClearCache(
        private val delegate: CastCache,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : CastCache {
        override suspend fun clearOnStartup(): Boolean {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            return delegate.clearOnStartup()
        }

        override fun begin(): CastCacheWriter = delegate.begin()

        override fun open(entryId: String): CastCacheReader? = delegate.open(entryId)

        override fun delete(entryId: String): Boolean = delegate.delete(entryId)
    }

    /** Cache wrapper whose first open blocks, parking a media handler mid-acquire. */
    private class BlockingOpenCache(
        private val delegate: CastCache,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : CastCache {
        private val opened = AtomicBoolean(false)

        override suspend fun clearOnStartup(): Boolean = delegate.clearOnStartup()

        override fun begin(): CastCacheWriter = delegate.begin()

        override fun open(entryId: String): CastCacheReader? {
            if (opened.compareAndSet(false, true)) {
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            return delegate.open(entryId)
        }

        override fun delete(entryId: String): Boolean = delegate.delete(entryId)
    }

    /** Cache wrapper whose deletes block until released, holding retirements in flight. */
    private class BlockingDeleteCache(
        private val delegate: CastCache,
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : CastCache {
        override suspend fun clearOnStartup(): Boolean = delegate.clearOnStartup()

        override fun begin(): CastCacheWriter = delegate.begin()

        override fun open(entryId: String): CastCacheReader? = delegate.open(entryId)

        override fun delete(entryId: String): Boolean {
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
            return delegate.delete(entryId)
        }
    }

    /** A cache whose writer creation fails, after the picker has already opened its input. */
    private class ThrowingCache : CastCache {
        override suspend fun clearOnStartup(): Boolean = true

        override fun begin(): CastCacheWriter = throw IOException("disk full")

        override fun open(entryId: String): CastCacheReader? = null

        override fun delete(entryId: String): Boolean = true
    }

    private var scope: CoroutineScope? = null
    private var server: ScriptedCastServer? = null
    private var feature: CastFeature? = null
    private var cacheDir: File? = null
    private val notices = CopyOnWriteArrayList<String>()

    @AfterTest
    fun tearDown() {
        val currentFeature = feature
        if (currentFeature != null) {
            runCatching {
                control.turn { currentFeature.beginClose(SystemMonotonicClock.nowMillis() + 1_000) }
            }
        }
        scope?.cancel()
        server?.close()
        cacheDir?.deleteRecursively()
        feature = null
        scope = null
        server = null
        cacheDir = null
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
        cache: CastCache? = null,
    ): CastFeature {
        val realScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = realScope
        server = scriptedServer
        val dir = Files.createTempDirectory("cast-feature-test").toFile()
        cacheDir = dir
        val created =
            CastFeature(
                scope = realScope,
                clock = SystemMonotonicClock,
                control = control,
                requireTurn = { control.requireTurn() },
                picker = picker,
                cache = cache ?: FileCastCache(dir),
                ports = ConnectionPorts(castPort = scriptedServer.port),
                writeTimeoutMillis = { 500L },
                notify = { text -> notices += text },
            )
        feature = created
        control.turn { created.onStart() }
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
        remoteDialHost: String = "127.0.0.1",
        projectionPort: Int = 0,
        isIpv6: Boolean = false,
        route: EffectiveRoute? =
            EffectiveRoute(
                selectionId = selectionId,
                idcSessionId = idcSessionId,
                targetIp = targetIp,
                localHost = localHost,
                remoteHost = "127.0.0.1",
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
            check(System.nanoTime() < deadline) { "condition not met within ${timeoutMillis}ms" }
            Thread.sleep(10)
        }
    }

    private fun remainingCacheCopies(): List<File> =
        cacheDir?.listFiles()?.filter { it.name.startsWith("cast-") }.orEmpty()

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
    fun cancellingPreparationStopsTheCopyAndFreesTheSlot() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = SlowMediaSource(ByteArray(1024 * 1024) { 1 })
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { (cast.view.preparingBytes ?: 0) > 0 }
        assertEquals(1024 * 1024L, cast.view.preparingTotalBytes)

        control.turn { cast.cancelPreparation() }
        awaitCondition { cast.view.preparingBytes == null && !cast.view.canCancelPreparation }
        Thread.sleep(300)
        assertEquals(0, scripted.setMediaCount())
        assertTrue(remainingCacheCopies().none { it.name.endsWith(".cache") }, remainingCacheCopies().toString())

        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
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
        assertEquals(0, cast.view.volume)

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 2) }
        awaitCondition { cast.view.title == "second.mp4" }
        awaitCondition(timeoutMillis = 5_000) { cast.view.positionMs == 77_000L }
    }

    /** B3: a selection build and a pick-time build must never hold two TV control sessions. */
    @Test
    fun concurrentSelectionBuildAndPickNeverOpenTwoControlSessions() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        val cast = createFeature(scripted, picker)

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val first = AtomicBoolean(true)
        cast.beforeChannelInstall = {
            if (first.compareAndSet(true, false)) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        }
        selectRoute(cast)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // The pick's activation reaches its own channel build while the first dial is held;
        // without single-flight it would dial a second session to the same TV.
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        Thread.sleep(300)
        release.countDown()

        awaitCondition { cast.view.title == "clip.mp4" }
        assertEquals(1, scripted.maxActiveConnections.get())
        assertEquals(1, scripted.connections.get())
    }

    /** B5: a failing cache.begin() after source.open() must still close the input. */
    @Test
    fun aCacheBeginFailureStillClosesThePickedInput() {
        val scripted = ScriptedCastServer()
        val closed = AtomicBoolean(false)
        val picker = FakePicker()
        picker.next =
            object : MediaSource {
                override val displayName: String = "clip.mp4"
                override val mimeType: String? = "video/mp4"
                override val totalBytes: Long = 4L

                override fun open(): MediaInput =
                    object : MediaInput {
                        override fun read(
                            buffer: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int = -1

                        override fun close() {
                            closed.set(true)
                        }
                    }
            }
        val cast = createFeature(scripted, picker, ThrowingCache())
        selectRoute(cast)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { notices.any { it.contains("无法准备所选媒体") } }
        assertTrue(closed.get(), "the picked input leaked when the cache refused the writer")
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
    fun acceptedReplacementDeletesThePreviousCopy() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        awaitCondition { remainingCacheCopies().count { it.name.endsWith(".cache") } == 1 }

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "second.mp4" }
        awaitCondition { remainingCacheCopies().count { it.name.endsWith(".cache") } == 1 }
    }

    @Test
    fun closeSettlesAndDeletesCopies() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        val cast = newFeature(scripted, picker)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }

        control.turn { cast.beginClose(SystemMonotonicClock.nowMillis() + 5_000) }
        awaitCondition(timeoutMillis = 8_000) { cast.closeResult() != null }
        assertTrue(cast.closeResult()?.closed == true)
        assertTrue(remainingCacheCopies().none { it.name.endsWith(".cache") }, remainingCacheCopies().toString())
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
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        assertEquals(1, scripted.connections.get())

        // Same selection, new IDC session, only the reported cast port changed.
        selectRoute(cast, idcSessionId = 2, projectionPort = 13521)
        awaitCondition { cast.view.title == null }
        awaitCondition { scripted.connections.get() == 2 }
        awaitCondition { remainingCacheCopies().none { it.name.endsWith(".cache") } }
        // The old channel was disconnected before the new dial completed.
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

    /** Replacing an active medium disconnects the old control channel before dialing anew. */
    @Test
    fun replacingActiveMediaDisconnectsTheOldChannelBeforeBuildingTheNewOne() {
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

    /** Natural completion stops polling AND retires the finished copy's cache. */
    @Test
    fun naturalCompletionAlsoDeletesTheFinishedCacheCopy() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        awaitCondition { remainingCacheCopies().count { it.name.endsWith(".cache") } == 1 }

        scripted.playbackState = "completed"
        awaitCondition { cast.view.playState == "completed" }
        awaitCondition { remainingCacheCopies().none { it.name.endsWith(".cache") } }
    }

    /** A cancel while the preparation still waits for the startup clear frees the slot. */
    @Test
    fun cancellingWhileWaitingForCacheReadyReleasesThePreparationSlot() {
        val scripted = ScriptedCastServer()
        val dir = Files.createTempDirectory("cast-feature-test").toFile()
        cacheDir = dir
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val picker = FakePicker()
        val cast = createFeature(scripted, picker, BlockingClearCache(FileCastCache(dir), entered, release))
        selectRoute(cast)
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.canCancelPreparation }
        control.turn { cast.cancelPreparation() }
        awaitCondition { !cast.view.canCancelPreparation && cast.view.preparingBytes == null }
        assertEquals(0, picker.calls)

        release.countDown()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
    }

    /**
     * A handler parked inside a blocking `cache.open` must not stall the control turn:
     * STOP returns at once, and once the open returns the sealed entry refuses the read
     * and the copy is deleted after the lease drains.
     */
    @Test
    fun stopDuringABlockedCacheOpenDoesNotBlockTheTurnAndRefusesTheRead() {
        val scripted = ScriptedCastServer()
        val dir = Files.createTempDirectory("cast-feature-test").toFile()
        cacheDir = dir
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val picker = FakePicker()
        picker.next = BytesMediaSource("clip.mp4", "video/mp4", "blocked-payload".toByteArray())
        val cast = createFeature(scripted, picker, BlockingOpenCache(FileCastCache(dir), entered, release))
        selectRoute(cast)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "clip.mp4" }
        val mediaUrl =
            Regex(""""content_url":"([^"]+)"""")
                .find(scripted.requests.single { it.target == "/setmedia" }.body)
                ?.groupValues
                ?.get(1)
                ?: error("no content_url recorded")
        val uri = java.net.URI(mediaUrl)

        val client = java.net.Socket()
        client.connect(java.net.InetSocketAddress(uri.host, uri.port))
        client.soTimeout = 5_000
        client.getOutputStream().write(
            "GET ${uri.path} HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
        )
        client.getOutputStream().flush()
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // STOP lands in a turn while cache.open is parked: it must return immediately.
        val stopThread =
            Thread({ control.turn { cast.cast(CastAction.STOP, 1) } }, "cast-stop-turn").apply {
                isDaemon = true
                start()
            }
        stopThread.join(2_000)
        assertFalse(stopThread.isAlive, "the control turn blocked on cache.open")

        release.countDown()
        val response =
            try {
                String(client.getInputStream().readBytes(), Charsets.ISO_8859_1)
            } finally {
                client.close()
            }
        // The sealed entry refused the read: no payload bytes reached the client.
        assertFalse(response.contains("blocked-payload"), response)
        awaitCondition {
            dir.listFiles().orEmpty().none { it.name.startsWith("cast-") && it.name.endsWith(".cache") }
        }
    }

    /**
     * Retired copies hold their capacity until their delete actually completes: with two
     * deletes parked, a third pick is refused; after release deletes settle and picking
     * works again.
     */
    @Test
    fun retiredCopiesHoldCapacityUntilTheirDeleteCompletes() {
        val scripted = ScriptedCastServer()
        val dir = Files.createTempDirectory("cast-feature-test").toFile()
        cacheDir = dir
        val deletesEntered = CountDownLatch(2)
        val releaseDeletes = CountDownLatch(1)
        val picker = FakePicker()
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        val cast =
            createFeature(scripted, picker, BlockingDeleteCache(FileCastCache(dir), deletesEntered, releaseDeletes))
        selectRoute(cast)

        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }
        control.turn { cast.cast(CastAction.STOP, 1) }

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "second.mp4" }
        control.turn { cast.cast(CastAction.STOP, 1) }
        assertTrue(deletesEntered.await(5, TimeUnit.SECONDS))

        picker.next = BytesMediaSource("third.mp4", "video/mp4", "third".toByteArray())
        val callsBefore = picker.calls
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        Thread.sleep(300)
        assertEquals(callsBefore, picker.calls)
        assertTrue(notices.any { it.contains("繁忙") }, notices.toString())

        releaseDeletes.countDown()
        awaitCondition {
            dir.listFiles().orEmpty().none { it.name.startsWith("cast-") && it.name.endsWith(".cache") }
        }
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "third.mp4" }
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

    /**
     * B1 regression: generation 1's media-server bind succeeds but its thread pauses
     * before the generation re-check; a reselection installs generation 2's listener
     * and media. When generation 1 resumes, its rejection must stop only its own
     * listener token — generation 2's listener, URL and registry stay intact.
     */
    @Test
    fun aLateEnsureMediaServerRejectionDoesNotKillTheNewGenerationListener() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        val cast = createFeature(scripted, picker)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val resumed = CountDownLatch(1)
        val isFirstStart = AtomicBoolean(true)
        cast.afterMediaServerStart = {
            if (isFirstStart.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "test never released the bind barrier" }
                resumed.countDown()
            }
        }
        selectRoute(cast)
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // Reselection while generation 1 is parked past its successful bind.
        selectRoute(cast, selectionId = 2, idcSessionId = 2)
        release.countDown()
        assertTrue(resumed.await(5, TimeUnit.SECONDS))

        picker.next = BytesMediaSource("gen2.mp4", "video/mp4", "gen2-payload".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 2) }
        awaitCondition { cast.view.title == "gen2.mp4" }
        val urlBefore = cast.view.mediaServerUrl
        assertTrue(urlBefore != null, "generation 2 media URL missing")
        Thread.sleep(300)
        // The late generation-1 rejection touched neither the URL nor the listener.
        assertEquals(urlBefore, cast.view.mediaServerUrl)

        val mediaUrl =
            Regex(""""content_url":"([^"]+)"""")
                .find(scripted.requests.last { it.target == "/setmedia" }.body)
                ?.groupValues
                ?.get(1)
                ?: error("no content_url recorded")
        val uri = java.net.URI(mediaUrl)
        val pulled =
            Socket().use { socket ->
                socket.connect(InetSocketAddress(uri.host, uri.port))
                socket.soTimeout = 5_000
                socket.getOutputStream().write(
                    "GET ${uri.path} HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n"
                        .toByteArray(Charsets.ISO_8859_1),
                )
                String(socket.getInputStream().readBytes(), Charsets.ISO_8859_1)
            }
        assertTrue(pulled.endsWith("gen2-payload"), pulled)
    }

    /**
     * B2 regression: generation 1's activation pauses just before the replacement
     * disconnect; a reselection installs generation 2's channel and media. When the
     * stale activation resumes, its disconnect turn must be a no-op for generation 2.
     */
    @Test
    fun aStaleActivationDoesNotDisconnectTheNewGenerationsChannel() {
        val scripted = ScriptedCastServer()
        val picker = FakePicker()
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
        val cast = newFeature(scripted, picker)
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "first.mp4" }

        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val isFirstAcquire = AtomicBoolean(true)
        cast.beforeReplacementDisconnect = {
            if (isFirstAcquire.compareAndSet(true, false)) {
                entered.countDown()
                check(release.await(10, TimeUnit.SECONDS)) { "test never released the activation barrier" }
            }
        }
        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))

        // Reselection installs generation 2's channel and media while gen 1 is parked.
        selectRoute(cast, selectionId = 2, idcSessionId = 2)
        picker.next = BytesMediaSource("third.mp4", "video/mp4", "third".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 2) }
        awaitCondition { cast.view.title == "third.mp4" }
        val playsBefore = scripted.requests.count { it.target == "/play" }

        release.countDown()
        Thread.sleep(500)
        // Generation 2's channel survived the stale activation exactly as installed.
        assertEquals(2, scripted.connections.get())
        awaitCondition { scripted.activeConnections.get() == 1 }
        assertEquals("third.mp4", cast.view.title)

        control.turn { cast.cast(CastAction.PLAY, 2) }
        awaitCondition { scripted.requests.count { it.target == "/play" } == playsBefore + 1 }
        assertEquals(2, scripted.connections.get())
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
            remoteDialHost = "127.0.0.1",
            isIpv6 = true,
        )
        awaitCondition { cast.view.mediaServerUrl != null }
        picker.next = BytesMediaSource("first.mp4", "video/mp4", "first".toByteArray())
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
            remoteDialHost = "127.0.0.1",
            isIpv6 = true,
        )
        awaitCondition { cast.view.title == null }
        awaitCondition { scripted.connections.get() == 2 }
        awaitCondition { remainingCacheCopies().none { it.name.endsWith(".cache") } }

        picker.next = BytesMediaSource("second.mp4", "video/mp4", "second".toByteArray())
        control.turn { cast.pickMedia(MediaKind.VIDEO, 1) }
        awaitCondition { cast.view.title == "second.mp4" }
    }
}
