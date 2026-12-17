package app.tvlink.app

import app.tvlink.link.DeviceSelection
import app.tvlink.link.IbWriteAdmission
import app.tvlink.link.IbWriterHandle
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbWriteResult
import app.tvlink.protocol.IdcWriteResult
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
 * Remote settlement rules: held keys advance only on written down batches (a release that
 * beats the settlement is deferred, a zero-frame revocation suppresses it), long-press
 * repeat (500 ms / 100 ms), power confirmation, IB 3.13 fallback to IDC, mode changes
 * draining and re-centring before CHANGETYPE, reconnect re-application, pauseInputs, and
 * modeEpoch gating.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // 按键、模式切换与暂停释放共用同一夹具，按结算规则分节而非拆类。
class RcControllerTest {
    private class FakeHandle(
        override val sessionId: Long,
    ) : IbWriterHandle {
        val outcome = CompletableDeferred<IbWriteResult>()
        override val result: Deferred<IbWriteResult> get() = outcome
        var revoked = false

        override fun revoke() {
            revoked = true
        }

        override fun release() = Unit

        fun completeWritten(atMillis: Long) {
            outcome.complete(IbWriteResult.Written(1, atMillis))
        }
    }

    private class FakeIdcHandle(
        override val selectionId: Long,
        override val idcSessionId: Long = 1L,
    ) : IdcFrameWriterHandle {
        override val result: Deferred<IdcWriteResult> =
            CompletableDeferred(IdcWriteResult.Written(0L))

        override fun revoke() = Unit

        override fun release() = Unit
    }

    private class FakeWriter(
        var sessionId: Long = SESSION_ID,
    ) {
        val batches = mutableListOf<List<IbCommand>>()
        val calls = mutableListOf<Pair<Long, Long>>()
        val handles = mutableListOf<FakeHandle>()
        var busyNext = false

        fun write(
            selectionId: Long,
            ibSessionId: Long,
            commands: List<IbCommand>,
        ): IbWriteAdmission {
            require(selectionId == SELECTION_ID)
            calls += selectionId to ibSessionId
            if (busyNext) {
                busyNext = false
                return IbWriteAdmission.Busy
            }
            batches += commands
            val handle = FakeHandle(sessionId)
            handles += handle
            return IbWriteAdmission.Accepted(handle)
        }

        fun bodies(): List<String> = batches.flatten().map { it.body }

        fun types(): List<Int> = batches.flatten().map { it.type }
    }

    private class TestClock(
        private val scope: TestScope,
    ) : MonotonicClock {
        override fun nowMillis(): Long = scope.testScheduler.currentTime

        override suspend fun sleep(millis: Long) = delay(millis)
    }

    private class Fixture(
        scope: TestScope,
    ) {
        val control = ControlLoop()
        val writer = FakeWriter()
        val notices = mutableListOf<String>()
        val idcKeyCalls = mutableListOf<Int>()
        var laneContext =
            DeviceSelection.LaneContext(
                idcReady = true,
                ibReady = true,
                ibVersionCode = 329,
                ibSessionId = SESSION_ID,
            )

        val controller =
            RcController(
                scope = scope.backgroundScope,
                clock = TestClock(scope),
                control = control,
                laneContext = { laneContext },
                writeIbBatch = writer::write,
                writeIdcKey = { selectionId, keyCode ->
                    idcKeyCalls += keyCode
                    IdcFrameAdmission.Accepted(FakeIdcHandle(selectionId))
                },
                vibrateKeyPress = {},
                notify = { text -> notices += text },
            )

        fun <T> turn(block: () -> T): T = control.turn(block)

        fun connected(
            selectionId: Long = SELECTION_ID,
            sessionId: Long = SESSION_ID,
            ibVersionCode: Int? = laneContext.ibVersionCode,
        ) {
            writer.sessionId = sessionId
            laneContext =
                laneContext.copy(
                    ibReady = true,
                    ibSessionId = sessionId,
                    ibVersionCode = ibVersionCode,
                )
            control.turn { controller.onSelectionState(selectionId) }
        }
    }

    @Test
    fun releaseBeforeDownSettlementSendsUpOnlyAfterWritten() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            assertEquals(listOf("[1,103,0,0,1]"), fixture.writer.bodies())

            fixture.turn { rc.keyUp(RemoteKey.UP) }
            runCurrent()
            assertEquals(1, fixture.writer.batches.size)

            fixture.writer.handles[0].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(listOf("[1,103,0,0,1]", "[1,103,0,0,0]"), fixture.writer.bodies())
        }

    @Test
    fun zeroFrameDownRevocationSuppressesTheDeferredUp() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.turn { rc.keyUp(RemoteKey.UP) }
            fixture.writer.handles[0].outcome.complete(
                IbWriteResult.NotWritten("Revoked", IbWriteResult.NoWrite.UNUSABLE),
            )
            runCurrent()
            assertEquals(1, fixture.writer.batches.size)
        }

    @Test
    fun writtenDownReleasesImmediatelyOnKeyUp() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            fixture.turn { rc.keyUp(RemoteKey.UP) }
            assertEquals(listOf("[1,103,0,0,1]", "[1,103,0,0,0]"), fixture.writer.bodies())
        }

    @Test
    fun pauseInputsCancelsHeldKeyStopsRepeatAndInvalidatesEpoch() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            val epochBeforePause = rc.view.modeEpoch

            fixture.turn { rc.pauseInputs() }
            assertTrue(rc.view.modeEpoch > epochBeforePause)

            // The repeat timer must not survive the pause, and keyUp after pause is a no-op.
            advanceTimeBy(2_000)
            runCurrent()
            fixture.turn { rc.keyUp(RemoteKey.UP) }
            assertEquals(1, fixture.writer.batches.size)
        }

    @Test
    fun pauseInputsDuringInFlightDownSuppressesRepeatAndLateSettlement() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            assertEquals(listOf("[1,103,0,0,1]"), fixture.writer.bodies())

            fixture.turn { rc.pauseInputs() }
            fixture.writer.handles[0].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            advanceTimeBy(2_000)
            runCurrent()
            assertEquals(1, fixture.writer.batches.size)
        }

    @Test
    fun pauseWithJoystickStreamSendsNeutralFrameAndInvalidatesEpoch() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            fixture.turn {
                rc.joystick(GamepadAxes(1f, 1f, 1f, 1f), release = false, SELECTION_ID, rc.modeEpoch)
            }
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            val epochBeforePause = rc.modeEpoch

            // Pause abandons the gesture but must still centre the TV stick.
            fixture.turn { rc.pauseInputs() }
            assertEquals(
                """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                fixture.writer.bodies().last(),
            )
            assertTrue(rc.modeEpoch > epochBeforePause)
        }

    @Test
    fun pauseWithTouchpadStreamAbortsInFlightBatchAndDropsStaleSamples() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            assertEquals(RemoteMode.TOUCHPAD, rc.view.mode)

            val epoch = rc.modeEpoch
            fixture.turn { rc.touchpadMove(5, 5, SELECTION_ID, epoch) }
            val inFlight = fixture.writer.handles[0]

            // Pause aborts the pointer stream: the in-flight batch is revoked and
            // no release frame follows it.
            fixture.turn { rc.pauseInputs() }
            assertTrue(inFlight.revoked)
            val batchesAfterPause = fixture.writer.batches.size
            inFlight.completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(batchesAfterPause, fixture.writer.batches.size)

            // Samples captured before the pause carry the old epoch and never land.
            fixture.turn { rc.touchpadMove(5, 5, SELECTION_ID, epoch) }
            runCurrent()
            assertEquals(batchesAfterPause, fixture.writer.batches.size)
        }

    @Test
    fun queueFullDownNotifiesBusyAndSendsNoUp() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.turn { rc.keyUp(RemoteKey.UP) }
            fixture.writer.handles[0].outcome.complete(
                IbWriteResult.NotWritten("QueueFull", IbWriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()
            assertEquals(listOf("输入正忙，请稍后重试"), fixture.notices)
            assertEquals(1, fixture.writer.batches.size)
        }

    @Test
    fun sessionChangeDiscardsHeldKeySettlement() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.connected(sessionId = SESSION_ID + 1)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            fixture.turn { rc.keyUp(RemoteKey.UP) }
            assertEquals(1, fixture.writer.batches.size)
        }

    @Test
    fun powerConfirmSendsOneAtomicBatchAndDismissClearsPending() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.POWER, SELECTION_ID) }
            assertTrue(rc.view.pendingPowerConfirmation)
            assertTrue(fixture.writer.batches.isEmpty())

            fixture.turn { rc.dismissPower() }
            assertFalse(rc.view.pendingPowerConfirmation)
            assertTrue(fixture.writer.batches.isEmpty())

            fixture.turn { rc.keyDown(RemoteKey.POWER, SELECTION_ID) }
            assertTrue(rc.view.pendingPowerConfirmation)
            fixture.turn { rc.confirmPower(SELECTION_ID) }
            assertFalse(rc.view.pendingPowerConfirmation)
            assertEquals(listOf("[1,116,0,0,1]", "[1,116,0,0,0]"), fixture.writer.bodies())
        }

    @Test
    fun holdingMuteSendsOneClickOnTheSelectedChannel() =
        runTest {
            for (version in listOf(313, 312, null)) {
                val fixture = Fixture(this)
                fixture.connected(ibVersionCode = version)
                fixture.turn { fixture.controller.keyDown(RemoteKey.MUTE, SELECTION_ID) }
                advanceTimeBy(800)
                fixture.turn { fixture.controller.keyUp(RemoteKey.MUTE) }

                if (version == 313) {
                    val batch = fixture.writer.batches.single()
                    assertEquals(listOf("[1,113,0,0,1]", "[1,113,0,0,0]"), batch.map { it.body })
                    assertTrue(fixture.idcKeyCalls.isEmpty())
                } else {
                    assertTrue(fixture.writer.batches.isEmpty())
                    assertEquals(listOf(164), fixture.idcKeyCalls)
                }
            }
        }

    @Test
    fun ib313KeysFallBackToIdcBelowVersionGateAndUseIbAtGate() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(ibVersionCode = 312)
            val rc = fixture.controller

            // Below IB 3.13 (313), OK and POWER fall back to IDC while UP stays on IB.
            fixture.turn { rc.keyDown(RemoteKey.OK, SELECTION_ID) }
            assertEquals(listOf(23), fixture.idcKeyCalls)
            assertTrue(fixture.writer.batches.isEmpty())

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            assertEquals(listOf("[1,103,0,0,1]"), fixture.writer.bodies())
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            fixture.turn { rc.keyUp(RemoteKey.UP) }

            fixture.turn { rc.keyDown(RemoteKey.POWER, SELECTION_ID) }
            fixture.turn { rc.confirmPower(SELECTION_ID) }
            assertEquals(listOf(23, 26), fixture.idcKeyCalls)

            // At IB 3.13, OK and POWER travel over IB.
            fixture.connected(sessionId = SESSION_ID + 1, ibVersionCode = 313)
            fixture.turn { rc.keyDown(RemoteKey.OK, SELECTION_ID) }
            assertEquals("[1,28,0,0,1]", fixture.writer.bodies().last())

            fixture.turn { rc.keyDown(RemoteKey.POWER, SELECTION_ID) }
            fixture.turn { rc.confirmPower(SELECTION_ID) }
            assertEquals(
                listOf("[1,116,0,0,1]", "[1,116,0,0,0]"),
                fixture.writer.batches
                    .last()
                    .map { it.body },
            )
            assertEquals(listOf(23, 26), fixture.idcKeyCalls)
        }

    @Test
    fun gamepadKeysAreIbOnlyWithWireCodes() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.A, SELECTION_ID) }
            assertEquals(listOf("[1,306,0,0,1]"), fixture.writer.bodies())
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            fixture.turn { rc.keyUp(RemoteKey.A) }
            assertEquals(listOf("[1,306,0,0,1]", "[1,306,0,0,0]"), fixture.writer.bodies())

            fixture.laneContext = fixture.laneContext.copy(ibReady = false)
            fixture.turn { rc.keyDown(RemoteKey.B, SELECTION_ID) }
            assertEquals(2, fixture.writer.batches.size)
            assertTrue(fixture.idcKeyCalls.isEmpty())
            assertTrue(fixture.notices.contains("当前连接不可用"))
        }

    private fun TestScope.gamepad(): Fixture {
        val fixture = Fixture(this)
        fixture.connected()
        fixture.turn { fixture.controller.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
        fixture.writer.handles
            .single()
            .completeWritten(atMillis = 0)
        runCurrent()
        return fixture
    }

    @Test
    fun gamepadHoldsDirectionsAndButtonsWithoutRepeatingOrCancellingEachOther() =
        runTest {
            val fixture = gamepad()
            val rc = fixture.controller
            val writer = fixture.writer
            fixture.turn {
                rc.keyDown(RemoteKey.RIGHT, SELECTION_ID)
                rc.keyDown(RemoteKey.A, SELECTION_ID)
                rc.keyDown(RemoteKey.A, SELECTION_ID)
                rc.keyDown(RemoteKey.LB, SELECTION_ID)
                rc.keyUp(RemoteKey.A)
            }
            writer.handles[2].completeWritten(0)
            writer.handles[3].outcome.complete(IbWriteResult.NotWritten("Revoked", IbWriteResult.NoWrite.UNUSABLE))
            writer.handles[1].completeWritten(0)
            advanceTimeBy(900)
            fixture.turn {
                rc.keyUp(RemoteKey.LB)
                rc.keyUp(RemoteKey.RIGHT)
                rc.keyUp(RemoteKey.A)
            }
            assertEquals(
                listOf("[1]", "[1,106,0,0,1]", "[1,306,0,0,1]", "[1,308,0,0,1]", "[1,306,0,0,0]", "[1,106,0,0,0]"),
                writer.bodies(),
            )
        }

    @Test
    fun gamepadRapidRepressKeepsBothEdgesAndPauseReleasesOnce() =
        runTest {
            val fixture = gamepad()
            val rc = fixture.controller
            val writer = fixture.writer
            fixture.turn {
                rc.keyDown(RemoteKey.A, SELECTION_ID)
                rc.keyUp(RemoteKey.A)
                rc.keyDown(RemoteKey.A, SELECTION_ID)
                rc.keyDown(RemoteKey.LT, SELECTION_ID)
            }
            writer.handles[1].completeWritten(0)
            writer.handles[2].completeWritten(0)
            runCurrent()
            fixture.turn { rc.pauseInputs() }
            writer.handles[3].completeWritten(0)
            runCurrent()
            fixture.turn { rc.keyUp(RemoteKey.LT) }
            assertEquals(
                listOf(
                    "[1]",
                    "[1,306,0,0,1]",
                    "[1,306,0,0,0]",
                    "[1,306,0,0,1]",
                    "[1,310,0,0,1]",
                    "[1,306,0,0,0]",
                    "[1,310,0,0,0]",
                ),
                writer.bodies(),
            )
        }

    @Test
    fun gamepadModeChangeWaitsForDownAndReleasesBeforeChangeType() =
        runTest {
            val fixture = gamepad()
            val rc = fixture.controller
            val writer = fixture.writer
            fixture.turn {
                rc.keyDown(RemoteKey.LEFT, SELECTION_ID)
                rc.keyDown(RemoteKey.START, SELECTION_ID)
                rc.setMode(RemoteMode.KEYPAD, SELECTION_ID)
                rc.keyUp(RemoteKey.LEFT)
                rc.keyDown(RemoteKey.A, SELECTION_ID)
            }
            writer.handles[2].completeWritten(0)
            runCurrent()
            assertEquals(3, writer.batches.size)
            writer.handles[1].completeWritten(0)
            runCurrent()
            assertEquals(listOf("[1,105,0,0,0]", "[1,312,0,0,0]", "[32]"), writer.batches.last().map { it.body })
            writer.handles.last().completeWritten(0)
            runCurrent()
            assertEquals(RemoteMode.KEYPAD, rc.view.mode)
        }

    @Test
    fun gamepadRetriesBusyReleaseWhenAnotherKeySettles() =
        runTest {
            val fixture = gamepad()
            val rc = fixture.controller
            val writer = fixture.writer
            fixture.turn {
                rc.keyDown(RemoteKey.A, SELECTION_ID)
                rc.keyDown(RemoteKey.B, SELECTION_ID)
            }
            writer.handles[1].completeWritten(0)
            runCurrent()
            writer.busyNext = true
            fixture.turn { rc.keyUp(RemoteKey.A) }
            assertEquals(3, writer.batches.size)
            writer.handles[2].completeWritten(0)
            runCurrent()
            assertEquals("[1,306,0,0,0]", writer.bodies().last())
            fixture.turn { rc.keyUp(RemoteKey.B) }
            assertEquals("[1,305,0,0,0]", writer.bodies().last())
        }

    @Test
    fun gamepadSessionReplacementDiscardsOldPressesAndGatesButtons() =
        runTest {
            val fixture = gamepad()
            val rc = fixture.controller
            val writer = fixture.writer
            fixture.turn { rc.keyDown(RemoteKey.A, SELECTION_ID) }
            fixture.connected(sessionId = SESSION_ID + 1)
            fixture.turn { rc.keyDown(RemoteKey.A, SELECTION_ID) }
            writer.handles[1].completeWritten(0)
            writer.handles[2].completeWritten(0)
            runCurrent()
            fixture.turn { rc.keyUp(RemoteKey.A) }
            assertEquals(listOf("[1]", "[1,306,0,0,1]", "[1]"), writer.bodies())
        }

    @Test
    fun joystickRequiresIbButTouchpadSwitchesLocally() =
        runTest {
            val fixture = Fixture(this)
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = 0)
            fixture.turn { fixture.controller.onSelectionState(SELECTION_ID) }
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            assertEquals(RemoteMode.KEYPAD, rc.view.mode)
            assertEquals(listOf("请先重连遥控通道"), fixture.notices)

            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            assertEquals(RemoteMode.TOUCHPAD, rc.view.mode)
            assertFalse(rc.view.pointerEnabled)
            assertTrue(fixture.writer.batches.isEmpty())
        }

    @Test
    fun modeChangeDrainsRecentersThenChangesType() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            assertEquals(RemoteMode.KEYPAD, rc.view.mode)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            fixture.turn {
                rc.joystick(GamepadAxes(1f, 1f, 1f, 1f), release = false, SELECTION_ID, rc.modeEpoch)
            }
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)
            // Neutral frame first, then the type change for touchpad (default 32), in order.
            assertEquals(3, fixture.writer.batches.size)
            assertEquals(
                listOf(
                    """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                    "[32]",
                ),
                fixture.writer.batches[2].map { it.body },
            )
            fixture.writer.handles[2].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.TOUCHPAD, rc.view.mode)
            assertTrue(rc.view.pointerEnabled)
        }

    @Test
    fun reconnectPublishesConnectingFirstAndGatesSticksUntilChangeTypeWritten() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            val newSessionId = SESSION_ID + 1
            fixture.writer.sessionId = newSessionId
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = newSessionId)
            fixture.turn { rc.onSelectionState(SELECTION_ID) }
            assertEquals(1, fixture.writer.batches.size)
            assertFalse(rc.view.ibReady)

            fixture.laneContext = fixture.laneContext.copy(ibReady = true)
            fixture.turn { rc.onSelectionState(SELECTION_ID) }
            assertEquals(2, fixture.writer.batches.size)
            assertEquals("[1]", fixture.writer.bodies()[1])

            // Until that CHANGETYPE [1] is confirmed written, stick input (samples and
            // releases alike) must not reach the TV as 296 frames in the default type.
            fixture.turn {
                rc.joystick(
                    GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f),
                    release = false,
                    SELECTION_ID,
                    rc.modeEpoch,
                )
            }
            fixture.turn {
                rc.joystick(
                    GamepadAxes(leftX = 0f, leftY = 0f, rightX = 0f, rightY = 0f),
                    release = true,
                    SELECTION_ID,
                    rc.modeEpoch,
                )
            }
            assertEquals(2, fixture.writer.batches.size)
            assertTrue(fixture.writer.types().none { it == 296 })

            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            fixture.turn {
                rc.joystick(
                    GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f),
                    release = false,
                    SELECTION_ID,
                    rc.modeEpoch,
                )
            }
            assertEquals(3, fixture.writer.batches.size)
            assertEquals(
                """[{"axis":0,"value":255},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                fixture.writer.bodies()[2],
            )
        }

    @Test
    fun failedJoystickReapplicationGatesSticksUntilReconfigured() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            val newSessionId = SESSION_ID + 1
            fixture.writer.sessionId = newSessionId
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = newSessionId)
            fixture.turn { rc.onSelectionState(SELECTION_ID) }
            fixture.laneContext = fixture.laneContext.copy(ibReady = true)
            fixture.turn { rc.onSelectionState(SELECTION_ID) }
            assertEquals("[1]", fixture.writer.bodies()[1])

            // The re-application is refused (queue full): this session stays unconfigured
            // and gates stick frames until CHANGETYPE [1] succeeds.
            fixture.writer.handles[1].outcome.complete(
                IbWriteResult.NotWritten("QueueFull", IbWriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)
            assertTrue(fixture.notices.contains("输入正忙，请稍后重试"))

            fixture.turn {
                rc.joystick(
                    GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f),
                    release = false,
                    SELECTION_ID,
                    rc.modeEpoch,
                )
            }
            assertEquals(2, fixture.writer.batches.size)

            // Re-running selection state re-drives CHANGETYPE [1] on the unconfigured session.
            fixture.turn { rc.onSelectionState(SELECTION_ID) }
            assertEquals(3, fixture.writer.batches.size)
            assertEquals("[1]", fixture.writer.bodies()[2])

            fixture.writer.handles[2].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            fixture.turn {
                rc.joystick(
                    GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f),
                    release = false,
                    SELECTION_ID,
                    rc.modeEpoch,
                )
            }
            assertEquals(4, fixture.writer.batches.size)
            assertEquals(
                """[{"axis":0,"value":255},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                fixture.writer.bodies()[3],
            )
        }

    @Test
    fun changedTypeFailureKeepsPublishedModeAndAllowsRetry() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            fixture.writer.handles[0].outcome.complete(
                IbWriteResult.NotWritten("QueueFull", IbWriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()
            assertEquals(RemoteMode.KEYPAD, rc.view.mode)
            assertTrue(fixture.notices.contains("输入正忙，请稍后重试"))

            // Joystick input is gated while published mode stays KEYPAD.
            fixture.turn {
                rc.joystick(GamepadAxes(1f, 0f, 0f, 0f), release = false, SELECTION_ID, rc.modeEpoch)
            }
            assertEquals(1, fixture.writer.batches.size)

            // Retrying setMode(JOYSTICK) sends a fresh CHANGETYPE [1].
            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            assertEquals(2, fixture.writer.batches.size)
            assertEquals("[1]", fixture.writer.bodies()[1])
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)
        }

    @Test
    fun uncertainChangeTypeFailureNotifiesUnconfirmedAndKeepsPublishedMode() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            // A Failed outcome (unlike NotWritten) may already have (partly) reached
            // the TV, so the notice must not claim the switch was never sent.
            fixture.writer.handles[0].outcome.complete(
                IbWriteResult.Failed(0, "SocketClosed"),
            )
            runCurrent()
            assertEquals(RemoteMode.KEYPAD, rc.view.mode)
            assertEquals(listOf("操作结果未确认"), fixture.notices)

            // The transition is cleared, so retrying sends a fresh CHANGETYPE [1].
            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            assertEquals(2, fixture.writer.batches.size)
            assertEquals("[1]", fixture.writer.bodies()[1])
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)
        }

    @Test
    fun continuousInputOutsideItsModeIsDropped() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.touchpadMove(1, 1, SELECTION_ID, rc.modeEpoch) }
            fixture.turn { rc.touchpadClick(SELECTION_ID, rc.modeEpoch) }
            fixture.turn {
                rc.joystick(GamepadAxes(1f, 0f, 0f, 0f), release = false, SELECTION_ID, rc.modeEpoch)
            }
            assertTrue(fixture.writer.batches.isEmpty())
        }

    @Test
    fun longPressRepeatFiresAt500msThenEvery100ms() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            advanceTimeBy(499)
            runCurrent()
            assertEquals(1, fixture.writer.batches.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, fixture.writer.batches.size)
            fixture.writer.handles[1].completeWritten(atMillis = 500)
            runCurrent()

            advanceTimeBy(99)
            runCurrent()
            assertEquals(2, fixture.writer.batches.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(3, fixture.writer.batches.size)
            fixture.writer.handles[2].completeWritten(atMillis = 600)
            runCurrent()

            fixture.turn { rc.keyUp(RemoteKey.UP) }
            assertEquals(4, fixture.writer.batches.size)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(4, fixture.writer.batches.size)
        }

    @Test
    fun idcLongPressRepeatFiresAt500msThenEvery100ms() =
        runTest {
            val fixture = Fixture(this)
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = 0)
            fixture.turn { fixture.controller.onSelectionState(SELECTION_ID) }
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            assertEquals(listOf(19), fixture.idcKeyCalls)

            advanceTimeBy(499)
            runCurrent()
            assertEquals(1, fixture.idcKeyCalls.size)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, fixture.idcKeyCalls.size)

            advanceTimeBy(100)
            runCurrent()
            assertEquals(3, fixture.idcKeyCalls.size)

            fixture.turn { rc.keyUp(RemoteKey.UP) }
            advanceTimeBy(500)
            runCurrent()
            assertEquals(3, fixture.idcKeyCalls.size)
        }

    @Test
    fun lateWrittenDownFromReplacedSessionNeverReleasesOntoTheNewSession() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            // Down on the first session, released before its settlement lands.
            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.turn { rc.keyUp(RemoteKey.UP) }
            assertEquals(1, fixture.writer.batches.size)

            // The same selection reconnects on a fresh IB session, then the old down
            // settles Written: the deferred release must not be sent on the new session.
            fixture.connected(sessionId = SESSION_ID + 1)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(1, fixture.writer.batches.size)
            assertTrue(fixture.writer.calls.all { it == (SELECTION_ID to SESSION_ID) })
        }

    @Test
    fun nonNeutralAxesSurviveQueueFullReleaseTerminationIntoTheNextModeSwitch() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            fixture.turn {
                rc.joystick(GamepadAxes(1f, 0f, 0f, 0f), release = false, SELECTION_ID, rc.modeEpoch)
            }
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            // The release is refused QUEUE_FULL, which terminates the stream while the TV
            // still holds the non-neutral axes from the written sample.
            fixture.turn {
                rc.joystick(GamepadAxes(0f, 0f, 0f, 0f), release = true, SELECTION_ID, rc.modeEpoch)
            }
            fixture.writer.handles[2].outcome.complete(
                IbWriteResult.NotWritten("QueueFull", IbWriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()
            assertEquals(3, fixture.writer.batches.size)

            // The next mode switch sees no live stream, but must still re-centre before CHANGETYPE.
            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            assertEquals(4, fixture.writer.batches.size)
            assertEquals(
                listOf(
                    """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                    "[32]",
                ),
                fixture.writer.batches[3].map { it.body },
            )
            fixture.writer.handles[3].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.TOUCHPAD, rc.view.mode)
        }

    @Test
    fun staleModeEpochSamplesAndReleasesAreDropped() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            // Touchpad: a sample captured before an IB session change is stale under it.
            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            val touchpadEpoch = rc.modeEpoch
            fixture.turn { rc.touchpadMove(4, 4, SELECTION_ID, touchpadEpoch) }
            fixture.writer.handles[0].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            fixture.connected(sessionId = SESSION_ID + 1)
            val afterTouchpadReconnect = fixture.writer.batches.size
            fixture.turn { rc.touchpadMove(9, 9, SELECTION_ID, touchpadEpoch) }
            fixture.turn { rc.touchpadClick(SELECTION_ID, touchpadEpoch) }
            assertEquals(afterTouchpadReconnect, fixture.writer.batches.size)
            fixture.turn { rc.touchpadMove(1, 1, SELECTION_ID, rc.modeEpoch) }
            assertEquals(afterTouchpadReconnect + 1, fixture.writer.batches.size)
            fixture.writer.handles
                .last()
                .completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            // Joystick: a release captured before the reconnect must not land afterwards.
            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            fixture.writer.handles
                .last()
                .completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            fixture.turn {
                rc.joystick(GamepadAxes(1f, 0f, 0f, 0f), release = false, SELECTION_ID, rc.modeEpoch)
            }
            fixture.writer.handles
                .last()
                .completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            val joystickEpoch = rc.modeEpoch
            fixture.connected(sessionId = SESSION_ID + 2)
            // Reconnecting re-applies the joystick intent with a fresh CHANGETYPE [1].
            assertEquals("[1]", fixture.writer.bodies().last())
            fixture.writer.handles
                .last()
                .completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            val afterJoystickReconnect = fixture.writer.batches.size
            fixture.turn {
                rc.joystick(GamepadAxes(0f, 0f, 0f, 0f), release = true, SELECTION_ID, joystickEpoch)
            }
            assertEquals(afterJoystickReconnect, fixture.writer.batches.size)
            fixture.turn {
                rc.joystick(GamepadAxes(0f, 0f, 0f, 0f), release = true, SELECTION_ID, rc.modeEpoch)
            }
            assertEquals(afterJoystickReconnect + 1, fixture.writer.batches.size)
        }

    @Test
    fun timedOutDownWaitsForRealSettlementBeforeDeferredUp() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.turn { rc.keyUp(RemoteKey.UP) }

            // The bounded wait expires and revokes, but must not fabricate a
            // certain NotWritten: no up is sent (or suppressed) on a guess.
            advanceTimeBy(3_000)
            runCurrent()
            assertEquals(1, fixture.writer.batches.size)
            assertTrue(fixture.writer.handles[0].revoked)

            fixture.writer.handles[0].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(listOf("[1,103,0,0,1]", "[1,103,0,0,0]"), fixture.writer.bodies())
        }

    @Test
    fun timedOutDownFromReplacedSessionNeverReleasesOntoTheNewSession() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.turn { rc.keyUp(RemoteKey.UP) }
            advanceTimeBy(3_000)
            runCurrent()

            fixture.connected(sessionId = SESSION_ID + 1)
            fixture.writer.handles[0].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            assertEquals(1, fixture.writer.batches.size)
            assertTrue(fixture.writer.calls.all { it == (SELECTION_ID to SESSION_ID) })
        }

    @Test
    fun queueFullNeutralKeepsNonNeutralFactUntilRetryRecentres() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)

            fixture.turn {
                rc.joystick(GamepadAxes(1f, 0f, 0f, 0f), release = false, SELECTION_ID, rc.modeEpoch)
            }
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            fixture.turn {
                rc.joystick(GamepadAxes(0f, 0f, 0f, 0f), release = true, SELECTION_ID, rc.modeEpoch)
            }
            fixture.writer.handles[2].outcome.complete(
                IbWriteResult.NotWritten("QueueFull", IbWriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()

            // The required neutral+CHANGETYPE batch is refused Busy while this session
            // stays alive in DeviceLink: published mode unchanged, axes fact preserved.
            fixture.writer.busyNext = true
            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.view.mode)
            assertEquals(3, fixture.writer.batches.size)

            // Retrying the switch sends neutral before CHANGETYPE [32].
            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            assertEquals(4, fixture.writer.batches.size)
            assertEquals(
                listOf(
                    """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                    "[32]",
                ),
                fixture.writer.batches[3].map { it.body },
            )
            fixture.writer.handles[3].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.TOUCHPAD, rc.view.mode)
        }

    @Test
    fun modeSwitchCancelsHeldRepeatKeyAndStopsRepeats() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            fixture.turn { rc.keyDown(RemoteKey.UP, SELECTION_ID) }
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            advanceTimeBy(500)
            runCurrent()
            assertEquals(2, fixture.writer.batches.size)
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            fixture.turn { rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID) }
            assertEquals(RemoteMode.TOUCHPAD, rc.view.mode)

            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(2, fixture.writer.bodies().count { it == "[1,103,0,0,1]" })
        }

    private companion object {
        const val SELECTION_ID = 11L
        const val SESSION_ID = 7L
    }
}
