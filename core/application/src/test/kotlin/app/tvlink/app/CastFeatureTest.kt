package app.tvlink.app

import app.tvlink.link.ConnectionPorts
import app.tvlink.link.EffectiveRoute
import app.tvlink.link.SystemMonotonicClock
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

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

    /** Builds a feature on a real IO scope, without selecting a route yet. */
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

    private fun selectRoute(
        cast: CastFeature,
        selectionId: Long = 1,
        idcSessionId: Long = 1,
        targetIp: String = "127.0.0.1",
        localHost: String = "127.0.0.1",
    ) {
        control.turn {
            cast.onSelectionState(
                selectionId = selectionId,
                idcSessionId = idcSessionId,
                connected = true,
                route =
                    EffectiveRoute(
                        selectionId = selectionId,
                        idcSessionId = idcSessionId,
                        targetIp = targetIp,
                        localHost = localHost,
                        remoteHost = "127.0.0.1",
                        isIpv6 = false,
                        projectionPort = 0,
                    ),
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
        cacheDir?.listFiles()?.filter { it.name.startsWith("cast-") } ?: emptyList()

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
}
