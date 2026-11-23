package app.tvlink.connection

import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.ChannelPhase
import app.tvlink.device.ConnectionChannel
import app.tvlink.device.DeviceTarget
import app.tvlink.device.InitialResult
import app.tvlink.device.RetryOutcome
import app.tvlink.proto.ib.IbCommand
import app.tvlink.proto.ib.IbConst
import app.tvlink.proto.idc.IdcConst
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ConnectionChannelsTest {
    @Test
    fun firstFailuresStopAndManualSuccessPreservesTheFirstResult() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                peers.idcPlan.add(false)
                peers.ibPlan.add(false)
                val clock = TestConnectionClock()
                val driver = ConnectionDriver(peers.idc.localPort, clock, ibPort = peers.ib.localPort)
                try {
                    driver.select(DeviceTarget("127.0.0.1", ibVer = "9.99", ibSid = "discovery-only"))
                    await {
                        driver.source.state.value.let {
                            it.idc.phase == ChannelPhase.UNAVAILABLE &&
                                it.ib.phase == ChannelPhase.UNAVAILABLE
                        }
                    }
                    assertEquals(null, driver.source.state.value.ibVersion)
                    assertEquals(InitialResult.FAILED, driver.source.state.value.idc.initialResult)
                    assertEquals(InitialResult.FAILED, driver.source.state.value.ib.initialResult)
                    assertTrue(!driver.source.state.value.idc.hasBeenReady)
                    assertTrue(!driver.source.state.value.ib.hasBeenReady)
                    clock.advance(60_000)
                    assertEquals(null, peers.idcAccepted.poll(100, TimeUnit.MILLISECONDS))
                    assertEquals(null, peers.ibAccepted.poll(100, TimeUnit.MILLISECONDS))
                    driver.retry(ConnectionChannel.IDC)
                    driver.retry(ConnectionChannel.IB)
                    await {
                        driver.source.state.value.let {
                            it.idc.phase == ChannelPhase.READY &&
                                it.ib.phase == ChannelPhase.READY
                        }
                    }
                    assertEquals(InitialResult.FAILED, driver.source.state.value.idc.initialResult)
                    assertEquals(InitialResult.FAILED, driver.source.state.value.ib.initialResult)
                    assertTrue(driver.source.state.value.idc.hasBeenReady)
                    assertTrue(driver.source.state.value.ib.hasBeenReady)
                    assertEquals("3.29", driver.source.state.value.ibVersion)
                    assertEquals(1, driver.remembered.size, "the first accepted channel remembers the selection once")
                    driver.retry(ConnectionChannel.IB)
                    assertEquals(
                        RetryOutcome.ALREADY_READY,
                        driver.source.state.value.retryFeedback
                            ?.outcome,
                    )
                    assertEquals(2, peers.ibAttempts.get())
                } finally {
                    driver.destroy()
                }
            }
        }

    @Test
    fun ibRecoversAfterOneSecondThenFiveAndRejectsOldSessionFaults() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val clock = TestConnectionClock()
                val driver = ConnectionDriver(peers.idc.localPort, clock, ibPort = peers.ib.localPort)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    await { driver.source.changes.value.ib.session != null }
                    val old = checkNotNull(driver.source.changes.value.ib.session)
                    peers.ibPlan.add(false)
                    peers.ibVersion = "3.10"
                    peers.ibSockets.last().close()
                    await { driver.source.state.value.ib.phase == ChannelPhase.WAITING_TO_RETRY }
                    assertEquals(null, driver.source.state.value.ibVersion)
                    assertEquals(1_100, driver.source.state.value.ib.retryAt)
                    clock.advance(999)
                    assertEquals(1, peers.ibAttempts.get())
                    clock.advance(1)
                    await {
                        peers.ibAttempts.get() == 2 &&
                            driver.source.state.value.ib.phase == ChannelPhase.WAITING_TO_RETRY
                    }
                    assertEquals(6_100, driver.source.state.value.ib.retryAt)
                    clock.advance(4_999)
                    assertEquals(2, peers.ibAttempts.get())
                    clock.advance(1)
                    await { driver.source.state.value.ib.phase == ChannelPhase.READY }
                    val fresh = checkNotNull(driver.source.changes.value.ib.session)
                    assertNotEquals(old, fresh)
                    assertEquals(310, driver.source.changes.value.ib.version)
                    assertEquals("3.10", driver.source.state.value.ibVersion)
                    assertEquals(old.selectionId, fresh.selectionId)
                    assertEquals(InitialResult.SUCCEEDED, driver.source.state.value.ib.initialResult)
                    driver.source.ibAccess.reportInputLoss(old)
                    assertEquals(fresh, driver.source.changes.value.ib.session)
                    assertEquals(IbWriterAdmission.Unavailable, driver.source.ibAccess.writer(old))
                    val writer = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(fresh)).writer
                    assertEquals(
                        IbWriteResult.Written,
                        writer.writeBatch(listOf(IbCommand(IbConst.PROTO_MOUSE, "[2,0,1,0,0]")), WRITE_TIMEOUT),
                    )
                    writer.revoke()
                    assertEquals(
                        IbWriteResult.NotWritten(IbWriteResult.NoWrite.WRITER_REVOKED),
                        writer.writeBatch(listOf(IbCommand(IbConst.PROTO_MOUSE, "[2,0,1,0,0]")), WRITE_TIMEOUT),
                    )
                    val next = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(fresh)).writer
                    assertEquals(
                        IbWriteResult.Written,
                        next.writeBatch(listOf(IbCommand(IbConst.PROTO_MOUSE, "[2,0,2,0,0]")), WRITE_TIMEOUT),
                    )
                    next.revoke()
                    assertEquals(1, peers.idcAttempts.get(), "IB recovery must not rebuild the healthy IDC")
                } finally {
                    driver.destroy()
                }
            }
        }

    @Test
    fun idcRecoveryKeepsItsOrdinalWhenManuallyAdvancedAndStopsAfterTwoFailures() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val clock = TestConnectionClock()
                val driver = ConnectionDriver(peers.idc.localPort, clock, ibPort = peers.ib.localPort)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    await {
                        driver.source.state.value.let {
                            it.idc.phase == ChannelPhase.READY &&
                                it.ib.phase == ChannelPhase.READY
                        }
                    }
                    peers.idcAccepted.clear()
                    peers.idcPlan.add(false)
                    peers.idcPlan.add(false)
                    peers.idcSockets.last().close()
                    await { driver.source.state.value.idc.phase == ChannelPhase.WAITING_TO_RETRY }
                    assertEquals(5_100, driver.source.state.value.idc.retryAt)
                    clock.advance(4_999)
                    assertEquals(1, peers.idcAttempts.get())
                    clock.advance(1)
                    await {
                        peers.idcAttempts.get() == 2 &&
                            driver.source.state.value.idc.phase == ChannelPhase.WAITING_TO_RETRY
                    }
                    assertEquals(20_100, driver.source.state.value.idc.retryAt)
                    driver.retry(ConnectionChannel.IDC)
                    assertEquals(
                        RetryOutcome.STARTED,
                        driver.source.state.value.retryFeedback
                            ?.outcome,
                    )
                    await {
                        peers.idcAttempts.get() == 3 && driver.source.state.value.idc.phase == ChannelPhase.UNAVAILABLE
                    }
                    clock.advance(60_000)
                    assertEquals(null, peers.idcAccepted.poll(100, TimeUnit.MILLISECONDS))
                    peers.idcPlan.add(false)
                    driver.retry(ConnectionChannel.IDC)
                    await {
                        peers.idcAttempts.get() == 4 && driver.source.state.value.idc.phase == ChannelPhase.UNAVAILABLE
                    }
                    assertEquals(
                        null,
                        driver.source.state.value.idc.retryAt,
                        "a failed independent manual attempt must not open an automatic cycle",
                    )
                    driver.retry(ConnectionChannel.IDC)
                    await { driver.source.state.value.idc.phase == ChannelPhase.READY }
                    assertEquals(InitialResult.SUCCEEDED, driver.source.state.value.idc.initialResult)
                    assertEquals(1, peers.ibAttempts.get())
                } finally {
                    driver.destroy()
                }
            }
        }

    @Test
    fun connectingRetryIsBusyAndTheOtherChannelCanStillFinish() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                peers.releaseIdc = CountDownLatch(1)
                val driver = ConnectionDriver(peers.idc.localPort, ibPort = peers.ib.localPort)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    await { driver.source.state.value.ib.phase == ChannelPhase.READY }
                    assertEquals(ChannelPhase.CONNECTING, driver.source.state.value.idc.phase)
                    driver.retry(ConnectionChannel.IDC)
                    assertEquals(
                        RetryOutcome.BUSY,
                        driver.source.state.value.retryFeedback
                            ?.outcome,
                    )
                    assertEquals(1, peers.idcAttempts.get())
                    peers.releaseIdc.countDown()
                    await { driver.source.state.value.idc.phase == ChannelPhase.READY }
                    assertEquals(1, peers.ibAttempts.get())
                    assertEquals(1, driver.remembered.size)
                } finally {
                    peers.releaseIdc.countDown()
                    driver.destroy()
                }
            }
        }

    @Test
    fun closingWritersRemainChargedAndTwoRetainedIbConnectionsDelayTheNextAttempt() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val driver = ConnectionDriver(peers.idc.localPort, ibPort = peers.ib.localPort)
                val entered = LinkedBlockingQueue<CountDownLatch>()
                val release = CopyOnWriteArrayList<CountDownLatch>()
                driver.beforeIbWrite {
                    val gate = CountDownLatch(1)
                    release.add(gate)
                    entered.add(gate)
                    while (gate.count > 0) {
                        try {
                            gate.await()
                        } catch (
                            _: InterruptedException,
                        ) {
                            // Deliberately non-returning native work.
                        }
                    }
                }
                try {
                    driver.select(DeviceTarget("127.0.0.1", name = "A"))
                    await { driver.source.changes.value.ib.session != null }
                    val first = checkNotNull(driver.source.changes.value.ib.session)
                    val writers =
                        List(8) { assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(first)).writer }
                    val blocked =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            writers.first().writeBatch(listOf(IbCommand(IbConst.PROTO_MOUSE, "[2,0,1,0,0]")), 30_000)
                        }
                    val releaseFirst = checkNotNull(entered.poll(2, TimeUnit.SECONDS))
                    writers.first().revoke()
                    assertEquals(IbWriterAdmission.Busy, driver.source.ibAccess.writer(first))
                    writers.drop(1).forEach { it.revoke() }
                    driver.select(DeviceTarget("127.0.0.1", name = "B"))
                    await {
                        driver.source.changes.value.ib.session
                            ?.selectionId == driver.source.state.value.selectionId
                    }
                    val second = checkNotNull(driver.source.changes.value.ib.session)
                    val secondWriter = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(second)).writer
                    val secondBlocked =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            secondWriter.writeBatch(listOf(IbCommand(IbConst.PROTO_MOUSE, "[2,0,2,0,0]")), 30_000)
                        }
                    checkNotNull(entered.poll(2, TimeUnit.SECONDS))
                    driver.select(DeviceTarget("127.0.0.1", name = "C"))
                    assertEquals(ChannelPhase.RETIRING, driver.source.state.value.ib.phase)
                    await { driver.source.state.value.idc.phase == ChannelPhase.READY }
                    assertEquals(2, peers.ibAttempts.get())
                    driver.beforeIbWrite { }
                    releaseFirst.countDown()
                    withTimeout(2_000) { blocked.await() }
                    await { driver.source.state.value.ib.phase == ChannelPhase.READY }
                    assertEquals(3, peers.ibAttempts.get())
                    val fresh = checkNotNull(driver.source.changes.value.ib.session)
                    driver.source.ibAccess.reportInputLoss(second)
                    assertEquals(fresh, driver.source.changes.value.ib.session)
                    assertIs<CloseReport.Failed>(driver.close(SystemMonotonicClock.now() + 100))
                    release.forEach { it.countDown() }
                    secondWriter.revoke()
                    withTimeout(2_000) { secondBlocked.await() }
                    assertEquals(
                        CloseReport.Closed,
                        withTimeout(3_000) { driver.close(SystemMonotonicClock.now() + 2_000) },
                    )
                } finally {
                    release.forEach { it.countDown() }
                    driver.destroy()
                }
            }
        }

    @Test
    fun cancellingAfterAPermittedPrefixRevokesTheExactIbAndKeepsItsUnstoppedWriterCharged() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val driver = ConnectionDriver(peers.idc.localPort, ibPort = peers.ib.localPort)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val frames = AtomicInteger()
                driver.beforeIbWrite {
                    if (frames.incrementAndGet() == 2) {
                        entered.countDown()
                        while (release.count > 0) {
                            try {
                                release.await()
                            } catch (_: InterruptedException) {
                            }
                        }
                    }
                }
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    await { driver.source.changes.value.ib.session != null }
                    val old = checkNotNull(driver.source.changes.value.ib.session)
                    val writer = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(old)).writer
                    val writing =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            writer.writeBatch(
                                listOf(
                                    IbCommand(IbConst.PROTO_MOUSE, "[1,28,0,0,1]"),
                                    IbCommand(IbConst.PROTO_MOUSE, "[1,28,0,0,0]"),
                                ),
                                WRITE_TIMEOUT,
                            )
                        }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    writing.cancelAndJoin()
                    assertEquals(IbWriterAvailability.SESSION_UNAVAILABLE, writer.availability())
                    assertEquals(IbWriterAdmission.Unavailable, driver.source.ibAccess.writer(old))
                    await { driver.source.state.value.ib.phase == ChannelPhase.WAITING_TO_RETRY }
                    assertIs<CloseReport.Failed>(driver.close(SystemMonotonicClock.now() + 100))
                    release.countDown()
                    assertEquals(
                        CloseReport.Closed,
                        withTimeout(3_000) { driver.close(SystemMonotonicClock.now() + 2_000) },
                    )
                } finally {
                    release.countDown()
                    driver.destroy()
                }
            }
        }

    @Test
    fun timingOutBeforeTheSecondBatchGetsAnyPermitKeepsTheIb() = settleSecondBatchBeforeItsPermit(isTimedOut = true)

    @Test
    fun cancellingBeforeTheSecondBatchGetsAnyPermitKeepsTheIb() = settleSecondBatchBeforeItsPermit(isTimedOut = false)

    private fun settleSecondBatchBeforeItsPermit(isTimedOut: Boolean) =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val clock = TestConnectionClock()
                val driver = ConnectionDriver(peers.idc.localPort, clock, ibPort = peers.ib.localPort)
                val gate = WriteGate()
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    await { driver.source.changes.value.ib.session != null }
                    val session = checkNotNull(driver.source.changes.value.ib.session)
                    val writer = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(session)).writer
                    val initial = IbCommand(IbConst.PROTO_MOUSE, "[2,0,1,0,0]")
                    assertEquals(IbWriteResult.Written, writer.writeBatch(listOf(initial), WRITE_TIMEOUT))
                    assertEquals(initial, peers.ibInputs.poll(2, TimeUnit.SECONDS))

                    driver.beforeIbWrite(gate::hold)
                    val blocked =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            writer.writeBatch(listOf(initial.copy(body = "[2,0,2,0,0]")), WRITE_TIMEOUT)
                        }
                    gate.awaitEntry()
                    if (isTimedOut) {
                        clock.advance(WRITE_TIMEOUT)
                        assertEquals(
                            IbWriteResult.NotWritten(IbWriteResult.NoWrite.TIMED_OUT),
                            withTimeout(3_000) { blocked.await() },
                        )
                    } else {
                        blocked.cancelAndJoin()
                    }
                    assertEquals(IbWriterAvailability.WRITER_REVOKED, writer.availability())
                    val holders =
                        List(7) { assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(session)).writer }
                    assertEquals(IbWriterAdmission.Busy, driver.source.ibAccess.writer(session))
                    holders.forEach { it.revoke() }

                    gate.close()
                    val next = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(session)).writer
                    val later = initial.copy(body = "[2,0,3,0,0]")
                    assertEquals(
                        IbWriteResult.Written,
                        withTimeout(3_000) { next.writeBatch(listOf(later), WRITE_TIMEOUT) },
                    )
                    assertEquals(later, peers.ibInputs.poll(2, TimeUnit.SECONDS))
                    assertEquals(session, driver.source.changes.value.ib.session)
                    next.revoke()
                } finally {
                    gate.close()
                    driver.destroy()
                }
            }
        }

    @Test
    fun timingOutAfterAPermitRevokesTheIbAndItsQueuedBatchRemainsUnsent() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val clock = TestConnectionClock()
                val driver = ConnectionDriver(peers.idc.localPort, clock, ibPort = peers.ib.localPort)
                val gate = WriteGate()
                val frame = AtomicInteger()
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    await { driver.source.changes.value.ib.session != null }
                    val session = checkNotNull(driver.source.changes.value.ib.session)
                    val writer = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(session)).writer
                    val down = IbCommand(IbConst.PROTO_MOUSE, "[1,28,0,0,1]")
                    val up = IbCommand(IbConst.PROTO_MOUSE, "[1,28,0,0,0]")
                    driver.beforeIbWrite { if (frame.incrementAndGet() == 2) gate.hold() }
                    val writing =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            writer.writeBatch(listOf(down, up), WRITE_TIMEOUT)
                        }
                    gate.awaitEntry()
                    assertEquals(down, peers.ibInputs.poll(2, TimeUnit.SECONDS))
                    val next = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(session)).writer
                    val queued =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            next.writeBatch(listOf(down, up), 2 * WRITE_TIMEOUT)
                        }

                    clock.advance(WRITE_TIMEOUT)
                    assertEquals(IbWriteResult.Unconfirmed, withTimeout(3_000) { writing.await() })
                    assertEquals(IbWriterAdmission.Unavailable, driver.source.ibAccess.writer(session))
                    assertEquals(
                        IbWriteResult.NotWritten(IbWriteResult.NoWrite.SESSION_UNAVAILABLE),
                        withTimeout(3_000) { queued.await() },
                    )
                    next.revoke()
                    await { driver.source.state.value.ib.phase == ChannelPhase.WAITING_TO_RETRY }
                    assertEquals(null, peers.ibInputs.poll())
                } finally {
                    gate.close()
                    driver.destroy()
                }
            }
        }

    @Test
    fun aRejectedSecondFrameSettlesThePartiallyWrittenBatchAsUnconfirmed() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val driver = ConnectionDriver(peers.idc.localPort, ibPort = peers.ib.localPort)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    await { driver.source.changes.value.ib.session != null }
                    val session = checkNotNull(driver.source.changes.value.ib.session)
                    val writer = assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(session)).writer
                    val down = IbCommand(IbConst.PROTO_MOUSE, "[1,28,0,0,1]")
                    val up = IbCommand(IbConst.PROTO_MOUSE, "[1,28,0,0,0]")
                    val frame = AtomicInteger()
                    driver.beforeIbWrite { if (frame.incrementAndGet() == 2) writer.revoke() }

                    assertEquals(IbWriteResult.Unconfirmed, writer.writeBatch(listOf(down, up), WRITE_TIMEOUT))
                    assertEquals(IbWriterAdmission.Unavailable, driver.source.ibAccess.writer(session))
                    assertEquals(down, peers.ibInputs.poll(2, TimeUnit.SECONDS))
                    assertEquals(null, peers.ibInputs.poll())
                } finally {
                    driver.destroy()
                }
            }
        }

    @Test
    fun disconnectRevokesTargetPermitCancelsScheduledRetriesAndAllowsReselectingSameIp() =
        runBlocking<Unit> {
            ChannelPeers().use { peers ->
                val clock = TestConnectionClock()
                val driver = ConnectionDriver(peers.idc.localPort, clock, ibPort = peers.ib.localPort)
                val target = DeviceTarget("127.0.0.1")
                try {
                    driver.select(target)
                    await {
                        driver.source.changes.value
                            .let { it.context.session != null && it.ib.session != null }
                    }
                    val oldId = driver.source.state.value.selectionId
                    assertTrue(driver.source.permitsTarget(oldId))
                    peers.idcAccepted.clear()
                    peers.ibAccepted.clear()
                    peers.idcSockets.last().close()
                    peers.ibSockets.last().close()
                    await {
                        driver.source.state.value.let {
                            it.idc.phase == ChannelPhase.WAITING_TO_RETRY &&
                                it.ib.phase == ChannelPhase.WAITING_TO_RETRY
                        }
                    }

                    driver.disconnect()
                    val disconnected = driver.source.state.value
                    assertFalse(driver.source.permitsTarget(oldId))
                    assertEquals(null, disconnected.target)
                    assertEquals(ChannelPhase.IDLE, disconnected.idc.phase)
                    assertEquals(ChannelPhase.IDLE, disconnected.ib.phase)
                    clock.advance(60_000)
                    assertEquals(null, peers.idcAccepted.poll(100, TimeUnit.MILLISECONDS))
                    assertEquals(null, peers.ibAccepted.poll(100, TimeUnit.MILLISECONDS))
                    driver.retry(ConnectionChannel.IDC, oldId)
                    assertEquals(
                        RetryOutcome.STALE,
                        driver.source.state.value.retryFeedback
                            ?.outcome,
                    )

                    driver.select(target)
                    val newId = driver.source.state.value.selectionId
                    assertNotEquals(oldId, newId)
                    assertTrue(driver.source.permitsTarget(newId))
                    await {
                        driver.source.changes.value
                            .let { it.context.session != null && it.ib.session != null }
                    }
                    assertEquals(ChannelPhase.READY, driver.source.state.value.idc.phase)
                    assertEquals(ChannelPhase.READY, driver.source.state.value.ib.phase)
                } finally {
                    driver.destroy()
                }
            }
        }

    private suspend fun await(condition: () -> Boolean) =
        withTimeout(3_000) {
            while (!condition()) delay(5)
        }

    private companion object {
        const val WRITE_TIMEOUT = 3_000L
    }
}

internal class WriteGate : AutoCloseable {
    private val entered = CountDownLatch(1)
    private val released = CountDownLatch(1)

    fun hold() {
        entered.countDown()
        while (released.count > 0) {
            try {
                released.await()
            } catch (_: InterruptedException) {
                // A writer that has not returned must still occupy its slot.
            }
        }
    }

    fun awaitEntry() = assertTrue(entered.await(2, TimeUnit.SECONDS))

    override fun close() = released.countDown()
}

internal class TestConnectionClock : MonotonicClock {
    private val time = MutableStateFlow(100L)

    override fun now() = time.value

    override suspend fun waitUntil(deadline: Long) {
        time.first { it >= deadline }
    }

    fun advance(amount: Long) {
        time.value += amount
    }
}

internal class ChannelPeers : AutoCloseable {
    val idc = ServerSocket(0)
    val ib = ServerSocket(0)
    val idcPlan = LinkedBlockingQueue<Boolean>()
    val ibPlan = LinkedBlockingQueue<Boolean>()
    val idcAttempts = AtomicInteger()
    val ibAttempts = AtomicInteger()
    val idcAccepted = LinkedBlockingQueue<Socket>()
    val ibAccepted = LinkedBlockingQueue<Socket>()
    val ibInputs = LinkedBlockingQueue<IbCommand>()
    val idcSockets = CopyOnWriteArrayList<Socket>()
    val ibSockets = CopyOnWriteArrayList<Socket>()

    @Volatile var ibVersion = "3.29"

    @Volatile var releaseIdc = CountDownLatch(0)

    @Volatile var releaseIb = CountDownLatch(0)
    private val workers = CopyOnWriteArrayList<Thread>()

    init {
        workers.add(
            thread(isDaemon = true) {
                while (!idc.isClosed) {
                    val socket = runCatching { idc.accept() }.getOrNull() ?: break
                    idcSockets.add(socket)
                    idcAttempts.incrementAndGet()
                    val isHelloAccepted = idcPlan.poll() ?: true
                    if (isHelloAccepted) {
                        idcAccepted.add(socket)
                        workers.add(thread(isDaemon = true) { runCatching { serveIdc(socket) } })
                    } else {
                        socket.close()
                    }
                }
            },
        )
        workers.add(
            thread(isDaemon = true) {
                while (!ib.isClosed) {
                    val socket = runCatching { ib.accept() }.getOrNull() ?: break
                    ibSockets.add(socket)
                    ibAttempts.incrementAndGet()
                    val isHelloAccepted = ibPlan.poll() ?: true
                    if (isHelloAccepted) {
                        ibAccepted.add(socket)
                        workers.add(thread(isDaemon = true) { runCatching { serveIb(socket) } })
                    } else {
                        socket.close()
                    }
                }
            },
        )
    }

    private fun serveIdc(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val header = ByteArray(16).also(input::readFully)
        val size = ByteBuffer.wrap(header).getInt(12)
        input.readFully(ByteArray(size - 16))
        releaseIdc.await()
        val response =
            ByteBuffer
                .allocate(28)
                .putInt(IdcConst.MAGIC)
                .putInt(4242)
                .putInt(IdcConst.ID_LOGIN_RESP)
                .putInt(28)
                .putInt(0)
                .putInt(4242)
                .putInt(0)
                .array()
        socket.getOutputStream().write(response)
        while (input.read() != -1) {
            Thread.yield()
        }
    }

    private fun serveIb(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        val header = ByteArray(20).also(input::readFully)
        input.readFully(ByteArray(ByteBuffer.wrap(header).getInt(4)))
        releaseIb.await()
        val body = """{"sid":123,"ver":"$ibVersion"}""".toByteArray()
        val response =
            ByteBuffer
                .allocate(20 + body.size)
                .putInt(IbConst.MAGIC)
                .putInt(body.size)
                .putInt(IbConst.RSP_MASK or IbConst.REQ_HELLO)
                .putInt(0)
                .putInt(0)
                .put(body)
                .array()
        socket.getOutputStream().write(response)
        while (true) {
            input.readFully(header)
            val frame = ByteBuffer.wrap(header)
            val frameBody = ByteArray(frame.getInt(4)).also(input::readFully)
            val type = frame.getInt(8)
            if (type == IbConst.PROTO_MOUSE) ibInputs.add(IbCommand(type, String(frameBody, Charsets.UTF_8)))
        }
    }

    override fun close() {
        idc.close()
        ib.close()
        releaseIdc.countDown()
        releaseIb.countDown()
        idcSockets.forEach { it.close() }
        ibSockets.forEach { it.close() }
        workers.forEach { it.join(1_000) }
    }
}
