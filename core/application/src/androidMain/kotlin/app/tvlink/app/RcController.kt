package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.DeviceSelection
import app.tvlink.link.IbWriteAdmission
import app.tvlink.link.IbWriterHandle
import app.tvlink.link.IdcWriteAdmission
import app.tvlink.link.IdcWriterHandle
import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Adapts DeviceLink's IB admission to the batch port the remote input stream consumes. */
internal fun adaptIbAdmission(admission: IbWriteAdmission): IbBatchAdmission =
    when (admission) {
        is IbWriteAdmission.Accepted -> IbBatchAdmission.Accepted(DeviceIbBatchHandle(admission.handle))
        IbWriteAdmission.Busy -> IbBatchAdmission.Busy
        IbWriteAdmission.Unavailable -> IbBatchAdmission.Unavailable
    }

private class DeviceIbBatchHandle(
    private val handle: IbWriterHandle,
) : IbBatchHandle {
    override val sessionId: Long get() = handle.sessionId
    override val result get() = handle.result

    override fun revoke() = handle.revoke()

    override fun release() = handle.release()
}

/**
 * Wire codes for one contract key: the IB code, the Android code used by the IDC fallback
 * (0 when the key has none, meaning IB-only), and whether IB use requires version 3.13+.
 */
private enum class KeySpec(
    val ibCode: Int,
    val androidCode: Int,
    val needsIb313: Boolean = false,
) {
    POWER(116, 26, needsIb313 = true),
    MAGIC(193, 0),
    UP(103, 19),
    DOWN(108, 20),
    LEFT(105, 21),
    RIGHT(106, 22),
    OK(28, 23, needsIb313 = true),
    BACK(1, 4, needsIb313 = true),
    HOME(172, 3, needsIb313 = true),
    MENU(139, 82, needsIb313 = true),
    VOLUME_DOWN(114, 25, needsIb313 = true),
    VOLUME_UP(115, 24, needsIb313 = true),
    A(306, 0),
    B(305, 0),
    X(307, 0),
    Y(304, 0),
    LB(308, 0),
    LT(310, 0),
    RB(309, 0),
    RT(311, 0),
    SELECT(296, 0),
    START(312, 0),
    ;

    companion object {
        // Entry names mirror RemoteKey names one-to-one, so the lookup stays name-based.
        private val byKeyName: Map<String, KeySpec> = entries.associateBy { it.name }

        fun of(key: RemoteKey): KeySpec = checkNotNull(byKeyName[key.name]) { "No wire spec for $key" }
    }
}

/** The IB mode value a remote mode maps to; only joystick differs from the default. */
private fun RemoteMode.ibModeValue(): Int =
    if (this == RemoteMode.JOYSTICK) IbConst.CHANGETYPE_JOYSTICK else IbConst.CHANGETYPE_DEFAULT

/**
 * Owns remote keys and continuous input inside AppControl's serial turn.
 *
 * A physical press is tracked from down to up: the initial down is admitted immediately,
 * a held direction or volume key repeats after 500 ms and then every 100 ms, and the up is
 * sent on release — but only after a down batch has actually been written. If the release
 * arrives before the down settlement, the up is deferred until that settlement, and a
 * zero-frame revocation of the down suppresses the up entirely. Power never sends on
 * press; confirming sends one atomic down+up batch. Selection or IB-session changes cancel
 * the held key, so a release belonging to an old session can never land on a new one.
 *
 * Modes split intent from publication: [desiredMode] is what the user asked for, while the
 * published mode follows only when the drain, any required neutral frame and the CHANGETYPE
 * batch ahead of it have actually been written. A reconnected IB session re-applies a
 * joystick intent because the handshake itself resets the TV to the default type: the
 * session is only recorded as configured once its wire mode actually matches
 * [desiredMode], and joystick frames stay gated until then.
 */
@Suppress("LargeClass", "LongParameterList") // 按键与连续输入的模式状态同属 Remote 的这一所有者，在同一串行回合内推进。
internal class RcController(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    private val laneContext: (selectionId: Long) -> DeviceSelection.LaneContext,
    private val writeIbBatch: (
        selectionId: Long,
        ibSessionId: Long,
        commands: List<IbCommand>,
    ) -> IbBatchAdmission,
    private val writeIdcKey: (selectionId: Long, keyCode: Int) -> IdcWriteAdmission,
    private val vibrateKeyPress: () -> Unit,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    private class HeldKey(
        val key: RemoteKey,
        val selectionId: Long,
        /** IB session the press belongs to; a late settlement may never release onto another. */
        val ibSessionId: Long,
    ) {
        var downSequence = 0
        var ibDownSent = false
        var upRequested = false
        var upSent = false
        var cancelled = false
    }

    private class Transition(
        val mode: RemoteMode,
        val selectionId: Long,
        val sessionId: Long,
        val deadlineMillis: Long,
    )

    private var heldKey: HeldKey? = null
    private var repeatJob: Job? = null
    private var stream: InputSession? = null
    private var transition: Transition? = null
    private var currentSelectionId = 0L
    private var currentIbSessionId = 0L

    /**
     * Whether the TV end of the *current* IB session still sits on non-neutral stick axes,
     * as settled by actual written frames. An [InputSession] that terminates early (for
     * example a release refused QUEUE_FULL) reports this at settlement; Remote keeps it
     * bound to the session so a later mode switch still re-centres before CHANGETYPE even
     * when no stream is alive any more. Cleared on session/selection change, disconnect,
     * and once a neutral frame has actually been written.
     */
    private var sessionHasNonNeutralAxes = false

    private var epochCounter = 0L

    /** Gesture generation published into [RemoteView.modeEpoch]; see Contract for the bump rules. */
    val modeEpoch: Long get() = epochCounter

    private fun bumpModeEpoch() {
        epochCounter++
    }

    /**
     * The IB session whose wire mode is known to match the published intent, and that wire
     * mode. Cleared whenever the selection or IB session changes, the IB lane disconnects,
     * or a transition fails as a lost session: a reconnect publishes the new session id
     * with `ibConnected = false` first, so configuration can never rely on a single
     * publication that also carries the session change.
     */
    private var configuredIbSessionId = 0L
    private var configuredWireMode: Int? = null

    var powerConfirmationPending: Boolean = false
        private set

    /** Mode the UI shows; flips only after the TV-side mode change was written. */
    var publishedMode: RemoteMode = RemoteMode.KEYPAD
        private set

    /** User intent (or the restored published mode after a failed transition). */
    var desiredMode: RemoteMode = RemoteMode.KEYPAD
        private set

    var ibReady: Boolean = false
        private set

    /** Mouse-area enablement for touchpad/wheel panels; direction keys stay usable regardless. */
    val pointerEnabled: Boolean
        get() = ibReady && (publishedMode == RemoteMode.TOUCHPAD || publishedMode == RemoteMode.WHEEL)

    fun keyDown(
        key: RemoteKey,
        selectionId: Long,
    ) {
        requireTurn()
        if (key == RemoteKey.POWER) {
            powerConfirmationPending = true
            vibrateKeyPress()
            return
        }
        if (heldKey != null) return
        val ibSessionId = laneContext(selectionId).ibSessionId
        val held = HeldKey(key, selectionId, ibSessionId)
        heldKey = held
        vibrateKeyPress()
        dispatchKeyEvent(held)
        if (key in REPEATABLE_KEYS) startRepeatJob(held)
    }

    fun keyUp(key: RemoteKey) {
        requireTurn()
        val held = heldKey ?: return
        if (held.key != key) return
        settleHeldKey()
    }

    /**
     * Settles the still-held key exactly as a release does: stops its repeat timer and
     * sends (or defers until the down settlement) the up. Used on release and on a mode
     * switch, so no repeat job can keep sending the old key into the new mode.
     */
    private fun settleHeldKey() {
        val held = heldKey ?: return
        heldKey = null
        repeatJob?.cancel()
        repeatJob = null
        if (held.cancelled || held.upSent) return
        when {
            held.ibDownSent -> {
                held.upSent = true
                sendKeyUp(held)
            }

            held.downSequence > 0 -> {
                // A down batch is admitted but not yet settled as written; its settlement
                // sends the up if the frame actually reached the TV.
                held.upRequested = true
            }

            else -> {
                Unit
            }
        }
    }

    fun confirmPower(selectionId: Long) {
        requireTurn()
        if (!powerConfirmationPending) return
        powerConfirmationPending = false
        val spec = KeySpec.of(RemoteKey.POWER)
        val context = laneContext(selectionId)
        if (isIbUsable(spec, context)) {
            vibrateKeyPress()
            val click = listOf(keyCommand(spec, pressed = true), keyCommand(spec, pressed = false))
            when (val admission = writeIbBatch(selectionId, context.ibSessionId, click)) {
                is IbBatchAdmission.Accepted -> settleIbWrite(admission.handle)
                IbBatchAdmission.Busy -> notify(BUSY_TEXT)
                IbBatchAdmission.Unavailable -> notify(UNAVAILABLE_TEXT)
            }
            return
        }
        val canFallBackToIdc = spec.androidCode != 0 && context.idcReady
        if (canFallBackToIdc) {
            vibrateKeyPress()
            dispatchIdcClick(selectionId, spec)
            return
        }
        notify(UNAVAILABLE_TEXT)
    }

    fun dismissPower() {
        requireTurn()
        powerConfirmationPending = false
    }

    /**
     * Releases inputs held at pause time without resetting the mode or session: a held key
     * settles exactly like a release (repeat timer stopped first), a joystick stream is
     * sent its neutral release frame, and a pointer stream is aborted. Queued and
     * in-flight cast/SAF work is untouched. The gesture generation advances so samples
     * captured before the pause can never land after the resume.
     */
    fun pauseInputs() {
        requireTurn()
        settleHeldKey()
        val activeStream = stream
        if (activeStream != null) {
            if (desiredMode == RemoteMode.JOYSTICK) {
                // Queue the neutral frame behind any samples already sent: the TV stick
                // must return to centre even though the gesture itself is abandoned.
                if (activeStream.release(GamepadAxes(0f, 0f, 0f, 0f)) == InputAdmission.BUSY) {
                    activeStream.abort()
                }
            } else {
                activeStream.abort()
            }
        }
        bumpModeEpoch()
        onStateChanged()
    }

    /** Drops held keys, continuous streams and pending transitions; used on selection change and close. */
    fun reset() {
        requireTurn()
        resetInternal()
        onStateChanged()
    }

    /**
     * Reconciles mode intent with a published selection state. A selection change, an IB
     * session change or a disconnect discards the previous stream, its pending settlements
     * and the record that the old session was configured; every connected observation then
     * re-drives the desired wire mode until the current session is configured. A new IB
     * session is first published with `ibConnected = false`, so the joystick re-application
     * after the handshake reset must not depend on that one publication.
     */
    fun onSelectionState(
        selectionId: Long,
        ibSessionId: Long,
        ibConnected: Boolean,
    ) {
        requireTurn()
        if (selectionId != currentSelectionId) {
            currentSelectionId = selectionId
            resetInternal()
            currentIbSessionId = ibSessionId
            ibReady = ibConnected
            if (ibConnected) ensureSessionConfigured(selectionId, ibSessionId)
            onStateChanged()
            return
        }
        val wasIbReady = ibReady
        val isSessionChanged = ibSessionId != currentIbSessionId
        if (isSessionChanged) {
            currentIbSessionId = ibSessionId
            clearConfiguredSession()
            transition = null
            cancelHeldKey()
            sessionHasNonNeutralAxes = false
            val previousStream = stream
            stream = null
            previousStream?.abort()
        }
        ibReady = ibConnected
        if (ibConnected) {
            ensureSessionConfigured(selectionId, ibSessionId)
        } else {
            clearConfiguredSession()
            transition = null
            cancelHeldKey()
            val previousStream = stream
            stream = null
            previousStream?.abort()
            if (wasIbReady || isSessionChanged) {
                // Clear after aborting the stream so a synchronous abort settlement on the
                // same session id cannot restore the old non-neutral axis state.
                sessionHasNonNeutralAxes = false
            }
        }
        if (isSessionChanged || (wasIbReady && !ibConnected)) {
            bumpModeEpoch()
        }
        onStateChanged()
    }

    /** True when [sessionId] is recorded as already carrying [mode]'s wire mode. */
    private fun isSessionConfigured(
        sessionId: Long,
        mode: RemoteMode,
    ): Boolean = configuredIbSessionId == sessionId && configuredWireMode == mode.ibModeValue()

    private fun clearConfiguredSession() {
        configuredIbSessionId = 0L
        configuredWireMode = null
    }

    /**
     * Drives the current connected session to [desiredMode]'s wire mode when it is not
     * recorded as configured yet. Joystick needs an explicit CHANGETYPE [1] written on
     * this session; the other modes share the handshake's default wire mode, so they are
     * recorded and published directly. An in-flight transition (normally this same
     * session and target) is left to finish instead of being duplicated.
     */
    private fun ensureSessionConfigured(
        selectionId: Long,
        ibSessionId: Long,
    ) {
        if (transition != null) return
        if (isSessionConfigured(ibSessionId, desiredMode)) {
            publishedMode = desiredMode
            return
        }
        if (desiredMode == RemoteMode.JOYSTICK) {
            startTransition(desiredMode, selectionId, ibSessionId)
        } else {
            configuredIbSessionId = ibSessionId
            configuredWireMode = desiredMode.ibModeValue()
            publishedMode = desiredMode
        }
    }

    // ------------------------------------------------------------ mode switching

    fun setMode(
        mode: RemoteMode,
        selectionId: Long,
    ) {
        requireTurn()
        if (selectionId != currentSelectionId) return
        val context = laneContext(selectionId)
        if (mode == desiredMode) {
            // Re-selecting the desired mode is a no-op only when that mode is already
            // being driven on, or already configured on, the current IB session. After a
            // failed transition the intent can be unconfigured (the TV never changed
            // type, or the session was lost), and the tap must re-drive it instead of
            // stranding the mode in a state that is neither effective nor retryable.
            val activeTransition = transition
            val isDrivingSameMode =
                activeTransition != null &&
                    activeTransition.mode == mode &&
                    activeTransition.selectionId == selectionId &&
                    activeTransition.sessionId == context.ibSessionId
            val sessionToCheck = if (context.ibReady) context.ibSessionId else currentIbSessionId
            if (isDrivingSameMode || (activeTransition == null && isSessionConfigured(sessionToCheck, mode))) {
                return
            }
        }
        if (transition != null) {
            notify(BUSY_TEXT)
            return
        }
        if (!context.ibReady) {
            if (mode == RemoteMode.JOYSTICK || mode == RemoteMode.WHEEL) {
                notify(IB_REQUIRED_TEXTS.getValue(mode))
                return
            }
            // Keypad and touchpad are local intents that need no IB session yet.
            settleHeldKey()
            desiredMode = mode
            publishedMode = mode
            bumpModeEpoch()
            clearConfiguredSession()
            val previousStream = stream
            stream = null
            previousStream?.abort()
            onStateChanged()
            return
        }
        desiredMode = mode
        startTransition(mode, selectionId, context.ibSessionId)
    }

    private fun startTransition(
        mode: RemoteMode,
        selectionId: Long,
        sessionId: Long,
    ) {
        // A mode switch settles a still-held (possibly repeating) key first, so its
        // repeat timer cannot keep sending the old key under the new mode.
        settleHeldKey()
        val operation =
            Transition(
                mode = mode,
                selectionId = selectionId,
                sessionId = sessionId,
                deadlineMillis = clock.nowMillis() + TRANSITION_TIMEOUT_MS,
            )
        transition = operation
        // A mode switch starts a new gesture generation: samples captured for the old mode
        // or the old session must not be submitted any more.
        bumpModeEpoch()
        val activeStream = stream
        if (activeStream != null) {
            activeStream.finish(operation.deadlineMillis)
        } else if (sessionHasNonNeutralAxes) {
            // The previous stream already terminated (for example its release was refused
            // QUEUE_FULL) but the TV still holds non-neutral axes: re-centre first, exactly
            // as the drained-stream path below would, instead of jumping to CHANGETYPE.
            writeRequiredNeutral(operation, drained = null)
        } else {
            continueTransition(operation, drained = null)
        }
    }

    private fun settleStream(
        completed: InputSession,
        settlement: InputSettlement,
    ) {
        requireTurn()
        if (stream === completed) stream = null
        val isCurrentSession =
            completed.selectionId == currentSelectionId && completed.sessionId == currentIbSessionId
        // A settlement from a replaced session or selection never advances the new stream.
        if (!isCurrentSession) return
        // The settlement's last-written axes state is bound to this session from now on:
        // even with no transition running, a later mode switch must re-centre first while
        // the TV still holds non-neutral axes.
        sessionHasNonNeutralAxes = settlement.hasNonNeutralAxes
        val operation = transition ?: return
        if (settlement.failure == InputFailureReason.UNCONFIRMED || settlement.end == InputEnd.REVOKED) {
            settleTransition(operation, settlement.failure, sessionLost = true)
            return
        }
        if (!settlement.hasNonNeutralAxes) {
            continueTransition(operation, settlement)
        } else {
            writeRequiredNeutral(operation, settlement)
        }
    }

    private fun writeRequiredNeutral(
        operation: Transition,
        drained: InputSettlement?,
    ) {
        val timeLeftMillis = operation.deadlineMillis - clock.nowMillis()
        if (timeLeftMillis <= 0) {
            settleTransition(operation, InputFailureReason.UNCONFIRMED, sessionLost = true)
            return
        }
        val neutral = IbCodec.joystickCommand(0f, 0f, 0f, 0f)
        writeTransitionBatch(operation, listOf(neutral), timeLeftMillis) { outcome ->
            when (outcome) {
                is IbTransport.WriteResult.Written -> {
                    // The neutral frame actually landed: the session is centred again.
                    sessionHasNonNeutralAxes = false
                    continueTransition(operation, drained)
                }

                is IbTransport.WriteResult.NotWritten -> {
                    when (outcome.noWrite) {
                        IbTransport.WriteResult.NoWrite.QUEUE_FULL -> {
                            // The TV may still hold non-neutral axes and DeviceLink has not
                            // retired this IB session: keep that fact (sessionLost stays
                            // false) until a neutral frame is really written or the session
                            // is retired through onSelectionState, so the next switch still
                            // recentres instead of jumping straight to CHANGETYPE.
                            settleTransition(operation, InputFailureReason.UNCONFIRMED, sessionLost = false)
                        }

                        else -> {
                            settleTransition(operation, InputFailureReason.NOT_SENT, sessionLost = true)
                        }
                    }
                }

                is IbTransport.WriteResult.Failed -> {
                    settleTransition(operation, InputFailureReason.UNCONFIRMED, sessionLost = true)
                }
            }
        }
    }

    private fun continueTransition(
        operation: Transition,
        drained: InputSettlement?,
    ) {
        requireTurn()
        if (transition !== operation) return
        val isConfigurable = drained == null || drained.end == InputEnd.DRAINED
        if (!isConfigurable) {
            settleTransition(operation, drained.failure, sessionLost = false)
            return
        }
        val timeLeftMillis = operation.deadlineMillis - clock.nowMillis()
        if (timeLeftMillis <= 0) {
            settleTransition(operation, InputFailureReason.NOT_SENT, sessionLost = false)
            return
        }
        val command = IbCodec.changeTypeCommand(operation.mode.ibModeValue())
        writeTransitionBatch(operation, listOf(command), timeLeftMillis) { outcome ->
            when (outcome) {
                is IbTransport.WriteResult.Written -> {
                    settleTransition(operation, drained?.failure, configuredMode = operation.mode)
                }

                is IbTransport.WriteResult.NotWritten -> {
                    when (outcome.noWrite) {
                        IbTransport.WriteResult.NoWrite.QUEUE_FULL -> {
                            settleTransition(operation, InputFailureReason.BUSY)
                        }

                        else -> {
                            settleTransition(operation, InputFailureReason.NOT_SENT, sessionLost = true)
                        }
                    }
                }

                is IbTransport.WriteResult.Failed -> {
                    settleTransition(operation, InputFailureReason.UNCONFIRMED, sessionLost = true)
                }
            }
        }
    }

    private fun settleTransition(
        operation: Transition,
        failure: InputFailureReason?,
        sessionLost: Boolean = false,
        configuredMode: RemoteMode? = null,
    ) {
        requireTurn()
        if (transition !== operation) return
        transition = null
        if (configuredMode != null) {
            publishedMode = configuredMode
            configuredIbSessionId = operation.sessionId
            configuredWireMode = configuredMode.ibModeValue()
        } else if (!sessionLost) {
            // The TV never changed type; fall back to publishing the old mode as the intent.
            // When the old published mode itself is unconfigured on this session (a failed
            // joystick re-application on a reconnect), desiredMode stays equal to it but
            // remains retryable through setMode instead of being stranded.
            desiredMode = publishedMode
        }
        if (sessionLost) {
            ibReady = false
            sessionHasNonNeutralAxes = false
            clearConfiguredSession()
            val activeStream = stream
            stream = null
            activeStream?.abort()
        }
        if (failure == InputFailureReason.BUSY) notify(BUSY_TEXT)
        onStateChanged()
    }

    /** Admits one transition batch and delivers its typed settlement back inside the turn. */
    private fun writeTransitionBatch(
        operation: Transition,
        commands: List<IbCommand>,
        timeoutMillis: Long,
        settle: (IbTransport.WriteResult) -> Unit,
    ) {
        requireTurn()
        when (val admission = writeIbBatch(operation.selectionId, operation.sessionId, commands)) {
            IbBatchAdmission.Busy -> {
                settle(IbTransport.WriteResult.NotWritten("QueueFull", IbTransport.WriteResult.NoWrite.QUEUE_FULL))
            }

            IbBatchAdmission.Unavailable -> {
                settle(IbTransport.WriteResult.NotWritten("Unavailable", IbTransport.WriteResult.NoWrite.UNUSABLE))
            }

            is IbBatchAdmission.Accepted -> {
                val handle = admission.handle
                scope.launch {
                    val outcome =
                        try {
                            awaitOutcome(handle, timeoutMillis)
                        } finally {
                            handle.release()
                        }
                    control.turn {
                        if (transition === operation && handle.sessionId == currentIbSessionId) {
                            settle(outcome)
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------ continuous input

    /** True only for a gesture captured under the current generation; stale samples are dropped. */
    private fun isEpochCurrent(modeEpoch: Long): Boolean = modeEpoch == epochCounter

    fun touchpadMove(
        dx: Int,
        dy: Int,
        selectionId: Long,
        modeEpoch: Long,
    ) {
        requireTurn()
        if (!isEpochCurrent(modeEpoch)) return
        if (desiredMode != RemoteMode.TOUCHPAD) return
        streamForContinuous(selectionId)?.submit(ContinuousSample.Pointer(dx, dy))
    }

    fun touchpadClick(
        selectionId: Long,
        modeEpoch: Long,
    ) {
        requireTurn()
        if (!isEpochCurrent(modeEpoch)) return
        if (desiredMode != RemoteMode.TOUCHPAD) return
        submitMouseClick(selectionId)
    }

    fun wheelMove(
        dx: Int,
        dy: Int,
        selectionId: Long,
        modeEpoch: Long,
    ) {
        requireTurn()
        if (!isEpochCurrent(modeEpoch)) return
        if (desiredMode != RemoteMode.WHEEL) return
        // The steering wheel drags the cursor opposite to the finger motion.
        streamForContinuous(selectionId)?.submit(ContinuousSample.Pointer(-dx, -dy))
    }

    fun wheelClick(
        selectionId: Long,
        modeEpoch: Long,
    ) {
        requireTurn()
        if (!isEpochCurrent(modeEpoch)) return
        if (desiredMode != RemoteMode.WHEEL) return
        submitMouseClick(selectionId)
    }

    fun joystick(
        axes: GamepadAxes,
        release: Boolean,
        selectionId: Long,
        modeEpoch: Long,
    ) {
        requireTurn()
        if (!isEpochCurrent(modeEpoch)) return
        if (desiredMode != RemoteMode.JOYSTICK) return
        // Until CHANGETYPE [1] has been written on this IB session the TV is still in the
        // handshake's default type, so no 296 joystick frame may reach it yet.
        if (!isSessionConfigured(currentIbSessionId, RemoteMode.JOYSTICK)) return
        val activeStream = streamForContinuous(selectionId) ?: return
        if (release) {
            if (activeStream.release(axes) == InputAdmission.BUSY) notify(BUSY_TEXT)
        } else {
            activeStream.submit(ContinuousSample.Gamepad(axes))
        }
    }

    private fun submitMouseClick(selectionId: Long) {
        val activeStream = stream
        if (activeStream != null) {
            if (activeStream.click(MOUSE_LEFT_DOWN, MOUSE_LEFT_UP) == InputAdmission.BUSY) {
                notify(BUSY_TEXT)
            }
            return
        }
        if (selectionId != currentSelectionId) return
        val context = laneContext(selectionId)
        if (!context.ibReady) return
        when (val admission = writeIbBatch(selectionId, context.ibSessionId, listOf(MOUSE_LEFT_DOWN, MOUSE_LEFT_UP))) {
            is IbBatchAdmission.Accepted -> settleIbWrite(admission.handle)
            IbBatchAdmission.Busy -> notify(BUSY_TEXT)
            IbBatchAdmission.Unavailable -> Unit
        }
    }

    private fun streamForContinuous(selectionId: Long): InputSession? {
        requireTurn()
        stream?.let { return it }
        if (selectionId != currentSelectionId) return null
        val context = laneContext(selectionId)
        if (!context.ibReady) return null
        val created =
            InputSession(
                scope = scope,
                clock = clock,
                control = control,
                requireTurn = requireTurn,
                selectionId = selectionId,
                sessionId = context.ibSessionId,
                writeIb = writeIbBatch,
                isSessionCurrent = {
                    selectionId == currentSelectionId && context.ibSessionId == currentIbSessionId
                },
                onStopped = { completed, settlement -> settleStream(completed, settlement) },
            )
        stream = created
        return created
    }

    // ------------------------------------------------------------ keys

    private fun startRepeatJob(held: HeldKey) {
        // Anchor the first tick at press time: a coroutine launched on a queued dispatcher
        // may only start running later, and a plain sleep would then drift past 500 ms.
        val firstTickAtMillis = clock.nowMillis() + LONG_PRESS_DELAY_MS
        repeatJob =
            scope.launch {
                var nextTickAtMillis = firstTickAtMillis
                while (isActive) {
                    val waitMillis = nextTickAtMillis - clock.nowMillis()
                    if (waitMillis > 0) clock.sleep(waitMillis)
                    var shouldContinue = false
                    control.turn {
                        if (heldKey === held) {
                            vibrateKeyPress()
                            dispatchKeyEvent(held)
                            shouldContinue = true
                        }
                    }
                    if (!shouldContinue) break
                    nextTickAtMillis += REPEAT_INTERVAL_MS
                    val overdueMillis = clock.nowMillis() - nextTickAtMillis
                    val isFarBehind = overdueMillis > REPEAT_INTERVAL_MS
                    if (isFarBehind) nextTickAtMillis = clock.nowMillis() + REPEAT_INTERVAL_MS
                }
            }
    }

    /**
     * Sends one press event for [held]: an IB down, or one IDC click when IB cannot take the
     * key. Keys pressed in joystick (gamepad) mode are gamepad keys: they are IB-only and
     * never fall back to an IDC click when IB is unavailable.
     */
    private fun dispatchKeyEvent(held: HeldKey) {
        val spec = KeySpec.of(held.key)
        val context = laneContext(held.selectionId)
        if (isIbUsable(spec, context)) {
            held.downSequence++
            when (
                val admission =
                    writeIbBatch(held.selectionId, held.ibSessionId, listOf(keyCommand(spec, pressed = true)))
            ) {
                is IbBatchAdmission.Accepted -> settleKeyDown(held, admission.handle)
                IbBatchAdmission.Busy -> notify(BUSY_TEXT)
                IbBatchAdmission.Unavailable -> notify(UNAVAILABLE_TEXT)
            }
            return
        }
        val isGamepadKey = desiredMode == RemoteMode.JOYSTICK
        val canFallBackToIdc = !isGamepadKey && spec.androidCode != 0 && context.idcReady
        if (canFallBackToIdc) {
            dispatchIdcClick(held.selectionId, spec)
            return
        }
        notify(UNAVAILABLE_TEXT)
    }

    private fun isIbUsable(
        spec: KeySpec,
        context: DeviceSelection.LaneContext,
    ): Boolean {
        val versionAllowsKey = !spec.needsIb313 || (context.ibVersionCode ?: 0) >= IB_VERSION_GATE
        return context.ibReady && versionAllowsKey
    }

    private fun dispatchIdcClick(
        selectionId: Long,
        spec: KeySpec,
    ) {
        when (val admission = writeIdcKey(selectionId, spec.androidCode)) {
            is IdcWriteAdmission.Accepted -> settleIdcClick(admission.handle)
            IdcWriteAdmission.Unavailable -> notify(UNAVAILABLE_TEXT)
        }
    }

    /**
     * Sends the release half of a held IB key once a written down is known to have landed.
     * The release is addressed with the press's own selection and IB session, and only while
     * both are still current: a late release belonging to a replaced session is dropped
     * instead of landing on the new session under the same selection.
     */
    private fun sendKeyUp(held: HeldKey) {
        if (held.selectionId != currentSelectionId || held.ibSessionId != currentIbSessionId) return
        val spec = KeySpec.of(held.key)
        when (
            val admission =
                writeIbBatch(held.selectionId, held.ibSessionId, listOf(keyCommand(spec, pressed = false)))
        ) {
            is IbBatchAdmission.Accepted -> settleIbWrite(admission.handle)
            IbBatchAdmission.Busy -> notify(BUSY_TEXT)
            IbBatchAdmission.Unavailable -> Unit
        }
    }

    /** Advances held-key state from the actual write outcome of one down batch. */
    private fun settleKeyDown(
        held: HeldKey,
        handle: IbBatchHandle,
    ) {
        scope.launch {
            val outcome =
                try {
                    awaitOutcome(handle, WRITE_TIMEOUT_MS)
                } finally {
                    handle.release()
                }
            control.turn {
                requireTurn()
                if (held.cancelled) return@turn
                // A down admitted on a previous IB session may settle only after the same
                // selection reconnected on a new one; its release must never be sent there.
                val isHeldSessionCurrent =
                    held.selectionId == currentSelectionId &&
                        held.ibSessionId == currentIbSessionId &&
                        handle.sessionId == currentIbSessionId
                if (!isHeldSessionCurrent) return@turn
                when (outcome) {
                    is IbTransport.WriteResult.Written -> {
                        when {
                            held.upSent -> {
                                Unit
                            }

                            // This down preceded the up on the wire (FIFO).
                            held.upRequested -> {
                                held.upRequested = false
                                held.upSent = true
                                sendKeyUp(held)
                            }

                            else -> {
                                held.ibDownSent = true
                            }
                        }
                    }

                    is IbTransport.WriteResult.NotWritten -> {
                        if (outcome.noWrite == IbTransport.WriteResult.NoWrite.QUEUE_FULL) {
                            notify(BUSY_TEXT)
                        }
                    }

                    is IbTransport.WriteResult.Failed -> {
                        Unit
                    }
                }
            }
        }
    }

    private fun settleIbWrite(handle: IbBatchHandle) {
        scope.launch {
            val outcome =
                try {
                    awaitOutcome(handle, WRITE_TIMEOUT_MS)
                } finally {
                    handle.release()
                }
            if (outcome is IbTransport.WriteResult.NotWritten &&
                outcome.noWrite == IbTransport.WriteResult.NoWrite.QUEUE_FULL
            ) {
                control.turn { notify(BUSY_TEXT) }
            }
        }
    }

    private fun settleIdcClick(handle: IdcWriterHandle) {
        scope.launch {
            try {
                var outcome = withTimeoutOrNull(WRITE_TIMEOUT_MS) { handle.result.await() }
                if (outcome == null) {
                    // Revoke, then wait for the real settlement: a timed-out click may
                    // already be in its native write and must not be reported as not sent.
                    handle.revoke()
                    outcome = handle.result.await()
                }
                if (outcome is IdcTransport.WriteResult.NotWritten && outcome.reason == "QueueFull") {
                    control.turn { notify(BUSY_TEXT) }
                }
            } catch (error: CancellationException) {
                handle.revoke()
                throw error
            } finally {
                handle.release()
            }
        }
    }

    /**
     * Awaits one batch with a bounded first wait. On timeout the batch is revoked and
     * the real settlement is awaited instead of fabricating a certain NotWritten: a
     * batch revoked before its native write settles NotWritten at once, while one
     * already writing settles with its true outcome, so a deferred key release is
     * still sent exactly when the down really landed.
     */
    private suspend fun awaitOutcome(
        handle: IbBatchHandle,
        timeoutMillis: Long,
    ): IbTransport.WriteResult =
        try {
            withTimeoutOrNull(timeoutMillis) { handle.result.await() } ?: run {
                handle.revoke()
                handle.result.await()
            }
        } catch (error: CancellationException) {
            handle.revoke()
            throw error
        }

    private fun cancelHeldKey() {
        heldKey?.cancelled = true
        heldKey = null
        repeatJob?.cancel()
        repeatJob = null
    }

    private fun resetInternal() {
        cancelHeldKey()
        bumpModeEpoch()
        sessionHasNonNeutralAxes = false
        powerConfirmationPending = false
        desiredMode = RemoteMode.KEYPAD
        publishedMode = RemoteMode.KEYPAD
        ibReady = false
        clearConfiguredSession()
        transition = null
        val previousStream = stream
        stream = null
        previousStream?.abort()
    }

    private fun keyCommand(
        spec: KeySpec,
        pressed: Boolean,
    ): IbCommand =
        if (pressed) {
            IbCodec.keyDownCommand(spec.ibCode)
        } else {
            IbCodec.keyUpCommand(spec.ibCode)
        }

    private companion object {
        const val IB_VERSION_GATE = 313
        const val LONG_PRESS_DELAY_MS = 500L
        const val REPEAT_INTERVAL_MS = 100L
        const val WRITE_TIMEOUT_MS = 3_000L
        const val TRANSITION_TIMEOUT_MS = 3_000L
        const val UNAVAILABLE_TEXT = "未连接电视，按键未发送"
        const val BUSY_TEXT = "输入正忙，请稍后重试"

        val REPEATABLE_KEYS =
            setOf(
                RemoteKey.UP,
                RemoteKey.DOWN,
                RemoteKey.LEFT,
                RemoteKey.RIGHT,
                RemoteKey.VOLUME_DOWN,
                RemoteKey.VOLUME_UP,
            )

        val IB_REQUIRED_TEXTS =
            mapOf(
                RemoteMode.JOYSTICK to "手柄需要 IB 通道",
                RemoteMode.WHEEL to "方向盘需要 IB 通道",
            )
    }
}
