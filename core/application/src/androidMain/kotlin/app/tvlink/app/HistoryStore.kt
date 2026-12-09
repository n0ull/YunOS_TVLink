package app.tvlink.app

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Serializes history loads and replacements, keeping only the newest unsaved intent. */
internal class HistoryStore(
    private val control: ControlLoop,
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val storage: HistoryStorage,
    private val onLoaded: (HistoryRead) -> Unit,
    private val onSaveFailed: () -> Unit,
) {
    private class PendingWrite(
        val target: DeviceTarget?,
    )

    var record: DeviceTarget? = null
        private set

    private var recordFromColdStartLoad = false
    private var latestSelectionId = 0L
    private var hasStartedLoad = false
    private var isClosing = false
    private var activeIo: Job? = null
    private var activeIoWatchdog: Job? = null
    private var activeIoTimedOut = false
    private var activeWrite: PendingWrite? = null
    private var unsaved: PendingWrite? = null
    private var closeDone: CompletableDeferred<Boolean>? = null
    private var closeDeadline = 0L
    private var tailAttempted = false

    fun loadOnce() {
        control.requireTurn()
        if (hasStartedLoad || latestSelectionId != 0L || isClosing) return
        hasStartedLoad = true
        launchIo(write = null)
    }

    fun remember(
        selectionId: Long,
        target: DeviceTarget,
    ) {
        control.requireTurn()
        if (isClosing || selectionId < latestSelectionId) return
        if (recordFromColdStartLoad && record == target) {
            latestSelectionId = selectionId
            return
        }
        if (selectionId == latestSelectionId && record == null) return
        latestSelectionId = selectionId
        queueWrite(target)
    }

    fun forget(selectionId: Long) {
        control.requireTurn()
        if (isClosing || record == null) return
        latestSelectionId = selectionId
        queueWrite(null)
    }

    /** Begins final history persistence within [deadlineMillis]; settles true iff saved in time. */
    fun beginClose(deadlineMillis: Long): CompletableDeferred<Boolean> {
        control.requireTurn()
        closeDone?.let { return it }
        isClosing = true
        closeDeadline = deadlineMillis
        val done = CompletableDeferred<Boolean>()
        closeDone = done
        activeIoWatchdog?.cancel()
        if (activeIo == null) {
            advanceClose(clock.nowMillis())
        } else {
            scope.launch {
                val remaining = (deadlineMillis - clock.nowMillis()).coerceAtLeast(0L)
                if (remaining > 0) clock.sleep(remaining)
                done.complete(false)
            }
        }
        return done
    }

    private fun queueWrite(target: DeviceTarget?) {
        val write = PendingWrite(target)
        recordFromColdStartLoad = false
        record = target
        unsaved = write
        if (activeIo == null) launchIo(write)
    }

    private fun launchIo(write: PendingWrite?) {
        activeWrite = write
        activeIoTimedOut = false
        val deadline = if (isClosing) closeDeadline else clock.nowMillis() + IO_BUDGET_MS
        activeIoWatchdog =
            scope.launch {
                val remaining = (deadline - clock.nowMillis()).coerceAtLeast(0L)
                if (remaining > 0) clock.sleep(remaining)
                control.turn {
                    if (activeWrite === write && !activeIoTimedOut) {
                        activeIoTimedOut = true
                        if (isClosing) {
                            closeDone?.complete(false)
                        } else if (write == null) {
                            onLoaded(HistoryRead.Failed)
                        } else if (unsaved === write) {
                            onSaveFailed()
                        }
                    }
                }
            }
        activeIo =
            scope.launch {
                val outcome =
                    try {
                        if (write == null) {
                            storage.load()
                        } else {
                            val hasTime = !isClosing || clock.nowMillis() < closeDeadline
                            hasTime && storage.replace(write.target)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        if (write == null) HistoryRead.Failed else false
                    }
                val completedAt = clock.nowMillis()
                control.turn { settleIo(write, outcome, completedAt, deadline) }
            }
    }

    private fun settleIo(
        write: PendingWrite?,
        outcome: Any,
        completedAt: Long,
        deadline: Long,
    ) {
        activeIoWatchdog?.cancel()
        activeIoWatchdog = null
        activeIo = null
        val timedOut = activeIoTimedOut || completedAt >= deadline
        activeWrite = null
        if (write != null && outcome == true && unsaved === write) {
            unsaved = null
        }
        if (isClosing) {
            advanceClose(completedAt)
            return
        }
        val next = unsaved
        if (write == null) {
            if (next != null) {
                launchIo(next)
            } else if (!timedOut) {
                val read = outcome as HistoryRead
                record = (read as? HistoryRead.Found)?.target
                recordFromColdStartLoad = record != null
                onLoaded(read)
            }
        } else if (next != null && next !== write) {
            launchIo(next)
        } else if (next === write && !activeIoTimedOut) {
            onSaveFailed()
        }
    }

    private fun advanceClose(nowMillis: Long) {
        val done = closeDone ?: return
        if (done.isCompleted) return
        val next = unsaved
        when {
            nowMillis >= closeDeadline -> {
                done.complete(false)
            }

            next == null -> {
                done.complete(true)
            }

            tailAttempted -> {
                done.complete(false)
            }

            else -> {
                tailAttempted = true
                launchIo(next)
            }
        }
    }

    private companion object {
        const val IO_BUDGET_MS = 2_000L
    }
}
