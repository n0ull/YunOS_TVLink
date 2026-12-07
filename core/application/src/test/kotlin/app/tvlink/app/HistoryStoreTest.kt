@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.tvlink.app

import app.tvlink.link.CloseReport
import app.tvlink.link.MonotonicClock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class HistoryStoreTest {
    @Test
    fun aTimedOutWriteKeepsItsSlotAndOnlyTheNewestUnsavedRecordRunsNext() =
        runTest {
            val f = Fixture(this)
            val first = DeviceTarget("127.0.0.1")
            val second = DeviceTarget("127.0.0.2")
            val last = DeviceTarget("127.0.0.3")
            f.control.turn { f.history.remember(1, first) }
            runCurrent()
            advanceTimeBy(1999)
            runCurrent()
            assertEquals(0, f.saveFailures)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(1, f.saveFailures)

            f.control.turn {
                f.history.remember(2, second)
                f.history.remember(3, last)
                f.history.remember(1, first.copy(name = "late IDC"))
            }
            runCurrent()
            assertEquals(listOf(first), f.writes.map { it.target })
            val firstWrite = f.writes.single()
            firstWrite.done.complete(false)
            runCurrent()
            assertEquals(listOf(first, last), f.writes.map { it.target })
            val latestWrite = f.writes.last()
            latestWrite.done.complete(true)
            runCurrent()

            assertEquals(last, f.control.turn { f.history.record })
            assertEquals(1, f.saveFailures)
            assertEquals(CloseReport(closed = true), f.control.turn { f.history.beginClose(7000) }.await())
        }

    @Test
    fun historyDoesNotRestoreOrWriteOverANewerRecordWhileReading() =
        runTest {
            val f = Fixture(this)
            f.control.turn { f.history.loadOnce() }
            runCurrent()
            val selected = DeviceTarget("127.0.0.2")
            f.control.turn { f.history.remember(1, selected) }
            runCurrent()
            assertEquals(emptyList(), f.writes)

            f.read.complete(HistoryRead.Found(DeviceTarget("127.0.0.1")))
            runCurrent()

            assertEquals(emptyList(), f.loaded)
            assertEquals(selected, f.control.turn { f.history.record })
            assertEquals(selected, f.writes.single().target)
        }

    @Test
    fun timedOutReadOffersOneErrorAndIgnoresTheLateTarget() =
        runTest {
            val f = Fixture(this)
            f.control.turn { f.history.loadOnce() }
            advanceTimeBy(2000)
            runCurrent()
            assertEquals(listOf<HistoryRead>(HistoryRead.Failed), f.loaded)

            f.read.complete(HistoryRead.Found(DeviceTarget("127.0.0.1")))
            runCurrent()
            f.control.turn { f.history.loadOnce() }
            runCurrent()

            assertEquals(listOf<HistoryRead>(HistoryRead.Failed), f.loaded)
            assertNull(f.control.turn { f.history.record })
        }

    @Test
    fun failedTailWriteReportsUnsettledHistoryWithoutRetryingAgain() =
        runTest {
            val f = Fixture(this)
            val target = DeviceTarget("127.0.0.1")
            f.control.turn { f.history.remember(1, target) }
            runCurrent()
            val closed = f.control.turn { f.history.beginClose(5000) }
            assertFalse(closed.isCompleted)

            val firstWrite = f.writes.single()
            firstWrite.done.complete(false)
            runCurrent()
            assertEquals(listOf(target, target), f.writes.map { it.target })
            val tailWrite = f.writes.last()
            tailWrite.done.complete(false)
            runCurrent()

            assertEquals(CloseReport(closed = false, failedOwner = "HistoryPersistence", unsettled = 1), closed.await())
            assertEquals(2, f.writes.size)
        }

    @Test
    fun aColdStartRecordReconnectingUnchangedIsNotRewrittenButNewMetadataAndForgetStillApply() =
        runTest {
            val f = Fixture(this)
            val target = DeviceTarget("127.0.0.1")
            f.control.turn { f.history.loadOnce() }
            runCurrent()
            f.read.complete(HistoryRead.Found(target))
            runCurrent()
            assertEquals(target, f.control.turn { f.history.record })

            // Same target, metadata completely unchanged: disk already holds it verbatim.
            f.control.turn { f.history.remember(1, target) }
            runCurrent()
            assertEquals(emptyList(), f.writes)

            // IDC enrichment under the same selection still lands on disk.
            val enriched = target.copy(name = "TV")
            f.control.turn { f.history.remember(1, enriched) }
            runCurrent()
            assertEquals(listOf(enriched), f.writes.map { it.target })
            val enrichedWrite = f.writes.single()
            enrichedWrite.done.complete(true)
            runCurrent()

            // Forgetting then discards the forgotten selection's late enrichment.
            f.control.turn { f.history.forget(1) }
            runCurrent()
            assertEquals(listOf(enriched, null), f.writes.map { it.target })
            val forgetWrite = f.writes.last()
            forgetWrite.done.complete(true)
            runCurrent()
            f.control.turn { f.history.remember(1, enriched.copy(name = "Late TV")) }
            runCurrent()

            assertEquals(2, f.writes.size)
            assertNull(f.control.turn { f.history.record })
            assertEquals(0, f.saveFailures)
        }

    private class Fixture(
        scope: TestScope,
    ) {
        val control = ControlLoop()
        val read = CompletableDeferred<HistoryRead>()
        val writes = mutableListOf<PendingSave>()
        val loaded = mutableListOf<HistoryRead>()
        var saveFailures = 0

        val history =
            HistoryStore(
                control = control,
                scope = scope.backgroundScope,
                clock =
                    object : MonotonicClock {
                        override fun nowMillis(): Long = scope.testScheduler.currentTime

                        override suspend fun sleep(millis: Long) = delay(millis)
                    },
                storage =
                    object : HistoryStorage {
                        override suspend fun load(): HistoryRead = read.await()

                        override suspend fun replace(target: DeviceTarget?): Boolean {
                            val pending = PendingSave(target)
                            writes.add(pending)
                            return pending.done.await()
                        }
                    },
                onLoaded = { loaded.add(it) },
                onSaveFailed = { saveFailures++ },
            )
    }

    private class PendingSave(
        val target: DeviceTarget?,
    ) {
        val done = CompletableDeferred<Boolean>()
    }
}

internal class MemoryHistoryStorage : HistoryStorage {
    private var target: DeviceTarget? = null

    override suspend fun load(): HistoryRead = target?.let(HistoryRead::Found) ?: HistoryRead.Empty

    override suspend fun replace(target: DeviceTarget?): Boolean {
        this.target = target
        return true
    }
}
