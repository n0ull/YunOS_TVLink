package app.tvlink.screenshot

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.connection.SelectedTarget
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlLoop
import app.tvlink.coordination.MonotonicClock
import app.tvlink.device.DeviceTarget
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.IdcPacket
import app.tvlink.proto.idc.ScreenShotReq
import app.tvlink.proto.idc.ScreenShotResp
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext

class ScreenshotTest {
    @Test
    fun cancelledDecodeStillConsumesImageBudgetBeforeANewCaptureIsAdmitted() =
        runBlocking<Unit> {
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val driver =
                Driver(imageBudget = 1, validateImage = {
                    entered.countDown()
                    check(release.await(3, TimeUnit.SECONDS))
                    true
                })
            try {
                driver.action(ScreenshotAction.Capture(1))
                val request = driver.sendAll(1).single()
                driver.idc.respond(request, byteArrayOf(1))
                driver.step()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val id = assertIs<CaptureProgress.Running>(driver.view.capture).operationId
                driver.action(ScreenshotAction.Cancel(id))
                driver.action(ScreenshotAction.Capture(1))
                assertEquals(CaptureRejection.IMAGE_BUDGET_EXCEEDED, driver.view.lastRejection)
            } finally {
                release.countDown()
                driver.close()
            }
        }

    @Test
    fun versionGateUsesTheCurrentSessionAndUnknownDoesNotClaimSupport() =
        runBlocking<Unit> {
            val driver = Driver()
            try {
                driver.context = driver.context.copy(rcsVersion = IdcConst.SCREENSHOT_MIN_RCS_VERSION - 1)
                driver.action(ScreenshotAction.Capture(1))
                assertEquals(CaptureAvailability.UNSUPPORTED, driver.view.availability)
                assertEquals(CaptureRejection.UNSUPPORTED, driver.view.lastRejection)
                assertEquals(CaptureProgress.Idle, driver.view.capture)
                assertTrue(driver.idc.requests.isEmpty())
                driver.context = driver.context.copy(rcsVersion = IdcConst.SCREENSHOT_MIN_RCS_VERSION)
                driver.action(ScreenshotAction.Capture(1))
                assertEquals(CaptureAvailability.AVAILABLE, driver.view.availability)
                val request = driver.sendAll(1).single()
                driver.respond(request, 1)
                driver.context = driver.context.copy(session = IdcSessionRef(1, 2), rcsVersion = null)
                driver.idc.session = checkNotNull(driver.context.session)
                driver.action(ScreenshotAction.Capture(1))
                assertEquals(CaptureAvailability.UNKNOWN, driver.view.availability)
                assertIs<CaptureProgress.Running>(driver.view.capture)
            } finally {
                driver.close()
            }
        }

    @Test
    fun saveTimeoutEndsWaitingButKeepsTheNativeSlotUntilTheWorkerReallyStops() =
        runBlocking<Unit> {
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val driver =
                Driver(saveImage = {
                    entered.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    ImageSaveResult.Saved("saved")
                })
            try {
                driver.action(ScreenshotAction.Capture(1))
                driver.respond(driver.sendAll(1).single(), 1)
                val image = assertNotNull(driver.view.latest).ref
                driver.action(ScreenshotAction.Save(image))
                entered.await()
                driver.clock.advance(5_000)
                driver.step()
                assertEquals(ImageSaveResult.Unconfirmed, assertIs<SaveProgress.Finished>(driver.view.save).result)
                driver.action(ScreenshotAction.Save(image))
                assertEquals(CaptureRejection.SAVE_BUSY, driver.view.lastRejection)
            } finally {
                release.complete(Unit)
                driver.close()
            }
        }

    @Test
    fun imageReadsAreBoundedAndClosingTheHandleStopsAlreadyOpenedStreams() =
        runBlocking<Unit> {
            val driver = Driver()
            try {
                driver.action(ScreenshotAction.Capture(1))
                driver.respond(driver.sendAll(1).single(), 1)
                val ref = assertNotNull(driver.view.latest).ref
                val first = assertIs<ImageReadAdmission.Acquired>(driver.module.acquireImage(ref)).read
                val second = assertIs<ImageReadAdmission.Acquired>(driver.module.acquireImage(ref)).read
                assertEquals(ImageReadAdmission.Busy, driver.module.acquireImage(ref))
                val stream = first.openStream()
                assertFailsWith<java.io.IOException> { first.openStream() }
                first.close()
                first.close()
                assertFailsWith<java.io.IOException> { stream.read() }
                assertFailsWith<java.io.IOException> { first.openStream() }
                second.close()
            } finally {
                driver.close()
            }
        }

    @Test
    fun firstFrameDoesNotFinishBurstAndOutOfOrderPreviewNeverRegresses() =
        runBlocking<Unit> {
            val driver = Driver()
            try {
                driver.action(ScreenshotAction.Burst(1))
                val requests = driver.sendAll(5)
                driver.respond(requests[4], 5)
                val oldView = driver.view
                assertEquals(1, assertIs<CaptureProgress.Running>(oldView.capture).received)
                driver.respond(requests[1], 2)
                driver.idc.respond(requests[4], byteArrayOf(5))
                driver.step()
                assertEquals(2, assertIs<CaptureProgress.Running>(driver.view.capture).received)
                assertContentEquals(byteArrayOf(5), driver.imageBytes())
                for (index in listOf(0, 2, 3)) driver.respond(requests[index], index + 1)
                val finished = assertIs<CaptureProgress.Finished>(driver.view.capture)
                assertEquals(CaptureEndReason.ALL_FRAMES_SETTLED, finished.reason)
                assertEquals(CaptureFrameSummary(5, 0, 0, 0), finished.summary)
                assertEquals(1, assertIs<CaptureProgress.Running>(oldView.capture).received)
            } finally {
                driver.close()
            }
        }

    @Test
    fun missingWrittenFrameRemainsUnconfirmedAndOldResponseCannotFinishNextCapture() =
        runBlocking<Unit> {
            val driver = Driver()
            try {
                driver.action(ScreenshotAction.Burst(1))
                val requests = driver.sendAll(5)
                requests.take(4).forEach { driver.respond(it, it.cmdReqId) }
                driver.clock.advance(20_000)
                driver.step()
                val finished = assertIs<CaptureProgress.Finished>(driver.view.capture)
                assertEquals(CaptureFrameSummary(4, 0, 0, 1), finished.summary)
                assertEquals(CaptureEndReason.DEADLINE_EXCEEDED, finished.reason)
                assertEquals(listOf(driver.context.session), driver.idc.suspected)
                driver.action(ScreenshotAction.Capture(1))
                val next = driver.sendAll(1).single()
                assertTrue(next.cmdReqId > requests.last().cmdReqId)
                driver.idc.respond(requests.last(), byteArrayOf(9))
                driver.step()
                assertIs<CaptureProgress.Running>(driver.view.capture)
                driver.respond(next, 6)
                assertIs<CaptureProgress.Finished>(driver.view.capture)
            } finally {
                driver.close()
            }
        }

    @Test
    fun responseBeforeWrittenAndSameTargetReconnectAreSourceBound() =
        runBlocking<Unit> {
            val driver = Driver()
            try {
                driver.idc.completion = CompletableDeferred()
                driver.action(ScreenshotAction.Capture(1))
                driver.step()
                val request = assertNotNull(driver.idc.requests.poll(2, TimeUnit.SECONDS))
                driver.respond(request, 1)
                assertEquals(1, assertIs<CaptureProgress.Finished>(driver.view.capture).summary.received)
                checkNotNull(driver.idc.completion).complete(IdcConnection.WriteResult.Written(driver.clock.now()))
                driver.idc.completion = null
                driver.action(ScreenshotAction.Burst(1))
                driver.sendAll(1)
                val source = driver.view.latest?.source
                driver.context = driver.context.copy(session = IdcSessionRef(1, 2))
                driver.input(ScreenshotInput.ContextChanged)
                assertEquals(
                    CaptureEndReason.CONNECTION_ENDED,
                    assertIs<CaptureProgress.Finished>(driver.view.capture).reason,
                )
                assertEquals(source, driver.view.latest?.source)
            } finally {
                driver.close()
            }
        }

    @Test
    fun oldQueuedDeadlineCannotFinishNewOperationAndUnsentFramesAreCounted() =
        runBlocking<Unit> {
            val driver = Driver()
            try {
                driver.action(ScreenshotAction.Burst(1))
                driver.sendAll(1)
                val old = assertIs<CaptureProgress.Running>(driver.view.capture).operationId
                driver.clock.advance(20_000)
                driver.action(ScreenshotAction.Cancel(old))
                val cancelled = assertIs<CaptureProgress.Finished>(driver.view.capture)
                assertEquals(CaptureFrameSummary(0, 4, 0, 1), cancelled.summary)
                driver.action(ScreenshotAction.Capture(1))
                val current = assertIs<CaptureProgress.Running>(driver.view.capture).operationId
                driver.stepUntilWrite()
                assertEquals(current, assertIs<CaptureProgress.Running>(driver.view.capture).operationId)
            } finally {
                driver.close()
            }
        }

    @Test
    fun cachePressureSettlesOnlyTheUnavailableFrameAndPreservesTheOldImage() =
        runBlocking<Unit> {
            val driver = Driver(imageBudget = 1)
            try {
                driver.action(ScreenshotAction.Capture(1))
                driver.respond(driver.sendAll(1).single(), 1)
                val old = assertNotNull(driver.view.latest).ref
                val read = assertIs<ImageReadAdmission.Acquired>(driver.module.acquireImage(old)).read
                driver.action(ScreenshotAction.Burst(1))
                // The old image exactly fills the budget: admission rejects before any writer is created.
                assertEquals(CaptureRejection.IMAGE_BUDGET_EXCEEDED, driver.view.lastRejection)
                read.close()
                assertIs<CaptureProgress.Finished>(driver.view.capture)
            } finally {
                driver.close()
            }
        }

    @Test
    fun inFlightOversizedImageDoesNotEndTheOtherFrames() =
        runBlocking<Unit> {
            val driver = Driver(imageBudget = 1)
            try {
                driver.action(ScreenshotAction.Burst(1))
                val requests = driver.sendAll(5)
                driver.idc.respond(requests.first(), byteArrayOf(1, 2))
                driver.step()
                assertIs<CaptureProgress.Running>(driver.view.capture)
                driver.clock.advance(20_000)
                driver.step()
                val finished = assertIs<CaptureProgress.Finished>(driver.view.capture)
                assertEquals(CaptureFrameSummary(0, 0, 1, 4), finished.summary)
                assertEquals(CaptureEndReason.DEADLINE_EXCEEDED, finished.reason)
            } finally {
                driver.close()
            }
        }

    @Test
    fun saveKeepsTheSpecifiedImageAcrossReplacementAndTargetChange() =
        runBlocking<Unit> {
            val gate = CompletableDeferred<Unit>()
            val saved = CompletableDeferred<ByteArray>()
            val driver =
                Driver(saveImage = { read ->
                    gate.await()
                    saved.complete(read.openStream().use { it.readBytes() })
                    ImageSaveResult.Saved("saved")
                })
            try {
                driver.action(ScreenshotAction.Capture(1))
                driver.respond(driver.sendAll(1).single(), 1)
                val old = assertNotNull(driver.view.latest).ref
                driver.action(ScreenshotAction.Save(old))
                driver.action(ScreenshotAction.Capture(1))
                driver.respond(driver.sendAll(1).single(), 2)
                driver.context = IdcContext(SelectedTarget(2, DeviceTarget("127.0.0.2")), IdcSessionRef(2, 3))
                driver.input(ScreenshotInput.ContextChanged)
                gate.complete(Unit)
                assertContentEquals(byteArrayOf(1), saved.await())
                driver.step()
                assertIs<SaveProgress.Finished>(driver.view.save)
            } finally {
                gate.complete(Unit)
                driver.close()
            }
        }

    @Test
    fun wrongControlContextAndReusedUpdatesAreRejectedBeforeStartingWork() =
        runBlocking<Unit> {
            val driver = Driver()
            try {
                assertFailsWith<IllegalStateException> {
                    driver.module.handle(driver.context, ScreenshotInput.Action(ScreenshotAction.Capture(1)), 0)
                }
                var update: ScreenshotUpdate? = null
                driver.control.turn {
                    update = driver.module.handle(driver.context, ScreenshotInput.ContextChanged, 0)
                    driver.module.afterCommit(checkNotNull(update))
                    driver.module.afterCommit(checkNotNull(update))
                }
                driver.control.turn {
                    assertFailsWith<IllegalStateException> {
                        driver.module.afterCommit(
                            checkNotNull(update),
                        )
                    }
                }
                assertTrue(driver.idc.requests.isEmpty())
            } finally {
                driver.close()
            }
        }

    @Test
    fun nonReturningSaveReportsFailedUntilTheRealWorkerStops() =
        runBlocking<Unit> {
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val driver =
                Driver(saveImage = {
                    started.complete(Unit)
                    withContext(NonCancellable) { release.await() }
                    ImageSaveResult.Saved("saved")
                })
            driver.action(ScreenshotAction.Capture(1))
            driver.respond(driver.sendAll(1).single(), 1)
            driver.action(ScreenshotAction.Save(assertNotNull(driver.view.latest).ref))
            started.await()
            driver.input(ScreenshotInput.Closing)
            val closing = async { driver.module.close(5_000) }
            driver.clock.advance(5_000)
            assertIs<CloseReport.Failed>(closing.await())
            release.complete(Unit)
            val finalClose = driver.module.close(Long.MAX_VALUE)
            assertEquals(CloseReport.Closed, finalClose)
        }

    @Test
    fun invalidImagesAreNotReportedAsReceived() =
        runBlocking<Unit> {
            val driver = Driver(validateImage = { false })
            try {
                driver.action(ScreenshotAction.Capture(1))
                driver.respond(driver.sendAll(1).single(), 1)
                val finished = assertIs<CaptureProgress.Finished>(driver.view.capture)
                assertEquals(CaptureFrameSummary(0, 0, 1, 0), finished.summary)
                assertEquals(null, driver.view.latest)
            } finally {
                driver.close()
            }
        }

    @Test
    fun cancelledNativeDecodersStillCountAgainstTheTwoOperationBudget() =
        runBlocking<Unit> {
            val entered = LinkedBlockingQueue<Unit>()
            val release = java.util.concurrent.CountDownLatch(1)
            val driver =
                Driver(validateImage = {
                    entered.add(Unit)
                    check(release.await(3, TimeUnit.SECONDS))
                    true
                })
            try {
                repeat(2) {
                    driver.action(ScreenshotAction.Capture(1))
                    val request = driver.sendAll(1).single()
                    driver.idc.respond(request, byteArrayOf(1))
                    driver.step()
                    assertNotNull(entered.poll(2, TimeUnit.SECONDS))
                    val id = assertIs<CaptureProgress.Running>(driver.view.capture).operationId
                    driver.action(ScreenshotAction.Cancel(id))
                }
                driver.action(ScreenshotAction.Capture(1))
                assertEquals(CaptureRejection.RETIRING, driver.view.lastRejection)
                assertTrue(driver.idc.requests.isEmpty())
            } finally {
                release.countDown()
                driver.close()
            }
        }
}

private class ManualClock : MonotonicClock {
    private val time = MutableStateFlow(0L)

    override fun now(): Long = time.value

    override suspend fun waitUntil(deadline: Long) {
        time.first { it >= deadline }
    }

    fun advance(time: Long) {
        this.time.value = time
    }
}

private class TestIdc(
    private val clock: MonotonicClock,
) : IdcAccess {
    val requests = LinkedBlockingQueue<ScreenShotReq>()
    val suspected = mutableListOf<IdcSessionRef>()
    var completion: CompletableDeferred<IdcConnection.WriteResult>? = null
    private var sink: ((CommandObservation) -> Unit)? = null
    private val receipts = ConcurrentHashMap<Int, CompletableDeferred<IdcConnection.WriteResult>>()
    var session = IdcSessionRef(1, 1)

    override fun observeCommands(
        types: Set<Int>,
        sink: (CommandObservation) -> Unit,
    ): AutoCloseable {
        this.sink = sink
        return AutoCloseable { this.sink = null }
    }

    override fun observeModule(
        key: IdcModuleKey,
        sink: (ModuleObservation) -> Unit,
    ): AutoCloseable = AutoCloseable {}

    override fun writer(session: IdcSessionRef): WriterAdmission {
        if (this.session != session) return WriterAdmission.Unavailable
        return WriterAdmission.Created(
            object : IdcWriter {
                @Volatile var isActive = true

                override suspend fun writeCommand(packet: IdcPacket): IdcConnection.WriteResult {
                    if (!isActive) return IdcConnection.WriteResult.NotWritten("Revoked")
                    val request = packet as ScreenShotReq
                    val receipt = completion ?: CompletableDeferred()
                    receipts[request.cmdReqId] = receipt
                    requests.add(request)
                    return receipt.await()
                }

                override suspend fun writeModule(
                    module: ModuleRef,
                    payload: ByteArray,
                ) = IdcConnection.WriteResult.NotWritten("ModuleUnavailable")

                override fun revoke() {
                    isActive = false
                }
            },
        )
    }

    override fun suspectUnresponsive(session: IdcSessionRef) {
        suspected.add(session)
    }

    fun completeWrite(request: ScreenShotReq) {
        checkNotNull(receipts.remove(request.cmdReqId)).complete(IdcConnection.WriteResult.Written(clock.now()))
    }

    fun respond(
        request: ScreenShotReq,
        bytes: ByteArray,
    ) {
        sink?.invoke(CommandObservation(session, ScreenShotResp(bytes, request.cmdReqId)))
    }
}

private class Driver(
    imageBudget: Int = 8 * 1024 * 1024,
    saveImage: suspend (ImageRead) -> ImageSaveResult = { ImageSaveResult.Saved("saved") },
    validateImage: (ByteArray) -> Boolean = { it.isNotEmpty() },
) {
    val clock = ManualClock()
    val control = ControlLoop()
    val idc = TestIdc(clock)
    private val inputs = LinkedBlockingQueue<ScreenshotInput>(64)
    val module =
        Screenshot(
            control.access,
            idc,
            clock,
            object : ScreenshotImages {
                override fun isDecodable(bytes: ByteArray): Boolean = validateImage(bytes)

                override suspend fun save(image: ImageRead): ImageSaveResult = saveImage(image)
            },
            { inputs.offer(it).also { accepted -> check(accepted) } },
            imageBudget,
        )
    var view = module.initialView
    var context = IdcContext(SelectedTarget(1, DeviceTarget("127.0.0.1")), IdcSessionRef(1, 1))

    fun input(input: ScreenshotInput) =
        control.turn {
            val update = module.handle(context, input, clock.now())
            view = update.view
            module.afterCommit(update)
        }

    fun action(action: ScreenshotAction) = input(ScreenshotInput.Action(action))

    fun step() = input(assertNotNull(inputs.poll(2, TimeUnit.SECONDS), "No domain result delivered"))

    fun stepUntilWrite() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (idc.requests.isEmpty()) {
            check(System.nanoTime() < deadline) { "No screenshot write started" }
            inputs.poll(20, TimeUnit.MILLISECONDS)?.let(::input)
        }
    }

    fun sendAll(count: Int): List<ScreenShotReq> =
        List(count) { index ->
            clock.advance(clock.now() + if (index == 0) 0 else 300)
            stepUntilWrite()
            val request = assertNotNull(idc.requests.poll(2, TimeUnit.SECONDS))
            idc.completeWrite(request)
            step()
            request
        }

    fun respond(
        request: ScreenShotReq,
        value: Int,
    ) {
        idc.respond(request, byteArrayOf(value.toByte()))
        step()
        step()
    }

    fun imageBytes(): ByteArray {
        val image = assertNotNull(view.latest)
        val read = assertIs<ImageReadAdmission.Acquired>(module.acquireImage(image.ref)).read
        return read.use { it.openStream().use { stream -> stream.readBytes() } }
    }

    suspend fun close() {
        input(ScreenshotInput.Closing)
        assertEquals(CloseReport.Closed, module.close(Long.MAX_VALUE))
    }
}
