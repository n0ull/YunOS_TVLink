package app.tvlink.app

import app.tvlink.link.DeviceSelection
import app.tvlink.link.IbWriteAdmission
import app.tvlink.link.IbWriterHandle
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IbWriteResult
import app.tvlink.protocol.IdcWriteResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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
    MUTE(113, 164, needsIb313 = true),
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
        private val byName = entries.associateBy { it.name }

        fun of(key: RemoteKey): KeySpec = checkNotNull(byName[key.name]) { "No wire spec for $key" }
    }
}

private fun RemoteMode.ibModeValue(): Int =
    if (this == RemoteMode.JOYSTICK) IbConst.CHANGETYPE_JOYSTICK else IbConst.CHANGETYPE_DEFAULT

/**
 * Owns S7/S8 remote keys, long-press repeat, power confirmation, mode switching, and
 * continuous touchpad and joystick input inside AppControl's serial turn.
 */
@Suppress("LongParameterList", "LargeClass")
internal class RcController(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: AppTurn,
    private val laneContext: (selectionId: Long) -> DeviceSelection.LaneContext,
    private val writeIbBatch: (selectionId: Long, ibSessionId: Long, commands: List<IbCommand>) -> IbWriteAdmission,
    private val writeIdcKey: (selectionId: Long, keyCode: Int) -> IdcFrameAdmission,
    private val vibrateKeyPress: () -> Unit,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    private class HeldKey(
        val key: RemoteKey,
        val selectionId: Long,
        val ibSessionId: Long,
    ) {
        var ibDownSent = false
        var upRequested = false
    }

    private class Transition(
        val mode: RemoteMode,
        val selectionId: Long,
        val sessionId: Long,
        val deadlineMillis: Long,
    )

    private val heldKeys = linkedMapOf<RemoteKey, HeldKey>()
    private var repeatJob: Job? = null
    private var stream: InputSession? = null
    private var transition: Transition? = null
    private var currentSelectionId = 0L
    private var currentIbSessionId = 0L
    private var sessionHasNonNeutralAxes = false
    private var epochCounter = 0L

    private var desiredMode = RemoteMode.KEYPAD
    private var publishedMode = RemoteMode.KEYPAD
    private var ibReady = false
    private var configuredIbSessionId = 0L
    private var configuredWireMode = IbConst.CHANGETYPE_DEFAULT
    private var powerConfirmationPending = false

    val modeEpoch: Long get() = epochCounter

    val view: RemoteView
        get() =
            RemoteView(
                mode = publishedMode,
                ibReady = ibReady,
                pointerEnabled = ibReady,
                pendingPowerConfirmation = powerConfirmationPending,
                modeEpoch = epochCounter,
            )

    // ------------------------------------------------------------------ keys

    fun keyDown(
        key: RemoteKey,
        selectionId: Long,
    ) {
        control.requireTurn()
        if (key == RemoteKey.POWER) {
            powerConfirmationPending = true
            onStateChanged()
            return
        }
        if (transition != null) return
        val gamepad = publishedMode == RemoteMode.JOYSTICK
        if (gamepad && !canPressGamepadKey(key)) return
        if (!gamepad) cancelHeldKeys()
        val spec = KeySpec.of(key)
        if (key == RemoteKey.MUTE) {
            sendClick(selectionId, spec)
            return
        }
        val context = laneContext(selectionId)
        val useIb = canSendOverIb(spec, context)
        if (!useIb && (!context.idcReady || spec.androidCode == 0)) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        val repeat = !gamepad && key in REPEATABLE_KEYS
        if (useIb) {
            val held = HeldKey(key, selectionId, context.ibSessionId)
            admitIbKeyDown(held, spec, startRepeat = repeat)
        } else {
            admitIdcClick(selectionId, spec)
            if (repeat) {
                val held = HeldKey(key, selectionId, 0L)
                heldKeys[key] = held
                startRepeatJob(held, spec, useIb = false)
            }
        }
    }

    private fun canPressGamepadKey(key: RemoteKey): Boolean {
        if (!ibReady || !gamepadConfigured()) return false
        val previous = heldKeys[key] ?: return true
        return previous.upRequested
    }

    fun keyUp(key: RemoteKey) {
        control.requireTurn()
        if (transition != null) return
        val held = heldKeys[key] ?: return
        repeatJob?.cancel()
        repeatJob = null
        held.upRequested = true
        if (held.ibSessionId == 0L) {
            heldKeys.remove(key)
        } else {
            flushKeyUps()
        }
    }

    private fun flushKeyUps() {
        if (transition != null || heldKeys.isEmpty()) return
        val released = heldKeys.values.filter { it.upRequested && it.ibDownSent }
        if (released.isEmpty()) return
        val commands = released.map { IbCodec.keyUpCommand(KeySpec.of(it.key).ibCode) }
        released.forEach { heldKeys.remove(it.key) }
        if (!sendIbBatch(currentSelectionId, currentIbSessionId, commands)) {
            released.forEach { heldKeys[it.key] = it }
        }
    }

    private fun endKeyPresses() {
        if (publishedMode == RemoteMode.JOYSTICK && ibReady) {
            heldKeys.values.forEach { it.upRequested = true }
        } else {
            cancelHeldKeys()
        }
    }

    fun confirmPower(selectionId: Long) {
        control.requireTurn()
        if (!powerConfirmationPending) return
        powerConfirmationPending = false
        onStateChanged()
        sendClick(selectionId, KeySpec.POWER)
    }

    private fun sendClick(
        selectionId: Long,
        spec: KeySpec,
    ) {
        val context = laneContext(selectionId)
        when {
            canSendOverIb(spec, context) -> {
                val batch = listOf(IbCodec.keyDownCommand(spec.ibCode), IbCodec.keyUpCommand(spec.ibCode))
                sendIbBatch(selectionId, context.ibSessionId, batch, vibrateOnAccept = true)
            }

            context.idcReady -> {
                admitIdcClick(selectionId, spec)
            }

            else -> {
                notify(UNAVAILABLE_TEXT)
            }
        }
    }

    fun dismissPower() {
        control.requireTurn()
        if (!powerConfirmationPending) return
        powerConfirmationPending = false
        onStateChanged()
    }

    fun pauseInputs() {
        control.requireTurn()
        val hadHeld = heldKeys.isNotEmpty()
        val activeStream = stream
        if (!hadHeld && activeStream == null && !sessionHasNonNeutralAxes) return
        endKeyPresses()
        flushKeyUps()
        val hadNonNeutral = activeStream?.hasNonNeutralAxes == true || sessionHasNonNeutralAxes
        abortStream()
        bumpModeEpoch()
        if (hadNonNeutral) {
            val ctx = laneContext(currentSelectionId)
            if (ctx.ibReady && ctx.ibSessionId == currentIbSessionId) {
                sessionHasNonNeutralAxes = false
                sendIbBatch(currentSelectionId, ctx.ibSessionId, listOf(IbCodec.joystickCommand(0f, 0f, 0f, 0f)))
            }
        }
        onStateChanged()
    }

    fun reset() {
        control.requireTurn()
        cancelHeldKeys()
        abortStream()
        bumpModeEpoch()
        sessionHasNonNeutralAxes = false
        powerConfirmationPending = false
        desiredMode = RemoteMode.KEYPAD
        publishedMode = RemoteMode.KEYPAD
        ibReady = false
        currentSelectionId = 0L
        currentIbSessionId = 0L
        configuredIbSessionId = 0L
        configuredWireMode = IbConst.CHANGETYPE_DEFAULT
        transition = null
        onStateChanged()
    }

    // ------------------------------------------------------------------ selection & mode

    fun onSelectionState(selectionId: Long) {
        control.requireTurn()
        val ctx = laneContext(selectionId)
        val selectionChanged = selectionId != currentSelectionId
        val sessionChanged = ctx.ibSessionId != currentIbSessionId
        val hadSession = currentSelectionId != 0L || currentIbSessionId != 0L
        currentSelectionId = selectionId
        currentIbSessionId = ctx.ibSessionId
        ibReady = ctx.ibReady
        if (selectionChanged || sessionChanged) {
            cancelHeldKeys()
            abortStream()
            transition = null
            sessionHasNonNeutralAxes = false
            configuredIbSessionId = 0L
            configuredWireMode = IbConst.CHANGETYPE_DEFAULT
            if (selectionChanged) {
                powerConfirmationPending = false
                desiredMode = RemoteMode.KEYPAD
                publishedMode = RemoteMode.KEYPAD
            }
            if (hadSession || selectionChanged) bumpModeEpoch()
        }
        if (ctx.ibReady && configuredIbSessionId != ctx.ibSessionId) {
            if (desiredMode.ibModeValue() == IbConst.CHANGETYPE_DEFAULT) {
                configuredIbSessionId = ctx.ibSessionId
                configuredWireMode = IbConst.CHANGETYPE_DEFAULT
            } else if (transition == null) {
                startTransition(desiredMode, selectionId, ctx.ibSessionId)
            }
        }
        onStateChanged()
    }

    fun setMode(
        mode: RemoteMode,
        selectionId: Long,
    ) {
        control.requireTurn()
        val ctx = laneContext(selectionId)
        if (mode == RemoteMode.JOYSTICK && !ctx.ibReady) {
            notify("请先重连遥控通道")
            return
        }
        if (mode == desiredMode && mode == publishedMode && transition == null) return
        endKeyPresses()
        desiredMode = mode
        bumpModeEpoch()
        val needsDrainOrWireChange =
            heldKeys.isNotEmpty() ||
                stream != null ||
                sessionHasNonNeutralAxes ||
                (ctx.ibReady && configuredWireMode != mode.ibModeValue())
        if (!needsDrainOrWireChange || !ctx.ibReady) {
            abortStream()
            transition = null
            publishedMode = mode
            onStateChanged()
            return
        }
        startTransition(mode, selectionId, ctx.ibSessionId)
    }

    private fun startTransition(
        mode: RemoteMode,
        selectionId: Long,
        sessionId: Long,
    ) {
        val next = Transition(mode, selectionId, sessionId, clock.nowMillis() + TRANSITION_TIMEOUT_MS)
        transition = next
        val activeStream = stream
        if (activeStream != null && activeStream.isActive) {
            activeStream.finish(next.deadlineMillis)
        } else {
            stream = null
            continueTransition(next)
        }
    }

    private fun continueTransition(active: Transition) {
        if (transition !== active) return
        if (active.selectionId != currentSelectionId || active.sessionId != currentIbSessionId || !ibReady) {
            transition = null
            return
        }
        // The last DOWN receipt resumes the transition. Release only keys the TV actually received.
        if (heldKeys.values.any { !it.ibDownSent }) return
        val commands = heldKeys.keys.mapTo(mutableListOf()) { IbCodec.keyUpCommand(KeySpec.of(it).ibCode) }
        val sendingNeutral = sessionHasNonNeutralAxes
        if (sendingNeutral) {
            commands += IbCodec.joystickCommand(0f, 0f, 0f, 0f)
        }
        val wireMode = active.mode.ibModeValue()
        val sendingChangeType = configuredIbSessionId != active.sessionId || configuredWireMode != wireMode
        if (sendingChangeType) {
            commands += IbCodec.changeTypeCommand(wireMode)
        }
        if (commands.isEmpty()) {
            transition = null
            publishedMode = active.mode
            onStateChanged()
            return
        }
        when (val admission = writeIbBatch(active.selectionId, active.sessionId, commands)) {
            IbWriteAdmission.Busy -> {
                finishTransitionFailure(BUSY_TEXT)
            }

            IbWriteAdmission.Unavailable -> {
                finishTransitionFailure(UNAVAILABLE_TEXT)
            }

            is IbWriteAdmission.Accepted -> {
                val timeout = (active.deadlineMillis - clock.nowMillis()).coerceAtLeast(1L)
                scope.launch {
                    val outcome = awaitIbOutcome(admission.handle, timeout)
                    control.turn { settleTransition(active, outcome, sendingNeutral, sendingChangeType, wireMode) }
                }
            }
        }
    }

    private fun finishTransitionFailure(notice: String) {
        transition = null
        flushKeyUps()
        notify(notice)
        onStateChanged()
    }

    private fun settleTransition(
        active: Transition,
        outcome: IbWriteResult,
        sendingNeutral: Boolean,
        sendingChangeType: Boolean,
        wireMode: Int,
    ) {
        if (transition !== active) return
        transition = null
        when {
            outcome is IbWriteResult.Written -> {
                heldKeys.clear()
                if (sendingNeutral) sessionHasNonNeutralAxes = false
                if (sendingChangeType) {
                    configuredIbSessionId = active.sessionId
                    configuredWireMode = wireMode
                }
                publishedMode = active.mode
            }

            outcome.isQueueFull() -> {
                notify(BUSY_TEXT)
            }

            outcome is IbWriteResult.Failed -> {
                notify(UNCONFIRMED_TEXT)
            }

            else -> {
                notify(UNAVAILABLE_TEXT)
            }
        }
        flushKeyUps()
        onStateChanged()
    }

    // ------------------------------------------------------------------ continuous input

    fun touchpadMove(
        dx: Int,
        dy: Int,
        selectionId: Long,
        modeEpoch: Long,
    ) {
        control.requireTurn()
        val session = continuousSession(RemoteMode.TOUCHPAD, selectionId, modeEpoch) ?: return
        handleAdmission(session.submit(ContinuousSample.Pointer(dx, dy)))
    }

    fun touchpadClick(
        selectionId: Long,
        modeEpoch: Long,
    ) {
        control.requireTurn()
        val session = continuousSession(RemoteMode.TOUCHPAD, selectionId, modeEpoch) ?: return
        handleAdmission(session.click())
    }

    fun joystick(
        axes: GamepadAxes,
        release: Boolean,
        selectionId: Long,
        modeEpoch: Long,
    ) {
        control.requireTurn()
        val session = continuousSession(RemoteMode.JOYSTICK, selectionId, modeEpoch) ?: return
        val result = if (release) session.release(axes) else session.submit(ContinuousSample.Gamepad(axes))
        handleAdmission(result)
    }

    private fun continuousSession(
        expectedMode: RemoteMode,
        selectionId: Long,
        modeEpoch: Long,
    ): InputSession? {
        if (modeEpoch != epochCounter || publishedMode != expectedMode || transition != null) return null
        val ctx = laneContext(selectionId)
        if (!ctx.ibReady || ctx.ibSessionId != currentIbSessionId) {
            notify(UNAVAILABLE_TEXT)
            return null
        }
        if (expectedMode == RemoteMode.JOYSTICK && !gamepadConfigured()) return null
        val existing = stream
        if (existing != null && existing.isActive) return existing
        val created =
            InputSession(
                scope = scope,
                clock = clock,
                control = control,
                intervalMillis = CONTINUOUS_INTERVAL_MS,
                writeBatch = { cmds -> writeIbBatch(selectionId, ctx.ibSessionId, cmds) },
                onStopped = { ended, settlement -> onStreamStopped(ended, settlement) },
                initialNonNeutralAxes = sessionHasNonNeutralAxes,
            )
        stream = created
        return created
    }

    private fun onStreamStopped(
        ended: InputSession,
        settlement: InputSettlement,
    ) {
        if (stream === ended) stream = null
        if (settlement.end != InputEnd.ABORTED) {
            sessionHasNonNeutralAxes = settlement.hasNonNeutralAxes
        }
        val activeTransition = transition
        if (activeTransition != null) {
            if (settlement.end == InputEnd.DRAINED) {
                continueTransition(activeTransition)
            } else {
                transition = null
                flushKeyUps()
                when (settlement.failure) {
                    InputFailureReason.BUSY -> notify(BUSY_TEXT)
                    InputFailureReason.UNAVAILABLE -> notify(UNAVAILABLE_TEXT)
                    InputFailureReason.UNCONFIRMED -> notify(UNCONFIRMED_TEXT)
                    null -> Unit
                }
                onStateChanged()
            }
        }
    }

    private fun handleAdmission(admission: InputAdmission) {
        when (admission) {
            InputAdmission.ADMITTED -> Unit
            InputAdmission.BUSY, InputAdmission.OVERFLOW -> notify(BUSY_TEXT)
            InputAdmission.UNAVAILABLE -> notify(UNAVAILABLE_TEXT)
        }
    }

    // ------------------------------------------------------------------ write helpers

    private fun canSendOverIb(
        spec: KeySpec,
        context: DeviceSelection.LaneContext,
    ): Boolean {
        if (!context.ibReady) return false
        if (!spec.needsIb313) return true
        val ver = context.ibVersionCode ?: return false
        return ver >= IB_VERSION_GATE
    }

    private fun gamepadConfigured(): Boolean =
        configuredIbSessionId == currentIbSessionId && configuredWireMode == IbConst.CHANGETYPE_JOYSTICK

    private fun admitIbKeyDown(
        held: HeldKey,
        spec: KeySpec,
        startRepeat: Boolean,
    ) {
        val commands = mutableListOf<IbCommand>()
        // A rapid second tap can beat the first DOWN's receipt. Keep UP before the new DOWN in the same FIFO.
        if (heldKeys[held.key]?.upRequested == true) commands += IbCodec.keyUpCommand(spec.ibCode)
        commands += IbCodec.keyDownCommand(spec.ibCode)
        when (val admission = writeIbBatch(held.selectionId, held.ibSessionId, commands)) {
            IbWriteAdmission.Busy -> {
                notify(BUSY_TEXT)
            }

            IbWriteAdmission.Unavailable -> {
                notify(UNAVAILABLE_TEXT)
            }

            is IbWriteAdmission.Accepted -> {
                heldKeys[held.key] = held
                vibrateKeyPress()
                if (startRepeat) startRepeatJob(held, spec, useIb = true)
                scope.launch {
                    val outcome = awaitIbOutcome(admission.handle, WRITE_TIMEOUT_MS)
                    control.turn { settleIbKeyDown(held, outcome) }
                }
            }
        }
    }

    private fun settleIbKeyDown(
        held: HeldKey,
        outcome: IbWriteResult,
    ) {
        if (heldKeys[held.key] !== held) return
        if (outcome is IbWriteResult.Written) {
            held.ibDownSent = true
        } else {
            heldKeys.remove(held.key)
            if (outcome.isQueueFull()) notify(BUSY_TEXT)
        }
        val active = transition
        if (active == null) {
            flushKeyUps()
        } else if (stream == null) {
            continueTransition(active)
        }
    }

    private fun IbWriteResult.isQueueFull(): Boolean =
        this is IbWriteResult.NotWritten && noWrite == IbWriteResult.NoWrite.QUEUE_FULL

    private fun startRepeatJob(
        held: HeldKey,
        spec: KeySpec,
        useIb: Boolean,
    ) {
        repeatJob?.cancel()
        repeatJob =
            scope.launch {
                clock.sleep(LONG_PRESS_DELAY_MS)
                while (isActive) {
                    val keepGoing =
                        control.turn {
                            if (heldKeys[held.key] !== held || held.upRequested) {
                                false
                            } else {
                                if (useIb) {
                                    sendIbBatch(
                                        held.selectionId,
                                        held.ibSessionId,
                                        listOf(IbCodec.keyDownCommand(spec.ibCode)),
                                        vibrateOnAccept = true,
                                    )
                                } else {
                                    admitIdcClick(held.selectionId, spec)
                                }
                                true
                            }
                        }
                    if (!keepGoing) break
                    clock.sleep(REPEAT_INTERVAL_MS)
                }
            }
    }

    private fun sendIbBatch(
        selectionId: Long,
        ibSessionId: Long,
        commands: List<IbCommand>,
        vibrateOnAccept: Boolean = false,
    ): Boolean {
        when (val admission = writeIbBatch(selectionId, ibSessionId, commands)) {
            IbWriteAdmission.Busy -> {
                notify(BUSY_TEXT)
            }

            IbWriteAdmission.Unavailable -> {
                notify(UNAVAILABLE_TEXT)
            }

            is IbWriteAdmission.Accepted -> {
                if (vibrateOnAccept) vibrateKeyPress()
                scope.launch {
                    val outcome = awaitIbOutcome(admission.handle, WRITE_TIMEOUT_MS)
                    control.turn {
                        if (outcome.isQueueFull()) notify(BUSY_TEXT)
                        if (ibSessionId == currentIbSessionId) flushKeyUps()
                    }
                }
                return true
            }
        }
        return false
    }

    private fun admitIdcClick(
        selectionId: Long,
        spec: KeySpec,
    ) {
        when (val admission = writeIdcKey(selectionId, spec.androidCode)) {
            IdcFrameAdmission.Unavailable -> {
                notify(UNAVAILABLE_TEXT)
            }

            is IdcFrameAdmission.Accepted -> {
                vibrateKeyPress()
                val handle = admission.handle
                scope.launch {
                    try {
                        val outcome =
                            withTimeoutOrNull(WRITE_TIMEOUT_MS) { handle.result.await() } ?: run {
                                handle.revoke()
                                handle.result.await()
                            }
                        if (outcome is IdcWriteResult.NotWritten && outcome.reason == "QueueFull") {
                            control.turn { notify(BUSY_TEXT) }
                        }
                    } catch (cancelled: CancellationException) {
                        handle.revoke()
                        throw cancelled
                    } finally {
                        handle.release()
                    }
                }
            }
        }
    }

    private suspend fun awaitIbOutcome(
        handle: IbWriterHandle,
        timeoutMillis: Long,
    ): IbWriteResult =
        try {
            withTimeoutOrNull(timeoutMillis) { handle.result.await() } ?: run {
                handle.revoke()
                handle.result.await()
            }
        } catch (cancelled: CancellationException) {
            handle.revoke()
            throw cancelled
        } finally {
            handle.release()
        }

    private fun cancelHeldKeys() {
        heldKeys.clear()
        repeatJob?.cancel()
        repeatJob = null
    }

    private fun abortStream() {
        val prev = stream
        stream = null
        prev?.abort()
    }

    private fun bumpModeEpoch() {
        epochCounter++
    }

    private companion object {
        const val IB_VERSION_GATE = 313
        const val CONTINUOUS_INTERVAL_MS = 40L
        const val LONG_PRESS_DELAY_MS = 500L
        const val REPEAT_INTERVAL_MS = 100L
        const val WRITE_TIMEOUT_MS = 3_000L
        const val TRANSITION_TIMEOUT_MS = 3_000L
        const val UNAVAILABLE_TEXT = "当前连接不可用"
        const val UNCONFIRMED_TEXT = "操作结果未确认"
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
    }
}
