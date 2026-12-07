package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the ASR text-command session: one command at a time, sent as the full frame
 * sequence `record_start` -> `asr_streaming(text)` -> `record_stop` with 150 ms gaps
 * through the TV's `com.yunos.tv.asr:etao` module. No recording and no local speech
 * recognition happen here; the text is forwarded as-is.
 *
 * A command that does not finish within 5 seconds still gets one best-effort
 * `record_stop` when the session was started but the stop frame never went out, so the
 * TV's listening card cannot stick. The outcome is reported to the user as written,
 * unconfirmed, or not submitted; a retired session or module suppresses the report.
 * Downstream module payloads are discarded on arrival (their inbound quota slot is
 * returned by DeviceLink right after this delivery).
 */
internal class AsrTextService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    observeInbound: (IdcInboundObserver) -> AutoCloseable,
    private val writeModule: (
        selectionId: Long,
        idcSessionId: Long,
        module: IdcModuleRef,
        payload: ByteArray,
    ) -> PendingIdcAdmission,
    private val notify: (text: String) -> Unit,
) {
    private class Operation(
        val module: IdcModuleRef,
    ) {
        var job: Job? = null

        @Volatile
        var currentHandle: PendingIdcWrite? = null

        @Volatile
        var isCancelled: Boolean = false
    }

    private val subscription = observeInbound { event -> onInbound(event) }

    private var trackedSelectionId = 0L
    private var trackedIdcSessionId = 0L
    private var isConnected = false
    private var module: IdcModuleRef? = null
    private var active: Operation? = null
    private var isClosed = false

    fun send(
        text: String,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        val streamingPayload = streamingJson(text).toByteArray(Charsets.UTF_8)
        if (text.isBlank() || streamingPayload.size > IdcConst.MAX_VCONN_PAYLOAD_BYTES) {
            notify(INVALID_TEXT)
            return
        }
        if (selectionId != trackedSelectionId || !isConnected || trackedIdcSessionId == 0L) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        if (active != null) {
            notify(BUSY_TEXT)
            return
        }
        val currentModule =
            module ?: run {
                notify(UNAVAILABLE_TEXT)
                return
            }
        if (currentModule.selectionId != trackedSelectionId ||
            currentModule.idcSessionId != trackedIdcSessionId
        ) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        val operation = Operation(currentModule)
        active = operation
        val job = scope.launch(start = CoroutineStart.LAZY) { execute(operation, streamingPayload) }
        operation.job = job
        job.start()
    }

    fun onSelectionState(
        selectionId: Long,
        idcSessionId: Long,
        connected: Boolean,
    ) {
        requireTurn()
        if (isClosed) return
        val isIdentityChanged = selectionId != trackedSelectionId || idcSessionId != trackedIdcSessionId
        val wasConnected = isConnected
        trackedSelectionId = selectionId
        trackedIdcSessionId = idcSessionId
        isConnected = connected
        if (isIdentityChanged || (wasConnected && !connected)) {
            module = null
            cancelActive()
        }
    }

    fun reset() {
        requireTurn()
        isClosed = true
        module = null
        cancelActive()
        subscription.close()
    }

    private fun onInbound(event: IdcInboundEvent) {
        requireTurn()
        if (isClosed) return
        if (event.selectionId != trackedSelectionId || event.idcSessionId != trackedIdcSessionId) return
        when (event) {
            is IdcInboundEvent.ModuleOnline -> {
                if (event.module.name == MODULE_NAME) module = event.module
            }

            is IdcInboundEvent.ModuleOffline -> {
                if (module == event.module) module = null
                if (active?.module == event.module) cancelActive()
            }

            is IdcInboundEvent.ModulePayload -> {}

            is IdcInboundEvent.Command -> {}
        }
    }

    private fun cancelActive() {
        val operation = active ?: return
        active = null
        operation.isCancelled = true
        operation.currentHandle?.revoke()
        operation.job?.cancel()
    }

    private suspend fun execute(
        operation: Operation,
        streamingPayload: ByteArray,
    ) {
        val deadlineMillis = clock.nowMillis() + SESSION_TIMEOUT_MS
        var isSubmitted = false
        var cancellation: CancellationException? = null
        try {
            isSubmitted = runSession(operation, streamingPayload, deadlineMillis)
        } catch (error: CancellationException) {
            cancellation = error
        }
        val cancelled = cancellation
        control.turn {
            if (active === operation) active = null
            if (cancelled == null && !isClosed && !operation.isCancelled && module == operation.module) {
                notify(if (isSubmitted) SUBMITTED_TEXT else UNCONFIRMED_TEXT)
            }
        }
        if (cancelled != null) throw cancelled
    }

    /**
     * The full frame sequence within [deadlineMillis]. True only when every frame was
     * written. Whenever the session was started but its stop frame definitively never
     * went out (failed or timed-out streaming write, a gap crossing the deadline, or
     * the final stop itself revoked on timeout), one bounded compensating stop is
     * attempted and the result stays unconfirmed.
     */
    private suspend fun runSession(
        operation: Operation,
        streamingPayload: ByteArray,
        deadlineMillis: Long,
    ): Boolean {
        val startPayload = simpleJson("record_start").toByteArray(Charsets.UTF_8)
        if (!writeOnce(operation, startPayload, deadlineMillis)) return false
        clock.sleep(SESSION_GAP_MS)
        if (!writeOnce(operation, streamingPayload, deadlineMillis)) {
            compensateStop(operation)
            return false
        }
        clock.sleep(SESSION_GAP_MS)
        val stopPayload = simpleJson("record_stop").toByteArray(Charsets.UTF_8)
        if (clock.nowMillis() >= deadlineMillis) {
            compensateStop(operation)
            return false
        }
        val isSubmitted = writeOnce(operation, stopPayload, deadlineMillis)
        if (!isSubmitted) compensateStop(operation)
        return isSubmitted
    }

    /** Best-effort closing stop with its own bounded wait; skipped for a cancelled operation. */
    private suspend fun compensateStop(operation: Operation) {
        if (operation.isCancelled) return
        val stopPayload = simpleJson("record_stop").toByteArray(Charsets.UTF_8)
        writeOnce(operation, stopPayload, compensationDeadlineMillis())
    }

    /** Deadline for a compensating stop: bounded so a stuck write cannot pin single-flight. */
    private fun compensationDeadlineMillis(): Long = clock.nowMillis() + COMPENSATION_TIMEOUT_MS

    /**
     * Writes one payload and awaits its settlement within [deadlineMillis]; a timeout
     * revokes the queued frame so it definitively never reaches the wire at that point.
     * A cancelled operation writes nothing.
     */
    private suspend fun writeOnce(
        operation: Operation,
        payload: ByteArray,
        deadlineMillis: Long,
    ): Boolean {
        if (operation.isCancelled) return false
        val timeoutMillis = deadlineMillis - clock.nowMillis()
        if (timeoutMillis <= 0) return false
        val admission =
            writeModule(
                operation.module.selectionId,
                operation.module.idcSessionId,
                operation.module,
                payload,
            )
        val handle =
            when (admission) {
                is PendingIdcAdmission.Accepted -> admission.handle
                PendingIdcAdmission.Unavailable -> return false
            }
        operation.currentHandle = handle
        try {
            val outcome = withTimeoutOrNull(timeoutMillis) { handle.result.await() }
            if (outcome == null) handle.revoke()
            return outcome is IdcTransport.WriteResult.Written
        } catch (error: CancellationException) {
            handle.revoke()
            throw error
        } finally {
            handle.release()
            if (operation.currentHandle === handle) operation.currentHandle = null
        }
    }

    companion object {
        const val MODULE_NAME = "com.yunos.tv.asr:etao"
        private const val SESSION_GAP_MS = 150L
        private const val SESSION_TIMEOUT_MS = 5_000L
        private const val COMPENSATION_TIMEOUT_MS = 1_000L
        private const val INVALID_TEXT = "语音指令为空或过长"
        private const val UNAVAILABLE_TEXT = "当前电视的语音模块不可用"
        private const val BUSY_TEXT = "上一条语音指令仍在发送"
        private const val SUBMITTED_TEXT = "语音指令已写出，电视执行未确认"
        private const val UNCONFIRMED_TEXT = "语音指令发送结果未确认"

        internal fun streamingJson(text: String): String =
            """{"asr_name":"$MODULE_NAME","asr_data":{"pk_type":"asr_streaming","pk_content":""" +
                """{"result_code":0,"device":"TVLink","question":"${jsonEscape(text)}","finish":"true"}}}"""

        internal fun simpleJson(type: String): String =
            """{"asr_name":"$MODULE_NAME","asr_data":{"pk_type":"$type","pk_content":{}}}"""

        private fun jsonEscape(value: String): String =
            buildString(value.length + 8) {
                for (char in value) {
                    when (char) {
                        '\\' -> append("\\\\")
                        '"' -> append("\\\"")
                        '\n' -> append("\\n")
                        '\r' -> append("\\r")
                        '\t' -> append("\\t")
                        else -> if (char < ' ') append("\\u%04x".format(Locale.ROOT, char.code)) else append(char)
                    }
                }
            }
    }
}
