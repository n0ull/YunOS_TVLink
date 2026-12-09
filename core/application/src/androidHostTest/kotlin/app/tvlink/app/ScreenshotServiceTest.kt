package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundObserver
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Screenshot ownership: version gate, registered-before-written replies, burst gaps,
 * two-group bound, the 8 MiB budget with pinned-frame protection, read leases, saving
 * by pinned id, and the close balance (依据 spec S11 与 inventory 3.7).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // 截屏服务的全量单测共用同一套内部替身与驱动夹具。
class ScreenshotServiceTest {
    private class FakeHandle : IdcFrameWriterHandle {
        val outcome = CompletableDeferred<IdcTransport.WriteResult>()
        override val result = outcome
        override val selectionId: Long = 1L
        override val idcSessionId: Long = 10L
        var revoked = false
        var released = false

        override fun revoke() {
            revoked = true
        }

        override fun release() {
            released = true
        }

        fun completeWritten() {
            outcome.complete(IdcTransport.WriteResult.Written(0))
        }
    }

    private class FakeWriter {
        var autoOutcome: IdcTransport.WriteResult? = IdcTransport.WriteResult.Written(0)
        val packetIds = mutableListOf<Int>()
        val calls = mutableListOf<Pair<Long, Long>>()
        val bodies = mutableListOf<ByteArray>()
        val handles = mutableListOf<FakeHandle>()

        /** When set, write() blocks after recording the frame until the gate opens. */
        var writeGate: CountDownLatch? = null
        val writeEntered = CountDownLatch(1)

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
            writeEntered.countDown()
            writeGate?.await(5, TimeUnit.SECONDS)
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
        val gate = java.util.concurrent.CountDownLatch(1)
        val saved = mutableListOf<ByteArray>()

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

    /** Turn double that fails loudly on nesting, like the production ControlLoop. */
    private class StrictControlAccess : ControlAccess {
        private val active = ThreadLocal<Boolean>()

        override fun <T> turn(block: () -> T): T {
            check(active.get() != true) { "Control turns cannot nest" }
            active.set(true)
            return try {
                block()
            } finally {
                active.set(false)
            }
        }
    }

    private class Fixture(
        scope: TestScope,
        imageBudgetBytes: Int = 8 * 1024 * 1024,
        realTime: Boolean = false,
        strictTurns: Boolean = false,
    ) {
        val writer = FakeWriter()
        val images = FakeImages()
        val notices = mutableListOf<String>()
        val observers = mutableListOf<IdcInboundObserver>()

        private val immediateControl =
            object : ControlAccess {
                override fun <T> turn(block: () -> T): T = block()
            }

        val control: ControlAccess = if (strictTurns) StrictControlAccess() else immediateControl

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
                requireTurn = {},
                observeInboundFiltered = { _, observer ->
                    observers += observer
                    AutoCloseable { observers.remove(observer) }
                },
                writeFrame = writer::write,
                screenshotImages = images,
                notify = { notices += it },
                imageBudgetBytes = imageBudgetBytes,
            )

        fun connected(version: Int? = SCREENSHOT_MIN_RCS_VERSION) {
            service.onSelectionState(SELECTION_ID, IDC_SESSION_ID, connected = true, version = version)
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
            observers.toList().forEach { it.onEvent(event) }
        }

        /** Runs one single-frame capture to completion with [jpeg] as the TV reply. */
        fun captureOne(
            scope: TestScope,
            jpeg: ByteArray,
        ) {
            val wireId = (writer.bodies.size + 1)
            service.capture(burst = false, selectionId = SELECTION_ID)
            scope.runCurrent()
            emitResponse(wireId, jpeg)
            scope.runCurrent()
        }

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

    /** Polls acquire until a reader slot frees (releases settle on a fresh turn). */
    private fun awaitRealLease(
        fixture: Fixture,
        imageId: Long,
    ): ScreenshotImageLease {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            fixture.service.acquire(imageId)?.let { return it }
            check(System.nanoTime() < deadline) { "lease for image $imageId was not granted within 5s" }
            Thread.sleep(10)
        }
    }

    @Test
    fun belowGateVersionRejectsWithoutWriting() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(version = SCREENSHOT_MIN_RCS_VERSION - 1)

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()

            assertEquals(CaptureAvailability.UNSUPPORTED, fixture.service.view.availability)
            assertEquals(listOf("电视版本不支持截屏"), fixture.notices)
            assertTrue(fixture.writer.bodies.isEmpty())
        }

    @Test
    fun unknownVersionNotifiesAndStillAttempts() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(version = null)

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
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

            fixture.service.capture(burst = false, selectionId = SELECTION_ID + 1)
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

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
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
                IdcTransport.WriteResult.NotWritten("QueueFull"),
            )
            runCurrent()
            assertEquals(1, fixture.service.view.received)
            assertEquals(false, fixture.service.view.running)
        }

    @Test
    fun failedWriteCleansThePendingFrameAndLateReplyIsDiscarded() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = IdcTransport.WriteResult.NotWritten("QueueFull")
            fixture.connected()

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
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
            fixture.connected()

            fixture.service.capture(burst = true, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)
            fixture.emitResponse(wireId = 1, jpeg = byteArrayOf(1))
            runCurrent()

            advanceTimeBy(299)
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, fixture.writer.bodies.size)
            assertEquals(listOf(1, 2), fixture.writer.wireIds())
            assertEquals(5, fixture.service.view.planned)
        }

    @Test
    fun thirdConcurrentGroupIsRejectedAsBusy() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()

            assertEquals(listOf("截取正忙，请稍后重试"), fixture.notices)
            assertEquals(listOf(1, 2), fixture.writer.wireIds())

            fixture.writer.handles.forEach { it.completeWritten() }
            runCurrent()
            fixture.emitResponse(wireId = 1, jpeg = byteArrayOf(1))
            fixture.emitResponse(wireId = 2, jpeg = byteArrayOf(2))
            runCurrent()
        }

    @Test
    fun timeoutFinishesTheGroupWithItsReason() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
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

            fixture.service.capture(burst = true, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)

            fixture.service.cancelCapture()
            runCurrent()
            advanceTimeBy(2_000)
            runCurrent()

            assertEquals(1, fixture.writer.bodies.size)
            assertEquals(false, fixture.service.view.running)
            assertEquals("已取消", fixture.service.view.endReason)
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
    fun saveWritesThePinnedImageNotTheLatest() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            fixture.captureOne(this, byteArrayOf(2))
            val secondId = assertNotNull(fixture.service.view.latestId)
            assertTrue(secondId != firstId)

            fixture.service.save(firstId)
            runCurrent()

            assertEquals(1, fixture.images.saved.size)
            val savedBytes = fixture.images.saved.single()
            assertTrue(savedBytes.contentEquals(byteArrayOf(1)))
            assertEquals(listOf("截图已保存"), fixture.notices)
        }

    @Test
    fun savingAnUnknownImageIdNeverFallsBackToLatest() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))

            fixture.service.save(999L)
            runCurrent()

            assertEquals(listOf("截图已失效，无法保存"), fixture.notices)
            assertTrue(fixture.images.saved.isEmpty())
        }

    @Test
    fun readLeasesAreBoundedToTwoAndReleaseRestoresCapacity() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)

            val first = assertNotNull(fixture.service.acquire(imageId))
            val second = assertNotNull(fixture.service.acquire(imageId))
            assertNull(fixture.service.acquire(imageId))

            first.close()
            runCurrent()
            val third = assertNotNull(fixture.service.acquire(imageId))
            second.close()
            third.close()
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

            // Retaining a third 4-byte frame must evict the oldest unpinned one.
            fixture.captureOne(this, byteArrayOf(3, 3, 3, 3))
            assertNull(fixture.service.acquire(firstId))
            assertNotNull(fixture.service.acquire(secondId)).close()
            assertNotNull(fixture.service.view.latestId).let { fixture.service.acquire(it)?.close() }

            // A single frame larger than the whole budget is unavailable, not retained.
            val oversized = Fixture(this, imageBudgetBytes = 8)
            oversized.connected()
            oversized.captureOne(this, ByteArray(9))
            assertEquals(0, oversized.service.view.received)
            assertNull(oversized.service.view.latestId)
        }

    @Test
    fun pinnedPreviewSurvivesEvictionWhileItsLeaseIsHeld() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1, 1, 1, 1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            val lease = assertNotNull(fixture.service.acquire(firstId))

            fixture.captureOne(this, byteArrayOf(2, 2, 2, 2))
            // The pinned first frame is still displayed and latest is still protected, so a
            // third capture cannot start over budget instead of evicting the pin.
            assertEquals(firstId, fixture.service.view.displayedId)
            fixture.captureOne(this, byteArrayOf(3, 3, 3, 3))
            assertEquals(listOf("图片资源暂不可用，请稍后重试"), fixture.notices)
            assertEquals(2, fixture.writer.bodies.size)

            fixture.service.save(firstId)
            runCurrent()
            val savedBytes = fixture.images.saved.single()
            assertTrue(savedBytes.contentEquals(byteArrayOf(1, 1, 1, 1)))
            lease.close()
        }

    @Test
    fun closeReportsUnsettledWorkPastTheDeadlineAndHeldLeases() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)
            val lease = assertNotNull(fixture.service.acquire(imageId))

            fixture.service.beginClose(deadlineMillis = fixture.clock.nowMillis() + 5_000)
            assertNull(fixture.service.closeResult())

            advanceTimeBy(5_000)
            runCurrent()
            val report = assertNotNull(fixture.service.closeResult())
            assertEquals(false, report.closed)
            assertEquals("Screenshot", report.failedOwner)
            assertTrue(report.unsettled >= 1)

            lease.close()
            runCurrent()
            // The deadline verdict is frozen: releasing the lease afterwards must not
            // rewrite the report that was due at the deadline.
            assertEquals(report, fixture.service.closeResult())
        }

    @Test
    fun cleanCloseReportsClosed() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.service.beginClose(deadlineMillis = fixture.clock.nowMillis() + 5_000)

            assertEquals(CloseReport(closed = true), fixture.service.closeResult())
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

                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 1 }
                fixture.emitResponse(wireId = 1, jpeg = firstBytes)

                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 2 }
                fixture.emitResponse(wireId = 2, jpeg = secondBytes)

                // The second group's reply must be found even though the first group
                // (still decoding) is listed first.
                awaitRealCondition { fixture.service.view.received == 1 }
                val secondId = assertNotNull(fixture.service.view.latestId)
                val secondLease = assertNotNull(fixture.service.acquire(secondId))
                assertTrue(secondLease.jpeg.contentEquals(secondBytes))
                secondLease.close()

                fixture.images.gate.countDown()
                // The early-arriving frame is retained second (image id 2) once its decode
                // settles, but latest stays with the later-arriving second frame.
                val firstLease = awaitRealLease(fixture, 2L)
                assertTrue(firstLease.jpeg.contentEquals(firstBytes))
                assertEquals(secondId, fixture.service.view.latestId)
                firstLease.close()
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
        }

    @Test
    fun globalReaderCapSpansImagesAndSave() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            fixture.captureOne(this, byteArrayOf(2))
            val secondId = assertNotNull(fixture.service.view.latestId)

            val firstLease = assertNotNull(fixture.service.acquire(firstId))
            val secondLease = assertNotNull(fixture.service.acquire(secondId))
            // A third reader is refused globally, across different images.
            assertNull(fixture.service.acquire(firstId))
            fixture.service.save(firstId)
            runCurrent()
            assertEquals(listOf("图片正在使用，请稍后重试"), fixture.notices)
            assertTrue(fixture.images.saved.isEmpty())

            firstLease.close()
            runCurrent()
            // Preview (second) plus save may run together, but no further reader.
            fixture.images.saveGate = CompletableDeferred()
            fixture.service.save(secondId)
            runCurrent()
            assertNull(fixture.service.acquire(firstId))

            val gate = fixture.images.saveGate
            assertNotNull(gate).complete(Unit)
            runCurrent()
            val again = assertNotNull(fixture.service.acquire(firstId))
            again.close()
            secondLease.close()
        }

    @Test
    fun budgetEvictionCountsInFlightRawBytes() =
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
                    fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                    awaitRealCondition { fixture.writer.bodies.size == expectedBodies }
                    fixture.emitResponse(wireId = wireId, jpeg = jpeg)
                    awaitRealCondition { fixture.service.view.latestId == expectedLatestId }
                }

                captureAndRetain(1, 1, byteArrayOf(1, 1, 1, 1), 1L)
                val pinnedLease = assertNotNull(fixture.service.acquire(1L))
                captureAndRetain(2, 2, byteArrayOf(2, 2, 2, 2), 2L)
                captureAndRetain(3, 3, byteArrayOf(3, 3, 3, 3), 3L)

                // The gated frame holds 8 raw bytes in flight; the next frame can only
                // be retained if eviction also accounts for those raw bytes.
                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 4 }
                fixture.emitResponse(wireId = 4, jpeg = gatedBytes)

                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 5 }
                fixture.emitResponse(wireId = 5, jpeg = byteArrayOf(5, 5, 5, 5))
                awaitRealCondition { fixture.service.view.received == 1 }

                fixture.images.gate.countDown()
                // The gated frame (wire 4, arrival 4) is retained last as image id 5, but
                // latest stays with wire 5 (image id 4, arrival 5): settlement order must
                // not rewind arrival order.
                val gatedLease = awaitRealLease(fixture, 5L)
                assertTrue(gatedLease.jpeg.contentEquals(gatedBytes))
                assertEquals(4L, fixture.service.view.latestId)
                gatedLease.close()

                assertNull(fixture.service.acquire(2L))
                val thirdLease = awaitRealLease(fixture, 3L)
                assertTrue(thirdLease.jpeg.contentEquals(byteArrayOf(3, 3, 3, 3)))
                thirdLease.close()
                val lastLease = awaitRealLease(fixture, 4L)
                assertTrue(lastLease.jpeg.contentEquals(byteArrayOf(5, 5, 5, 5)))
                lastLease.close()
                pinnedLease.close()
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
        }

    @Test
    fun decodeCancelledBeforeRunningReturnsRawBytesToBudget() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8)
            fixture.connected()

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)
            // The reply counts its 8 bytes raw, but the decode job has not run yet.
            fixture.emitResponse(wireId = 1, jpeg = ByteArray(8) { 7 })

            fixture.service.cancelCapture()
            advanceTimeBy(10)
            runCurrent()

            // If the raw bytes leaked, this capture would be rejected over budget.
            val noticesBefore = fixture.notices.size
            fixture.captureOne(this, byteArrayOf(1))
            assertEquals(1, fixture.service.view.received)
            assertNotNull(fixture.service.view.latestId)
            assertEquals(noticesBefore, fixture.notices.size)
        }

    @Test
    fun incomingFrameEvictsBeforeReservingSoBudgetIsNeverExceededTransiently() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8, realTime = true)
            try {
                fixture.connected()

                fun captureAndRetain(
                    expectedBodies: Int,
                    wireId: Int,
                    jpeg: ByteArray,
                    expectedLatestId: Long,
                ) {
                    fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                    awaitRealCondition { fixture.writer.bodies.size == expectedBodies }
                    fixture.emitResponse(wireId = wireId, jpeg = jpeg)
                    awaitRealCondition { fixture.service.view.latestId == expectedLatestId }
                }

                captureAndRetain(1, 1, byteArrayOf(1, 1, 1, 1), 1L)
                // Resident is now a full 8 bytes (frames 1 and 2); frame 3 needs room.
                captureAndRetain(2, 2, byteArrayOf(2, 2, 2, 2), 2L)

                val gatedBytes = byteArrayOf(3, 3, 3, 3)
                fixture.images.gateBytes = gatedBytes
                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 3 }
                fixture.emitResponse(wireId = 3, jpeg = gatedBytes)

                // gatedBytes is still decoding, yet the oldest unpinned frame is already
                // evicted: proof the room was freed before the raw bytes were reserved,
                // so resident + raw never exceeded the 8-byte budget in between.
                assertNull(fixture.service.acquire(1L))
                assertNotNull(fixture.service.acquire(2L)).close()

                // With frame 3's raw bytes counted, the budget is exactly full and a
                // further capture is rejected instead of over-reserving.
                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                assertEquals(3, fixture.writer.bodies.size)
                assertTrue(fixture.notices.contains("图片资源暂不可用，请稍后重试"))

                fixture.images.gate.countDown()
                awaitRealCondition { fixture.service.view.latestId == 3L }
                val retainedLease = assertNotNull(fixture.service.acquire(3L))
                assertTrue(retainedLease.jpeg.contentEquals(gatedBytes))
                retainedLease.close()
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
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

                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 1 }
                fixture.emitResponse(wireId = 1, jpeg = firstBytes)

                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 2 }
                fixture.emitResponse(wireId = 2, jpeg = secondBytes)

                awaitRealCondition { fixture.service.view.latestId != null }
                val secondId = assertNotNull(fixture.service.view.latestId)
                assertEquals(secondId, fixture.service.view.displayedId)

                fixture.images.gate.countDown()
                // The early frame (retained as image id 2) is still stored and saveable,
                // but it must not become latest or displayed again.
                val firstLease = awaitRealLease(fixture, 2L)
                assertTrue(firstLease.jpeg.contentEquals(firstBytes))
                firstLease.close()
                assertEquals(secondId, fixture.service.view.latestId)
                assertEquals(secondId, fixture.service.view.displayedId)

                fixture.service.save(2L)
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

    // Real elapsed time is the assertion: a virtual delay would skip past any
    // wrongly scheduled next frame instead of exposing it.
    @Suppress("SleepInsteadOfDelay")
    @Test
    fun cancelWhileWriteAdmissionInFlightRevokesFrameAndSendsNoFurtherFrames() =
        runTest {
            val fixture = Fixture(this, realTime = true)
            try {
                fixture.writer.autoOutcome = null
                val writeGate = CountDownLatch(1)
                fixture.writer.writeGate = writeGate
                fixture.connected()

                fixture.service.capture(burst = true, selectionId = SELECTION_ID)
                assertTrue(fixture.writer.writeEntered.await(5, TimeUnit.SECONDS))

                // Cancel lands while admission is still in flight (the writer is blocked
                // inside writeFrame); the frame must be revoked, never sent on.
                fixture.service.cancelCapture()
                writeGate.countDown()

                awaitRealCondition {
                    fixture.writer.handles
                        .single()
                        .revoked
                }
                assertEquals(false, fixture.service.view.running)
                assertEquals("已取消", fixture.service.view.endReason)
                Thread.sleep(450)
                assertEquals(1, fixture.writer.bodies.size)
            } finally {
                fixture.writer.writeGate?.countDown()
                fixture.shutdown()
            }
        }

    @Test
    fun cancelWhileWriteOutcomePendingRevokesInstalledHandle() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.service.capture(burst = true, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(1, fixture.writer.bodies.size)

            fixture.service.cancelCapture()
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
    fun closeDeadlineVerdictIsFrozenAgainstLateLeaseRelease() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)
            val lease = assertNotNull(fixture.service.acquire(imageId))

            fixture.service.beginClose(deadlineMillis = fixture.clock.nowMillis() + 5_000)
            advanceTimeBy(5_000)
            runCurrent()

            // No poll before the release: the release turn itself must freeze the
            // deadline verdict (the lease was still outstanding at the deadline).
            lease.close()
            runCurrent()
            val frozen = assertNotNull(fixture.service.closeResult())
            assertEquals(false, frozen.closed)
            assertEquals("Screenshot", frozen.failedOwner)
            assertTrue(frozen.unsettled >= 1)

            lease.close()
            runCurrent()
            assertEquals(frozen, fixture.service.closeResult())
        }

    @Test
    fun duplicateLeaseCloseIsIdempotentAndNeverNestsATurn() =
        runTest {
            val fixture = Fixture(this, strictTurns = true)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)
            val lease = assertNotNull(fixture.service.acquire(imageId))

            // Closing inside a turn must not nest another turn or throw; settlement is
            // delivered by a fresh turn afterwards, exactly once despite the duplicate.
            fixture.control.turn {
                lease.close()
                lease.close()
            }
            runCurrent()

            val first = assertNotNull(fixture.service.acquire(imageId))
            val second = assertNotNull(fixture.service.acquire(imageId))
            assertNull(fixture.service.acquire(imageId))

            first.close()
            runCurrent()
            val third = assertNotNull(fixture.service.acquire(imageId))
            second.close()
            third.close()
            runCurrent()
        }

    @Test
    fun selectionChangeRetainsReceivedImagesForOfflineSave() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)
            assertEquals(imageId, fixture.service.view.displayedId)

            fixture.service.onSelectionState(
                SELECTION_ID + 1,
                IDC_SESSION_ID,
                connected = false,
                version = null,
            )

            // Q1: the received cache survives the switch; only in-flight groups cancel.
            assertEquals(imageId, fixture.service.view.latestId)
            assertEquals(imageId, fixture.service.view.displayedId)
            val lease = assertNotNull(fixture.service.acquire(imageId))
            assertTrue(lease.jpeg.contentEquals(byteArrayOf(1)))
            lease.close()
            runCurrent()

            fixture.service.save(imageId)
            runCurrent()
            assertEquals(1, fixture.images.saved.size)
            assertTrue(
                fixture.images.saved
                    .single()
                    .contentEquals(byteArrayOf(1)),
            )
            assertEquals(listOf("截图已保存"), fixture.notices)
        }

    @Test
    fun pinKeepsPresentedFrameSaveableWhenBudgetFills() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1, 1, 1, 1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            val pin = assertNotNull(fixture.service.pin(firstId))
            assertNull(fixture.service.pin(999L))

            // A pin holds no read slot: readers still fit beside it.
            assertNotNull(fixture.service.acquire(firstId)).close()
            runCurrent()

            fixture.captureOne(this, byteArrayOf(2, 2, 2, 2))
            val secondId = assertNotNull(fixture.service.view.latestId)
            assertEquals(firstId, fixture.service.view.displayedId)

            // Both frames are protected and the budget is full: a third capture is
            // refused over budget instead of evicting the pinned presented frame.
            fixture.captureOne(this, byteArrayOf(3, 3, 3, 3))
            assertTrue(
                fixture.notices.contains("图片资源暂不可用，请稍后重试"),
                fixture.notices.toString(),
            )

            fixture.service.save(firstId)
            runCurrent()
            assertTrue(
                fixture.images.saved
                    .single()
                    .contentEquals(byteArrayOf(1, 1, 1, 1)),
            )

            pin.close()
            runCurrent()
            assertEquals(secondId, fixture.service.view.displayedId)
        }

    @Test
    fun previewLeaseReleaseDoesNotAdvanceDisplayedWhilePinHeld() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val firstId = assertNotNull(fixture.service.view.latestId)
            val lease = assertNotNull(fixture.service.acquire(firstId))
            val pin = assertNotNull(fixture.service.pin(firstId))

            fixture.captureOne(this, byteArrayOf(2))
            val secondId = assertNotNull(fixture.service.view.latestId)
            assertEquals(firstId, fixture.service.view.displayedId)

            // Releasing the decode lease must respect the still-held presented
            // pin: displayedId stays on the pinned frame, exactly as a pin
            // release would leave it, instead of jumping to the latest frame.
            lease.close()
            runCurrent()
            assertEquals(firstId, fixture.service.view.displayedId)

            pin.close()
            runCurrent()
            assertEquals(secondId, fixture.service.view.displayedId)
        }

    @Test
    fun closeCountsEachHeldLeaseAndPinOnce() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.captureOne(this, byteArrayOf(1))
            val imageId = assertNotNull(fixture.service.view.latestId)
            val lease = assertNotNull(fixture.service.acquire(imageId))
            val pin = assertNotNull(fixture.service.pin(imageId))

            fixture.service.beginClose(deadlineMillis = fixture.clock.nowMillis() + 5_000)
            advanceTimeBy(5_000)
            runCurrent()

            val report = assertNotNull(fixture.service.closeResult())
            assertEquals(false, report.closed)
            assertEquals(2, report.unsettled, "one lease plus one pin, each counted once")

            lease.close()
            pin.close()
            runCurrent()
            assertEquals(report, fixture.service.closeResult())
        }

    @Test
    fun activeGroupsTrackTwoConcurrentGroups() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(1, fixture.service.view.activeGroups)

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(2, fixture.service.view.activeGroups)

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(2, fixture.service.view.activeGroups)
            assertEquals(listOf("截取正忙，请稍后重试"), fixture.notices)
        }

    @Test
    fun presentedFrameStaysSaveableWhileNextDecodeIsBlocked() =
        runTest {
            val fixture = Fixture(this, imageBudgetBytes = 8, realTime = true)
            try {
                fixture.connected()
                val firstBytes = byteArrayOf(1, 1, 1, 1)
                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 1 }
                fixture.emitResponse(wireId = 1, jpeg = firstBytes)
                awaitRealCondition { fixture.service.view.latestId == 1L }
                val firstId = assertNotNull(fixture.service.view.latestId)
                val pin = assertNotNull(fixture.service.pin(firstId))

                // The next frame's decode blocks, holding the rest of the budget.
                val gatedBytes = byteArrayOf(2, 2, 2, 2)
                fixture.images.gateBytes = gatedBytes
                fixture.service.capture(burst = false, selectionId = SELECTION_ID)
                awaitRealCondition { fixture.writer.bodies.size == 2 }
                fixture.emitResponse(wireId = 2, jpeg = gatedBytes)

                // The frame still on screen saves its exact bytes mid-decode.
                fixture.service.save(firstId)
                awaitRealCondition { fixture.images.saved.size == 1 }
                assertTrue(
                    fixture.images.saved
                        .single()
                        .contentEquals(firstBytes),
                )

                fixture.images.gate.countDown()
                awaitRealCondition { fixture.service.view.latestId == 2L }
                assertEquals(firstId, fixture.service.view.displayedId)

                pin.close()
                awaitRealCondition { fixture.service.view.displayedId == 2L }
            } finally {
                fixture.images.gate.countDown()
                fixture.shutdown()
            }
        }

    @Test
    fun activeGroupsReportsTwoParallelGroups() =
        runTest {
            val fixture = Fixture(this)
            fixture.writer.autoOutcome = null
            fixture.connected()

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(1, fixture.service.view.activeGroups)

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(2, fixture.service.view.activeGroups)

            fixture.service.capture(burst = false, selectionId = SELECTION_ID)
            runCurrent()
            assertEquals(listOf("截取正忙，请稍后重试"), fixture.notices)
            assertEquals(2, fixture.service.view.activeGroups)
        }

    private companion object {
        const val SELECTION_ID = 1L
        const val IDC_SESSION_ID = 10L
    }
}
