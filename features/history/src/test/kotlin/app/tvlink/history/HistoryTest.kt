package app.tvlink.history

import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlLoop
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.DeviceTarget
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class HistoryTest {
    @Test
    fun loadTimeoutReportsAReadFailureAndRetainsItsSlotWithoutRestoringALateRecord() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val clock = TestClock()
            val driver = Driver(storage, clock)
            try {
                driver.send(HistoryInput.Load)
                storage.loaded.await()
                clock.advance(2_000)
                val timedOut = driver.next()
                assertEquals(HistoryStatus.LOAD_FAILED, timedOut.view.status)
                assertEquals(HistoryLoadFailure.TIMEOUT, timedOut.view.loadFailure)
                driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.2")))
                assertNull(storage.writes.poll())
                storage.loadResult.complete(StoredTargetResult.Found(DeviceTarget("127.0.0.1")))
                assertNull(driver.next().proposal)
                val write = storage.nextWrite()
                assertEquals("127.0.0.2", write.target?.ip)
                write.result.complete(StorageResult.SAVED)
                val saved = driver.next()
                assertEquals(HistoryStatus.SAVED, saved.view.status)
                assertEquals("127.0.0.2", saved.view.target?.ip)
            } finally {
                driver.close()
            }
        }

    @Test
    fun closeRequestBetweenHandleAndCommitDefersTheAcceptedRecordToTheSingleTailWrite() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val driver = Driver(storage)
            driver.control.turn {
                val update = driver.owner.handle(HistoryInput.Remember(DeviceTarget("127.0.0.1")))
                driver.owner.beginClose()
                driver.owner.afterCommit(update)
            }
            assertNull(storage.writes.poll())
            driver.send(HistoryInput.Closing)
            val closing =
                async(start = CoroutineStart.UNDISPATCHED) { driver.owner.close(SystemMonotonicClock.now() + 2_000) }
            val write = storage.nextWrite()
            assertEquals("127.0.0.1", write.target?.ip)
            write.result.complete(StorageResult.SAVED)
            assertEquals(CloseReport.Closed, closing.await())
            assertNull(storage.writes.poll())
        }

    @Test
    fun aFailedFinalWriteStillBelongsToTheClosingTail() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val driver = Driver(storage)
            driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.1")))
            storage.nextWrite().result.complete(StorageResult.FAILED)
            assertEquals(HistoryStatus.FAILED, driver.next().view.status)
            driver.send(HistoryInput.Closing)
            val closing =
                async(start = CoroutineStart.UNDISPATCHED) { driver.owner.close(SystemMonotonicClock.now() + 2_000) }
            val retry = storage.nextWrite()
            assertEquals("127.0.0.1", retry.target?.ip)
            retry.result.complete(StorageResult.FAILED)
            assertIs<CloseReport.Failed>(closing.await())
            assertIs<CloseReport.Failed>(driver.owner.awaitStopped())
        }

    @Test
    fun aLateLoadCannotReplaceANewerRememberAndWritesKeepOnlyTheLatestPendingTarget() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val driver = Driver(storage)
            try {
                driver.send(HistoryInput.Load)
                storage.loaded.await()
                driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.2")))
                storage.loadResult.complete(StoredTargetResult.Found(DeviceTarget("127.0.0.1")))
                val loaded = driver.next()
                assertNull(loaded.proposal)
                assertEquals("127.0.0.2", loaded.view.target?.ip)
                val b = storage.nextWrite()
                driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.3")))
                driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.4")))
                assertNull(storage.writes.poll())
                b.result.complete(StorageResult.SAVED)
                driver.next()
                val d = storage.nextWrite()
                assertEquals("127.0.0.4", d.target?.ip)
                assertNull(storage.writes.poll())
                d.result.complete(StorageResult.SAVED)
                assertEquals(HistoryStatus.SAVED, driver.next().view.status)
            } finally {
                driver.close()
            }
        }

    @Test
    fun restoreIsAOnceConsumedProposalAndForgetInvalidatesIt() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val driver = Driver(storage)
            try {
                driver.send(HistoryInput.Load)
                storage.loadResult.complete(StoredTargetResult.Found(DeviceTarget("127.0.0.1")))
                val proposal = assertNotNull(driver.next().proposal)
                assertEquals("127.0.0.1", driver.send(HistoryInput.ConfirmRestore(proposal)).restore?.ip)
                assertNull(driver.send(HistoryInput.ConfirmRestore(proposal)).restore)
                driver.send(HistoryInput.Forget)
                assertNull(driver.send(HistoryInput.ConfirmRestore(proposal)).restore)
                val clear = storage.nextWrite()
                assertNull(clear.target)
                clear.result.complete(StorageResult.SAVED)
                driver.next()
            } finally {
                driver.close()
            }
        }

    @Test
    fun timedOutNativeWriteRetainsTheSlotUntilItActuallyReturns() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val clock = TestClock()
            val driver = Driver(storage, clock)
            try {
                driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.1")))
                val first = storage.nextWrite()
                clock.advance(2_000)
                assertEquals(HistoryStatus.UNCONFIRMED, driver.next().view.status)
                driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.2")))
                assertNull(storage.writes.poll(), "Cancellation cannot release a nonreturning storage slot")
                first.result.complete(StorageResult.SAVED)
                driver.next()
                val next = storage.nextWrite()
                assertEquals("127.0.0.2", next.target?.ip)
                next.result.complete(StorageResult.SAVED)
                driver.next()
            } finally {
                driver.close()
            }
        }

    @Test
    fun closingCapturesTheLatestPendingRecordAndDoesNotNeedBusinessQueueDelivery() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val driver = Driver(storage)
            driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.1")))
            val first = storage.nextWrite()
            driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.2")))
            driver.send(HistoryInput.Closing)
            val closing =
                async(start = CoroutineStart.UNDISPATCHED) {
                    driver.owner.close(
                        SystemMonotonicClock.now() + 3_000,
                    )
                }
            first.result.complete(StorageResult.SAVED)
            val tail = storage.nextWrite()
            assertEquals("127.0.0.2", tail.target?.ip)
            tail.result.complete(StorageResult.SAVED)
            assertEquals(CloseReport.Closed, withTimeout(3_000) { closing.await() })
        }

    @Test
    fun deadlineCannotHideAnUnpersistedLatestRecord() =
        runBlocking<Unit> {
            val storage = HeldStorage()
            val driver = Driver(storage)
            driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.1")))
            val first = storage.nextWrite()
            driver.send(HistoryInput.Remember(DeviceTarget("127.0.0.2")))
            driver.send(HistoryInput.Closing)
            assertIs<CloseReport.Failed>(driver.owner.close(SystemMonotonicClock.now()))
            first.result.complete(StorageResult.SAVED)
            assertIs<CloseReport.Failed>(withTimeout(3_000) { driver.owner.awaitStopped() })
            assertNull(storage.writes.poll())
        }

    @Test
    fun domainEntryRequiresTheRealControlTurnAndTheMatchingCommittedUpdate() =
        runBlocking<Unit> {
            val driver = Driver(NoHistoryStorage)
            assertFailsWith<IllegalStateException> { driver.owner.handle(HistoryInput.Load) }
            driver.control.turn {
                val update = driver.owner.handle(HistoryInput.Load)
                assertFailsWith<IllegalStateException> { driver.owner.handle(HistoryInput.Forget) }
                driver.owner.afterCommit(update)
                driver.owner.afterCommit(update)
            }
            driver.control.turn {
                val update = driver.owner.handle(HistoryInput.Closing)
                driver.owner.afterCommit(update)
            }
            assertEquals(CloseReport.Closed, driver.owner.close(SystemMonotonicClock.now() + 2_000))
        }

    @Test
    fun codecPreservesDisplayMetadataButDropsRuntimeCredentialsAndRejectsUnknownSchema() {
        val target = DeviceTarget("127.0.0.1", "电视\nA", ibVer = "3.29", ibSid = "secret-session")
        val record = TargetRecordCodec.encode(target)
        val found = assertIs<StoredTargetResult.Found>(TargetRecordCodec.decode(record)).target
        assertEquals(target.copy(ibVer = "", ibSid = ""), found)
        assertEquals(StoredTargetResult.Empty, TargetRecordCodec.decode(TargetRecordCodec.encode(null)))
        assertEquals(StoredTargetResult.Unsupported, TargetRecordCodec.decode("schema=99".toByteArray()))
        assertEquals(StoredTargetResult.Corrupt, TargetRecordCodec.decode(ByteArray(8_193)))
        assertEquals(StoredTargetResult.Corrupt, TargetRecordCodec.decode("schema=1\nip=hostname".toByteArray()))
    }
}

private class Driver(
    storage: HistoryStorage,
    clock: MonotonicClock = SystemMonotonicClock,
) {
    val control = ControlLoop()
    private val inputs = LinkedBlockingQueue<HistoryInput>()
    val owner = History(control.access, storage, clock, { inputs.add(it) })

    fun send(input: HistoryInput): HistoryUpdate =
        control.turn {
            owner.handle(input).also(owner::afterCommit)
        }

    fun next(): HistoryUpdate = send(checkNotNull(inputs.poll(3, TimeUnit.SECONDS)) { "No History result" })

    suspend fun close() {
        send(HistoryInput.Closing)
        assertEquals(CloseReport.Closed, owner.close(SystemMonotonicClock.now() + 2_000))
    }
}

private data class Write(
    val target: DeviceTarget?,
    val result: CompletableDeferred<StorageResult> = CompletableDeferred(),
)

private class HeldStorage : HistoryStorage {
    val loaded = CompletableDeferred<Unit>()
    val loadResult = CompletableDeferred<StoredTargetResult>()
    val writes = LinkedBlockingQueue<Write>()

    override suspend fun load(): StoredTargetResult =
        withContext(NonCancellable) {
            loaded.complete(Unit)
            loadResult.await()
        }

    override suspend fun replace(target: DeviceTarget?): StorageResult =
        withContext(NonCancellable) {
            val write = Write(target)
            writes.add(write)
            write.result.await()
        }

    fun nextWrite(): Write = checkNotNull(writes.poll(3, TimeUnit.SECONDS)) { "No storage write" }
}

private class TestClock : MonotonicClock {
    private val time = MutableStateFlow(SystemMonotonicClock.now())

    override fun now(): Long = time.value

    override suspend fun waitUntil(deadline: Long) {
        time.first { it >= deadline }
    }

    fun advance(delta: Long) {
        time.value += delta
    }
}
