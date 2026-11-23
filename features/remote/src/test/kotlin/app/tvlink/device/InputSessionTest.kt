package app.tvlink.device

import app.tvlink.connection.IbWriteResult
import app.tvlink.connection.IbWriteResult.NoWrite
import app.tvlink.connection.IbWriter
import app.tvlink.connection.IbWriterAvailability
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.ib.IbCommand
import app.tvlink.proto.ib.IbConst
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class InputSessionTest {
    @Test
    fun deltaCoalescesWithoutMovingAcrossTheClick() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(5, 6)))
                assertEquals("[2,0,5,6,0]", writer.next().single().body)

                input.submit(ContinuousSample.Pointer(1, 2))
                input.submit(ContinuousSample.Pointer(2, 3))
                val down = IbCommand(IbConst.PROTO_MOUSE, "down")
                val up = IbCommand(IbConst.PROTO_MOUSE, "up")
                assertEquals(RemoteAdmission.ACCEPTED, input.click(down, up))
                input.submit(ContinuousSample.Pointer(8, 9))
                clock.time.value = 39
                assertNull(writer.observed.tryReceive().getOrNull())

                clock.time.value = 40
                assertEquals("[2,0,3,5,0]", writer.next().single().body)
                assertEquals(listOf(down, up), writer.next())
                clock.time.value = 80
                assertEquals("[2,0,8,9,0]", writer.next().single().body)
                input.finish(3_080)
                assertEquals(InputSettlement(InputEnd.DRAINED, null, false), input.settlement())
            } finally {
                input.abort()
            }
        }

    @Test
    fun fullInputQueueRejectsNewSegmentsAndKeepsAcceptedClicks() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val releaseWrite = CompletableDeferred<Unit>()
            writer.gate = releaseWrite
            val input = InputSession(writer, clock, this) { _, _ -> }
            val down = IbCommand(IbConst.PROTO_MOUSE, "down")
            val up = IbCommand(IbConst.PROTO_MOUSE, "up")
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(1, 1)))
                assertEquals("[2,0,1,1,0]", writer.next().single().body)
                repeat(64) {
                    assertEquals(RemoteAdmission.ACCEPTED, input.click(down, up))
                }

                assertEquals(RemoteAdmission.BUSY, input.click(down, up))
                assertEquals(RemoteAdmission.BUSY, input.submit(ContinuousSample.Pointer(2, 2)))
                input.finish(3_000)
                releaseWrite.complete(Unit)

                repeat(64) {
                    assertEquals(listOf(down, up), writer.next())
                }
                assertEquals(InputSettlement(InputEnd.DRAINED, null, false), input.settlement())
                assertNull(writer.observed.tryReceive().getOrNull())
            } finally {
                releaseWrite.complete(Unit)
                input.abort()
            }
        }

    @Test
    fun pointerAdditionOverflowLeavesThePendingDeltaIntact() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val releaseWrite = CompletableDeferred<Unit>()
            writer.gate = releaseWrite
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(1, 1)))
                writer.next()
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(7, Int.MAX_VALUE)))
                assertEquals(RemoteAdmission.INVALID_INPUT, input.submit(ContinuousSample.Pointer(1, 1)))
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(2, -1)))

                releaseWrite.complete(Unit)
                assertEquals(40L, withTimeout(2_000) { clock.waits.receive() })
                clock.time.value = 40
                assertEquals("[2,0,9,${Int.MAX_VALUE - 1},0]", writer.next().single().body)
                input.finish(3_040)
                assertEquals(InputSettlement(InputEnd.DRAINED, null, false), input.settlement())
            } finally {
                releaseWrite.complete(Unit)
                input.abort()
            }
        }

    @Test
    fun gamepadMappingAndMotionRatesCanBeVerifiedWithoutTheApplicationOrUi() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                input.submit(ContinuousSample.Gamepad(GamepadAxes(0.049f, -1f, 1f, 0f)))
                val axes = writer.next().single()
                assertEquals(
                    """[{"axis":0,"value":128},{"axis":1,"value":0},{"axis":2,"value":255},{"axis":5,"value":128}]""",
                    axes.body,
                )
                input.submit(ContinuousSample.Motion(SensorKind.ACCELEROMETER, 1f, 2f, 3f))
                assertEquals("[2000,-4000,3000]", writer.next().single().body)
                input.submit(ContinuousSample.Motion(SensorKind.ACCELEROMETER, 2f, 3f, 4f))
                input.submit(ContinuousSample.Motion(SensorKind.ACCELEROMETER, 3f, 4f, 5f))
                clock.time.value = 50
                assertEquals("[6000,-8000,5000]", writer.next().single().body)
            } finally {
                input.abort()
            }
        }

    @Test
    fun throttleWaitRechecksAnIndependentSampleWithoutCrossingAnEdge() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                val accel = ContinuousSample.Motion(SensorKind.ACCELEROMETER, 1f, 2f, 3f)
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(accel))
                assertEquals(IbConst.PROTO_G_SENSOR, writer.next().single().type)
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(accel.copy(x = 2f)))
                assertEquals(50L, withTimeout(2_000) { clock.waits.receive() })

                clock.time.value = 10
                val gyro = ContinuousSample.Motion(SensorKind.GYROSCOPE, 1f, 2f, 3f)
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(gyro))
                assertEquals(IbConst.PROTO_GYRO_SENSOR, writer.next().single().type)

                val down = IbCommand(IbConst.PROTO_MOUSE, "down")
                val up = IbCommand(IbConst.PROTO_MOUSE, "up")
                assertEquals(RemoteAdmission.ACCEPTED, input.click(down, up))
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(1, 2)))
                clock.time.value = 50
                assertEquals("[4000,-4000,3000]", writer.next().single().body)
                assertEquals(listOf(down, up), writer.next())
                assertEquals("[2,0,1,2,0]", writer.next().single().body)
            } finally {
                input.abort()
            }
        }

    @Test
    fun notWrittenSampleKeepsTheConnectionAndTheSessionContinues() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                writer.nextResult = IbWriteResult.NotWritten(NoWrite.QUEUE_FULL)
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(5, 6)))
                assertEquals("[2,0,5,6,0]", writer.next().single().body)

                // 丢帧照常推进该类别的发送截止：worker 等待到 40，而不是立刻重发这一帧。
                clock.time.value = 20
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(1, 2)))
                assertEquals(40L, withTimeout(2_000) { clock.waits.receive() })
                assertNull(writer.observed.tryReceive().getOrNull())

                clock.time.value = 40
                assertEquals("[2,0,1,2,0]", writer.next().single().body)
                assertEquals(IbWriterAvailability.READY, writer.availability())
            } finally {
                input.abort()
            }
        }

    @Test
    fun theDeadlineAfterASuccessfulWriteComesFromTheSessionClock() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            val writeGate = CompletableDeferred<Unit>()
            writer.gate = writeGate
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(5, 6)))
                assertEquals("[2,0,5,6,0]", writer.next().single().body)

                clock.time.value = 20
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(1, 2)))
                writeGate.complete(Unit)
                assertEquals(60L, withTimeout(2_000) { clock.waits.receive() })
            } finally {
                writeGate.complete(Unit)
                input.abort()
            }
        }

    @Test
    fun notWrittenClickKeepsTheStreamAndThePendingRecenterIsStillWritten() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val settlements = mutableListOf<InputSettlement>()
            val input = InputSession(writer, clock, this) { _, settlement -> settlements.add(settlement) }
            val clickGate = CompletableDeferred<Unit>()
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f))))
                writer.next()

                writer.nextResult = IbWriteResult.NotWritten(NoWrite.QUEUE_FULL)
                writer.gate = clickGate
                val down = IbCommand(IbConst.PROTO_MOUSE, "down")
                val up = IbCommand(IbConst.PROTO_MOUSE, "up")
                assertEquals(RemoteAdmission.ACCEPTED, input.click(down, up))
                writer.next()

                // 回中帧先排进队列，再放掉点击帧的失败：点击丢失不能连带丢掉已排队的回中。
                assertEquals(RemoteAdmission.ACCEPTED, input.release(GamepadAxes()))
                clickGate.complete(Unit)

                // 点击帧没写出后继续排空：随后的回中帧照常写出，电视侧不会停在非中立值。
                assertEquals(neutralGamepadCommand(), writer.next().single())

                input.finish(3_000)
                val expected = InputSettlement(InputEnd.DRAINED, RemoteFailureReason.NOT_SENT, false)
                assertEquals(expected, input.settlement())
                assertEquals(listOf(expected), settlements)
            } finally {
                clickGate.complete(Unit)
                input.abort()
            }
        }

    @Test
    fun aRecenterThatDidNotWritePreservesTheOutstandingRecenter() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f))))
                writer.next()

                writer.nextResult = IbWriteResult.NotWritten(NoWrite.QUEUE_FULL)
                assertEquals(RemoteAdmission.ACCEPTED, input.release(GamepadAxes()))
                assertEquals(neutralGamepadCommand(), writer.next().single())
                assertEquals(InputSettlement(InputEnd.FAILED, RemoteFailureReason.NOT_SENT, true), input.settlement())
            } finally {
                input.abort()
            }
        }

    @Test
    fun aRecenterThatDidNotWriteWhenAlreadyNeutralAllowsDrain() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                writer.nextResult = IbWriteResult.NotWritten(NoWrite.QUEUE_FULL)
                assertEquals(RemoteAdmission.ACCEPTED, input.release(GamepadAxes()))
                assertEquals(neutralGamepadCommand(), writer.next().single())

                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Gamepad(GamepadAxes(0.049f))))
                assertEquals(neutralGamepadCommand(), writer.next().single())
                input.finish(3_000)
                assertEquals(InputSettlement(InputEnd.DRAINED, RemoteFailureReason.NOT_SENT, false), input.settlement())
            } finally {
                input.abort()
            }
        }

    @Test
    fun releasingOnlyTheLeftStickLeavesTheRightStickNonNeutral() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                val held = GamepadAxes(leftX = 1f, rightX = -1f)
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Gamepad(held)))
                writer.next()

                assertEquals(RemoteAdmission.ACCEPTED, input.release(held.copy(leftX = 0f)))
                assertEquals(
                    """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":0},{"axis":5,"value":128}]""",
                    writer.next().single().body,
                )
                input.finish(3_000)
                assertEquals(InputSettlement(InputEnd.DRAINED, null, true), input.settlement())
            } finally {
                input.abort()
            }
        }

    @Test
    fun revocationKeepsTheInFlightBatchOutcomeAndDiscardsTheRest() =
        runBlocking {
            checkRevocation(IbWriteResult.Written, InputSettlement(InputEnd.REVOKED, null, false))
            checkRevocation(
                IbWriteResult.NotWritten(NoWrite.SESSION_UNAVAILABLE),
                InputSettlement(InputEnd.REVOKED, RemoteFailureReason.NOT_SENT, false),
            )
            checkRevocation(
                IbWriteResult.Unconfirmed,
                InputSettlement(InputEnd.FAILED, RemoteFailureReason.UNCONFIRMED, false),
            )
        }

    private suspend fun checkRevocation(
        receipt: IbWriteResult,
        expected: InputSettlement,
    ) = coroutineScope {
        val clock = InputClock()
        val writer = RecordingWriter()
        val settlements = mutableListOf<InputSettlement>()
        val input = InputSession(writer, clock, this) { _, settlement -> settlements.add(settlement) }
        val inFlight = CompletableDeferred<Unit>()
        writer.nextResult = receipt
        writer.gate = inFlight
        try {
            assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(5, 6)))
            writer.next()
            assertEquals(RemoteAdmission.ACCEPTED, input.release(GamepadAxes()))
            input.abort()
            assertEquals(RemoteAdmission.STALE, input.submit(ContinuousSample.Pointer(2, 0)))
            assertTrue(settlements.isEmpty())

            inFlight.complete(Unit)
            assertEquals(expected, input.settlement())
            assertEquals(listOf(expected), settlements)
            assertNull(writer.observed.tryReceive().getOrNull())
            assertEquals(IbWriterAvailability.WRITER_REVOKED, writer.availability())
        } finally {
            inFlight.complete(Unit)
            input.abort()
        }
    }

    @Test
    fun aDrainDeadlineCanExpireBeforeTheNextSampleIsDue() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f))))
                writer.next()

                clock.time.value = 10
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Gamepad(GamepadAxes())))
                assertEquals(40L, withTimeout(2_000) { clock.waits.receive() })
                input.finish(25)
                assertEquals(25L, withTimeout(2_000) { clock.waits.receive() })

                clock.time.value = 25
                assertEquals(InputSettlement(InputEnd.FAILED, RemoteFailureReason.NOT_SENT, true), input.settlement())
                assertNull(writer.observed.tryReceive().getOrNull())
            } finally {
                input.abort()
            }
        }

    @Test
    fun aWriteAtTheDrainDeadlineSettlesOnceWithTheConnectionReceipt() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val settlements = mutableListOf<InputSettlement>()
            val input = InputSession(writer, clock, this) { _, settlement -> settlements.add(settlement) }
            val firstGate = CompletableDeferred<Unit>()
            val recenterGate = CompletableDeferred<Unit>()
            writer.gate = firstGate
            try {
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Gamepad(GamepadAxes(leftX = 1f))))
                assertEquals(3_000L, writer.nextAttempt().timeoutMillis)

                clock.time.value = 10
                assertEquals(RemoteAdmission.ACCEPTED, input.release(GamepadAxes()))
                input.finish(25)
                writer.nextResult = IbWriteResult.NotWritten(NoWrite.TIMED_OUT)
                writer.gate = recenterGate
                firstGate.complete(Unit)

                val recenter = writer.nextAttempt()
                assertEquals(listOf(neutralGamepadCommand()), recenter.commands)
                assertEquals(15L, recenter.timeoutMillis)
                clock.time.value = 25
                recenterGate.complete(Unit)

                val expected = InputSettlement(InputEnd.FAILED, RemoteFailureReason.NOT_SENT, true)
                assertEquals(expected, input.settlement())
                assertEquals(listOf(expected), settlements)
            } finally {
                firstGate.complete(Unit)
                recenterGate.complete(Unit)
                input.abort()
            }
        }

    @Test
    fun anUnexpectedWriteExceptionSettlesAsUnconfirmed() =
        runBlocking {
            val clock = InputClock()
            val writer = RecordingWriter()
            val input = InputSession(writer, clock, this) { _, _ -> }
            try {
                writer.nextException = IllegalStateException("Injected")
                assertEquals(RemoteAdmission.ACCEPTED, input.submit(ContinuousSample.Pointer(5, 6)))
                writer.next()
                assertEquals(
                    InputSettlement(InputEnd.FAILED, RemoteFailureReason.UNCONFIRMED, false),
                    input.settlement(),
                )
                assertEquals(IbWriterAvailability.WRITER_REVOKED, writer.availability())
            } finally {
                input.abort()
            }
        }
}

private suspend fun InputSession.settlement(): InputSettlement = withTimeout(2_000) { awaitDrained() }

private class InputClock : MonotonicClock {
    val time = MutableStateFlow(0L)
    val waits = Channel<Long>(Channel.CONFLATED)

    override fun now(): Long = time.value

    override suspend fun waitUntil(deadline: Long) {
        waits.trySend(deadline)
        time.first { it >= deadline }
    }
}

private class RecordingWriter : IbWriter {
    data class Attempt(
        val commands: List<IbCommand>,
        val timeoutMillis: Long,
    )

    val observed = Channel<Attempt>(8)
    var nextResult: IbWriteResult? = null
    var nextException: Exception? = null
    var gate: CompletableDeferred<Unit>? = null
    private var isActive = true

    override fun availability() = if (isActive) IbWriterAvailability.READY else IbWriterAvailability.WRITER_REVOKED

    override suspend fun writeBatch(
        commands: List<IbCommand>,
        timeoutMillis: Long,
    ): IbWriteResult {
        val receipt = nextResult.also { nextResult = null }
        val error = nextException.also { nextException = null }
        val pending = gate.also { gate = null }
        observed.send(Attempt(commands, timeoutMillis))
        pending?.await()
        if (error != null) throw error
        return receipt ?: IbWriteResult.Written
    }

    override fun revoke() {
        isActive = false
    }

    suspend fun next(): List<IbCommand> = nextAttempt().commands

    suspend fun nextAttempt(): Attempt = withTimeout(2_000) { observed.receive() }
}
