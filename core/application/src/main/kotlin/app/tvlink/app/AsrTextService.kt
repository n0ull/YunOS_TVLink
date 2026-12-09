package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.link.ModuleKey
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
 * `record_stop` only when the start frame certainly went out and the stop frame certainly
 * never did, so the TV's listening card cannot stick; a stop that may already be on the
 * wire is never replayed. The outcome is reported to the user as written, unconfirmed, or
 * not submitted; a retired session or module suppresses the report.
 * Downstream module payloads are discarded on arrival (their inbound quota slot is
 * returned by DeviceLink right after this delivery).
 */
internal class AsrTextService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    observeInboundFiltered: (IdcInboundFilter, IdcInboundObserver) -> AutoCloseable,
    private val writeModule: (
        module: IdcModuleRef,
        payload: ByteArray,
    ) -> IdcFrameAdmission,
    private val notify: (text: String) -> Unit,
) {
    /** Three-state settlement of one frame write: certain written, certain not, or maybe on the wire. */
    private enum class FrameOutcome { WRITTEN, NOT_WRITTEN, UNCERTAIN }

    private class Operation(
        val module: IdcModuleRef,
    ) {
        var job: Job? = null

        @Volatile
        var currentHandle: IdcFrameWriterHandle? = null

        @Volatile
        var isCancelled: Boolean = false
    }

    private val subscription =
        observeInboundFiltered(
            IdcInboundFilter(moduleKey = MODULE_KEY, moduleKeys = setOf(BARE_MODULE_KEY)),
        ) { event ->
            onInbound(event)
        }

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
        if (event is IdcInboundEvent.SessionAccepted) {
            onSessionAccepted(event)
            return
        }
        if (event.selectionId != trackedSelectionId || event.idcSessionId != trackedIdcSessionId) return
        when (event) {
            is IdcInboundEvent.ModuleOnline -> {
                // Structured key first; the bare `name:category` broadcast (empty category)
                // names the same module on firmware that never splits it into JSON fields.
                if (event.module.key == MODULE_KEY || event.module.key == BARE_MODULE_KEY) {
                    module = event.module
                }
            }

            is IdcInboundEvent.ModuleOffline -> {
                if (module == event.module) module = null
                if (active?.module == event.module) cancelActive()
            }

            is IdcInboundEvent.ModulePayload -> {}

            is IdcInboundEvent.Command -> {}

            is IdcInboundEvent.SessionAccepted -> {
                onSessionAccepted(event)
            }
        }
    }

    /**
     * The accepted session arrived ahead of the directory replay. Adopting its
     * identity here (idempotently, when the selection turn already did) is what
     * lets the directory events that follow this one find their module.
     */
    private fun onSessionAccepted(event: IdcInboundEvent.SessionAccepted) {
        val isIdentityChanged =
            event.selectionId != trackedSelectionId || event.idcSessionId != trackedIdcSessionId
        trackedSelectionId = event.selectionId
        trackedIdcSessionId = event.idcSessionId
        isConnected = true
        if (isIdentityChanged) {
            module = null
            cancelActive()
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
     * written. One bounded compensating `record_stop` is attempted only when the start frame
     * is certain to have been written and the stop frame is certain never to have gone out:
     * a failed streaming write, a gap crossing the deadline, a stop that never got attempted,
     * or a final stop revoked before its write. A final stop whose outcome is uncertain (it
     * entered the native write and timed out or failed mid-write, so it may be on the wire)
     * is never replayed; the session is reported unconfirmed instead.
     */
    private suspend fun runSession(
        operation: Operation,
        streamingPayload: ByteArray,
        deadlineMillis: Long,
    ): Boolean {
        val startPayload = simpleJson("record_start").toByteArray(Charsets.UTF_8)
        if (writeOnce(operation, startPayload, deadlineMillis) != FrameOutcome.WRITTEN) return false
        clock.sleep(SESSION_GAP_MS)
        if (writeOnce(operation, streamingPayload, deadlineMillis) != FrameOutcome.WRITTEN) {
            compensateStop(operation)
            return false
        }
        clock.sleep(SESSION_GAP_MS)
        val stopPayload = simpleJson("record_stop").toByteArray(Charsets.UTF_8)
        if (clock.nowMillis() >= deadlineMillis) {
            compensateStop(operation)
            return false
        }
        val stopOutcome = writeOnce(operation, stopPayload, deadlineMillis)
        if (stopOutcome == FrameOutcome.NOT_WRITTEN) compensateStop(operation)
        return stopOutcome == FrameOutcome.WRITTEN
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
     * Writes one payload and awaits its settlement within [deadlineMillis] as a three-state
     * outcome. On timeout the queued frame is revoked and its definitive settlement is given
     * a short bounded chance to land: a frame revoked before its write settles NotWritten, a
     * frame already in its native write settles Written or Uncertain, and a frame that still
     * has not settled is Uncertain (it may be on the wire and must not be replayed). A
     * cancelled operation writes nothing.
     */
    private suspend fun writeOnce(
        operation: Operation,
        payload: ByteArray,
        deadlineMillis: Long,
    ): FrameOutcome {
        if (operation.isCancelled) return FrameOutcome.NOT_WRITTEN
        val timeoutMillis = deadlineMillis - clock.nowMillis()
        if (timeoutMillis <= 0) return FrameOutcome.NOT_WRITTEN
        val admission = writeModule(operation.module, payload)
        val handle =
            when (admission) {
                is IdcFrameAdmission.Accepted -> admission.handle
                IdcFrameAdmission.Unavailable -> return FrameOutcome.NOT_WRITTEN
            }
        operation.currentHandle = handle
        try {
            val outcome =
                withTimeoutOrNull(timeoutMillis) { handle.result.await() } ?: run {
                    handle.revoke()
                    withTimeoutOrNull(SETTLE_GRACE_MS) { handle.result.await() }
                        ?: return FrameOutcome.UNCERTAIN
                }
            return when (outcome) {
                is IdcTransport.WriteResult.Written -> FrameOutcome.WRITTEN
                is IdcTransport.WriteResult.NotWritten -> FrameOutcome.NOT_WRITTEN
                is IdcTransport.WriteResult.Uncertain -> FrameOutcome.UNCERTAIN
            }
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

        /** Structured module key for the ASR module as split on the wire. */
        val MODULE_KEY = ModuleKey(name = "com.yunos.tv.asr", category = "etao")

        /** The same module when a broadcast carries the bare `name:category` string unsplit. */
        val BARE_MODULE_KEY = ModuleKey(name = MODULE_NAME, category = "")

        private const val SESSION_GAP_MS = 150L
        private const val SESSION_TIMEOUT_MS = 5_000L
        private const val COMPENSATION_TIMEOUT_MS = 1_000L
        private const val SETTLE_GRACE_MS = 1_000L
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
