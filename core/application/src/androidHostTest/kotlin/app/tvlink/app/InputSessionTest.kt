package app.tvlink.app

import app.tvlink.link.IbWriteAdmission
import app.tvlink.link.IbWriterHandle
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
 * Continuous-input settlement behavior: 40 ms throttle anchored at write completion,
 * pointer delta coalescing, gamepad 0.10 deadband, click/release edges, busy/unavailable/
 * overflow handling, drain/abort settlement, and non-neutral axes tracking.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class InputSessionTest {
    private class FakeHandle(
        override val sessionId: Long = SESSION_ID,
    ) : IbWriterHandle {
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
        var isUnavailable = false

        fun write(commands: List<IbCommand>): IbWriteAdmission {
            if (isUnavailable) return IbWriteAdmission.Unavailable
            if (isBusy) return IbWriteAdmission.Busy
            batches += commands
            val handle = FakeHandle()
            handles += handle
            return IbWriteAdmission.Accepted(handle)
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
        control: ControlLoop,
        writer: FakeWriter,
        settlements: MutableList<InputSettlement>,
        initialNonNeutralAxes: Boolean = false,
    ): InputSession =
        InputSession(
            scope = backgroundScope,
            clock = TestClock(this),
            control = control,
            intervalMillis = INTERVAL_MILLIS,
            writeBatch = writer::write,
            onStopped = { _, settlement -> settlements += settlement },
            initialNonNeutralAxes = initialNonNeutralAxes,
        )

    @Test
    fun throttleRunsFortyMillisecondsFromWriteCompletion() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.submit(ContinuousSample.Pointer(1, 1)) },
            )
            assertEquals(listOf("[2,0,1,1,0]"), writer.bodies())

            // Submitted while the first batch is in flight: coalesces into the pending pointer delta.
            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.submit(ContinuousSample.Pointer(2, 3)) },
            )

            // Completion at t=100 (the write itself took until then) anchors the throttle.
            advanceTimeBy(100)
            writer.handles[0].completeWritten(atMillis = 100)
            runCurrent()
            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.submit(ContinuousSample.Pointer(10, 10)) },
            )

            advanceTimeBy(39)
            runCurrent()
            assertEquals(1, writer.batches.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf("[2,0,1,1,0]", "[2,0,12,13,0]"), writer.bodies())
        }

    @Test
    fun clickEdgeDispatchesWithoutWaitingForOrResettingThrottle() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.submit(ContinuousSample.Pointer(1, 0)) },
            )
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()

            // No continuous sample is pending, so click dispatches immediately as an edge.
            advanceTimeBy(10)
            assertEquals(InputAdmission.ADMITTED, control.turn { session.click() })
            assertEquals(
                listOf("[2,0,1,0,0]", "[1,272,0,0,1]", "[1,272,0,0,0]"),
                writer.bodies(),
            )
            writer.handles[1].completeWritten(frames = 2, atMillis = 10)
            runCurrent()

            // The edge did not advance the throttle anchor (still t=0), so a sample at t=10 waits 30 ms.
            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.submit(ContinuousSample.Pointer(5, 5)) },
            )
            advanceTimeBy(29)
            runCurrent()
            assertEquals(2, writer.batches.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals("[2,0,5,5,0]", writer.bodies().last())
        }

    @Test
    fun releaseEdgeClearsPendingGamepadSampleAndUpdatesAxesState() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Gamepad(GamepadAxes(1f, 0f, 0f, 0f))) }
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertTrue(session.hasNonNeutralAxes)

            // Queue a throttled gamepad sample, then release before the next slot.
            control.turn { session.submit(ContinuousSample.Gamepad(GamepadAxes(0.5f, 0f, 0f, 0f))) }
            assertEquals(1, writer.batches.size)

            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.release(GamepadAxes(0f, 0f, 0f, 0f)) },
            )
            // Release cleared the pending sample and sent neutral immediately.
            assertEquals(2, writer.batches.size)
            assertEquals(
                """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                writer.bodies()[1],
            )
            writer.handles[1].completeWritten(atMillis = 0)
            runCurrent()
            assertFalse(session.hasNonNeutralAxes)

            advanceTimeBy(100)
            runCurrent()
            assertEquals(2, writer.batches.size)
        }

    @Test
    fun edgeQueueCapRefusesExcessEdgesWhilePointerCoalescingStillFits() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Pointer(1, 1)) } // in flight
            repeat(16) {
                assertEquals(InputAdmission.ADMITTED, control.turn { session.click() })
            }
            // Edge queue is full at 16, so another edge is BUSY while pointer merging still fits.
            assertEquals(InputAdmission.BUSY, control.turn { session.click() })
            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.submit(ContinuousSample.Pointer(2, 2)) },
            )
            assertTrue(settlements.isEmpty())
        }

    @Test
    fun pointerMergeOverflowReturnsOverflow() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Pointer(1, 1)) }
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            // The next sample waits out the throttle, where delta coalescing applies.
            assertEquals(
                InputAdmission.ADMITTED,
                control.turn { session.submit(ContinuousSample.Pointer(Int.MAX_VALUE, 0)) },
            )
            val admission = control.turn { session.submit(ContinuousSample.Pointer(1, 0)) }
            assertEquals(InputAdmission.OVERFLOW, admission)
        }

    @Test
    fun busyWriteAdmissionFailsSessionWithBusy() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            writer.isBusy = true
            assertEquals(
                InputAdmission.BUSY,
                control.turn { session.submit(ContinuousSample.Pointer(1, 1)) },
            )
            assertTrue(writer.batches.isEmpty())
            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.BUSY, false)),
                settlements,
            )
            assertEquals(
                InputAdmission.UNAVAILABLE,
                control.turn { session.submit(ContinuousSample.Pointer(1, 1)) },
            )
        }

    @Test
    fun unavailableWriteAdmissionFailsSessionWithUnavailable() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            writer.isUnavailable = true
            assertEquals(
                InputAdmission.UNAVAILABLE,
                control.turn { session.submit(ContinuousSample.Pointer(1, 1)) },
            )
            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.UNAVAILABLE, false)),
                settlements,
            )
        }

    @Test
    fun queueFullWriteResultFailsSessionAndPreservesNonNeutralAxes() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn {
                session.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f)))
            }
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()

            control.turn {
                session.release(GamepadAxes(leftX = 0f, leftY = 0f, rightX = 0f, rightY = 0f))
            }
            writer.handles[1].outcome.complete(
                IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()

            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.BUSY, true)),
                settlements,
            )
            assertEquals(
                InputAdmission.UNAVAILABLE,
                control.turn { session.submit(ContinuousSample.Pointer(1, 1)) },
            )
        }

    @Test
    fun unusableWriteResultEndsSessionUnavailable() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Pointer(1, 1)) }
            writer.handles[0].outcome.complete(
                IbTransport.WriteResult.NotWritten("Revoked", IbTransport.WriteResult.NoWrite.UNUSABLE),
            )
            runCurrent()

            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.UNAVAILABLE, false)),
                settlements,
            )
            assertEquals(
                InputAdmission.UNAVAILABLE,
                control.turn { session.submit(ContinuousSample.Pointer(1, 1)) },
            )
        }

    @Test
    fun partialWriteEndsStreamFailedUnconfirmed() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.click() }
            writer.handles[0].outcome.complete(IbTransport.WriteResult.Failed(1, "Revoked"))
            runCurrent()

            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.UNCONFIRMED, false)),
                settlements,
            )
        }

    @Test
    fun nonNeutralAxesFollowTheLastSuccessfulWrittenFrame() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn {
                session.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f, leftY = 1f, rightX = 0f, rightY = 0f)))
            }
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertTrue(session.hasNonNeutralAxes)

            advanceTimeBy(40)
            control.turn { session.submit(ContinuousSample.Gamepad(GamepadAxes(0f, 0f, 0f, 0f))) }
            writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertFalse(session.hasNonNeutralAxes)

            control.turn { session.finish(testScheduler.currentTime + 10_000) }
            assertEquals(
                listOf(InputSettlement(InputEnd.DRAINED, null, false)),
                settlements,
            )
        }

    @Test
    fun initialNonNeutralAxesIsCarriedIntoSettlement() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements, initialNonNeutralAxes = true)

            assertTrue(session.hasNonNeutralAxes)
            control.turn { session.finish(testScheduler.currentTime + 10_000) }
            assertEquals(
                listOf(InputSettlement(InputEnd.DRAINED, null, true)),
                settlements,
            )
        }

    @Test
    fun gamepadDeadbandIsAppliedInRemoteBeforeTheWireCodec() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            // 0.09 is inside Remote's 0.10 deadband, so the wire frame is centred even
            // though the pure IbCodec quantization alone would map it to 139.
            control.turn {
                session.submit(
                    ContinuousSample.Gamepad(GamepadAxes(leftX = 0.09f, leftY = -0.09f, rightX = 0f, rightY = 0f)),
                )
            }
            assertEquals(
                listOf(
                    """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                ),
                writer.bodies(),
            )
            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertFalse(session.hasNonNeutralAxes)

            // 0.10 sits on the edge (not inside) and maps through the linear scale.
            advanceTimeBy(40)
            control.turn {
                session.submit(
                    ContinuousSample.Gamepad(GamepadAxes(leftX = 0.1f, leftY = 0f, rightX = 0f, rightY = 0f)),
                )
            }
            assertEquals(
                """[{"axis":0,"value":140},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                writer.bodies()[1],
            )
            writer.handles[1].completeWritten(atMillis = 40)
            runCurrent()
            assertTrue(session.hasNonNeutralAxes)
        }

    @Test
    fun finishDrainsPendingSamplesAndRejectsFurtherInput() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Pointer(1, 1)) }
            control.turn { session.submit(ContinuousSample.Pointer(2, 2)) }
            control.turn { session.finish(testScheduler.currentTime + 10_000) }
            assertEquals(
                InputAdmission.UNAVAILABLE,
                control.turn { session.submit(ContinuousSample.Pointer(3, 3)) },
            )
            assertTrue(settlements.isEmpty())

            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            advanceTimeBy(40)
            runCurrent()
            assertEquals(listOf("[2,0,1,1,0]", "[2,0,2,2,0]"), writer.bodies())

            writer.handles[1].completeWritten(atMillis = 40)
            runCurrent()
            assertEquals(
                listOf(InputSettlement(InputEnd.DRAINED, null, false)),
                settlements,
            )
        }

    @Test
    fun finishDeadlineExpiresAnUndrainedStream() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Pointer(1, 1)) }
            control.turn { session.finish(testScheduler.currentTime + 1_000) }
            advanceTimeBy(999)
            runCurrent()
            assertTrue(settlements.isEmpty())

            advanceTimeBy(1)
            runCurrent()
            assertEquals(
                listOf(InputSettlement(InputEnd.FAILED, InputFailureReason.UNCONFIRMED, false)),
                settlements,
            )
            // Expiry revokes the in-flight batch synchronously, before any late settlement.
            assertTrue(writer.handles[0].revoked)
            assertTrue(writer.handles[0].released)

            // A late settlement of the expired write changes nothing.
            writer.handles[0].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(1, settlements.size)
        }

    @Test
    fun abortRevokesInFlightAndDropsQueuedWork() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Pointer(1, 1)) }
            runCurrent()
            control.turn { session.submit(ContinuousSample.Pointer(2, 2)) }
            control.turn { session.abort() }
            assertTrue(writer.handles[0].revoked)
            assertEquals(listOf(InputSettlement(InputEnd.ABORTED, null, false)), settlements)

            writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertTrue(writer.handles[0].released)
            assertEquals(1, settlements.size)
            assertEquals(1, writer.batches.size)
        }

    @Test
    fun writeTimeoutWaitsForTheRealSettlement() =
        runTest {
            val control = ControlLoop()
            val writer = FakeWriter()
            val settlements = mutableListOf<InputSettlement>()
            val session = newSession(control, writer, settlements)

            control.turn { session.submit(ContinuousSample.Pointer(1, 1)) }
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
            control.turn { session.submit(ContinuousSample.Pointer(2, 2)) }
            advanceTimeBy(39)
            runCurrent()
            assertEquals(1, writer.batches.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(listOf("[2,0,1,1,0]", "[2,0,2,2,0]"), writer.bodies())
        }

    private companion object {
        const val SESSION_ID = 7L
        const val INTERVAL_MILLIS = 40L
    }
}
