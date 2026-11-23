package app.tvlink.application

import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.MonotonicClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

data class AppClosing(
    val cause: String?,
    val report: CloseReport? = null,
    val settlement: CloseReport? = null,
)

internal class AppShutdown(
    private val clock: MonotonicClock,
    watchdogDispatcher: CoroutineDispatcher,
    private val permitsRevoked: Deferred<CloseReport>,
) {
    private val scope = CoroutineScope(SupervisorJob() + watchdogDispatcher)
    private val state = MutableStateFlow<AppClosing?>(null)
    private val completion = CompletableDeferred<CloseReport>()

    val view = state.asStateFlow()
    val report: Deferred<CloseReport> = completion

    fun begin(
        deadline: Long,
        cause: String?,
        tasks: List<Pair<String, suspend () -> CloseReport>>,
    ) {
        val initial = AppClosing(cause)
        scope.launch {
            settle(initial, deadline, tasks)
            scope.cancel()
        }
        scope.launch {
            permitsRevoked.await()
            state.compareAndSet(null, initial)
        }
    }

    @Suppress("InjectDispatcher") // A blocked cleanup must leave the deadline observer runnable.
    private suspend fun settle(
        initial: AppClosing,
        deadline: Long,
        tasks: List<Pair<String, suspend () -> CloseReport>>,
    ) = supervisorScope {
        val gate = Any()
        val pending = tasks.map { it.first }.toMutableList()
        val failures = mutableListOf<CloseReport.Failed>()
        var deadlineReport: CloseReport? = null

        fun captureDeadline(): CloseReport {
            deadlineReport?.let { return it }
            val outstanding = pending.map { CloseReport.Failed(it, 1) }
            return summarize(failures + outstanding).also { deadlineReport = it }
        }

        val watchdog =
            scope.launch {
                clock.waitUntil(deadline)
                val result = synchronized(gate) { captureDeadline() }
                publish(initial, result)
            }
        val workers =
            tasks.map { (owner, stop) ->
                launch(Dispatchers.IO) {
                    val result =
                        try {
                            val stopped = stop()
                            currentCoroutineContext().ensureActive()
                            stopped
                        } catch (error: Throwable) {
                            CloseReport.Failed("$owner (${error.javaClass.simpleName})", 1)
                        }
                    synchronized(gate) {
                        if (clock.now() >= deadline) captureDeadline()
                        pending.remove(owner)
                        if (result is CloseReport.Failed) failures.add(result)
                    }
                }
            }
        workers.joinAll()
        val (result, settlement) =
            synchronized(gate) {
                val settled = summarize(failures)
                val firstReport = deadlineReport ?: settled
                deadlineReport = firstReport
                firstReport to settled
            }
        publish(initial, result, settlement)
        watchdog.cancel()
    }

    private suspend fun publish(
        initial: AppClosing,
        report: CloseReport,
        settlement: CloseReport? = null,
    ) {
        completion.complete(report)
        permitsRevoked.await()
        state.update { previous ->
            val current = previous ?: initial
            current.copy(report = report, settlement = settlement ?: current.settlement)
        }
    }

    private fun summarize(failures: List<CloseReport.Failed>): CloseReport {
        if (failures.isEmpty()) return CloseReport.Closed
        return CloseReport.Failed(failures.joinToString { it.owner }, failures.sumOf { it.unsettled })
    }
}
