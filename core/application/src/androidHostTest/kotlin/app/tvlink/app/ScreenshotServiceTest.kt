package app.tvlink.app

import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcWriteResult
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Screenshot ownership: version gate, registered-before-written replies, burst gaps,
 * two-group bound, the 8 MiB budget keeping `displayedId` and `latestId`, saving by
 * displayed id, timeout, cancel, disconnect, and clean shutdown (依据 spec S11 与 inventory 3.7).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // 截屏服务的全量单测共用同一套内部替身与驱动夹具。
class ScreenshotServiceTest {
    private class FakeHandle : IdcFrameWriterHandle {
        val outcome = CompletableDeferred<IdcWriteResult>()
        override val result = outcome
        override val selectionId: Long = SELECTION_ID
        override val idcSessionId: Long = IDC_SESSION_ID
        var revoked = false
        var released = false

        override fun revoke() {
            revoked = true
        }

        override fun release() {
            released = true
        }

        fun completeWritten() {
            outcome.complete(IdcWriteResult.Written(0))
        }
    }

    private class FakeWriter {
        var autoOutcome: IdcWriteResult? = IdcWriteResult.Written(0)
        val packetIds = mutableListOf<Int>()
        val calls = mutableListOf<Pair<Long, Long>>()
        val bodies = mutableListOf<ByteArray>()
        val handles = mutableListOf<FakeHandle>()

        fun write(
            selectionId: Long,
            idcSessionId: Long,
            packetId: Int,
            body: ByteArray,
        ): IdcFrameAdmission {
            calls += selectionId to idcSessionId
            packetIds += packetId
            bodies += body.copyOf()
            val handle = FakeHandle()
            autoOutcome?.let { handle.outcome.complete(it) }
            handles += handle
            return IdcFrameAdmission.Accepted(handle)
        }

        fun wireIds(): List<Int> =
            bodies.map { body ->
                val text = String(body, Charsets.UTF_8)
                val match = Regex(""""cmdReqID":(\d+)""").find(text)
                val rawId: String? = match?.groupValues?.get(1)
                rawId?.toIntOrNull() ?: -1
            }
    }

    private class FakeImages : ScreenshotImages {
        var decodable: (ByteArray) -> Boolean = { it.isNotEmpty() }
        var saveGate: CompletableDeferred<Unit>? = null
        var gateBytes: ByteArray? = null
        val gate = CountDownLatch(1)
        val saved = CopyOnWriteArrayList<ByteArray>()

        override fun isDecodable(jpeg: ByteArray): Boolean {
            val gated = gateBytes
            if (gated != null && gated.contentEquals(jpeg)) {
                gate.await(5, TimeUnit.SECONDS)
            }
            return decodable(jpeg)
        }

        override suspend fun save(jpeg: ByteArray): ScreenshotSaveResult {
            saveGate?.await()
            saved += jpeg.copyOf()
            return ScreenshotSaveResult.Saved
        }
    }

    private class TestClock(
        private val scope: TestScope,
    ) : MonotonicClock {
        override fun nowMillis(): Long = scope.testScheduler.currentTime

        override suspend fun sleep(millis: Long) = delay(millis)
    }

    private class Fixture(
        scope: TestScope,
        imageBudgetBytes: Int = 8 * 1024 * 1024,
        realTime: Boolean = false,
    ) {
        val writer = FakeWriter()
        val images = FakeImages()
        val notices = mutableListOf<String>()
        private val subscriptions = mutableListOf<Pair<IdcInboundFilter, IdcInboundObserver>>()
        val observers: List<IdcInboundObserver>
            get() = subscriptions.map { it.second }
        val control = ControlLoop()

        private val realJob = SupervisorJob()

        // Real-time fixtures run the service on a real IO pool by design.
        @Suppress("InjectDispatcher")
        private val serviceScope: CoroutineScope =
            if (realTime) CoroutineScope(realJob + Dispatchers.IO) else scope.backgroundScope

        val clock: MonotonicClock = if (realTime) SystemMonotonicClock else TestClock(scope)
        val service =
            ScreenshotService(
                scope = serviceScope,
                clock = clock,
                control = control,
                observeInboundFiltered = { filter, observer ->
                    val entry = filter to observer
                    subscriptions += entry
                    AutoCloseable { subscriptions.remove(entry) }
                },
                writeFrame = writer::write,
                screenshotImages = images,
                notify = { notices += it },
                imageBudgetBytes = imageBudgetBytes,
            )

        fun connected(rcsVersion: Int? = SCREENSHOT_MIN_RCS_VERSION) {
            control.turn {
                service.onSelectionState(SELECTION_ID, IDC_SESSION_ID, connected = true, rcsVersion = rcsVersion)
            }
        }

        fun emitResponse(
            wireId: Int,
            jpeg: ByteArray,
            idcSessionId: Long = IDC_SESSION_ID,
        ) {
            val event =
                IdcInboundEvent.Command(
                    selectionId = SELECTION_ID,
                    idcSessionId = idcSessionId,
                    packetId = IdcConst.ID_CMD_SCREENSHOT_RESP,
                    body = IdcCodec.encodeScreenshotResponseBody(wireId, jpeg),
                )
            control.turn {
                subscriptions.toList().forEach { (filter, observer) ->
                    if (filter.matches(event)) observer.onEvent(event)
                }
            }
        }

        /** Runs one single-frame capture to completion with [jpeg] as the TV reply. */
        fun captureOne(
            scope: TestScope,
            jpeg: ByteArray,
        ) {
            val wireId = control.turn { writer.bodies.size + 1 }
            control.turn { service.capture(burst = false, selectionId = SELECTION_ID) }
            scope.runCurrent()
            emitResponse(wireId, jpeg)
            scope.runCurrent()
        }

        fun screenshotBytes(imageId: Long): ByteArray? = control.turn { service.screenshotBytes(imageId) }

        fun view(): ScreenshotView = control.turn { service.view }

        fun shutdown() {
            realJob.cancel()
        }
    }

    private fun awaitRealCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met within 5s" }
            Thread.sleep(10)
        }
    }

    private fun awaitRealBytes(
        fixture: Fixture,
        imageId: Long,
    ): ByteArray {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            fixture.screenshotBytes(imageId)?.let { return it }
            check(System.nanoTime() < deadline) { "image $imageId was not retained within 5s" }
            Thread.sleep(10)
        }
    }

    @Test
    fun belowGateVersionRejectsWithoutWriting() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(rcsVersion = SCREENSHOT_MIN_RCS_VERSION - 1)

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()

            assertEquals(CaptureAvailability.UNSUPPORTED, fixture.service.view.availability)
            assertEquals(listOf("电视版本不支持截屏"), fixture.notices)
            assertTrue(fixture.writer.bodies.isEmpty())
        }

    @Test
    fun unknownVersionNotifiesAndStillAttempts() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(rcsVersion = null)

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()

            assertEquals(CaptureAvailability.UNKNOWN, fixture.service.view.availability)
            assertEquals(listOf("能力未知，可尝试"), fixture.notices)
            assertEquals(1, fixture.writer.bodies.size)
        }

    @Test
    fun staleSelectionIsRejectedBeforeWriting() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID + 1) }
            runCurrent()

            assertEquals(listOf("设备已切换，请重新截取"), fixture.notices)
            assertTrue(fixture.writer.bodies.isEmpty())
        }

    @Test
    fun replyBeforeWrittenCountsOnceAndWriteFailureAfterReplyDoesNotUndoIt() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)

            fixture.emitResponse(wireId = 1, jpeg = byteArrayOf(7))
            runCurrent()
            assertEquals(1, fixture.service.view.received)
            assertNotNull(fixture.service.view.latestId)

            // A duplicate reply for the same frame must not count twice.
            fixture.emitResponse(wireId = 1, jpeg = byteArrayOf(8))
            runCurrent()
            assertEquals(1, fixture.service.view.received)

            fixture.writer.handles.single().outcome.complete(
                IdcWriteResult.NotWritten("QueueFull"),
            )
            runCurrent()
            assertEquals(1, fixture.service.view.received)
            assertEquals(false, fixture.service.view.running)
        }

    @Test
    fun failedWriteCleansThePendingFrameAndLateReplyIsDiscarded() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = IdcWriteResult.NotWritten("QueueFull")
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(false, fixture.service.view.running)
            assertEquals(0, fixture.service.view.received)

            fixture.emitResponse(wireId = 1, jpeg = byteArrayOf(7))
            runCurrent()
            assertEquals(0, fixture.service.view.received)
            assertNull(fixture.service.view.latestId)
        }

    @Test
    fun burstSendsFiveFramesWith300msGapsAfterEachWrite() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = true, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(5, fixture.service.view.planned)

            // Verify all 5 frames: the 300ms gap starts only after each write completes.
            for (frame in 1..5) {
                assertEquals(frame, fixture.writer.bodies.size)
                advanceTimeBy(500)
                runCurrent()
                assertEquals(frame, fixture.writer.bodies.size)

                fixture.writer.handles[frame - 1].completeWritten()
                runCurrent()
                fixture.emitResponse(wireId = frame, jpeg = byteArrayOf(frame.toByte()))
                runCurrent()

                if (frame < 5) {
                    advanceTimeBy(299)
                    runCurrent()
                    assertEquals(frame, fixture.writer.bodies.size)
                    advanceTimeBy(1)
                    runCurrent()
                }
            }
            assertEquals(listOf(1, 2, 3, 4, 5), fixture.writer.wireIds())
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(5, fixture.writer.bodies.size)
            assertEquals(5, fixture.service.view.received)
            assertEquals(false, fixture.service.view.running)
        }

    @Test
    fun activeGroupsTrackTwoConcurrentGroupsAndRejectThirdAsBusy() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(1, fixture.service.view.activeGroups)

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(2, fixture.service.view.activeGroups)

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(2, fixture.service.view.activeGroups)
            assertEquals(listOf(1, 2), fixture.writer.wireIds())
            assertTrue(fixture.notices.single().isNotBlank())

            fixture.writer.handles.forEach { it.completeWritten() }
            runCurrent()
            fixture.emitResponse(wireId = 1, jpeg = byteArrayOf(1))
            fixture.emitResponse(wireId = 2, jpeg = byteArrayOf(2))
            runCurrent()
            assertEquals(0, fixture.service.view.activeGroups)
        }

    @Test
    fun timeoutFinishesTheGroupWithItsReason() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()

            assertEquals(false, fixture.service.view.running)
            assertEquals(0, fixture.service.view.received)
            assertEquals("等待超时", fixture.service.view.endReason)
        }

    @Test
    fun cancellingStopsTheBurstAndReportsTheReason() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = true, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)

            fixture.control.turn { fixture.service.cancelCapture() }
            runCurrent()
            advanceTimeBy(2_000)
            runCurrent()

            assertEquals(1, fixture.writer.bodies.size)
            assertEquals(false, fixture.service.view.running)
            assertEquals("已取消", fixture.service.view.endReason)
        }

    @Test
    fun cancelWhileWriteOutcomePendingRevokesInstalledHandle() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = true, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)

            fixture.control.turn { fixture.service.cancelCapture() }
            runCurrent()

            assertTrue(
                fixture.writer.handles
                    .single()
                    .revoked,
            )
            assertEquals(false, fixture.service.view.running)
            assertEquals("已取消", fixture.service.view.endReason)

            fixture.writer.handles
                .single()
                .completeWritten()
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)
        }

    @Test
    fun undecodableReplyIsNotReceived() =
        runTest {
            val fixture = Fixture(this)
            fixture.images.decodable = { false }
            fixture.connected()

            fixture.captureOne(this, byteArrayOf(1))
            advanceTimeBy(100)
            runCurrent()

            assertEquals(0, fixture.service.view.received)
            assertNull(fixture.service.view.latestId)
        }

    @Test
    fun saveWritesTheDisplayedImageNotTheLatest() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            fixture.captureOne(this, byteArrayOf(2))
            val secondId = assertNotNull(fixture.service.view.latestId)
            assertTrue(secondId != firstId)
            assertEquals(firstId, fixture.service.view.displayedId)

            fixture.control.turn { fixture.service.save(firstId) }
            runCurrent()

            assertEquals(1, fixture.images.saved.size)
            val savedBytes = fixture.images.saved.single()
            assertTrue(savedBytes.contentEquals(byteArrayOf(1)))
            assertEquals(firstId, fixture.service.view.savedId)
            assertTrue(fixture.notices.isEmpty())
        }

    @Test
    fun savingAnUnknownImageIdNeverFallsBackToLatest() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))

            fixture.control.turn { fixture.service.save(999L) }
            runCurrent()

            assertEquals(listOf("截图已失效，无法保存"), fixture.notices)
            assertTrue(fixture.images.saved.isEmpty())
        }

    @Test
    fun lateSaveDoesNotMarkThePreviewAsSaved() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val id = assertNotNull(fixture.service.view.latestId)
            val gate = CompletableDeferred<Unit>()
            fixture.images.saveGate = gate
            fixture.control.turn { fixture.service.save(id) }
            advanceTimeBy(5_000)
            runCurrent()
            assertEquals("截图保存结果未确认", fixture.service.view.saveError)

            gate.complete(Unit)
            runCurrent()
            assertNull(fixture.service.view.savedId)
            assertEquals(false, fixture.service.view.saving)
            assertEquals("截图保存结果未确认", fixture.service.view.saveError)

            fixture.control.turn { fixture.service.save(id) }
            runCurrent()
            assertEquals(id, fixture.service.view.savedId)
            assertNull(fixture.service.view.saveError)
        }

    @Test
    fun concurrentSaveIsRejectedAsBusy() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)

            val saveGate = CompletableDeferred<Unit>()
            fixture.images.saveGate = saveGate
            fixture.control.turn { fixture.service.save(imageId) }
            runCurrent()

            fixture.control.turn { fixture.service.save(imageId) }
            runCurrent()
            assertEquals(listOf("上一保存仍在结束"), fixture.notices)
            assertTrue(fixture.service.view.saving)
            assertNull(fixture.service.view.savedId)

            saveGate.complete(Unit)
            runCurrent()
            assertEquals(false, fixture.service.view.saving)
            assertEquals(imageId, fixture.service.view.savedId)
            assertEquals(1, fixture.images.saved.size)
            assertEquals(listOf("上一保存仍在结束"), fixture.notices)
        }

    @Test
    fun budgetEvictsTheOldestUnpinnedFrameAndRejectsOversizedOnes() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1, 1, 1, 1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            fixture.captureOne(this, byteArrayOf(2, 2, 2, 2))
            val secondId = assertNotNull(fixture.service.view.latestId)

            // Advancing display to secondId unpins firstId so a third 4-byte frame evicts it.
            fixture.control.turn { fixture.service.displayScreenshot(secondId) }
            fixture.captureOne(this, byteArrayOf(3, 3, 3, 3))
            assertNull(fixture.screenshotBytes(firstId))
            assertTrue(assertNotNull(fixture.screenshotBytes(secondId)).contentEquals(byteArrayOf(2, 2, 2, 2)))
            val thirdId = assertNotNull(fixture.service.view.latestId)
            assertTrue(assertNotNull(fixture.screenshotBytes(thirdId)).contentEquals(byteArrayOf(3, 3, 3, 3)))

            // A single frame larger than the whole budget is unavailable, not retained.
            val oversized = Fixture(this, imageBudgetBytes = 8)
            oversized.connected()
            oversized.captureOne(this, ByteArray(9))
            assertEquals(0, oversized.service.view.received)
            assertNull(oversized.service.view.latestId)
            assertEquals(listOf("图片资源暂不可用，请稍后重试"), oversized.notices)
        }

    @Test
    fun displayedAndLatestFramesSurviveEvictionAndStaySaveable() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1, 1, 1, 1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            fixture.captureOne(this, byteArrayOf(2, 2, 2, 2))
            val secondId = assertNotNull(fixture.service.view.latestId)

            // Both displayedId (firstId) and latestId (secondId) are protected from eviction,
            // so a third 4-byte frame cannot evict either and reports budget exhaustion.
            assertEquals(firstId, fixture.service.view.displayedId)
            assertEquals(secondId, fixture.service.view.latestId)
            fixture.captureOne(this, byteArrayOf(3, 3, 3, 3))
            assertEquals(listOf("图片资源暂不可用，请稍后重试"), fixture.notices)
            assertTrue(assertNotNull(fixture.screenshotBytes(firstId)).contentEquals(byteArrayOf(1, 1, 1, 1)))
            assertTrue(assertNotNull(fixture.screenshotBytes(secondId)).contentEquals(byteArrayOf(2, 2, 2, 2)))

            fixture.control.turn { fixture.service.save(firstId) }
            runCurrent()
            val savedBytes = fixture.images.saved.single()
            assertTrue(savedBytes.contentEquals(byteArrayOf(1, 1, 1, 1)))

            // Switching display to secondId allows firstId to be evicted on the next capture.
            fixture.control.turn { fixture.service.displayScreenshot(secondId) }
            assertEquals(secondId, fixture.service.view.displayedId)
            fixture.captureOne(this, byteArrayOf(4, 4, 4, 4))
            assertNull(fixture.screenshotBytes(firstId))
            assertTrue(assertNotNull(fixture.screenshotBytes(secondId)).contentEquals(byteArrayOf(2, 2, 2, 2)))
            val fourthId = assertNotNull(fixture.service.view.latestId)
            assertTrue(assertNotNull(fixture.screenshotBytes(fourthId)).contentEquals(byteArrayOf(4, 4, 4, 4)))
        }

    @Test
    fun cleanCloseStopsCaptureAndClearsState() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val firstId = assertNotNull(fixture.service.view.latestId)

            fixture.writer.autoOutcome = null
            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            val pendingHandle = fixture.writer.handles.last()

            fixture.control.turn { fixture.service.close() }
            runCurrent()

            assertTrue(fixture.observers.isEmpty())
            assertTrue(pendingHandle.revoked)
            assertEquals(false, fixture.service.view.running)
            assertEquals("截取已停止", fixture.service.view.endReason)
            assertNull(fixture.service.view.latestId)
            assertNull(fixture.service.view.displayedId)
            assertNull(fixture.screenshotBytes(firstId))

            val bodiesBefore = fixture.writer.bodies.size
            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(bodiesBefore, fixture.writer.bodies.size)
        }

    @Test
    fun secondGroupReplyArrivesWhileFirstGroupStillDecoding() =
        runTest {
            val fixture = Fixture(this, realTime = true)
            try {
                val firstBytes = byteArrayOf(9, 9, 9, 9)
                val secondBytes = byteArrayOf(2, 2, 2, 2)
                fixture.images.gateBytes = firstBytes
                fixture.connected()

                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 1 } }
                fixture.emitResponse(wireId = 1, jpeg = firstBytes)

                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 2 } }
                fixture.emitResponse(wireId = 2, jpeg = secondBytes)

                // The second group's reply must be found even though the first group
                // (still decoding) is listed first.
                awaitRealCondition { fixture.view().received == 1 }
                val secondId = assertNotNull(fixture.view().latestId)
                assertTrue(assertNotNull(fixture.screenshotBytes(secondId)).contentEquals(secondBytes))

                fixture.images.gate.countDown()
                // The early-arriving frame is retained second (image id 2) once its decode
                // settles, but latest stays with the later-arriving second frame.
                val firstRetained = awaitRealBytes(fixture, 2L)
                assertTrue(firstRetained.contentEquals(firstBytes))
                assertEquals(secondId, fixture.view().latestId)
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
        }

    @Test
    fun budgetEvictionPreservesDisplayedAndLatestAcrossOutOfOrderDecodes() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 20, realTime = true)
            try {
                val gatedBytes = ByteArray(8) { 9 }
                fixture.images.gateBytes = gatedBytes
                fixture.connected()

                fun captureAndRetain(
                    expectedBodies: Int,
                    wireId: Int,
                    jpeg: ByteArray,
                    expectedLatestId: Long,
                ) {
                    fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                    awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == expectedBodies } }
                    fixture.emitResponse(wireId = wireId, jpeg = jpeg)
                    awaitRealCondition { fixture.view().latestId == expectedLatestId }
                }

                captureAndRetain(1, 1, byteArrayOf(1, 1, 1, 1), 1L)
                captureAndRetain(2, 2, byteArrayOf(2, 2, 2, 2), 2L)
                captureAndRetain(3, 3, byteArrayOf(3, 3, 3, 3), 3L)

                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 4 } }
                fixture.emitResponse(wireId = 4, jpeg = gatedBytes)

                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 5 } }
                fixture.emitResponse(wireId = 5, jpeg = byteArrayOf(5, 5, 5, 5))
                awaitRealCondition { fixture.view().received == 1 }

                fixture.images.gate.countDown()
                // The gated 8-byte frame (wire 4, arrival 4) is retained last as image id 5
                // by evicting the oldest unprotected frame (id 2), keeping displayedId (1) and
                // latestId (4) intact without rewinding arrival order.
                val gatedRetained = awaitRealBytes(fixture, 5L)
                assertTrue(gatedRetained.contentEquals(gatedBytes))
                assertEquals(4L, fixture.view().latestId)
                assertEquals(1L, fixture.view().displayedId)

                assertNull(fixture.screenshotBytes(2L))
                assertTrue(assertNotNull(fixture.screenshotBytes(1L)).contentEquals(byteArrayOf(1, 1, 1, 1)))
                assertTrue(assertNotNull(fixture.screenshotBytes(3L)).contentEquals(byteArrayOf(3, 3, 3, 3)))
                assertTrue(assertNotNull(fixture.screenshotBytes(4L)).contentEquals(byteArrayOf(5, 5, 5, 5)))
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
        }

    @Test
    fun decodeCancelledBeforeRunningDoesNotRetainImage() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8)
            fixture.connected()

            fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)
            fixture.emitResponse(wireId = 1, jpeg = ByteArray(8) { 7 })

            fixture.control.turn { fixture.service.cancelCapture() }
            advanceTimeBy(10)
            runCurrent()

            val noticesBefore = fixture.notices.size
            fixture.captureOne(this, byteArrayOf(1))
            assertEquals(1, fixture.service.view.received)
            assertNotNull(fixture.service.view.latestId)
            assertEquals(noticesBefore, fixture.notices.size)
        }

    @Test
    fun lateDecodingEarlyArrivalDoesNotRewindLatestOrDisplayed() =
        runTest {
            val fixture = Fixture(this, realTime = true)
            try {
                val firstBytes = byteArrayOf(9, 9, 9, 9)
                val secondBytes = byteArrayOf(2, 2, 2, 2)
                fixture.images.gateBytes = firstBytes
                fixture.connected()

                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 1 } }
                fixture.emitResponse(wireId = 1, jpeg = firstBytes)

                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 2 } }
                fixture.emitResponse(wireId = 2, jpeg = secondBytes)

                awaitRealCondition { fixture.view().latestId != null }
                val secondId = assertNotNull(fixture.view().latestId)
                assertEquals(secondId, fixture.view().displayedId)

                fixture.images.gate.countDown()
                // The early frame (retained as image id 2) is still stored and saveable,
                // but it must not become latest or displayed again.
                val firstRetained = awaitRealBytes(fixture, 2L)
                assertTrue(firstRetained.contentEquals(firstBytes))
                assertEquals(secondId, fixture.view().latestId)
                assertEquals(secondId, fixture.view().displayedId)

                fixture.control.turn { fixture.service.save(2L) }
                awaitRealCondition { fixture.images.saved.size == 1 }
                assertTrue(
                    fixture.images.saved
                        .single()
                        .contentEquals(firstBytes),
                )
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
        }

    @Test
    fun selectionChangeRetainsReceivedImagesForOfflineSave() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)
            assertEquals(imageId, fixture.service.view.displayedId)

            fixture.control.turn {
                fixture.service.onSelectionState(
                    SELECTION_ID + 1,
                    IDC_SESSION_ID,
                    connected = false,
                    rcsVersion = null,
                )
            }

            // Q1: the received cache survives the switch; only in-flight groups cancel.
            assertEquals(imageId, fixture.service.view.latestId)
            assertEquals(imageId, fixture.service.view.displayedId)
            assertTrue(assertNotNull(fixture.screenshotBytes(imageId)).contentEquals(byteArrayOf(1)))

            fixture.control.turn { fixture.service.save(imageId) }
            runCurrent()
            assertEquals(1, fixture.images.saved.size)
            assertTrue(
                fixture.images.saved
                    .single()
                    .contentEquals(byteArrayOf(1)),
            )
            assertEquals(imageId, fixture.service.view.savedId)
            assertTrue(fixture.notices.isEmpty())
        }

    @Test
    fun disconnectCancelsActiveCaptureAndRetainsReceivedImages() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)

            fixture.writer.autoOutcome = null
            fixture.control.turn { fixture.service.capture(burst = true, selectionId = SELECTION_ID) }
            runCurrent()
            val pendingHandle = fixture.writer.handles.last()
            assertEquals(true, fixture.service.view.running)

            fixture.control.turn {
                fixture.service.onSelectionState(
                    SELECTION_ID,
                    IDC_SESSION_ID,
                    connected = false,
                    rcsVersion = null,
                )
            }
            runCurrent()

            assertTrue(pendingHandle.revoked)
            assertEquals(false, fixture.service.view.running)
            assertEquals("电视连接已断开", fixture.service.view.endReason)
            assertEquals(CaptureAvailability.NO_CONNECTION, fixture.service.view.availability)
            assertEquals(imageId, fixture.service.view.displayedId)
            assertTrue(assertNotNull(fixture.screenshotBytes(imageId)).contentEquals(byteArrayOf(1)))
        }

    @Test
    fun presentedFrameStaysSaveableWhileNextDecodeIsBlocked() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8, realTime = true)
            try {
                fixture.connected()
                val firstBytes = byteArrayOf(1, 1, 1, 1)
                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 1 } }
                fixture.emitResponse(wireId = 1, jpeg = firstBytes)
                awaitRealCondition { fixture.view().latestId == 1L }
                val firstId = assertNotNull(fixture.view().latestId)
                assertEquals(firstId, fixture.view().displayedId)

                // The next frame's decode blocks while firstId remains displayed.
                val gatedBytes = byteArrayOf(2, 2, 2, 2)
                fixture.images.gateBytes = gatedBytes
                fixture.control.turn { fixture.service.capture(burst = false, selectionId = SELECTION_ID) }
                awaitRealCondition { fixture.control.turn { fixture.writer.bodies.size == 2 } }
                fixture.emitResponse(wireId = 2, jpeg = gatedBytes)

                // The frame still on screen saves its exact bytes mid-decode.
                fixture.control.turn { fixture.service.save(firstId) }
                awaitRealCondition { fixture.images.saved.size == 1 }
                assertTrue(
                    fixture.images.saved
                        .single()
                        .contentEquals(firstBytes),
                )

                fixture.images.gate.countDown()
                awaitRealCondition { fixture.view().latestId == 2L }
                assertEquals(firstId, fixture.view().displayedId)

                fixture.control.turn { fixture.service.displayScreenshot(2L) }
                assertEquals(2L, fixture.view().displayedId)
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
        }

    private companion object {
        const val SELECTION_ID = 1L
        const val IDC_SESSION_ID = 10L
    }
}
