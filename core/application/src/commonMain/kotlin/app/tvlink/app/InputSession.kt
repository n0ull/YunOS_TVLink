package app.tvlink.app

import app.tvlink.link.IbWriteAdmission
import app.tvlink.link.IbWriterHandle
import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IbWriteResult
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class InputAdmission { ADMITTED, BUSY, UNAVAILABLE, OVERFLOW }

internal enum class InputEnd { DRAINED, FAILED, ABORTED }

internal enum class InputFailureReason { BUSY, UNAVAILABLE, UNCONFIRMED }

internal data class InputSettlement(
    val end: InputEnd,
    val failure: InputFailureReason?,
    val hasNonNeutralAxes: Boolean,
)

internal sealed interface ContinuousSample {
    data class Pointer(
        val dx: Int,
        val dy: Int,
    ) : ContinuousSample

    data class Gamepad(
        val axes: GamepadAxes,
    ) : ContinuousSample
}

/**
 * Throttles continuous remote input (40 ms cadence) on one IB session.
 *
 * Pointer deltas accumulate while waiting for the next slot; gamepad axes keep only the
 * latest sample (with 0.10 deadband). Clicks and joystick releases run as explicit edges.
 */
internal class InputSession(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: AppTurn,
    private val intervalMillis: Long,
    private val writeBatch: (List<IbCommand>) -> IbWriteAdmission,
    private val onStopped: (InputSession, InputSettlement) -> Unit,
    initialNonNeutralAxes: Boolean = false,
) {
    private sealed interface Edge {
        data object Click : Edge

        data class Release(
            val axes: GamepadAxes,
        ) : Edge
    }

    private data class Outgoing(
        val commands: List<IbCommand>,
        val isEdge: Boolean,
        val hasNonNeutralAxesAfterWrite: Boolean?,
    )

    private var pendingPointer: ContinuousSample.Pointer? = null
    private var pendingGamepad: GamepadAxes? = null
    private val pendingEdges = ArrayDeque<Edge>()

    private var inFlightHandle: IbWriterHandle? = null
    private var inFlightJob: Job? = null
    private var timerJob: Job? = null
    private var lastWriteAtMillis: Long? = null
    private var drainDeadlineMillis: Long? = null
    private var isAborted = false
    private var isFinished = false
    private var failure: InputFailureReason? = null

    var hasNonNeutralAxes: Boolean = initialNonNeutralAxes
        private set

    val isActive: Boolean get() = !isFinished

    fun submit(sample: ContinuousSample): InputAdmission {
        control.requireTurn()
        if (isFinished || drainDeadlineMillis != null) return InputAdmission.UNAVAILABLE
        when (sample) {
            is ContinuousSample.Pointer -> {
                val merged = mergePointer(pendingPointer, sample) ?: return InputAdmission.OVERFLOW
                pendingPointer = merged
            }

            is ContinuousSample.Gamepad -> {
                pendingGamepad = sample.axes
            }
        }
        return pumpAndReport()
    }

    fun click(): InputAdmission = enqueueEdge(Edge.Click)

    fun release(axes: GamepadAxes): InputAdmission = enqueueEdge(Edge.Release(axes))

    fun finish(deadlineMillis: Long) {
        control.requireTurn()
        if (isFinished) return
        val existing = drainDeadlineMillis
        drainDeadlineMillis = if (existing == null) deadlineMillis else minOf(existing, deadlineMillis)
        pump()
    }

    fun abort() {
        control.requireTurn()
        if (isFinished) return
        isAborted = true
        clearPending()
        timerJob?.cancel()
        timerJob = null
        inFlightHandle?.revoke()
        inFlightJob?.cancel()
        inFlightJob = null
        complete(InputEnd.ABORTED)
    }

    private fun enqueueEdge(edge: Edge): InputAdmission {
        control.requireTurn()
        if (isFinished || drainDeadlineMillis != null) return InputAdmission.UNAVAILABLE
        if (pendingEdges.size >= MAX_EDGES) return InputAdmission.BUSY
        if (edge is Edge.Release) pendingGamepad = null
        pendingEdges.addLast(edge)
        return pumpAndReport()
    }

    private fun pumpAndReport(): InputAdmission {
        pump()
        return when (failure) {
            null -> InputAdmission.ADMITTED
            InputFailureReason.BUSY -> InputAdmission.BUSY
            InputFailureReason.UNAVAILABLE, InputFailureReason.UNCONFIRMED -> InputAdmission.UNAVAILABLE
        }
    }

    private fun pump() {
        if (isFinished) return
        val now = clock.nowMillis()
        val deadline = drainDeadlineMillis
        if (deadline != null && now >= deadline) {
            expireDrain()
            return
        }
        if (inFlightHandle != null) {
            if (deadline != null) scheduleTimer(deadline)
            return
        }
        val next = takeNextOutgoing(now, deadline)
        if (next == null) {
            if (deadline != null && !hasPending()) complete(InputEnd.DRAINED)
            return
        }
        startWrite(next, now, deadline)
    }

    private fun takeNextOutgoing(
        now: Long,
        deadline: Long?,
    ): Outgoing? {
        val last = lastWriteAtMillis
        val sampleDueAt = if (last == null) now else last + intervalMillis
        if (pendingPointer != null || pendingGamepad != null) {
            if (now >= sampleDueAt) {
                pendingPointer?.let { p ->
                    pendingPointer = null
                    return Outgoing(listOf(IbCodec.mouseMoveCommand(p.dx, p.dy)), isEdge = false, null)
                }
                pendingGamepad?.let { axes ->
                    pendingGamepad = null
                    return gamepadOutgoing(axes, isEdge = false)
                }
            }
            val wake = if (deadline != null) minOf(sampleDueAt, deadline) else sampleDueAt
            scheduleTimer(wake)
            return null
        }
        val edge = pendingEdges.removeFirstOrNull() ?: return null
        return when (edge) {
            Edge.Click -> Outgoing(listOf(MOUSE_LEFT_DOWN, MOUSE_LEFT_UP), isEdge = true, null)
            is Edge.Release -> gamepadOutgoing(edge.axes, isEdge = true)
        }
    }

    private fun startWrite(
        outgoing: Outgoing,
        now: Long,
        deadline: Long?,
    ) {
        when (val admission = writeBatch(outgoing.commands)) {
            IbWriteAdmission.Busy -> {
                failure = InputFailureReason.BUSY
                failAndStop()
            }

            IbWriteAdmission.Unavailable -> {
                failure = InputFailureReason.UNAVAILABLE
                failAndStop()
            }

            is IbWriteAdmission.Accepted -> {
                val handle = admission.handle
                inFlightHandle = handle
                val timeout =
                    if (deadline != null) {
                        minOf(WRITE_TIMEOUT_MILLIS, (deadline - now).coerceAtLeast(1L))
                    } else {
                        WRITE_TIMEOUT_MILLIS
                    }
                inFlightJob =
                    scope.launch {
                        val outcome =
                            try {
                                withTimeoutOrNull(timeout) { handle.result.await() } ?: run {
                                    handle.revoke()
                                    handle.result.await()
                                }
                            } catch (cancelled: CancellationException) {
                                handle.revoke()
                                throw cancelled
                            } finally {
                                handle.release()
                            }
                        control.turn { settleWrite(handle, outgoing, outcome) }
                    }
            }
        }
    }

    private fun settleWrite(
        handle: IbWriterHandle,
        outgoing: Outgoing,
        outcome: IbWriteResult,
    ) {
        if (inFlightHandle !== handle) return
        inFlightHandle = null
        inFlightJob = null
        if (isFinished) return
        when (outcome) {
            is IbWriteResult.Written -> {
                if (!outgoing.isEdge) lastWriteAtMillis = outcome.completedAtMillis
                outgoing.hasNonNeutralAxesAfterWrite?.let { hasNonNeutralAxes = it }
                pump()
            }

            is IbWriteResult.NotWritten -> {
                failure =
                    when (outcome.noWrite) {
                        IbWriteResult.NoWrite.QUEUE_FULL -> InputFailureReason.BUSY

                        IbWriteResult.NoWrite.UNUSABLE,
                        IbWriteResult.NoWrite.INVALID_BATCH,
                        -> InputFailureReason.UNAVAILABLE
                    }
                failAndStop()
            }

            is IbWriteResult.Failed -> {
                failure = InputFailureReason.UNCONFIRMED
                failAndStop()
            }
        }
    }

    private fun expireDrain() {
        inFlightHandle?.revoke()
        inFlightJob?.cancel()
        inFlightHandle = null
        inFlightJob = null
        failure = InputFailureReason.UNCONFIRMED
        failAndStop()
    }

    private fun failAndStop() {
        clearPending()
        timerJob?.cancel()
        timerJob = null
        complete(InputEnd.FAILED)
    }

    private fun complete(end: InputEnd) {
        if (isFinished) return
        isFinished = true
        timerJob?.cancel()
        timerJob = null
        if (end == InputEnd.FAILED && failure == null) failure = InputFailureReason.UNCONFIRMED
        onStopped(this, InputSettlement(end, failure, hasNonNeutralAxes))
    }

    private fun scheduleTimer(wakeAtMillis: Long) {
        timerJob?.cancel()
        val delay = wakeAtMillis - clock.nowMillis()
        if (delay <= 0) return
        timerJob =
            scope.launch {
                clock.sleep(delay)
                control.turn {
                    timerJob = null
                    pump()
                }
            }
    }

    private fun hasPending(): Boolean = pendingPointer != null || pendingGamepad != null || pendingEdges.isNotEmpty()

    private fun clearPending() {
        pendingPointer = null
        pendingGamepad = null
        pendingEdges.clear()
    }

    private fun gamepadOutgoing(
        axes: GamepadAxes,
        isEdge: Boolean,
    ): Outgoing {
        val lx = axes.leftX.deadbanded()
        val ly = axes.leftY.deadbanded()
        val rx = axes.rightX.deadbanded()
        val ry = axes.rightY.deadbanded()
        return Outgoing(
            commands = listOf(IbCodec.joystickCommand(lx, ly, rx, ry)),
            isEdge = isEdge,
            hasNonNeutralAxesAfterWrite = !IbCodec.areAxesNeutral(lx, ly, rx, ry),
        )
    }

    private fun Float.deadbanded(): Float = if (abs(this) < GAMEPAD_DEADBAND) 0f else this

    private fun mergePointer(
        old: ContinuousSample.Pointer?,
        added: ContinuousSample.Pointer,
    ): ContinuousSample.Pointer? {
        if (old == null) return added
        val dx = old.dx.toLong() + added.dx
        val dy = old.dy.toLong() + added.dy
        val intRange = Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()
        if (dx !in intRange || dy !in intRange) return null
        return ContinuousSample.Pointer(dx.toInt(), dy.toInt())
    }

    private companion object {
        const val MAX_EDGES = 16
        const val WRITE_TIMEOUT_MILLIS = 3_000L
        const val GAMEPAD_DEADBAND = 0.10f
    }
}

internal val MOUSE_LEFT_DOWN: IbCommand = IbCodec.keyDownCommand(IbConst.BTN_LEFT)
internal val MOUSE_LEFT_UP: IbCommand = IbCodec.keyUpCommand(IbConst.BTN_LEFT)
