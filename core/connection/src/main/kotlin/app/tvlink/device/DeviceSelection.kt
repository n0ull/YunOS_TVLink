package app.tvlink.device

import app.tvlink.connection.ConnectionPorts
import app.tvlink.connection.IbAccess
import app.tvlink.connection.IbContext
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.SelectedTarget
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlAccess
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.proto.idc.IdcConnection
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class SelectionSnapshot(
    val selectionId: Long = 0,
    val target: DeviceTarget? = null,
    val idc: ChannelStatus = ChannelStatus(),
    val ib: ChannelStatus = ChannelStatus(),
    val retryFeedback: RetryFeedback? = null,
    val ibVersion: String? = null,
)

internal class ChannelLease {
    @Volatile
    var isActive = true
        private set

    fun revoke() {
        isActive = false
    }
}

internal class TargetLease(
    val selectionId: Long,
) {
    private val lock = Any()

    @Volatile
    var isActive = true
        private set

    fun revoke() {
        synchronized(lock) { isActive = false }
    }

    fun revoke(channel: ChannelLease) {
        synchronized(lock) { channel.revoke() }
    }

    /** A permit is ordered with revocation; socket I/O happens after this lock is released. */
    fun acquire(channel: ChannelLease): Boolean = synchronized(lock) { isActive && channel.isActive }

    fun acquire(
        channel: ChannelLease,
        operation: OperationLease,
    ): Boolean = synchronized(lock) { isActive && channel.isActive && operation.isActive }

    fun revoke(operation: OperationLease) {
        synchronized(lock) { operation.isActive = false }
    }
}

internal class OperationLease {
    @Volatile var isActive = true
}

internal class IdcBinding(
    val connectionId: Long,
    val targetLease: TargetLease,
    val channelLease: ChannelLease,
    val connection: IdcConnection,
) {
    val isActive: Boolean
        get() = targetLease.isActive && channelLease.isActive
}

internal data class SelectionBinding(
    val lease: TargetLease,
    val target: DeviceTarget,
)

data class ConnectionChange(
    val snapshot: SelectionSnapshot,
    val context: IdcContext,
    val ib: IbContext = IbContext(),
)

sealed interface ConnectionInput {
    data class Choose(
        val target: DeviceTarget,
    ) : ConnectionInput

    data class Retry(
        val expectedSelectionId: Long,
        val channel: ConnectionChannel,
    ) : ConnectionInput

    data object Disconnect : ConnectionInput

    data object Closing : ConnectionInput
}

class ConnectionUpdate internal constructor(
    val change: ConnectionChange,
    val remember: DeviceTarget?,
    internal val owner: DeviceSelection,
    internal val turn: Long,
    internal val work: List<() -> Unit>,
) {
    internal var isCommitted = false
}

/** Selected-target authority; its concrete channel branches own their session and resource lifetimes. */
class DeviceSelection(
    private val control: ControlAccess,
    emit: (ConnectionInput) -> Boolean,
    ports: ConnectionPorts = ConnectionPorts(),
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    clock: MonotonicClock = SystemMonotonicClock,
) {
    private val lifecycleLock = Any()
    private val idcLane = IdcLane(control, emit, clock, dispatcher, ports.idc)
    private val ibLane = IbLane(control, emit, clock, dispatcher, ports.ib)
    val idcAccess: IdcAccess get() = idcLane
    val ibAccess: IbAccess get() = ibLane
    private val stateValue = MutableStateFlow(SelectionSnapshot())
    val state: StateFlow<SelectionSnapshot> = stateValue
    private val changeState = MutableStateFlow(ConnectionChange(SelectionSnapshot(), IdcContext()))
    val changes: StateFlow<ConnectionChange> = changeState
    internal val retainedIdcInboxes get() = idcLane.retainedInboxes
    internal val connection get() = idcLane.connection

    @Volatile private var selected: SelectionBinding? = null

    @Volatile private var isDestroyed = false
    private var selectionCounter = 0L
    private var retryFeedbackSequence = 0L
    private var retryFeedback: RetryFeedback? = null
    private var hasRemembered = false
    private var previous: ConnectionUpdate? = null

    internal var beforeIbWrite: () -> Unit
        get() = ibLane.beforeFrame
        set(value) {
            ibLane.beforeFrame = value
        }
    internal var beforeConnectedPublish: (Long) -> Unit
        get() = idcLane.beforeConnectedPublish
        set(value) {
            idcLane.beforeConnectedPublish = value
        }
    internal var beforeCloseSubmission: () -> Unit
        get() = idcLane.beforeCloseSubmission
        set(value) {
            idcLane.beforeCloseSubmission = value
        }

    fun handle(input: ConnectionInput): ConnectionUpdate {
        val turn = control.requireTurn()
        check(previous?.isCommitted != false || input == ConnectionInput.Closing) {
            "Connection update must be committed before another input"
        }
        val work = mutableListOf<() -> Unit>()
        val isChannelAccepted =
            when (input) {
                is ConnectionInput.Choose -> {
                    choose(input.target, work)
                    false
                }

                is ConnectionInput.Retry -> {
                    retry(input, work)
                    false
                }

                ConnectionInput.Disconnect, ConnectionInput.Closing -> {
                    clear(work)
                    false
                }

                is IdcInput -> {
                    val target = idcLane.handle(input, work)
                    if (target != null) synchronized(lifecycleLock) { selected = selected?.copy(target = target) }
                    target != null
                }

                is IbInput -> {
                    ibLane.handle(input, work)
                }
            }
        val remember =
            if (isChannelAccepted && !hasRemembered) {
                hasRemembered = true
                selected?.target
            } else {
                null
            }
        return ConnectionUpdate(currentChange(), remember, this, turn, work).also { previous = it }
    }

    private fun currentChange(): ConnectionChange {
        val binding = selected
        val target = binding?.let { SelectedTarget(it.lease.selectionId, it.target) }
        val idc = idcLane.context(target)
        val ib = ibLane.context(target)
        val version = ib.version?.let { "${it / 100}.${(it % 100).toString().padStart(2, '0')}" }
        val snapshot =
            SelectionSnapshot(
                selectionCounter,
                target?.description,
                idcLane.status,
                ibLane.status,
                retryFeedback,
                version,
            )
        return ConnectionChange(snapshot, idc, ib)
    }

    fun afterCommit(update: ConnectionUpdate) {
        val turn = control.requireTurn()
        check(update.owner === this && update.turn == turn && previous === update)
        if (update.isCommitted) return
        update.isCommitted = true
        stateValue.value = update.change.snapshot
        changeState.value = update.change
        update.work.forEach { it() }
    }

    private fun choose(
        target: DeviceTarget,
        work: MutableList<() -> Unit>,
    ) {
        if (isDestroyed) return
        clear(work)
        val binding =
            synchronized(lifecycleLock) {
                if (isDestroyed) return
                SelectionBinding(TargetLease(selectionCounter), target).also { selected = it }
            }
        hasRemembered = false
        idcLane.select(binding, work)
        ibLane.select(SelectedTarget(binding.lease.selectionId, target), binding.lease, work)
    }

    private fun clear(work: MutableList<() -> Unit>) {
        synchronized(lifecycleLock) {
            selected?.lease?.revoke()
            selected = null
            selectionCounter++
        }
        retryFeedback = null
        idcLane.clear(work)
        ibLane.clear(work)
    }

    private fun retry(
        input: ConnectionInput.Retry,
        work: MutableList<() -> Unit>,
    ) {
        val isCurrent = !isDestroyed && input.expectedSelectionId == selected?.lease?.selectionId
        val result =
            if (!isCurrent) {
                RetryOutcome.STALE
            } else {
                when (input.channel) {
                    ConnectionChannel.IDC -> idcLane.retry(work)
                    ConnectionChannel.IB -> ibLane.retry(work)
                }
            }
        retryFeedback = RetryFeedback(++retryFeedbackSequence, input.channel, result)
    }

    fun permitsTarget(expectedSelectionId: Long): Boolean {
        val lease = selected?.lease ?: return false
        return lease.selectionId == expectedSelectionId && lease.isActive
    }

    fun beginClose() {
        synchronized(lifecycleLock) {
            isDestroyed = true
            selected?.lease?.revoke()
        }
        idcLane.beginClose()
        ibLane.beginClose()
    }

    fun destroy() {
        beginClose()
        idcLane.destroy()
        ibLane.destroy()
    }

    suspend fun close(deadline: Long): CloseReport =
        coroutineScope {
            destroy()
            val idc = async { idcLane.close(deadline) }
            val ib = async { ibLane.close(deadline) }
            val failures = listOf(idc.await(), ib.await()).filterIsInstance<CloseReport.Failed>()
            if (failures.isEmpty()) {
                CloseReport.Closed
            } else {
                CloseReport.Failed(
                    failures.joinToString {
                        it.owner
                    },
                    failures.sumOf { it.unsettled },
                )
            }
        }

    suspend fun awaitStopped() =
        coroutineScope {
            val idc = async { idcLane.awaitStopped() }
            val ib = async { ibLane.awaitStopped() }
            idc.await()
            ib.await()
        }
}
