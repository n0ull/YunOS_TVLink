package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.DeviceSelection
import app.tvlink.link.MonotonicClock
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
 * Remote settlement rules: held keys advance only on written down batches (a release that
 * beats the settlement is deferred, a zero-frame revocation suppresses it), mode changes
 * drain and re-centre before CHANGETYPE, and settlements from a replaced IB session under
 * the same selection are discarded.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RcControllerTest {
    private class FakeHandle(
        override val sessionId: Long,
    ) : IbBatchHandle {
        val outcome = CompletableDeferred<IbTransport.WriteResult>()
        override val result: Deferred<IbTransport.WriteResult> get() = outcome
        var revoked = false

        override fun revoke() {
            revoked = true
        }

        override fun release() = Unit

        fun completeWritten(atMillis: Long) {
            outcome.complete(IbTransport.WriteResult.Written(1, atMillis))
        }
    }

    private class FakeWriter(
        var sessionId: Long = SESSION_ID,
    ) {
        val batches = mutableListOf<List<IbCommand>>()
        val handles = mutableListOf<FakeHandle>()

        fun write(
            selectionId: Long,
            commands: List<IbCommand>,
        ): IbBatchAdmission {
            require(selectionId == SELECTION_ID)
            batches += commands
            val handle = FakeHandle(sessionId)
            handles += handle
            return IbBatchAdmission.Accepted(handle)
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
        val writer = FakeWriter()
        val notices = mutableListOf<String>()
        var laneContext =
            DeviceSelection.LaneContext(
                idcReady = true,
                ibReady = true,
                ibVersionCode = 329,
                ibSessionId = SESSION_ID,
            )

        private val immediateControl =
            object : ControlAccess {
                override fun <T> turn(block: () -> T): T = block()
            }

        val controller =
            RcController(
                scope = scope.backgroundScope,
                clock = TestClock(scope),
                control = immediateControl,
                requireTurn = {},
                laneContext = { laneContext },
                writeIbBatch = writer::write,
                writeIdcKey = { _, _ -> app.tvlink.link.IdcWriteAdmission.Unavailable },
                vibrateKeyPress = {},
                notify = { text -> notices += text },
            )

        fun connected(
            selectionId: Long = SELECTION_ID,
            sessionId: Long = SESSION_ID,
        ) {
            writer.sessionId = sessionId
            laneContext = laneContext.copy(ibReady = true, ibSessionId = sessionId)
            controller.onSelectionState(selectionId, sessionId, ibConnected = true)
        }
    }

    @Test
    fun releaseBeforeDownSettlementSendsUpOnlyAfterWritten() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.keyDown(RemoteKey.UP, SELECTION_ID)
            assertEquals(listOf("[1,103,0,0,1]"), fixture.writer.bodies())

            rc.keyUp(RemoteKey.UP)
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

            rc.keyDown(RemoteKey.UP, SELECTION_ID)
            rc.keyUp(RemoteKey.UP)
            fixture.writer.handles[0].outcome.complete(
                IbTransport.WriteResult.NotWritten("Revoked", IbTransport.WriteResult.NoWrite.UNUSABLE),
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

            rc.keyDown(RemoteKey.UP, SELECTION_ID)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            rc.keyUp(RemoteKey.UP)
            assertEquals(listOf("[1,103,0,0,1]", "[1,103,0,0,0]"), fixture.writer.bodies())
        }

    @Test
    fun queueFullDownNotifiesBusyAndSendsNoUp() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.keyDown(RemoteKey.UP, SELECTION_ID)
            rc.keyUp(RemoteKey.UP)
            fixture.writer.handles[0].outcome.complete(
                IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL),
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

            rc.keyDown(RemoteKey.UP, SELECTION_ID)
            fixture.connected(sessionId = SESSION_ID + 1)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            rc.keyUp(RemoteKey.UP)
            assertEquals(1, fixture.writer.batches.size)
        }

    @Test
    fun powerConfirmSendsOneAtomicBatch() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.keyDown(RemoteKey.POWER, SELECTION_ID)
            assertTrue(rc.powerConfirmationPending)
            assertTrue(fixture.writer.batches.isEmpty())

            rc.confirmPower(SELECTION_ID)
            assertEquals(listOf("[1,116,0,0,1]", "[1,116,0,0,0]"), fixture.writer.bodies())
        }

    @Test
    fun gamepadKeysAreIbOnlyWithWireCodes() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.keyDown(RemoteKey.A, SELECTION_ID)
            assertEquals(listOf("[1,306,0,0,1]"), fixture.writer.bodies())
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            rc.keyUp(RemoteKey.A)
            assertEquals(listOf("[1,306,0,0,1]", "[1,306,0,0,0]"), fixture.writer.bodies())

            fixture.laneContext = fixture.laneContext.copy(ibReady = false)
            rc.keyDown(RemoteKey.B, SELECTION_ID)
            assertEquals(2, fixture.writer.batches.size)
            assertTrue(fixture.notices.contains("未连接电视，按键未发送"))
        }

    @Test
    fun joystickAndWheelRequireIbTouchpadSwitchesLocally() =
        runTest {
            val fixture = Fixture(this)
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = 0)
            fixture.controller.onSelectionState(SELECTION_ID, 0, ibConnected = false)
            val rc = fixture.controller

            rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID)
            assertEquals(RemoteMode.KEYPAD, rc.publishedMode)
            assertEquals(RemoteMode.KEYPAD, rc.desiredMode)
            assertTrue(fixture.notices.contains("手柄需要 IB 通道"))

            rc.setMode(RemoteMode.WHEEL, SELECTION_ID)
            assertEquals(RemoteMode.KEYPAD, rc.publishedMode)
            assertTrue(fixture.notices.contains("方向盘需要 IB 通道"))

            rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID)
            assertEquals(RemoteMode.TOUCHPAD, rc.publishedMode)
            assertFalse(rc.pointerEnabled)
            assertTrue(fixture.writer.batches.isEmpty())
        }

    @Test
    fun modeChangeDrainsRecentersThenChangesType() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID)
            assertEquals(RemoteMode.KEYPAD, rc.publishedMode)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)

            rc.joystick(GamepadAxes(1f, 1f, 1f, 1f), release = false, SELECTION_ID)
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()

            rc.setMode(RemoteMode.TOUCHPAD, SELECTION_ID)
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)
            // Neutral frame first, then the type change for the touchpad (default 32).
            assertEquals(3, fixture.writer.batches.size)
            assertEquals(
                """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                fixture.writer.bodies()[2],
            )
            fixture.writer.handles[2].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals("[32]", fixture.writer.bodies()[3])
            fixture.writer.handles[3].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.TOUCHPAD, rc.publishedMode)
            assertTrue(rc.pointerEnabled)
        }

    @Test
    fun reconnectReappliesJoystickIntent() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)

            // The same selection gets a fresh IB session; the handshake reset the TV to 32,
            // so the joystick intent is re-applied with a new CHANGETYPE 1. Production
            // publishes the new session id first with ibConnected = false (CONNECTING),
            // and only later with ibConnected = true once the handshake completes.
            val newSessionId = SESSION_ID + 1
            fixture.writer.sessionId = newSessionId
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = newSessionId)
            rc.onSelectionState(SELECTION_ID, newSessionId, ibConnected = false)
            assertEquals(1, fixture.writer.batches.size)

            fixture.laneContext = fixture.laneContext.copy(ibReady = true)
            rc.onSelectionState(SELECTION_ID, newSessionId, ibConnected = true)
            assertEquals(2, fixture.writer.batches.size)
            assertEquals("[1]", fixture.writer.bodies()[1])
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)
        }

    @Test
    fun reconnectPublishesConnectingFirstAndGatesSticksUntilChangeTypeWritten() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)

            // Real production order on IB reconnect: the new session id is published
            // while still connecting, then published again once the handshake lands.
            val newSessionId = SESSION_ID + 1
            fixture.writer.sessionId = newSessionId
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = newSessionId)
            rc.onSelectionState(SELECTION_ID, newSessionId, ibConnected = false)
            assertEquals(1, fixture.writer.batches.size)
            assertFalse(rc.ibReady)

            fixture.laneContext = fixture.laneContext.copy(ibReady = true)
            rc.onSelectionState(SELECTION_ID, newSessionId, ibConnected = true)
            assertEquals(2, fixture.writer.batches.size)
            assertEquals("[1]", fixture.writer.bodies()[1])

            // Until that CHANGETYPE [1] is confirmed written, stick input (samples and
            // releases alike) must not reach the TV as 296 frames in the default type.
            rc.joystick(GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f), release = false, SELECTION_ID)
            rc.joystick(GamepadAxes(leftX = 0f, leftY = 0f, rightX = 0f, rightY = 0f), release = true, SELECTION_ID)
            assertEquals(2, fixture.writer.batches.size)
            assertTrue(fixture.writer.types().none { it == 296 })

            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)

            rc.joystick(GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f), release = false, SELECTION_ID)
            assertEquals(3, fixture.writer.batches.size)
            assertEquals(
                """[{"axis":0,"value":255},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                fixture.writer.bodies()[2],
            )
        }

    @Test
    fun failedJoystickReapplicationCanBeRetriedBySelectingJoystickAgain() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)

            val newSessionId = SESSION_ID + 1
            fixture.writer.sessionId = newSessionId
            fixture.laneContext = fixture.laneContext.copy(ibReady = false, ibSessionId = newSessionId)
            rc.onSelectionState(SELECTION_ID, newSessionId, ibConnected = false)
            fixture.laneContext = fixture.laneContext.copy(ibReady = true)
            rc.onSelectionState(SELECTION_ID, newSessionId, ibConnected = true)
            assertEquals("[1]", fixture.writer.bodies()[1])

            // The re-application is refused (queue full): the intent stays joystick and
            // the published mode is restored to it, but this session is unconfigured.
            fixture.writer.handles[1].outcome.complete(
                IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.desiredMode)
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)
            assertTrue(fixture.notices.contains("输入正忙，请稍后重试"))

            rc.joystick(GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f), release = false, SELECTION_ID)
            assertEquals(2, fixture.writer.batches.size)

            // Selecting the already-desired joystick mode re-drives the configuration
            // instead of returning early on mode == desiredMode.
            rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID)
            assertEquals(3, fixture.writer.batches.size)
            assertEquals("[1]", fixture.writer.bodies()[2])

            fixture.writer.handles[2].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(RemoteMode.JOYSTICK, rc.publishedMode)

            rc.joystick(GamepadAxes(leftX = 1f, leftY = 0f, rightX = 0f, rightY = 0f), release = false, SELECTION_ID)
            assertEquals(4, fixture.writer.batches.size)
            assertEquals(
                """[{"axis":0,"value":255},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
                fixture.writer.bodies()[3],
            )
        }

    @Test
    fun changedTypeFailureRestoresPublishedIntent() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.setMode(RemoteMode.JOYSTICK, SELECTION_ID)
            fixture.writer.handles[0].outcome.complete(
                IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL),
            )
            runCurrent()
            assertEquals(RemoteMode.KEYPAD, rc.publishedMode)
            assertEquals(RemoteMode.KEYPAD, rc.desiredMode)
            assertTrue(fixture.notices.contains("输入正忙，请稍后重试"))

            // Joystick input is gated by the restored intent.
            rc.joystick(GamepadAxes(1f, 0f, 0f, 0f), release = false, SELECTION_ID)
            assertEquals(1, fixture.writer.batches.size)
        }

    @Test
    fun wheelDragIsReversedBeforeEncoding() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.setMode(RemoteMode.WHEEL, SELECTION_ID)
            fixture.writer.handles[0].completeWritten(atMillis = 0)
            runCurrent()
            rc.wheelMove(5, -3, SELECTION_ID)
            assertEquals("[2,0,-5,3,0]", fixture.writer.bodies()[1])

            rc.wheelClick(SELECTION_ID)
            fixture.writer.handles[1].completeWritten(atMillis = testScheduler.currentTime)
            runCurrent()
            assertEquals(listOf("[1,272,0,0,1]", "[1,272,0,0,0]"), fixture.writer.batches[2].map { it.body })
        }

    @Test
    fun continuousInputOutsideItsModeIsDropped() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.touchpadMove(1, 1, SELECTION_ID)
            rc.wheelMove(1, 1, SELECTION_ID)
            rc.joystick(GamepadAxes(1f, 0f, 0f, 0f), release = false, SELECTION_ID)
            assertTrue(fixture.writer.batches.isEmpty())
        }

    @Test
    fun longPressRepeatAnchorsAtPressTime() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val rc = fixture.controller

            rc.keyDown(RemoteKey.UP, SELECTION_ID)
            advanceTimeBy(499)
            runCurrent()
            assertEquals(1, fixture.writer.batches.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, fixture.writer.batches.size)
            rc.keyUp(RemoteKey.UP)
        }

    private companion object {
        const val SELECTION_ID = 11L
        const val SESSION_ID = 7L
    }
}
