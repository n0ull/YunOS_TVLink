package app.tvlink.device

import app.tvlink.connection.IbWriteResult
import app.tvlink.connection.IbWriter
import app.tvlink.connection.IbWriterAvailability
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.ib.IbCommand
import app.tvlink.proto.ib.IbConst
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

enum class RemoteAdmission { ACCEPTED, BUSY, UNAVAILABLE, STALE, INVALID_INPUT }

enum class RemoteFailureReason { BUSY, NOT_SENT, UNCONFIRMED }

enum class InputEnd { DRAINED, REVOKED, FAILED }

data class InputSettlement(
    val end: InputEnd,
    val failure: RemoteFailureReason?,
    val hasNonNeutralAxes: Boolean,
)

data class GamepadAxes(
    val leftX: Float = 0f,
    val leftY: Float = 0f,
    val rightX: Float = 0f,
    val rightY: Float = 0f,
) {
    internal fun isValid() = listOf(leftX, leftY, rightX, rightY).all { it in -1f..1f }
}

fun neutralGamepadCommand(): IbCommand = GamepadAxes().toFrame().command

private const val AXIS_CENTER = 128

private data class GamepadFrame(
    val command: IbCommand,
    val isNeutral: Boolean,
)

private fun GamepadAxes.toFrame(): GamepadFrame {
    val axes =
        listOf(
            0 to leftX.toWireAxis(),
            1 to leftY.toWireAxis(),
            2 to rightX.toWireAxis(),
            5 to rightY.toWireAxis(),
        )
    val body = axes.joinToString(",", "[", "]") { (axis, value) -> """{"axis":$axis,"value":$value}""" }
    return GamepadFrame(IbCommand(IbConst.PROTO_JOYSTICK, body), axes.all { (_, value) -> value == AXIS_CENTER })
}

private fun Float.toWireAxis(): Int = if (abs(this) < 0.05f) AXIS_CENTER else ((this + 1) * 255 / 2).roundToInt()

sealed interface ContinuousSample {
    data class Pointer(
        val dx: Int,
        val dy: Int,
    ) : ContinuousSample

    data class Gamepad(
        val axes: GamepadAxes,
    ) : ContinuousSample

    data class Motion(
        val kind: SensorKind,
        val x: Float,
        val y: Float,
        val z: Float,
    ) : ContinuousSample
}

enum class SensorKind { ACCELEROMETER, GYROSCOPE }

/**
 * One writer and one bounded queue for a continuous surface. Edges seal the preceding
 * sample segment so coalescing cannot move an input across a click or release.
 */
class InputSession(
    private val writer: IbWriter,
    private val clock: MonotonicClock,
    scope: CoroutineScope,
    private val onStopped: (InputSession, InputSettlement) -> Unit,
) {
    private enum class Kind(
        val interval: Long,
    ) {
        POINTER(40),
        GAMEPAD(40),
        ACCEL(50),
        GYRO(50),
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
            val write: Drain.Write,
        ) : Pending
    }

    private sealed interface Drain {
        data object Empty : Drain

        data class Stop(
            val end: InputEnd,
            val failure: RemoteFailureReason? = null,
        ) : Drain

        data class After(
            val time: Long,
        ) : Drain

        data class Write(
            val commands: List<IbCommand>,
            val role: Role,
            val hasNonNeutralAxesAfterWrite: Boolean? = null,
        ) : Drain
    }

    private val lock = Any()
    private val pending = ArrayDeque<Pending>()
    private val nextSampleTime = mutableMapOf<Kind, Long>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val stopped = CompletableDeferred<InputSettlement>()
    private var drainDeadline: Long? = null
    private var isAborted = false
    private var end: InputEnd? = null
    private var failure: RemoteFailureReason? = null
    private var hasNonNeutralAxes = false
    private val worker =
        scope.launch {
            try {
                drain()
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                stop(InputEnd.FAILED, RemoteFailureReason.UNCONFIRMED)
            }
        }

    init {
        worker.invokeOnCompletion {
            val settlement =
                synchronized(lock) {
                    val terminal = end ?: if (worker.isCancelled) InputEnd.REVOKED else InputEnd.FAILED
                    if (terminal == InputEnd.FAILED && failure == null) failure = RemoteFailureReason.UNCONFIRMED
                    end = terminal
                    pending.clear()
                    InputSettlement(terminal, failure, hasNonNeutralAxes)
                }
            writer.revoke()
            try {
                onStopped(this, settlement)
            } finally {
                stopped.complete(settlement)
            }
        }
    }

    private fun acceptsInput(): Boolean {
        val isEnding = isAborted || drainDeadline != null || end != null
        return !isEnding && writer.availability() == IbWriterAvailability.READY
    }

    fun submit(sample: ContinuousSample): RemoteAdmission =
        synchronized(lock) {
            if (!acceptsInput()) return RemoteAdmission.STALE
            if (!sample.isValid()) return RemoteAdmission.INVALID_INPUT
            val samples = pending.lastOrNull() as? Pending.Samples
            if (samples == null && pending.size >= CAPACITY) return RemoteAdmission.BUSY
            val segment = samples ?: Pending.Samples().also(pending::addLast)
            val kind = sample.kind()
            val previous = segment.values[kind]
            val merged = merge(previous, sample) ?: return RemoteAdmission.INVALID_INPUT
            segment.values[kind] = merged
            if (previous == null) wake.trySend(Unit)
            RemoteAdmission.ACCEPTED
        }

    /**
     * 一次点击边沿：按下与抬起必须在同一批写出。
     * 边界上强制成对，调用方不能只送一半——那会让先写出的按下失去配对的抬起。
     */
    fun click(
        down: IbCommand,
        up: IbCommand,
    ): RemoteAdmission = edge(Drain.Write(listOf(down, up), Role.Click))

    fun release(axes: GamepadAxes): RemoteAdmission {
        if (!axes.isValid()) return RemoteAdmission.INVALID_INPUT
        return edge(gamepadWrite(axes, Role.Release))
    }

    private fun edge(write: Drain.Write): RemoteAdmission =
        synchronized(lock) {
            if (!acceptsInput()) return RemoteAdmission.STALE
            if (pending.size >= CAPACITY) return RemoteAdmission.BUSY
            pending.addLast(Pending.Edge(write))
            wake.trySend(Unit)
            RemoteAdmission.ACCEPTED
        }

    fun finish(deadline: Long) {
        synchronized(lock) {
            if (isAborted || end != null) return
            drainDeadline = minOf(drainDeadline ?: deadline, deadline)
        }
        wake.trySend(Unit)
    }

    fun abort() {
        synchronized(lock) {
            if (end != null) return
            isAborted = true
            pending.clear()
        }
        // The old lease is already revoked. Let any submitted batch return its write facts.
        wake.trySend(Unit)
    }

    suspend fun awaitDrained(): InputSettlement = stopped.await()

    private suspend fun drain() {
        while (true) {
            when (val step = next()) {
                Drain.Empty -> {
                    wake.receive()
                }

                is Drain.Stop -> {
                    stop(step.end, step.failure)
                    return
                }

                is Drain.After -> {
                    awaitSampleOrInput(step.time)
                }

                is Drain.Write -> {
                    if (!write(step)) return
                }
            }
        }
    }

    private fun stop(
        end: InputEnd,
        reason: RemoteFailureReason? = null,
    ) {
        synchronized(lock) {
            this.end = end
            if (reason != null) failure = reason
        }
    }

    private suspend fun awaitSampleOrInput(deadline: Long) =
        coroutineScope {
            val timer = async { clock.waitUntil(deadline) }
            try {
                select<Unit> {
                    wake.onReceive { }
                    timer.onAwait { }
                }
            } finally {
                timer.cancel()
            }
        }

    private suspend fun write(step: Drain.Write): Boolean {
        val timeout =
            synchronized(lock) {
                if (isAborted) return@synchronized null
                val deadline = drainDeadline ?: return@synchronized WRITE_TIMEOUT_MILLIS
                minOf(WRITE_TIMEOUT_MILLIS, deadline - clock.now())
            }
        if (timeout == null) {
            stop(InputEnd.REVOKED)
            return false
        }
        if (timeout <= 0) {
            val expired = expireDrain()
            stop(expired.end, expired.failure)
            return false
        }
        return when (val receipt = writer.writeBatch(step.commands, timeout)) {
            IbWriteResult.Written -> {
                val role = step.role
                if (role is Role.Sample) nextSampleTime[role.kind] = clock.now() + role.kind.interval
                step.hasNonNeutralAxesAfterWrite?.let { hasNonNeutralAxes = it }
                true
            }

            is IbWriteResult.NotWritten -> {
                handleNotWritten(step.role, receipt.reason)
            }

            IbWriteResult.Unconfirmed -> {
                stop(InputEnd.FAILED, RemoteFailureReason.UNCONFIRMED)
                false
            }
        }
    }

    private fun handleNotWritten(
        role: Role,
        reason: IbWriteResult.NoWrite,
    ): Boolean {
        if (reason == IbWriteResult.NoWrite.QUEUE_FULL) {
            if (role is Role.Sample) {
                nextSampleTime[role.kind] = clock.now() + role.kind.interval
                return true
            }
            if (role == Role.Click || !hasNonNeutralAxes) {
                failure = RemoteFailureReason.NOT_SENT
                return true
            }
        }
        val outcome = if (reason == IbWriteResult.NoWrite.SESSION_UNAVAILABLE) InputEnd.REVOKED else InputEnd.FAILED
        stop(outcome, RemoteFailureReason.NOT_SENT)
        return false
    }

    private fun next(): Drain =
        synchronized(lock) {
            if (isAborted) return@synchronized Drain.Stop(InputEnd.REVOKED)
            val deadline = drainDeadline
            val head = pending.firstOrNull()
            if (head == null) {
                if (deadline == null) return@synchronized Drain.Empty
                val isSessionLost = writer.availability() == IbWriterAvailability.SESSION_UNAVAILABLE
                return@synchronized Drain.Stop(if (isSessionLost) InputEnd.REVOKED else InputEnd.DRAINED)
            }
            val now = clock.now()
            if (deadline != null && now >= deadline) {
                return@synchronized expireDrain()
            }
            when (head) {
                is Pending.Edge -> {
                    pending.removeFirst()
                    head.write
                }

                is Pending.Samples -> {
                    nextSample(head, now, deadline)
                }
            }
        }

    private fun expireDrain(): Drain.Stop =
        if (writer.availability() == IbWriterAvailability.SESSION_UNAVAILABLE) {
            Drain.Stop(InputEnd.REVOKED)
        } else {
            Drain.Stop(InputEnd.FAILED, RemoteFailureReason.NOT_SENT)
        }

    private fun nextSample(
        segment: Pending.Samples,
        now: Long,
        deadline: Long?,
    ): Drain {
        val kind = segment.values.keys.minBy { nextSampleTime[it] ?: now }
        val due = nextSampleTime[kind] ?: now
        if (due > now) return Drain.After(minOf(due, deadline ?: due))
        val sample = checkNotNull(segment.values.remove(kind))
        if (segment.values.isEmpty()) pending.removeFirst()
        val role = Role.Sample(kind)
        return when (sample) {
            is ContinuousSample.Pointer -> {
                val command = IbCommand(IbConst.PROTO_MOUSE, "[${IbConst.EV_REL},0,${sample.dx},${sample.dy},0]")
                Drain.Write(listOf(command), role)
            }

            is ContinuousSample.Gamepad -> {
                gamepadWrite(sample.axes, role)
            }

            is ContinuousSample.Motion -> {
                Drain.Write(listOf(motion(sample)), role)
            }
        }
    }

    private fun ContinuousSample.kind() =
        when (this) {
            is ContinuousSample.Pointer -> Kind.POINTER
            is ContinuousSample.Gamepad -> Kind.GAMEPAD
            is ContinuousSample.Motion -> if (kind == SensorKind.ACCELEROMETER) Kind.ACCEL else Kind.GYRO
        }

    private fun ContinuousSample.isValid() =
        when (this) {
            is ContinuousSample.Gamepad -> axes.isValid()
            is ContinuousSample.Motion -> x.isFinite() && y.isFinite() && z.isFinite()
            is ContinuousSample.Pointer -> true
        }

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

    // Match the original client's portrait axes and fixed-point units (docs/re/02-remote-control.md §4.4).
    private fun motion(sample: ContinuousSample.Motion): IbCommand =
        with(sample) {
            if (kind == SensorKind.ACCELEROMETER) {
                IbCommand(
                    IbConst.PROTO_G_SENSOR,
                    "[${(x * 2000).toInt()},${(y * -2000).toInt()},${(z * 1000).toInt()}]",
                )
            } else {
                val scale = 286.47888f
                IbCommand(
                    IbConst.PROTO_GYRO_SENSOR,
                    "[${(x * scale).toInt()},${(y * scale).toInt()},${(z * scale).toInt()}]",
                )
            }
        }

    private fun gamepadWrite(
        axes: GamepadAxes,
        role: Role,
    ): Drain.Write {
        val frame = axes.toFrame()
        return Drain.Write(listOf(frame.command), role, hasNonNeutralAxesAfterWrite = !frame.isNeutral)
    }

    private companion object {
        const val CAPACITY = 64
        const val WRITE_TIMEOUT_MILLIS = 3_000L
    }
}
