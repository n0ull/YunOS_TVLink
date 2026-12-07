package app.tvlink.app

import app.tvlink.link.CloseReport
import app.tvlink.link.MonotonicClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal const val HISTORY_PERSISTENCE = "HistoryPersistence"
internal const val HISTORY_SAVE_FAILED = "设备历史尚未保存，下次启动可能需要重新选择"

/** Serializes reads and replacements, keeping only the newest unsaved intent for the next write. */
internal class HistoryStore(
    private val control: ControlLoop,
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val storage: HistoryStorage,
    private val onLoaded: (HistoryRead) -> Unit,
    private val onSaveFailed: () -> Unit,
) {
    private class Write(
        val target: DeviceTarget?,
    )

    private class Operation(
        val write: Write?,
        val deadline: Long,
    ) {
        var watchdog: Job? = null
        var timedOut = false
    }

    private class Closing(
        val deadline: Long,
    ) {
        val done = CompletableDeferred<CloseReport>()
    }

    var record: DeviceTarget? = null
        private set

    /** True while [record] is still exactly the record loaded from disk at startup. */
    private var recordFromColdStartLoad = false
    private var latestSelectionId = 0L
    private var hasStartedLoad = false
    private var unsaved: Write? = null
    private var active: Operation? = null
    private var closing: Closing? = null

    fun loadOnce() {
        control.requireTurn()
        if (hasStartedLoad || latestSelectionId != 0L || closing != null) return
        hasStartedLoad = true
        val operation = beginOperation(write = null)
        scope.launch {
            val result =
                try {
                    storage.load()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    HistoryRead.Failed
                }
            val completedAt = clock.nowMillis()
            control.turn {
                finishOperation(operation, completedAt)
                if (continueClose(completedAt)) return@turn
                val next = unsaved
                if (next != null) {
                    startWrite(next)
                } else if (!operation.timedOut) {
                    record = (result as? HistoryRead.Found)?.target
                    recordFromColdStartLoad = record != null
                    onLoaded(result)
                }
            }
        }
    }

    fun remember(
        selectionId: Long,
        target: DeviceTarget,
    ) {
        control.requireTurn()
        if (closing != null || selectionId < latestSelectionId) return
        if (recordFromColdStartLoad && record == target) {
            // The cold-start record reconnected with metadata completely unchanged and is
            // already on disk verbatim: adopt this selection without rewriting it. A record
            // written during this session still goes through the normal write path.
            latestSelectionId = selectionId
            return
        }
        if (selectionId == latestSelectionId && record == null) return
        latestSelectionId = selectionId
        queueWrite(target)
    }

    fun forget(selectionId: Long) {
        control.requireTurn()
        if (closing != null || record == null) return
        // Retain the selection identity even after the record is cleared. IDC may still be logging in.
        latestSelectionId = selectionId
        queueWrite(null)
    }

    fun beginClose(deadline: Long): CompletableDeferred<CloseReport> {
        control.requireTurn()
        val close = Closing(deadline)
        closing = close
        active?.watchdog?.cancel()
        if (active == null) continueClose(clock.nowMillis())
        return close.done
    }

    private fun queueWrite(target: DeviceTarget?) {
        val write = Write(target)
        recordFromColdStartLoad = false
        record = target
        unsaved = write
        if (active == null) startWrite(write)
    }

    private fun startWrite(
        write: Write,
        tail: Closing? = null,
    ) {
        val operation = beginOperation(write, tail)
        scope.launch {
            val saved =
                try {
                    val hasTime = tail == null || clock.nowMillis() < tail.deadline
                    hasTime && storage.replace(write.target)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
            val completedAt = clock.nowMillis()
            control.turn {
                finishOperation(operation, completedAt)
                if (saved && unsaved === write) unsaved = null
                if (tail != null) {
                    val settled = unsaved == null && completedAt < tail.deadline
                    tail.done.complete(closeReport(settled))
                    return@turn
                }
                if (continueClose(completedAt)) return@turn
                val next = unsaved ?: return@turn
                if (next !== write) {
                    startWrite(next)
                } else if (!operation.timedOut) {
                    onSaveFailed()
                }
            }
        }
    }

    private fun beginOperation(
        write: Write?,
        tail: Closing? = null,
    ): Operation {
        check(active == null)
        val deadline = tail?.deadline ?: (clock.nowMillis() + IO_BUDGET_MS)
        val operation = Operation(write, deadline)
        active = operation
        if (tail == null) {
            operation.watchdog =
                scope.launch {
                    val remaining = (deadline - clock.nowMillis()).coerceAtLeast(0)
                    if (remaining > 0) clock.sleep(remaining)
                    control.turn { expire(operation) }
                }
        }
        return operation
    }

    private fun expire(operation: Operation) {
        if (active !== operation || operation.timedOut || closing != null) return
        // A timed-out filesystem call can still commit. Keep its slot until it actually returns.
        operation.timedOut = true
        if (operation.write === unsaved) {
            if (operation.write == null) onLoaded(HistoryRead.Failed) else onSaveFailed()
        }
    }

    private fun finishOperation(
        operation: Operation,
        completedAt: Long,
    ) {
        check(active === operation)
        operation.watchdog?.cancel()
        if (completedAt >= operation.deadline) expire(operation)
        active = null
    }

    private fun continueClose(completedAt: Long): Boolean {
        val close = closing ?: return false
        val next = unsaved
        when {
            completedAt >= close.deadline -> close.done.complete(closeReport(false))
            next == null -> close.done.complete(closeReport(true))
            clock.nowMillis() >= close.deadline -> close.done.complete(closeReport(false))
            else -> startWrite(next, tail = close)
        }
        return true
    }

    private fun closeReport(settled: Boolean): CloseReport {
        if (settled) return CloseReport(closed = true)
        return CloseReport(closed = false, failedOwner = HISTORY_PERSISTENCE, unsettled = 1)
    }

    private companion object {
        const val IO_BUDGET_MS = 2_000L
    }
}
