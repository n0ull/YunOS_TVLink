package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IbTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Why a continuous-input submission was not queued. */
internal enum class InputAdmission { ACCEPTED, BUSY, STALE, INVALID_INPUT }

/** How a drained continuous-input stream ended. */
internal enum class InputEnd { DRAINED, REVOKED, FAILED }

/** Why a drained stream reports a user-visible input failure, when it ends with one. */
internal enum class InputFailureReason { BUSY, NOT_SENT, UNCONFIRMED }

/**
 * Settlement of one [InputSession]. [hasNonNeutralAxes] reflects the last gamepad frame that
 * was actually written, never the latest submitted UI value, so mode transitions can decide
 * whether the TV still needs a neutral frame.
 */
internal data class InputSettlement(
    val end: InputEnd,
    val failure: InputFailureReason?,
    val hasNonNeutralAxes: Boolean,
)

/** One admitted IB batch as the input stream consumes it; DeviceLink hands out the real one. */
internal interface IbBatchHandle {
    /** IB session the batch was admitted on; settlements from older sessions are discarded. */
    val sessionId: Long
    val result: Deferred<IbTransport.WriteResult>

    fun revoke()

    fun release()
}

/** Admission of one IB batch, mirroring DeviceLink's typed outcomes. */
internal sealed interface IbBatchAdmission {
    data class Accepted(
        val handle: IbBatchHandle,
    ) : IbBatchAdmission

    data object Busy : IbBatchAdmission

    data object Unavailable : IbBatchAdmission
}

/** One continuous sample. Pointer deltas accumulate; gamepad samples carry the latest axes. */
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
 * One writer session for continuous input (pointer moves and joystick frames), owned by Remote.
 *
 * All state changes run inside the caller's control turn; write settlements and throttle
 * wakeups re-enter through [control]. Submissions happen synchronously in the turn: the
 * first due sample is admitted immediately, later ones merge per kind into the tail segment
 * (pointer deltas sum, gamepad snapshots replace) until a click/release edge seals the
 * segment. Capacity counts segments and edges, not samples, and merging into a tail segment
 * stays possible on a full queue. Throttling (40 ms per kind) starts at the actual write
 * completion reported by the transport, so a slow write cannot compress the gap.
 *
 * A queue-full sample is dropped and only advances its throttle clock; a queue-full click is
 * recorded as not sent but draining continues; a queue-full release while the last written
 * frame was non-neutral fails the stream so the owner can re-centre explicitly.
 */
@Suppress("LongParameterList") // Session wiring is assembled in one place (Remote/AppControl).
internal class InputSession(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    val selectionId: Long,
    val sessionId: Long,
    private val writeIb: (selectionId: Long, ibSessionId: Long, commands: List<IbCommand>) -> IbBatchAdmission,
    private val isSessionCurrent: () -> Boolean,
    private val onStopped: (InputSession, InputSettlement) -> Unit,
) {
    private enum class Kind(
        val intervalMillis: Long,
    ) {
        POINTER(40),
        GAMEPAD(40),
    }

    private sealed interface Role {
        data class Sample(
            val kind: Kind,
        ) : Role

        data object Click : Role

        data object Release : Role
    }

    private sealed interface Pending {
        class Samples(
            val values: MutableMap<Kind, ContinuousSample> = linkedMapOf(),
        ) : Pending

        data class Edge(
            val write: DrainWrite,
        ) : Pending
    }

    private data class DrainWrite(
        val commands: List<IbCommand>,
        val role: Role,
        val hasNonNeutralAxesAfterWrite: Boolean? = null,
    )

    private val pending = ArrayDeque<Pending>()
    private val nextSampleAtMillis = mutableMapOf<Kind, Long>()
    private var timerJob: Job? = null
    private var inFlightHandle: IbBatchHandle? = null
    private var inFlightToken = 0L
    private var drainDeadlineMillis: Long? = null
    private var isAborted = false
    private var isFinished = false
    private var failure: InputFailureReason? = null
    private var hasNonNeutralAxes = false

    /**
     * Queues [sample], merging it into the tail segment when one is open. Returns BUSY only
     * when a new segment would exceed capacity; merging into an existing segment always fits.
     */
    fun submit(sample: ContinuousSample): InputAdmission {
        requireTurn()
        if (!acceptsInput()) return InputAdmission.STALE
        val segment =
            pending.lastOrNull() as? Pending.Samples ?: run {
                if (pending.size >= CAPACITY) return InputAdmission.BUSY
                Pending.Samples().also(pending::addLast)
            }
        val kind = sample.kind()
        val merged = merge(segment.values[kind], sample) ?: return InputAdmission.INVALID_INPUT
        segment.values[kind] = merged
        pump()
        return InputAdmission.ACCEPTED
    }

    /** Queues one atomic click edge (down and up in a single batch) behind prior samples. */
    fun click(
        down: IbCommand,
        up: IbCommand,
    ): InputAdmission = edge(DrainWrite(listOf(down, up), Role.Click))

    /** Queues a stick-release frame as an edge; its axes are encoded exactly as supplied. */
    fun release(axes: GamepadAxes): InputAdmission = edge(gamepadWrite(axes, Role.Release))

    /** Seals the stream: no new input is accepted and queued work drains until [deadlineMillis]. */
    fun finish(deadlineMillis: Long) {
        requireTurn()
        if (isAborted || isFinished) return
        drainDeadlineMillis = minOf(drainDeadlineMillis ?: deadlineMillis, deadlineMillis)
        if (pending.isEmpty() && inFlightHandle == null) {
            finishWith(finalEndAfterDrain())
        } else {
            if (inFlightHandle != null) scheduleTimer(deadlineMillis)
            pump()
        }
    }

    /** Drops queued work and revokes the in-flight batch; settlement reports REVOKED. */
    fun abort() {
        requireTurn()
        if (isFinished) return
        isAborted = true
        pending.clear()
        timerJob?.cancel()
        timerJob = null
        inFlightHandle?.revoke()
        if (inFlightHandle == null) finishWith(InputEnd.REVOKED)
        // With a batch in flight the settlement completes the stream as REVOKED.
    }

    private fun edge(write: DrainWrite): InputAdmission {
        requireTurn()
        if (!acceptsInput()) return InputAdmission.STALE
        if (pending.size >= CAPACITY) return InputAdmission.BUSY
        pending.addLast(Pending.Edge(write))
        pump()
        return InputAdmission.ACCEPTED
    }

    private fun acceptsInput(): Boolean = !isAborted && !isFinished && drainDeadlineMillis == null

    private fun pump() {
        requireTurn()
        if (isFinished) return
        if (isDrainDeadlineExpiredWithWork()) {
            expireDrain()
            return
        }
        if (inFlightHandle != null) return
        if (isAborted) {
            finishWith(InputEnd.REVOKED)
            return
        }
        val write = takeNextWrite(clock.nowMillis()) ?: return
        startWrite(write)
    }

    private fun isDrainDeadlineExpiredWithWork(): Boolean {
        val deadline = drainDeadlineMillis ?: return false
        val hasWork = inFlightHandle != null || pending.isNotEmpty()
        return hasWork && clock.nowMillis() >= deadline
    }

    /** Removes and returns the next due write, or null when idle or waiting out a throttle. */
    private fun takeNextWrite(now: Long): DrainWrite? {
        val head = pending.firstOrNull()
        if (head == null) {
            if (drainDeadlineMillis != null) finishWith(finalEndAfterDrain())
            return null
        }
        return when (head) {
            is Pending.Edge -> {
                pending.removeFirst()
                head.write
            }

            is Pending.Samples -> {
                takeDueSampleWrite(head, now)
            }
        }
    }

    private fun takeDueSampleWrite(
        segment: Pending.Samples,
        now: Long,
    ): DrainWrite? {
        val kind = segment.values.keys.minBy { nextSampleAtMillis[it] ?: now }
        val dueAtMillis = nextSampleAtMillis[kind] ?: now
        if (dueAtMillis > now) {
            scheduleTimer(minOf(dueAtMillis, drainDeadlineMillis ?: dueAtMillis))
            return null
        }
        val sample = checkNotNull(segment.values.remove(kind))
        if (segment.values.isEmpty()) pending.removeFirst()
        return writeFor(sample)
    }

    private fun startWrite(write: DrainWrite) {
        when (val admission = writeIb(selectionId, sessionId, write.commands)) {
            IbBatchAdmission.Busy -> {
                settleOutcome(write, queueFullOutcome())
            }

            IbBatchAdmission.Unavailable -> {
                settleOutcome(write, unusableOutcome())
            }

            is IbBatchAdmission.Accepted -> {
                val handle = admission.handle
                if (handle.sessionId != sessionId) {
                    // The batch was admitted on a newer session than this stream belongs to;
                    // revoke it before it can write and end this stream as revoked.
                    handle.revoke()
                    handle.release()
                    settleOutcome(write, unusableOutcome())
                    return
                }
                val token = ++inFlightToken
                inFlightHandle = handle
                scope.launch {
                    val outcome =
                        try {
                            awaitOutcome(handle)
                        } finally {
                            handle.release()
                        }
                    control.turn {
                        if (inFlightToken == token && inFlightHandle === handle) {
                            inFlightHandle = null
                            settleOutcome(write, outcome)
                        }
                    }
                }
            }
        }
    }

    /**
     * Awaits one batch, revoking it on timeout and then awaiting the real settlement:
     * a batch already in its native write may still land, and only its true outcome
     * may advance the axes/throttle state. Release stays with the caller exactly once.
     */
    private suspend fun awaitOutcome(handle: IbBatchHandle): IbTransport.WriteResult =
        try {
            withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { handle.result.await() } ?: run {
                handle.revoke()
                handle.result.await()
            }
        } catch (error: CancellationException) {
            handle.revoke()
            throw error
        }

    private fun settleOutcome(
        write: DrainWrite,
        outcome: IbTransport.WriteResult,
    ) {
        requireTurn()
        when (outcome) {
            is IbTransport.WriteResult.Written -> {
                val role = write.role
                if (role is Role.Sample) {
                    nextSampleAtMillis[role.kind] = outcome.completedAtMillis + role.kind.intervalMillis
                }
                write.hasNonNeutralAxesAfterWrite?.let { hasNonNeutralAxes = it }
            }

            is IbTransport.WriteResult.NotWritten -> {
                val isQueueFullHandled =
                    when (outcome.noWrite) {
                        IbTransport.WriteResult.NoWrite.QUEUE_FULL -> {
                            handleQueueFull(write.role)
                        }

                        IbTransport.WriteResult.NoWrite.UNUSABLE -> {
                            stop(InputEnd.REVOKED, InputFailureReason.NOT_SENT)
                            false
                        }

                        IbTransport.WriteResult.NoWrite.INVALID_BATCH -> {
                            stop(InputEnd.FAILED, InputFailureReason.NOT_SENT)
                            false
                        }
                    }
                if (!isQueueFullHandled) return
            }

            is IbTransport.WriteResult.Failed -> {
                // Partial write: the transport has already closed the session.
                stop(InputEnd.FAILED, InputFailureReason.UNCONFIRMED)
                return
            }
        }
        if (isAborted) {
            finishWith(InputEnd.REVOKED)
            return
        }
        if (isFinished) return
        if (drainDeadlineMillis != null && pending.isEmpty()) {
            finishWith(finalEndAfterDrain())
            return
        }
        pump()
    }

    /** Returns false when the stream must stop instead of continuing to drain. */
    private fun handleQueueFull(role: Role): Boolean =
        when {
            role is Role.Sample -> {
                nextSampleAtMillis[role.kind] = clock.nowMillis() + role.kind.intervalMillis
                true
            }

            role == Role.Click || !hasNonNeutralAxes -> {
                failure = InputFailureReason.NOT_SENT
                true
            }

            else -> {
                // A release that cannot leave while the TV holds non-neutral axes is a
                // failure the owner must repair with an explicit neutral frame.
                stop(InputEnd.FAILED, InputFailureReason.NOT_SENT)
                false
            }
        }

    private fun stop(
        end: InputEnd,
        reason: InputFailureReason? = null,
    ) {
        if (reason != null) failure = reason
        finishWith(end)
    }

    private fun expireDrain() {
        // Revoke the in-flight batch synchronously: this stream is about to be reported as
        // not sent, so the batch must not land on the TV after the settlement.
        inFlightHandle?.revoke()
        inFlightHandle = null
        inFlightToken++
        if (isSessionCurrent()) {
            stop(InputEnd.FAILED, InputFailureReason.NOT_SENT)
        } else {
            finishWith(InputEnd.REVOKED)
        }
    }

    private fun finalEndAfterDrain(): InputEnd = if (isSessionCurrent()) InputEnd.DRAINED else InputEnd.REVOKED

    private fun finishWith(end: InputEnd) {
        requireTurn()
        if (isFinished) return
        isFinished = true
        pending.clear()
        timerJob?.cancel()
        timerJob = null
        if (end == InputEnd.FAILED && failure == null) failure = InputFailureReason.UNCONFIRMED
        onStopped(this, InputSettlement(end, failure, hasNonNeutralAxes))
    }

    private fun scheduleTimer(wakeAtMillis: Long) {
        timerJob?.cancel()
        val delayMillis = wakeAtMillis - clock.nowMillis()
        if (delayMillis <= 0) return
        timerJob =
            scope.launch {
                clock.sleep(delayMillis)
                control.turn {
                    timerJob = null
                    pump()
                }
            }
    }

    private fun writeFor(sample: ContinuousSample): DrainWrite =
        when (sample) {
            is ContinuousSample.Pointer -> {
                DrainWrite(
                    listOf(IbCodec.mouseMoveCommand(sample.dx, sample.dy)),
                    Role.Sample(Kind.POINTER),
                )
            }

            is ContinuousSample.Gamepad -> {
                gamepadWrite(sample.axes, Role.Sample(Kind.GAMEPAD))
            }
        }

    private fun gamepadWrite(
        axes: GamepadAxes,
        role: Role,
    ): DrainWrite {
        // The 0.10 stick deadband is a Remote input semantic: magnitudes inside it are
        // neutral here, before the pure wire quantization in IbCodec ever sees them.
        val effective = axes.withDeadband()
        return DrainWrite(
            commands =
                listOf(
                    IbCodec.joystickCommand(
                        effective.leftX,
                        effective.leftY,
                        effective.rightX,
                        effective.rightY,
                    ),
                ),
            role = role,
            hasNonNeutralAxesAfterWrite =
                !IbCodec.areAxesNeutral(
                    effective.leftX,
                    effective.leftY,
                    effective.rightX,
                    effective.rightY,
                ),
        )
    }

    private fun GamepadAxes.withDeadband(): GamepadAxes =
        GamepadAxes(
            leftX = leftX.deadbanded(),
            leftY = leftY.deadbanded(),
            rightX = rightX.deadbanded(),
            rightY = rightY.deadbanded(),
        )

    private fun Float.deadbanded(): Float = if (kotlin.math.abs(this) < GAMEPAD_DEADBAND) 0f else this

    private fun merge(
        old: ContinuousSample?,
        added: ContinuousSample,
    ): ContinuousSample? {
        if (old !is ContinuousSample.Pointer || added !is ContinuousSample.Pointer) return added
        return try {
            ContinuousSample.Pointer(Math.addExact(old.dx, added.dx), Math.addExact(old.dy, added.dy))
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun ContinuousSample.kind(): Kind =
        when (this) {
            is ContinuousSample.Pointer -> Kind.POINTER
            is ContinuousSample.Gamepad -> Kind.GAMEPAD
        }

    private fun queueFullOutcome() =
        IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL)

    private fun unusableOutcome() =
        IbTransport.WriteResult.NotWritten("Unavailable", IbTransport.WriteResult.NoWrite.UNUSABLE)

    private companion object {
        const val CAPACITY = 64
        const val WRITE_TIMEOUT_MILLIS = 3_000L

        /** Stick deadband of the Remote input semantic; IbCodec stays a pure wire mapping. */
        const val GAMEPAD_DEADBAND = 0.10f
    }
}

internal val MOUSE_LEFT_DOWN: IbCommand = IbCodec.keyDownCommand(IbConst.BTN_LEFT)
internal val MOUSE_LEFT_UP: IbCommand = IbCodec.keyUpCommand(IbConst.BTN_LEFT)
