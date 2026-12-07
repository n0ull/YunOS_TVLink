package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.DeviceSelection
import app.tvlink.link.IbWriteAdmission
import app.tvlink.link.IbWriterHandle
import app.tvlink.link.IdcWriteAdmission
import app.tvlink.link.IdcWriterHandle
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Wire codes for one contract key: the IB code, the Android code used by the IDC fallback
 * (0 when the key has none), and whether IB use requires version 3.13 or newer.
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
    ;

    companion object {
        fun of(key: RemoteKey): KeySpec =
            when (key) {
                RemoteKey.POWER -> POWER
                RemoteKey.MAGIC -> MAGIC
                RemoteKey.UP -> UP
                RemoteKey.DOWN -> DOWN
                RemoteKey.LEFT -> LEFT
                RemoteKey.RIGHT -> RIGHT
                RemoteKey.OK -> OK
                RemoteKey.BACK -> BACK
                RemoteKey.HOME -> HOME
                RemoteKey.MENU -> MENU
                RemoteKey.VOLUME_DOWN -> VOLUME_DOWN
                RemoteKey.VOLUME_UP -> VOLUME_UP
            }
    }
}

/**
 * Owns key routing inside AppControl's serial turn.
 *
 * A physical press is tracked from down to up: the initial down goes out immediately, a
 * held direction or volume key repeats after 500 ms and then every 100 ms, and the up is
 * sent on release when an IB down actually left. Power never sends on press; it only opens
 * the confirmation the caller publishes, and confirming sends one atomic down+up batch.
 * Selection changes reset any held key, so a release belonging to an old selection can never
 * land on the new session. All entry points run inside the caller's turn; asynchronous
 * write settlements re-enter through [control] only to publish a busy notice.
 */
internal class RcController(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    private val laneContext: (selectionId: Long) -> DeviceSelection.LaneContext,
    private val writeIb: (selectionId: Long, commands: List<IbCommand>) -> IbWriteAdmission,
    private val writeIdcKey: (selectionId: Long, keyCode: Int) -> IdcWriteAdmission,
    private val vibrateKeyPress: () -> Unit,
    private val notify: (text: String) -> Unit,
) {
    private class HeldKey(
        val key: RemoteKey,
        val selectionId: Long,
    ) {
        var ibDownSent: Boolean = false
    }

    private var heldKey: HeldKey? = null
    private var repeatJob: Job? = null

    var powerConfirmationPending: Boolean = false
        private set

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
        val held = HeldKey(key, selectionId)
        heldKey = held
        vibrateKeyPress()
        dispatchKeyEvent(held)
        if (key in REPEATABLE_KEYS) startRepeatJob(held)
    }

    fun keyUp(key: RemoteKey) {
        requireTurn()
        val held = heldKey ?: return
        if (held.key != key) return
        heldKey = null
        repeatJob?.cancel()
        repeatJob = null
        if (!held.ibDownSent) return
        val spec = KeySpec.of(key)
        when (val admission = writeIb(held.selectionId, listOf(keyCommand(spec, pressed = false)))) {
            is IbWriteAdmission.Accepted -> settleIbWrite(admission.handle)
            IbWriteAdmission.Busy -> notify(BUSY_TEXT)
            IbWriteAdmission.Unavailable -> Unit // The session is already gone; nothing is held.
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
            when (val admission = writeIb(selectionId, click)) {
                is IbWriteAdmission.Accepted -> settleIbWrite(admission.handle)
                IbWriteAdmission.Busy -> notify(BUSY_TEXT)
                IbWriteAdmission.Unavailable -> notify(UNAVAILABLE_TEXT)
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

    /** Drops any held key and pending confirmation; used on selection change, disconnect and close. */
    fun reset() {
        requireTurn()
        heldKey = null
        repeatJob?.cancel()
        repeatJob = null
        powerConfirmationPending = false
    }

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

    /** Sends one press event for [held]: an IB down, or one IDC click when IB cannot take the key. */
    private fun dispatchKeyEvent(held: HeldKey) {
        val spec = KeySpec.of(held.key)
        val context = laneContext(held.selectionId)
        if (isIbUsable(spec, context)) {
            when (val admission = writeIb(held.selectionId, listOf(keyCommand(spec, pressed = true)))) {
                is IbWriteAdmission.Accepted -> {
                    held.ibDownSent = true
                    settleIbWrite(admission.handle)
                }

                IbWriteAdmission.Busy -> {
                    notify(BUSY_TEXT)
                }

                IbWriteAdmission.Unavailable -> {
                    notify(UNAVAILABLE_TEXT)
                }
            }
            return
        }
        val canFallBackToIdc = spec.androidCode != 0 && context.idcReady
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

    private fun settleIbWrite(handle: IbWriterHandle) {
        scope.launch {
            try {
                val outcome = withTimeoutOrNull(WRITE_TIMEOUT_MS) { handle.result.await() }
                if (outcome == null) {
                    handle.revoke()
                } else if (outcome is IbTransport.WriteResult.NotWritten &&
                    outcome.noWrite == IbTransport.WriteResult.NoWrite.QUEUE_FULL
                ) {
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

    private fun settleIdcClick(handle: IdcWriterHandle) {
        scope.launch {
            try {
                val outcome = withTimeoutOrNull(WRITE_TIMEOUT_MS) { handle.result.await() }
                if (outcome == null) {
                    handle.revoke()
                } else if (outcome is IdcTransport.WriteResult.NotWritten && outcome.reason == "QueueFull") {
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
        const val WRITE_TIMEOUT_MS = 3000L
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
    }
}
