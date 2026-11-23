package app.tvlink.device

import app.tvlink.connection.IbAccess
import app.tvlink.connection.IbAppObservation
import app.tvlink.connection.IbSessionRef
import app.tvlink.connection.IbWriteResult
import app.tvlink.connection.IbWriterAdmission
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.proto.ib.IbCommand
import app.tvlink.proto.ib.IbConst
import app.tvlink.proto.ib.RcKey
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.OpCmdKey
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

enum class RemoteMode(
    internal val ibMode: Int,
) {
    KEYPAD(IbConst.CHANGETYPE_DEFAULT),
    TOUCHPAD(IbConst.CHANGETYPE_DEFAULT),
    JOYSTICK(IbConst.CHANGETYPE_JOYSTICK),
    WHEEL(IbConst.CHANGETYPE_DEFAULT),
    MOTION(IbConst.CHANGETYPE_MOTIONPAD),
}

data class RemoteInputContext(
    val selectionId: Long,
    val session: IbSessionRef?,
    val modeEpoch: Long,
)

data class RemoteFailure(
    val selectionId: Long,
    val sequence: Long,
    val reason: RemoteFailureReason,
)

data class RemoteState(
    val selectionId: Long = 0,
    val isIbReady: Boolean = false,
    val mode: RemoteMode = RemoteMode.KEYPAD,
    val currentApp: String? = null,
    val input: RemoteInputContext = RemoteInputContext(0, null, 0),
    val isModeChanging: Boolean = false,
    val failure: RemoteFailure? = null,
)

/** Owns remote mode, input eligibility and routing through the accepted channels. */
class RcController(
    private val idc: IdcAccess,
    private val ib: IbAccess,
    private val changes: StateFlow<ConnectionChange>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val permitsTarget: (Long) -> Boolean,
    val hasMotionSensor: Boolean = true,
) {
    private class InputTransition(
        val session: IbSessionRef,
        val mode: RemoteMode?,
        val deadline: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val stateValue = MutableStateFlow(RemoteState())
    val state: StateFlow<RemoteState> = stateValue
    private var context = ConnectionChange(SelectionSnapshot(), app.tvlink.connection.IdcContext())
    private var appSubscription: AutoCloseable? = null
    private var appSequence = 0L
    private var epoch = 0L
    private var failureSequence = 0L
    private var isDestroyed = false
    private var isForeground = true
    private var desiredMode = RemoteMode.KEYPAD
    private var stream: InputSession? = null
    private var transition: InputTransition? = null
    private var clicksInFlight = 0
    internal var beforeChannelInstallation: () -> Unit = {}

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            changes.collect { reconcile(it) }
        }
    }

    private fun reconcile(change: ConnectionChange) {
        val ref =
            synchronized(lock) {
                if (isDestroyed) return
                val previous = context
                context = change
                if (previous.snapshot.selectionId != change.snapshot.selectionId) {
                    desiredMode = RemoteMode.KEYPAD
                    stateValue.value = RemoteState(selectionId = change.snapshot.selectionId)
                }
                if (previous.ib.session == change.ib.session) return
                val previousStream = stream
                stream = null
                transition = null
                clicksInFlight = 0
                appSubscription?.close()
                appSubscription = null
                appSequence = 0
                val input = RemoteInputContext(change.snapshot.selectionId, change.ib.session, ++epoch)
                stateValue.value =
                    stateValue.value.copy(isIbReady = false, input = input, currentApp = null, isModeChanging = false)
                previousStream?.abort()
                change.ib.session?.also { candidate ->
                    appSubscription = ib.observeCurrentApp { observation -> observeApp(candidate, observation) }
                }
            } ?: return
        beforeChannelInstallation()
        synchronized(lock) {
            if (!isCurrentSession(ref)) return
            val desired = desiredMode
            if (desired.ibMode == IbConst.CHANGETYPE_DEFAULT) {
                stateValue.value = stateValue.value.copy(isIbReady = true, mode = desired)
            } else {
                sealInput(ref, desired)
            }
        }
    }

    private fun observeApp(
        expected: IbSessionRef,
        observation: IbAppObservation,
    ) {
        synchronized(lock) {
            if (isDestroyed || observation.session != expected || context.ib.session != expected) return
            if (observation.sequence <= appSequence) return
            appSequence = observation.sequence
            stateValue.value = stateValue.value.copy(currentApp = observation.packageName)
        }
    }

    private fun reportFailure(
        selectionId: Long,
        reason: RemoteFailureReason?,
    ) {
        if (reason == null || !hasSelectedTarget(selectionId)) return
        stateValue.value = stateValue.value.copy(failure = RemoteFailure(selectionId, ++failureSequence, reason))
    }

    private fun reject(admission: RemoteAdmission): RemoteAdmission {
        val reason = if (admission == RemoteAdmission.BUSY) RemoteFailureReason.BUSY else RemoteFailureReason.NOT_SENT
        reportFailure(context.snapshot.selectionId, reason)
        return admission
    }

    private fun hasSelectedTarget(expected: Long): Boolean =
        !isDestroyed &&
            expected == context.snapshot.selectionId &&
            changes.value.snapshot.selectionId == expected &&
            context.snapshot.target != null &&
            permitsTarget(expected)

    private fun isCurrentSession(session: IbSessionRef): Boolean {
        val isSameSession = context.ib.session == session && changes.value.ib.session == session
        return isSameSession && hasSelectedTarget(session.selectionId)
    }

    fun keyClick(
        key: RcKey,
        expectedSelectionId: Long,
    ): RemoteAdmission =
        synchronized(lock) {
            if (!isForeground || !hasSelectedTarget(expectedSelectionId)) return@synchronized RemoteAdmission.STALE
            if (transition != null) return@synchronized reject(RemoteAdmission.BUSY)
            val ib = context.ib.session
            val isIbUsable =
                ib != null && stateValue.value.isIbReady && (!key.needIb313 || (context.ib.version ?: 0) >= 313)
            if (isIbUsable) {
                val down = keyCommand(key, true)
                val up = keyCommand(key, false)
                return@synchronized submitClick(checkNotNull(ib), down, up)
            }
            submitIdcClick(key, expectedSelectionId)
        }

    private fun submitIdcClick(
        key: RcKey,
        expectedSelectionId: Long,
    ): RemoteAdmission {
        val session = context.context.session
        if (key.androidVal == 0 || session == null) return reject(RemoteAdmission.UNAVAILABLE)
        val writer =
            when (val admission = idc.writer(session)) {
                is WriterAdmission.Created -> admission.writer
                WriterAdmission.Busy -> return reject(RemoteAdmission.BUSY)
                WriterAdmission.Unavailable -> return reject(RemoteAdmission.UNAVAILABLE)
            }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val result = withTimeout(3_000) { writer.writeCommand(OpCmdKey(key.androidVal, 0)) }
                val reason =
                    when (result) {
                        is IdcConnection.WriteResult.Written -> null
                        is IdcConnection.WriteResult.NotWritten -> RemoteFailureReason.NOT_SENT
                        is IdcConnection.WriteResult.Failed -> RemoteFailureReason.UNCONFIRMED
                    }
                synchronized(lock) {
                    reportFailure(expectedSelectionId, reason)
                }
            } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
                synchronized(lock) { reportFailure(expectedSelectionId, RemoteFailureReason.UNCONFIRMED) }
            } finally {
                writer.revoke()
            }
        }
        return RemoteAdmission.ACCEPTED
    }

    private fun keyCommand(
        key: RcKey,
        isDown: Boolean,
    ) = IbCommand(IbConst.PROTO_MOUSE, "[${IbConst.EV_KEY},${key.ibVal},0,0,${if (isDown) 1 else 0}]")

    private fun valid(input: RemoteInputContext): Boolean {
        val session = input.session ?: return false
        val current = stateValue.value
        return isForeground && input == current.input && current.isIbReady && isCurrentSession(session)
    }

    private fun submitContinuous(
        input: RemoteInputContext,
        isRelease: Boolean = false,
        offer: (InputSession) -> RemoteAdmission,
    ): RemoteAdmission =
        synchronized(lock) {
            if (!valid(input)) return@synchronized RemoteAdmission.STALE
            if (transition != null || clicksInFlight > 0) return@synchronized RemoteAdmission.BUSY
            val ref = checkNotNull(input.session)
            val active =
                stream ?: when (val admission = ib.writer(ref)) {
                    is IbWriterAdmission.Created -> {
                        InputSession(admission.writer, clock, scope) { completed, result ->
                            synchronized(lock) { settleStream(ref, completed, result) }
                        }.also { stream = it }
                    }

                    IbWriterAdmission.Busy -> {
                        return@synchronized reject(RemoteAdmission.BUSY)
                    }

                    IbWriterAdmission.Unavailable -> {
                        return@synchronized reject(RemoteAdmission.UNAVAILABLE)
                    }
                }
            val result = offer(active)
            if (result == RemoteAdmission.BUSY && isRelease) {
                sealInput(ref, mode = null)
                return@synchronized reject(result)
            }
            result
        }

    private fun submitIb(
        ref: IbSessionRef,
        commands: List<IbCommand>,
        timeoutMillis: Long,
        settle: (IbWriteResult) -> Unit,
    ): RemoteAdmission {
        val writer =
            when (val admission = ib.writer(ref)) {
                is IbWriterAdmission.Created -> admission.writer
                IbWriterAdmission.Busy -> return RemoteAdmission.BUSY
                IbWriterAdmission.Unavailable -> return RemoteAdmission.UNAVAILABLE
            }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result =
                try {
                    writer.writeBatch(commands, timeoutMillis)
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) {
                        if (isCurrentSession(ref)) ib.reportInputLoss(ref)
                    }
                    IbWriteResult.Unconfirmed
                } finally {
                    writer.revoke()
                }
            synchronized(lock) { settle(result) }
        }
        return RemoteAdmission.ACCEPTED
    }

    private fun submitClick(
        ref: IbSessionRef,
        down: IbCommand,
        up: IbCommand,
    ): RemoteAdmission {
        val active = stream
        if (active != null) {
            val admission = active.click(down, up)
            return if (admission == RemoteAdmission.BUSY) reject(admission) else admission
        }
        clicksInFlight++
        val admission =
            submitIb(ref, listOf(down, up), INPUT_TIMEOUT_MILLIS) { result ->
                reportFailure(ref.selectionId, result.failureReason())
                if (context.ib.session == ref) clicksInFlight--
                if (!isCurrentSession(ref)) return@submitIb
                if (result.sessionWasLost()) {
                    hideLostSession()
                } else {
                    val pending = transition
                    if (pending != null && clicksInFlight == 0) continueTransition(pending)
                }
            }
        if (admission == RemoteAdmission.ACCEPTED) return admission
        clicksInFlight--
        return reject(admission)
    }

    fun mouseMove(
        input: RemoteInputContext,
        dx: Int,
        dy: Int,
    ): RemoteAdmission = submitContinuous(input) { it.submit(ContinuousSample.Pointer(dx, dy)) }

    fun mouseClick(input: RemoteInputContext): RemoteAdmission =
        synchronized(lock) {
            if (!valid(input)) return@synchronized RemoteAdmission.STALE
            if (transition != null) return@synchronized reject(RemoteAdmission.BUSY)
            val down = IbCommand(IbConst.PROTO_MOUSE, "[${IbConst.EV_KEY},${IbConst.BTN_LEFT},0,0,1]")
            val up = IbCommand(IbConst.PROTO_MOUSE, "[${IbConst.EV_KEY},${IbConst.BTN_LEFT},0,0,0]")
            submitClick(checkNotNull(input.session), down, up)
        }

    fun joystick(
        input: RemoteInputContext,
        axes: GamepadAxes,
        isRelease: Boolean = false,
    ): RemoteAdmission =
        submitContinuous(input, isRelease) {
            if (isRelease) it.release(axes) else it.submit(ContinuousSample.Gamepad(axes))
        }

    fun motion(
        input: RemoteInputContext,
        kind: SensorKind,
        x: Float,
        y: Float,
        z: Float,
    ): RemoteAdmission {
        if (!hasMotionSensor) return RemoteAdmission.UNAVAILABLE
        return submitContinuous(input) { it.submit(ContinuousSample.Motion(kind, x, y, z)) }
    }

    private fun isSensorAvailable(mode: RemoteMode): Boolean = mode != RemoteMode.MOTION || hasMotionSensor

    fun setMode(
        mode: RemoteMode,
        expectedSelectionId: Long,
    ): RemoteAdmission =
        synchronized(lock) {
            if (!isForeground || !hasSelectedTarget(expectedSelectionId)) return@synchronized RemoteAdmission.STALE
            if (transition != null) return@synchronized reject(RemoteAdmission.BUSY)
            if (!isSensorAvailable(mode)) return@synchronized reject(RemoteAdmission.UNAVAILABLE)
            val current = stateValue.value
            val ref = context.ib.session
            if (mode == current.mode && (current.isIbReady || ref == null)) {
                desiredMode = mode
                return@synchronized RemoteAdmission.ACCEPTED
            }
            if (ref == null) {
                if (mode != RemoteMode.KEYPAD && mode != RemoteMode.TOUCHPAD) {
                    return@synchronized reject(RemoteAdmission.UNAVAILABLE)
                }
                desiredMode = mode
                stateValue.value = current.copy(mode = mode, input = current.input.copy(modeEpoch = ++epoch))
                return@synchronized RemoteAdmission.ACCEPTED
            }
            if (!isCurrentSession(ref)) return@synchronized reject(RemoteAdmission.UNAVAILABLE)
            val previousDesired = desiredMode
            desiredMode = mode
            val admission = sealInput(ref, mode)
            if (admission != RemoteAdmission.ACCEPTED) desiredMode = previousDesired
            admission
        }

    private fun startTransition(
        ref: IbSessionRef,
        mode: RemoteMode?,
    ): InputTransition {
        val operation = InputTransition(ref, mode, clock.now() + INPUT_TIMEOUT_MILLIS)
        transition = operation
        val current = stateValue.value
        stateValue.value = current.copy(isModeChanging = true, input = current.input.copy(modeEpoch = ++epoch))
        return operation
    }

    private fun sealInput(
        ref: IbSessionRef,
        mode: RemoteMode?,
    ): RemoteAdmission {
        val operation = startTransition(ref, mode)
        val active = stream
        if (active != null) {
            active.finish(operation.deadline)
            return RemoteAdmission.ACCEPTED
        }
        if (clicksInFlight > 0) return RemoteAdmission.ACCEPTED
        return continueTransition(operation)
    }

    private fun settleStream(
        ref: IbSessionRef,
        completed: InputSession,
        result: InputSettlement,
    ) {
        val isTrackedStream = stream === completed
        if (isTrackedStream) stream = null
        if (!isTrackedStream || !isCurrentSession(ref)) {
            reportFailure(ref.selectionId, result.failure)
            return
        }
        val isUnconfirmed = result.failure == RemoteFailureReason.UNCONFIRMED
        if (isUnconfirmed || result.end == InputEnd.REVOKED) {
            if (isUnconfirmed) ib.reportInputLoss(ref)
            if (isCurrentSession(ref)) hideLostSession()
            reportFailure(ref.selectionId, result.failure)
            return
        }

        val pending = transition
        if (!result.hasNonNeutralAxes) {
            if (pending == null) reportFailure(ref.selectionId, result.failure) else continueTransition(pending, result)
            return
        }
        val operation = pending ?: startTransition(ref, mode = null)
        writeRequiredNeutral(operation, result)
    }

    private fun writeRequiredNeutral(
        operation: InputTransition,
        drained: InputSettlement,
    ) {
        val timeLeft = operation.deadline - clock.now()
        if (timeLeft <= 0) {
            failRequiredNeutral(operation)
            return
        }
        val admission =
            submitIb(operation.session, listOf(neutralGamepadCommand()), timeLeft) { result ->
                when {
                    result == IbWriteResult.Written -> {
                        continueTransition(operation, drained)
                    }

                    result.sessionWasLost() -> {
                        settleTransition(operation, result.failureReason(), sessionLost = true)
                    }

                    else -> {
                        failRequiredNeutral(operation)
                    }
                }
            }
        when (admission) {
            RemoteAdmission.BUSY -> {
                failRequiredNeutral(operation)
            }

            RemoteAdmission.UNAVAILABLE -> {
                settleTransition(operation, RemoteFailureReason.NOT_SENT, sessionLost = true)
            }

            else -> {
                Unit
            }
        }
    }

    private fun failRequiredNeutral(operation: InputTransition) {
        val reason =
            if (isCurrentTransition(operation)) {
                ib.reportInputLoss(operation.session)
                RemoteFailureReason.UNCONFIRMED
            } else {
                RemoteFailureReason.NOT_SENT
            }
        settleTransition(operation, reason, sessionLost = true)
    }

    private fun continueTransition(
        operation: InputTransition,
        drained: InputSettlement? = null,
    ): RemoteAdmission {
        val mode = operation.mode
        val isConfigurable = drained == null || drained.end == InputEnd.DRAINED
        if (!isCurrentTransition(operation) || mode == null || !isConfigurable) {
            settleTransition(operation, drained?.failure)
            return RemoteAdmission.ACCEPTED
        }

        val timeLeft = operation.deadline - clock.now()
        if (timeLeft <= 0) {
            settleTransition(operation, RemoteFailureReason.NOT_SENT)
            return RemoteAdmission.UNAVAILABLE
        }
        val command = IbCommand(IbConst.REQ_CHANGETYPE, "[${mode.ibMode}]")
        val admission =
            submitIb(operation.session, listOf(command), timeLeft) { result ->
                settleTransition(
                    operation,
                    result.failureReason() ?: drained?.failure,
                    sessionLost = result.sessionWasLost(),
                    configuredMode = mode.takeIf { result == IbWriteResult.Written },
                )
            }
        when (admission) {
            RemoteAdmission.BUSY -> {
                settleTransition(operation, RemoteFailureReason.BUSY)
            }

            RemoteAdmission.UNAVAILABLE -> {
                settleTransition(operation, RemoteFailureReason.NOT_SENT, sessionLost = true)
            }

            else -> {
                Unit
            }
        }
        return admission
    }

    private fun isCurrentTransition(operation: InputTransition): Boolean =
        transition === operation && isCurrentSession(operation.session)

    private fun settleTransition(
        operation: InputTransition,
        failure: RemoteFailureReason?,
        sessionLost: Boolean = false,
        configuredMode: RemoteMode? = null,
    ) {
        if (isCurrentTransition(operation)) {
            val current = stateValue.value
            val isRestoreNeeded =
                !sessionLost && operation.mode != null && current.isIbReady && configuredMode == null
            if (isRestoreNeeded) desiredMode = current.mode
            transition = null
            stateValue.value =
                current.copy(
                    mode = configuredMode ?: current.mode,
                    isIbReady = !sessionLost && (configuredMode != null || current.isIbReady),
                    isModeChanging = false,
                )
        }
        reportFailure(operation.session.selectionId, failure)
    }

    private fun hideLostSession() {
        transition = null
        stateValue.value = stateValue.value.copy(isIbReady = false, isModeChanging = false)
    }

    private fun IbWriteResult.failureReason(): RemoteFailureReason? =
        when (this) {
            IbWriteResult.Written -> null
            is IbWriteResult.NotWritten -> RemoteFailureReason.NOT_SENT
            IbWriteResult.Unconfirmed -> RemoteFailureReason.UNCONFIRMED
        }

    private fun IbWriteResult.sessionWasLost(): Boolean =
        this == IbWriteResult.Unconfirmed ||
            (this is IbWriteResult.NotWritten && reason == IbWriteResult.NoWrite.SESSION_UNAVAILABLE)

    fun finishInput(input: RemoteInputContext) {
        synchronized(lock) {
            val current = stateValue.value
            if (!isForeground || !hasSelectedTarget(input.selectionId) || input != current.input) return
            val ref = input.session
            val hasInputToDrain = transition == null && stream != null
            if (hasInputToDrain && ref != null && isCurrentSession(ref)) {
                sealInput(ref, mode = null)
            } else {
                stateValue.value = current.copy(input = input.copy(modeEpoch = ++epoch))
            }
        }
    }

    fun setForeground(isActive: Boolean) {
        synchronized(lock) {
            if (!isActive) finishInput(stateValue.value.input)
            if (isActive && !isForeground) {
                stateValue.value = stateValue.value.copy(input = stateValue.value.input.copy(modeEpoch = ++epoch))
            }
            isForeground = isActive
        }
    }

    fun destroy() {
        synchronized(lock) {
            isDestroyed = true
            transition = null
            stream?.abort()
            stream = null
            appSubscription?.close()
            appSubscription = null
        }
        scope.cancel()
    }

    suspend fun awaitStopped() = scope.coroutineContext.job.join()

    private companion object {
        const val INPUT_TIMEOUT_MILLIS = 3_000L
    }
}
