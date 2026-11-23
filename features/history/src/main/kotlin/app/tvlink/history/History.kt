package app.tvlink.history

import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlAccess
import app.tvlink.coordination.MonotonicClock
import app.tvlink.device.DeviceTarget
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class RestoreProposal internal constructor(
    internal val loadId: Long,
    internal val target: DeviceTarget,
)

sealed interface HistoryInput {
    data object Load : HistoryInput

    data class Remember(
        val target: DeviceTarget,
    ) : HistoryInput

    data object Forget : HistoryInput

    data class ConfirmRestore(
        val proposal: RestoreProposal,
    ) : HistoryInput

    data object Closing : HistoryInput
}

class HistoryUpdate internal constructor(
    val view: HistoryView,
    val proposal: RestoreProposal?,
    val restore: DeviceTarget?,
    internal val owner: History,
    internal val turn: Long,
    internal val work: List<() -> Unit>,
) {
    internal var isCommitted = false
}

/** Owns restore validity and serialized persistence; workers report facts, never choose the next write. */
class History(
    private val control: ControlAccess,
    private val storage: HistoryStorage,
    private val clock: MonotonicClock,
    private val emit: (HistoryInput) -> Boolean,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    watchdogDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private data class Finished(
        val token: Long,
        val result: Outcome,
    ) : HistoryInput

    private data class TimedOut(
        val token: Long,
    ) : HistoryInput

    private sealed interface Outcome {
        data class Loaded(
            val result: StoredTargetResult,
        ) : Outcome

        data class Replaced(
            val result: StorageResult,
        ) : Outcome
    }

    private data class Write(
        val version: Long,
        val target: DeviceTarget?,
    )

    private data class Active(
        val token: Long,
        val write: Write?,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val watchdogScope = CoroutineScope(SupervisorJob() + watchdogDispatcher)
    private val resourceLock = Any()
    private var isCloseRequested = false
    private var worker: Job? = null
    private var timer: Job? = null
    private var receipt: Pair<Long, StorageResult>? = null
    private var tail: Job? = null
    private var closeResult: CloseReport? = null
    private var view = HistoryView()
    val initialView: HistoryView get() = HistoryView()
    private var sequence = 0L
    private var version = 0L
    private var persistedVersion = 0L
    private var hasLoaded = false
    private var isClosing = false
    private var active: Active? = null
    private var isExpired = false
    private var proposal: RestoreProposal? = null
    private var latest: Write? = null
    private var pending: Write? = null
    private var tailPlan: Write? = null
    private var previous: HistoryUpdate? = null

    fun handle(input: HistoryInput): HistoryUpdate {
        control.requireTurn()
        check(previous?.isCommitted != false || input == HistoryInput.Closing) {
            "History update must be committed before another input"
        }
        val work = mutableListOf<() -> Unit>()
        var offered: RestoreProposal? = null
        var restore: DeviceTarget? = null
        if (isClosing) return update(null, null, work)
        when (input) {
            HistoryInput.Load -> loadOnce(work)
            is HistoryInput.Remember -> remember(input.target)
            HistoryInput.Forget -> remember(null)
            is HistoryInput.ConfirmRestore -> restore = confirmRestore(input.proposal)
            is TimedOut -> timedOut(input.token, work)
            is Finished -> offered = finished(input)
            HistoryInput.Closing -> beginClosing()
        }
        if (!isClosing && active == null) pending?.let { start(it, work) }
        return update(offered, restore, work)
    }

    private fun update(
        offered: RestoreProposal?,
        restore: DeviceTarget?,
        work: List<() -> Unit>,
    ): HistoryUpdate = HistoryUpdate(view, offered, restore, this, control.requireTurn(), work).also { previous = it }

    private fun loadOnce(work: MutableList<() -> Unit>) {
        if (hasLoaded) return
        hasLoaded = true
        if (version != 0L) return
        view = view.copy(status = HistoryStatus.LOADING)
        start(null, work)
    }

    private fun confirmRestore(expected: RestoreProposal): DeviceTarget? {
        val target = if (proposal === expected) proposal?.target else null
        proposal = null
        return target
    }

    private fun timedOut(
        token: Long,
        work: MutableList<() -> Unit>,
    ) {
        val operation = active?.takeIf { it.token == token } ?: return
        isExpired = true
        val isCurrentLoad = operation.write == null && version == 0L
        view =
            if (isCurrentLoad) {
                view.copy(status = HistoryStatus.LOAD_FAILED, loadFailure = HistoryLoadFailure.TIMEOUT)
            } else {
                view.copy(status = HistoryStatus.UNCONFIRMED)
            }
        work.add { synchronized(resourceLock) { worker }?.cancel() }
    }

    private fun finished(input: Finished): RestoreProposal? {
        val completed = active?.takeIf { it.token == input.token } ?: return null
        active = null
        timer?.cancel()
        if (completed.write != null) {
            replaced(completed.write, input.result)
            return null
        }
        if (isExpired || version != 0L) return null
        return loaded(input.token, input.result)
    }

    private fun beginClosing() {
        beginClose()
        isClosing = true
        proposal = null
        tailPlan = latest?.takeIf { it.version > persistedVersion }
        pending = null
        if (tailPlan != null) view = view.copy(status = HistoryStatus.UNCONFIRMED)
        timer?.cancel()
    }

    private fun remember(target: DeviceTarget?) {
        version++
        proposal = null
        view = HistoryView(target, HistoryStatus.SAVING, view.loadFailure)
        latest = Write(version, target)
        pending = latest
    }

    private fun loaded(
        token: Long,
        outcome: Outcome,
    ): RestoreProposal? {
        val result = (outcome as? Outcome.Loaded)?.result ?: StoredTargetResult.Failed
        if (result is StoredTargetResult.Found) {
            view = HistoryView(result.target)
            return RestoreProposal(token, result.target).also { proposal = it }
        }
        val error =
            when (result) {
                StoredTargetResult.Empty -> null
                StoredTargetResult.Unsupported -> HistoryLoadFailure.UNSUPPORTED
                StoredTargetResult.Corrupt -> HistoryLoadFailure.CORRUPT
                else -> HistoryLoadFailure.FAILED
            }
        view =
            HistoryView(
                status =
                    if (error ==
                        null
                    ) {
                        HistoryStatus.IDLE
                    } else {
                        HistoryStatus.LOAD_FAILED
                    },
                loadFailure = error,
            )
        return null
    }

    private fun replaced(
        write: Write,
        outcome: Outcome,
    ) {
        val result = (outcome as? Outcome.Replaced)?.result ?: StorageResult.UNCONFIRMED
        if (result == StorageResult.SAVED) persistedVersion = write.version
        if (write.version != version) return
        view =
            view.copy(
                status =
                    when (result) {
                        StorageResult.SAVED -> HistoryStatus.SAVED
                        StorageResult.FAILED -> HistoryStatus.FAILED
                        StorageResult.UNCONFIRMED -> HistoryStatus.UNCONFIRMED
                    },
            )
    }

    private fun start(
        write: Write?,
        work: MutableList<() -> Unit>,
    ) {
        val token = ++sequence
        active = Active(token, write)
        isExpired = false
        if (write != null) pending = null
        val due = clock.now() + 2_000
        work.add { execute(token, write, due) }
    }

    private fun execute(
        token: Long,
        write: Write?,
        due: Long,
    ) {
        val result =
            AtomicReference<Outcome>(
                if (write ==
                    null
                ) {
                    Outcome.Loaded(StoredTargetResult.Failed)
                } else {
                    Outcome.Replaced(StorageResult.UNCONFIRMED)
                },
            )
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                result.set(
                    try {
                        if (write ==
                            null
                        ) {
                            Outcome.Loaded(storage.load())
                        } else {
                            Outcome.Replaced(storage.replace(write.target))
                        }
                    } catch (_: Exception) {
                        if (write ==
                            null
                        ) {
                            Outcome.Loaded(StoredTargetResult.Failed)
                        } else {
                            Outcome.Replaced(StorageResult.UNCONFIRMED)
                        }
                    },
                )
            }
        val isAdmitted =
            synchronized(resourceLock) {
                if (isCloseRequested) {
                    false
                } else {
                    worker = job
                    true
                }
            }
        if (!isAdmitted) {
            job.cancel()
            return
        }
        job.invokeOnCompletion {
            synchronized(resourceLock) {
                if (write != null) receipt = write.version to ((result.get() as Outcome.Replaced).result)
                if (worker === job) worker = null
            }
            emit(Finished(token, result.get()))
        }
        timer =
            watchdogScope.launch {
                clock.waitUntil(due)
                emit(TimedOut(token))
            }
        job.start()
    }

    fun beginClose() {
        synchronized(resourceLock) { isCloseRequested = true }
        timer?.cancel()
    }

    fun afterCommit(update: HistoryUpdate) {
        val turn = control.requireTurn()
        check(update.owner === this && update.turn == turn && previous === update)
        if (update.isCommitted) return
        update.isCommitted = true
        update.work.forEach { it() }
    }

    suspend fun close(deadline: Long): CloseReport {
        check(isClosing) { "History must handle Closing before closing resources" }
        synchronized(resourceLock) {
            if (tail == null) {
                tail =
                    scope.launch {
                        synchronized(resourceLock) { worker }?.join()
                        val plan = tailPlan
                        val isPersisted =
                            plan == null ||
                                synchronized(resourceLock) { receipt == (plan.version to StorageResult.SAVED) }
                        val result =
                            if (isPersisted) {
                                StorageResult.SAVED
                            } else if (clock.now() < deadline) {
                                try {
                                    storage.replace(checkNotNull(plan).target)
                                } catch (
                                    _: Exception,
                                ) {
                                    StorageResult.UNCONFIRMED
                                }
                            } else {
                                StorageResult.UNCONFIRMED
                            }
                        synchronized(resourceLock) {
                            closeResult =
                                if (result ==
                                    StorageResult.SAVED
                                ) {
                                    CloseReport.Closed
                                } else {
                                    CloseReport.Failed("HistoryPersistence", 1)
                                }
                        }
                    }
            }
        }
        while (true) {
            synchronized(resourceLock) { closeResult }?.let {
                scope.cancel()
                watchdogScope.cancel()
                return it
            }
            if (clock.now() >=
                deadline
            ) {
                synchronized(resourceLock) { tail }?.cancel()
                return CloseReport.Failed("HistoryPersistence", 1)
            }
            delay(10)
        }
    }

    suspend fun awaitStopped(): CloseReport {
        synchronized(resourceLock) { worker }?.join()
        synchronized(resourceLock) { tail }?.join()
        scope.cancel()
        watchdogScope.cancel()
        val plan = tailPlan
        return if (plan == null ||
            synchronized(resourceLock) {
                receipt == (plan.version to StorageResult.SAVED) ||
                    closeResult == CloseReport.Closed
            }
        ) {
            CloseReport.Closed
        } else {
            CloseReport.Failed("HistoryPersistence", 1)
        }
    }
}
