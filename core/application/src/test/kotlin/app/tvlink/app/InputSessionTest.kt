package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IbTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Continuous-input settlement behavior: throttle anchored at write completion, per-kind
 * merging sealed by edges, segment-counted capacity, and the queue-full asymmetries.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InputSessionTest {
    private val immediateControl =
        object : ControlAccess {
            override fun <T> turn(block: () -> T): T = block()
        }

    private class FakeHandle(
        override val sessionId: Long = SESSION_ID,
    ) : IbBatchHandle {
        val outcome = CompletableDeferred<IbTransport.WriteResult>()
        override val result: Deferred<IbTransport.WriteResult> get() = outcome
        var revoked = false
        var released = false

        override fun revoke() {
            revoked = true
        }

        override fun release() {
            released = true
        }

        fun completeWritten(
            frames: Int = 1,
            atMillis: Long,
        ) {
            outcome.complete(IbTransport.WriteResult.Written(frames, atMillis))
        }
    }

    private class FakeWriter {
        val batches = mutableListOf<List<IbCommand>>()
        val handles = mutableListOf<FakeHandle>()
        var isBusy = false
        var handleSessionId: Long = SESSION_ID

        fun write(
            selectionId: Long,
            ibSessionId: Long,
            commands: List<IbCommand>,
        ): IbBatchAdmission {
            require(selectionId == SELECTION_ID)
            require(ibSessionId == SESSION_ID)
            if (isBusy) return IbBatchAdmission.Busy
            batches += commands
            val handle = FakeHandle(handleSessionId)
            handles += handle
            return IbBatchAdmission.Accepted(handle)
        }

        fun bodies(): List<String> = batches.flatten().map { it.body }
    }

    private class TestClock(
        private val scope: TestScope,
    ) : MonotonicClock {
        override fun nowMillis(): Long = scope.testScheduler.currentTime

        override suspend fun sleep(millis: Long) = delay(millis)
    }

    private fun TestScope.newSession(
        writer: FakeWriter,
        settlements: MutableList<InputSettlement>,
        isCurrent: () -> Boolean = { true },
    ): InputSession =
        InputSession(
            scope = backgroundScope,
            clock = TestClock(this),
            control = immediateControl,
            requireTurn = {},
            selectionId = SELECTION_ID,
            sessionId = SESSION_ID,
            writeIb = writer::write,
            isSessionCurrent = isCurrent,
            onStopped = { _, settlement -> settlements += settlement },
        )

    @Test
    fun throttleRunsFortyMillisecondsFromWriteCompletion() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            assertEquals(InputAdmission.ACCEPTED, session.submit(ContinuousSample.Pointer(1, 1)))
            assertEquals(listOf("[2,0,1,1,0]"), writer.bodies())

            // Submitted while the first batch is in flight: merges into the next segment.
            session.submit(ContinuousSample.Pointer(2, 3))

            // Completion at t=100 (the write itself took until then) anchors the throttle.
            advanceTimeBy(100)
            writer.handles[0].completeWritten(atMillis = 100)
            runCurrent()
            session.submit(ContinuousSample.Pointer(10, 10))

            advanceTimeBy(39)
            runCurrent()
            assertEquals(1, writer.batches.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf("[2,0,1,1,0]", "[2,0,12,13,0]"), writer.bodies())
        }

    @Test
    fun edgesSealSegmentsSoClickCannotAbsorbSamples() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 0))
            session.submit(ContinuousSample.Pointer(1, 0))
            session.click(IbCodec.keyDownCommand(IbConst.BTN_LEFT), IbCodec.keyUpCommand(IbConst.BTN_LEFT))
            session.submit(ContinuousSample.Pointer(5, 5))

            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            advanceTimeBy(40)
            runCurrent()
            assertEquals(listOf("[2,0,1,0,0]", "[2,0,1,0,0]"), writer.bodies())

            writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(
                listOf("[2,0,1,0,0]", "[2,0,1,0,0]", "[1,272,0,0,1]", "[1,272,0,0,0]"),
                writer.bodies(),
            )

            writer.handles[2].completeWritten(frames = 2, atMillis = testScheduler.currentTime)
            runCurrent()
            advanceTimeBy(40)
            runCurrent()
            assertEquals("[2,0,5,5,0]", writer.bodies().last())
        }

    @Test
    fun capacityCountsSegmentsAndEdgesAndMergingStaysPossibleWhenFull() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)
            val down = IbCodec.keyDownCommand(IbConst.BTN_LEFT)
            val up = IbCodec.keyUpCommand(IbConst.BTN_LEFT)

            session.submit(ContinuousSample.Pointer(1, 1)) // in flight, not counted
            repeat(63) { session.click(down, up) }
            assertEquals(InputAdmission.ACCEPTED, session.submit(ContinuousSample.Pointer(1, 1)))
            // 64 pending entries now: one more edge is refused, merging a sample still fits.
            assertEquals(InputAdmission.BUSY, session.click(down, up))
            assertEquals(InputAdmission.ACCEPTED, session.submit(ContinuousSample.Pointer(1, 1)))
        }

    @Test
    fun pointerMergeOverflowIsInvalidInput() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            // The next sample waits out the throttle in its segment, where merging applies.
            session.submit(ContinuousSample.Pointer(Int.MAX_VALUE, 0))
            val admission = session.submit(ContinuousSample.Pointer(1, 0))
            assertEquals(InputAdmission.INVALID_INPUT, admission)
        }

    @Test
    fun queueFullSampleIsDroppedAndOnlyAdvancesThrottle() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            writer.handles[0].outcome.complete(
                IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()

            session.submit(ContinuousSample.Pointer(2, 2))
            advanceTimeBy(39)
            runCurrent()
            assertEquals(1, writer.batches.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf("[2,0,1,1,0]", "[2,0,2,2,0]"), writer.bodies())
            assertTrue(settlements.isEmpty())
        }

    @Test
    fun busyAdmissionSampleIsDroppedLikeQueueFull() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            writer.isBusy = true
            assertEquals(InputAdmission.ACCEPTED, session.submit(ContinuousSample.Pointer(1, 1)))
            assertTrue(writer.batches.isEmpty())

            writer.isBusy = false
            session.submit(ContinuousSample.Pointer(3, 3))
            advanceTimeBy(39)
            runCurrent()
            assertTrue(writer.batches.isEmpty())

            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf("[2,0,3,3,0]"), writer.bodies())
        }

    @Test
    fun queueFullClickRecordsNotSentButDrainingContinues() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            session.click(IbCodec.keyDownCommand(IbConst.BTN_LEFT), IbCodec.keyUpCommand(IbConst.BTN_LEFT))
            writer.handles[1].outcome.complete(
                IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()

            session.submit(ContinuousSample.Pointer(4, 4))
            advanceTimeBy(40)
            runCurrent()
            assertEquals("[2,0,4,4,0]", writer.bodies().last())

            writer.handles[2].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            session.finish(testScheduler.currentTime + 10_000)
            assertEquals(
                listOf(InputSettlement(InputEnd.DRAINED, InputFailureReason.NOT_SENT, false)),
                settlements,
            )
        }

    @Test
    fun queueFullReleaseWhileNonNeutralWrittenFailsTheStream() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f)))
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()

            session.release(GamepadAxes(leftX = 0f, leftY = 0f, rightX = 1f, rightY = 0f))
            writer.handles[1].outcome.complete(
                IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()

            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.NOT_SENT, true)),
                settlements,
            )
            assertEquals(InputAdmission.STALE, session.submit(ContinuousSample.Pointer(1, 1)))
        }

    @Test
    fun nonNeutralAxesFollowTheLastSuccessfulWrittenFrame() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f, leftY = 1f, rightX = 0f, rightY = 0f)))
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            advanceTimeBy(40)
            session.submit(ContinuousSample.Gamepad(GamepadAxes(0f, 0f, 0f, 0f)))
            writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            session.finish(testScheduler.currentTime + 10_000)
            assertEquals(
                listOf(InputSettlement(InputEnd.DRAINED, null, false)),
                settlements,
            )
        }

    @Test
    fun gamepadDeadbandIsAppliedInRemoteBeforeTheWireCodec() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            // 0.09 is inside Remote's 0.10 deadband, so the wire frame is centred even
            // though the pure IbCodec quantization alone would map it to 139.
            session.submit(
                ContinuousSample.Gamepad(GamepadAxes(leftX = 0.09f, leftY = -0.09f, rightX = 0f, rightY = 0f)),
            )
            assertEquals(
                listOf(
                    """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                ),
                writer.bodies(),
            )
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()

            // 0.10 sits on the edge (not inside) and maps through the linear scale.
            advanceTimeBy(40)
            session.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 0.1f, leftY = 0f, rightX = 0f, rightY = 0f)))
            assertEquals(
                """[{"axis":0,"value":140},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                writer.bodies()[1],
            )
        }

    @Test
    fun zeroFrameRevocationEndsStreamRevoked() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            writer.handles[0].outcome.complete(
                IbTransport.WriteResult.NotWritten("Revoked", IbTransport.WriteResult.NoWrite.UNUSABLE),
            )
            runCurrent()

            assertEquals(
                listOf(InputSettlement(InputEnd.REVOKED, InputFailureReason.NOT_SENT, false)),
                settlements,
            )
            assertEquals(InputAdmission.STALE, session.submit(ContinuousSample.Pointer(1, 1)))
        }

    @Test
    fun partialWriteEndsStreamFailedUnconfirmed() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.click(IbCodec.keyDownCommand(IbConst.BTN_LEFT), IbCodec.keyUpCommand(IbConst.BTN_LEFT))
            writer.handles[0].outcome.complete(IbTransport.WriteResult.Failed(1, "Revoked"))
            runCurrent()

            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.UNCONFIRMED, false)),
                settlements,
            )
        }

    @Test
    fun finishDeadlineExpiresAnUndrainedStream() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            session.finish(testScheduler.currentTime + 1_000)
            advanceTimeBy(999)
            runCurrent()
            assertTrue(settlements.isEmpty())

            advanceTimeBy(1)
            runCurrent()
            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.NOT_SENT, false)),
                settlements,
            )
            // Expiry revokes the in-flight batch synchronously, before any late settlement.
            assertTrue(writer.handles[0].revoked)

            // A late settlement of the expired write changes nothing.
            writer.handles[0].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(1, settlements.size)
            assertTrue(writer.handles[0].released)
        }

    @Test
    fun abortRevokesInFlightAndDropsQueuedWork() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            session.submit(ContinuousSample.Pointer(2, 2))
            session.abort()
            assertTrue(writer.handles[0].revoked)

            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(listOf(InputSettlement(InputEnd.REVOKED, null, false)), settlements)
            assertEquals(1, writer.batches.size)
        }

    @Test
    fun batchFromAnotherSessionIsRevokedNotWrittenThrough() =
        runTest {
            val writer = FakeWriter()
            writer.handleSessionId = SESSION_ID + 1
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            assertTrue(writer.handles[0].revoked)
            assertTrue(writer.handles[0].released)
            assertEquals(
                listOf(InputSettlement(InputEnd.REVOKED, InputFailureReason.NOT_SENT, false)),
                settlements,
            )
        }

    @Test
    fun finishWhileSessionLostReportsRevokedNotDrained() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            var isCurrent = true
            val session = newSession(writer, settlements) { isCurrent }

            session.submit(ContinuousSample.Pointer(1, 1))
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            isCurrent = false
            session.finish(testScheduler.currentTime + 10_000)
            assertEquals(listOf(InputSettlement(InputEnd.REVOKED, null, false)), settlements)
        }

    @Test
    fun writeTimeoutWaitsForTheRealSettlement() =
        runTest {
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(writer, settlements)

            session.submit(ContinuousSample.Pointer(1, 1))
            advanceTimeBy(3_000)
            runCurrent()
            // Timeout revoked the wait but fabricated no certain outcome: the
            // stream is still pending its real settlement.
            assertTrue(writer.handles[0].revoked)
            assertTrue(settlements.isEmpty())

            writer.handles[0].completeWritten(atMillis = 3_000)
            runCurrent()
            assertTrue(settlements.isEmpty())

            // Throttling anchors at the real completion time, not the timeout.
            session.submit(ContinuousSample.Pointer(2, 2))
            advanceTimeBy(39)
            runCurrent()
            assertEquals(1, writer.batches.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf("[2,0,1,1,0]", "[2,0,2,2,0]"), writer.bodies())
        }

    private companion object {
        const val SELECTION_ID = 11L
        const val SESSION_ID = 7L
    }
}
