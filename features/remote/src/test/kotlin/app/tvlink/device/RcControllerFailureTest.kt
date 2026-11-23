package app.tvlink.device

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IbAccess
import app.tvlink.connection.IbAppObservation
import app.tvlink.connection.IbContext
import app.tvlink.connection.IbSessionRef
import app.tvlink.connection.IbWriteResult
import app.tvlink.connection.IbWriter
import app.tvlink.connection.IbWriterAdmission
import app.tvlink.connection.IbWriterAvailability
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.SelectedTarget
import app.tvlink.connection.WriterAdmission
import app.tvlink.proto.ib.IbCommand
import app.tvlink.proto.ib.IbConst
import app.tvlink.proto.idc.IdcModuleKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class RcControllerFailureTest {
    @Test
    fun bothClickEntrypointsReportZeroFramesWithoutKillingIb() =
        runBlocking {
            for (isContinuous in listOf(false, true)) {
                withRemote {
                    val input = remote.state.value.input
                    if (isContinuous) startStream()
                    ib.results.addLast(IbWriteResult.NotWritten(IbWriteResult.NoWrite.QUEUE_FULL))
                    assertEquals(RemoteAdmission.ACCEPTED, remote.mouseClick(input))
                    assertEquals(2, nextWrite().size)

                    if (isContinuous) remote.finishInput(input)
                    awaitState { it.failure != null }
                    assertEquals(
                        RemoteFailureReason.NOT_SENT,
                        remote.state.value.failure
                            ?.reason,
                    )
                    assertTrue(ib.inputLosses.isEmpty())
                    assertTrue(remote.state.value.isIbReady)
                    assertEquals(RemoteAdmission.ACCEPTED, remote.mouseMove(remote.state.value.input, 1, 2))
                    assertEquals(IbConst.PROTO_MOUSE, nextWrite().single().type)
                }
            }
        }

    @Test
    fun zeroFrameModeChangeKeepsTheConfiguredModeAcrossReconnect() =
        runBlocking {
            withRemote {
                ib.results.addLast(IbWriteResult.NotWritten(IbWriteResult.NoWrite.TIMED_OUT))
                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.JOYSTICK))
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.failure != null }
                assertEquals(
                    RemoteFailureReason.NOT_SENT,
                    remote.state.value.failure
                        ?.reason,
                )
                assertTrue(remote.state.value.isIbReady)

                killIbSession()
                replaceIbSession()
                awaitState { it.isIbReady }
                assertEquals(RemoteMode.KEYPAD, remote.state.value.mode)
                assertTrue(ib.writes.tryReceive().isFailure)

                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.JOYSTICK))
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.mode == RemoteMode.JOYSTICK && it.isIbReady }
            }
        }

    @Test
    fun zeroFrameReconfigurationCanRetryTheModeAlreadyDisplayed() =
        runBlocking {
            withRemote {
                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.JOYSTICK))
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.mode == RemoteMode.JOYSTICK && it.isIbReady }

                killIbSession()
                ib.results.addLast(IbWriteResult.NotWritten(IbWriteResult.NoWrite.QUEUE_FULL))
                replaceIbSession()
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.failure?.reason == RemoteFailureReason.NOT_SENT }
                assertFalse(remote.state.value.isIbReady)
                assertEquals(RemoteMode.JOYSTICK, remote.state.value.mode)
                assertEquals(
                    RemoteAdmission.STALE,
                    remote.joystick(remote.state.value.input, GamepadAxes(leftX = 0.4f)),
                )

                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.JOYSTICK))
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.isIbReady && !it.isModeChanging }
            }
        }

    @Test
    fun acceptedModeIntentSurvivesARealSessionLoss() =
        runBlocking {
            withRemote {
                ib.results.addLast(IbWriteResult.NotWritten(IbWriteResult.NoWrite.SESSION_UNAVAILABLE))
                ib.holdWrites()
                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.JOYSTICK))
                nextWrite()
                killIbSession()
                awaitState { it.input.session == null }
                ib.releaseWrites()
                awaitState { it.failure?.reason == RemoteFailureReason.NOT_SENT }

                replaceIbSession()
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.mode == RemoteMode.JOYSTICK && it.isIbReady }
            }
        }

    @Test
    fun modeRejectedByAnAlreadyRevokedSessionIsNotReplayedOnReconnect() =
        runBlocking {
            withRemote {
                val oldSession = checkNotNull(remote.state.value.input.session)
                ib.loseSession(oldSession)
                assertEquals(RemoteAdmission.UNAVAILABLE, setMode(RemoteMode.JOYSTICK))

                replaceIbSession()
                awaitState { it.isIbReady && it.input.session != oldSession }
                assertEquals(RemoteMode.KEYPAD, remote.state.value.mode)
                assertTrue(ib.writes.tryReceive().isFailure)
            }
        }

    @Test
    fun revokedSessionDoesNotLookLikeADrainTimeoutWhileConnectionObservationLags() =
        runBlocking {
            withRemote {
                startStream()
                val input = remote.state.value.input
                assertEquals(RemoteAdmission.ACCEPTED, remote.mouseMove(input, 2, 3))
                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.JOYSTICK))

                ib.loseSession(checkNotNull(input.session))
                clock.time.value = 3_000
                awaitState { !it.isModeChanging }
                assertNull(remote.state.value.failure)
                assertTrue(ib.writes.tryReceive().isFailure)

                replaceIbSession()
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.isIbReady && it.mode == RemoteMode.JOYSTICK }
            }
        }

    @Test
    fun sessionLostDuringDrainDoesNotTurnAnUnsubmittedModeCommandIntoAFailure() =
        runBlocking {
            withRemote {
                val input = remote.state.value.input
                ib.holdWrites()
                assertEquals(RemoteAdmission.ACCEPTED, remote.mouseMove(input, 2, 3))
                nextWrite()
                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.JOYSTICK))

                ib.loseSession(checkNotNull(input.session))
                ib.releaseWrites()
                awaitState { !it.isModeChanging }
                assertNull(remote.state.value.failure)
                assertTrue(ib.writes.tryReceive().isFailure)

                replaceIbSession()
                assertEquals(IbConst.REQ_CHANGETYPE, nextWrite().single().type)
                awaitState { it.isIbReady && it.mode == RemoteMode.JOYSTICK }
            }
        }

    @Test
    fun independentAndStreamClicksKeepTheirActualResultsAfterSessionLoss() =
        runBlocking {
            val outcomes =
                listOf(
                    IbWriteResult.NotWritten(IbWriteResult.NoWrite.SESSION_UNAVAILABLE) to RemoteFailureReason.NOT_SENT,
                    IbWriteResult.Unconfirmed to RemoteFailureReason.UNCONFIRMED,
                )
            for (isContinuous in listOf(false, true)) {
                for ((receipt, reason) in outcomes) {
                    withRemote {
                        if (isContinuous) startStream()
                        ib.holdWrites()
                        ib.results.addLast(receipt)
                        assertEquals(RemoteAdmission.ACCEPTED, remote.mouseClick(remote.state.value.input))
                        assertEquals(2, nextWrite().size)

                        killIbSession()
                        awaitState { it.input.session == null }
                        ib.releaseWrites()

                        val failure = checkNotNull(awaitState { it.failure != null }.failure)
                        assertEquals(reason, failure.reason)
                        assertEquals(1L, failure.selectionId)
                        assertEquals(1L, failure.sequence)
                    }
                }
            }
        }

    @Test
    fun revokedTargetSuppressesSettlementsEvenBeforeTheConnectionChangeIsProcessed() =
        runBlocking {
            for (isContinuous in listOf(false, true)) {
                withRemote {
                    if (isContinuous) startStream()
                    val input = remote.state.value.input
                    ib.holdWrites()
                    ib.results.addLast(IbWriteResult.Unconfirmed)
                    assertEquals(RemoteAdmission.ACCEPTED, remote.mouseClick(input))
                    nextWrite()
                    if (isContinuous) remote.finishInput(input)

                    isTargetPermitted = false
                    ib.releaseWrites()

                    assertNull(remote.state.value.failure)
                    assertEquals(input.session, remote.state.value.input.session)
                    assertTrue(ib.inputLosses.isEmpty())
                }
            }
        }

    @Test
    fun simultaneousWriteAndDrainTimeoutSettleOnce() =
        runBlocking {
            withRemote {
                val input = remote.state.value.input
                ib.holdWrites()
                ib.results.addLast(IbWriteResult.NotWritten(IbWriteResult.NoWrite.TIMED_OUT))
                assertEquals(RemoteAdmission.ACCEPTED, remote.mouseMove(input, 1, 1))
                nextWrite()
                assertEquals(RemoteAdmission.ACCEPTED, remote.setMode(RemoteMode.TOUCHPAD, input.selectionId))
                clock.time.value = 3_000
                ib.releaseWrites()

                val settled = awaitState { !it.isModeChanging && it.failure != null }
                assertEquals(RemoteMode.KEYPAD, settled.mode)
                assertEquals(RemoteFailureReason.NOT_SENT, settled.failure?.reason)
                assertEquals(1L, settled.failure?.sequence)
                assertTrue(settled.isIbReady)
                assertTrue(ib.inputLosses.isEmpty())
            }
        }

    @Test
    fun motionModeIsRejectedWhenSensorIsUnavailableWithoutSendingChangeType() =
        runBlocking {
            withRemote(hasMotionSensor = false) {
                assertEquals(RemoteAdmission.UNAVAILABLE, setMode(RemoteMode.MOTION))
                assertTrue(ib.writes.tryReceive().isFailure)
                assertEquals(RemoteMode.KEYPAD, remote.state.value.mode)
                assertEquals(
                    RemoteFailureReason.NOT_SENT,
                    remote.state.value.failure
                        ?.reason,
                )
                assertEquals(
                    RemoteAdmission.UNAVAILABLE,
                    remote.motion(remote.state.value.input, SensorKind.ACCELEROMETER, 1f, 0f, 0f),
                )
            }
        }

    @Test
    fun motionModeIsAcceptedWhenSensorAndIbAreAvailable() =
        runBlocking {
            withRemote(hasMotionSensor = true) {
                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.MOTION))
                val cmd = nextWrite().single()
                assertEquals(IbConst.REQ_CHANGETYPE, cmd.type)
                assertEquals("[${IbConst.CHANGETYPE_MOTIONPAD}]", cmd.body)
                awaitState { it.mode == RemoteMode.MOTION && it.isIbReady }
            }
        }

    @Test
    fun touchpadModeCanBeSelectedWithoutIbWhilePointerInputStaysStale() =
        runBlocking {
            withRemote {
                killIbSession()
                awaitState { it.input.session == null }

                assertEquals(RemoteAdmission.ACCEPTED, setMode(RemoteMode.TOUCHPAD))
                assertEquals(RemoteMode.TOUCHPAD, remote.state.value.mode)
                assertEquals(RemoteAdmission.STALE, remote.mouseMove(remote.state.value.input, 3, 4))
                assertEquals(RemoteAdmission.STALE, remote.mouseClick(remote.state.value.input))
                assertEquals(RemoteAdmission.UNAVAILABLE, setMode(RemoteMode.WHEEL))
                assertEquals(RemoteAdmission.UNAVAILABLE, setMode(RemoteMode.JOYSTICK))
            }
        }

    private suspend fun withRemote(
        hasMotionSensor: Boolean = true,
        action: suspend RemoteFixture.() -> Unit,
    ) {
        val fixture = RemoteFixture(hasMotionSensor)
        try {
            fixture.action()
        } finally {
            fixture.remote.destroy()
            fixture.remote.awaitStopped()
        }
    }
}

private class RemoteFixture(
    hasMotionSensor: Boolean = true,
) {
    private val initialSession = IbSessionRef(selectionId = 1, connectionId = 7)
    val ib = ScriptedIb()
    val clock = RemoteTestClock()
    var isTargetPermitted = true
    private val changes = MutableStateFlow(change(initialSession))

    @Suppress("InjectDispatcher")
    val remote =
        RcController(
            UnusedIdc(),
            ib,
            changes,
            Dispatchers.Unconfined,
            clock,
            permitsTarget = { selectionId -> isTargetPermitted && selectionId == initialSession.selectionId },
            hasMotionSensor = hasMotionSensor,
        )

    fun setMode(mode: RemoteMode) = remote.setMode(mode, initialSession.selectionId)

    suspend fun awaitState(condition: (RemoteState) -> Boolean) = withTimeout(5_000) { remote.state.first(condition) }

    suspend fun nextWrite() = withTimeout(5_000) { ib.writes.receive() }

    suspend fun startStream() {
        assertEquals(RemoteAdmission.ACCEPTED, remote.mouseMove(remote.state.value.input, 1, 1))
        assertEquals(IbConst.PROTO_MOUSE, nextWrite().single().type)
    }

    fun killIbSession() {
        ib.loseSession(checkNotNull(changes.value.ib.session))
        changes.value = change(null)
    }

    fun replaceIbSession() {
        changes.value = change(initialSession.copy(connectionId = initialSession.connectionId + 1))
    }

    private fun change(ibSession: IbSessionRef?): ConnectionChange {
        val target = DeviceTarget(ip = "127.0.0.1")
        return ConnectionChange(
            SelectionSnapshot(
                selectionId = initialSession.selectionId,
                target = target,
                ib = ChannelStatus(phase = ChannelPhase.READY, hasBeenReady = true),
            ),
            IdcContext(),
            IbContext(
                target = SelectedTarget(initialSession.selectionId, target),
                session = ibSession,
                version = 329,
            ),
        )
    }
}

private class ScriptedIb : IbAccess {
    val results = ArrayDeque<IbWriteResult>()
    val inputLosses = mutableListOf<IbSessionRef>()
    val writes = Channel<List<IbCommand>>(Channel.UNLIMITED)
    private val deadSessions = mutableSetOf<IbSessionRef>()
    private var gate: CompletableDeferred<Unit>? = null

    override fun writer(session: IbSessionRef): IbWriterAdmission {
        if (session in deadSessions) return IbWriterAdmission.Unavailable
        return IbWriterAdmission.Created(ScriptedWriter(session))
    }

    override fun reportInputLoss(session: IbSessionRef) {
        if (deadSessions.add(session)) inputLosses += session
    }

    override fun observeCurrentApp(sink: (IbAppObservation) -> Unit): AutoCloseable = AutoCloseable { }

    fun holdWrites() {
        gate = CompletableDeferred()
    }

    fun releaseWrites() {
        gate?.complete(Unit)
    }

    fun loseSession(session: IbSessionRef) {
        deadSessions.add(session)
    }

    private inner class ScriptedWriter(
        private val session: IbSessionRef,
    ) : IbWriter {
        private var isActive = true

        override fun availability() =
            when {
                session in deadSessions -> IbWriterAvailability.SESSION_UNAVAILABLE
                !isActive -> IbWriterAvailability.WRITER_REVOKED
                else -> IbWriterAvailability.READY
            }

        override suspend fun writeBatch(
            commands: List<IbCommand>,
            timeoutMillis: Long,
        ): IbWriteResult {
            val result = results.removeFirstOrNull() ?: IbWriteResult.Written
            val barrier = gate
            check(writes.trySend(commands).isSuccess)
            barrier?.await()
            if (result == IbWriteResult.Unconfirmed) loseSession(session)
            return result
        }

        override fun revoke() {
            isActive = false
        }
    }
}

private class UnusedIdc : IdcAccess {
    override fun observeCommands(
        types: Set<Int>,
        sink: (CommandObservation) -> Unit,
    ): AutoCloseable = AutoCloseable { }

    override fun observeModule(
        key: IdcModuleKey,
        sink: (ModuleObservation) -> Unit,
    ): AutoCloseable = AutoCloseable { }

    override fun writer(session: IdcSessionRef): WriterAdmission = WriterAdmission.Unavailable

    override fun suspectUnresponsive(session: IdcSessionRef) = Unit
}
