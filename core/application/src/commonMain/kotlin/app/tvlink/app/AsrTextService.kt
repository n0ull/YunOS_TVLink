package app.tvlink.app

import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.link.ModuleKey
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcWriteResult
import kotlin.concurrent.Volatile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Owns the single-flight ASR text-command session: `record_start` -> `asr_streaming(text)` ->
 * `record_stop` (150 ms gaps) over the TV's `com.yunos.tv.asr:etao` module.
 */
internal class AsrTextService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: AppTurn,
    observeInboundFiltered: (IdcInboundFilter, IdcInboundObserver) -> AutoCloseable,
    private val writeModule: (module: IdcModuleRef, payload: ByteArray) -> IdcFrameAdmission,
    private val notify: (text: String) -> Unit,
) {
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
        ) { event -> onInbound(event) }

    private var trackedSelectionId = 0L
    private var trackedIdcSessionId = 0L
    private var isConnected = false
    private var module: IdcModuleRef? = null
    private var active: Operation? = null
    private var isClosed = false

    val available: Boolean get() = isConnected && module != null

    fun send(
        text: String,
        selectionId: Long,
    ): Boolean {
        control.requireTurn()
        if (isClosed) return false
        val streamingPayload = streamingJson(text).encodeToByteArray()
        if (text.isBlank() || streamingPayload.size > IdcConst.MAX_VCONN_PAYLOAD_BYTES) {
            notify(INVALID_TEXT)
            return false
        }
        val currentModule = module
        if (selectionId != trackedSelectionId || !isConnected || currentModule == null) {
            notify(UNAVAILABLE_TEXT)
            return false
        }
        if (active != null) {
            notify(BUSY_TEXT)
            return false
        }
        val operation = Operation(currentModule)
        active = operation
        operation.job = scope.launch { execute(operation, streamingPayload) }
        return true
    }

    fun onSelectionState(
        selectionId: Long,
        idcSessionId: Long,
        connected: Boolean,
    ) {
        control.requireTurn()
        if (isClosed) return
        val changed = selectionId != trackedSelectionId || idcSessionId != trackedIdcSessionId
        val dropped = isConnected && !connected
        trackedSelectionId = selectionId
        trackedIdcSessionId = idcSessionId
        isConnected = connected
        if (changed || dropped) {
            module = null
            cancelActive()
        }
    }

    fun reset() {
        control.requireTurn()
        isClosed = true
        module = null
        cancelActive()
        subscription.close()
    }

    private fun onInbound(event: IdcInboundEvent) {
        control.requireTurn()
        if (isClosed) return
        when (event) {
            is IdcInboundEvent.SessionAccepted -> {
                val changed = event.selectionId != trackedSelectionId || event.idcSessionId != trackedIdcSessionId
                trackedSelectionId = event.selectionId
                trackedIdcSessionId = event.idcSessionId
                isConnected = true
                if (changed) {
                    module = null
                    cancelActive()
                }
            }

            is IdcInboundEvent.ModuleOnline -> {
                if (event.selectionId == trackedSelectionId && event.idcSessionId == trackedIdcSessionId) {
                    if (event.module.key == MODULE_KEY || event.module.key == BARE_MODULE_KEY) {
                        module = event.module
                    }
                }
            }

            is IdcInboundEvent.ModuleOffline -> {
                if (module == event.module) module = null
                if (active?.module == event.module) cancelActive()
            }

            is IdcInboundEvent.ModulePayload, is IdcInboundEvent.Command -> {
                Unit
            }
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
        val deadline = clock.nowMillis() + SESSION_TIMEOUT_MS
        var submitted = false
        var cancellation: CancellationException? = null
        try {
            submitted = runSession(operation, streamingPayload, deadline)
        } catch (error: CancellationException) {
            cancellation = error
        }
        control.turn {
            if (active === operation) active = null
            if (cancellation == null && !isClosed && !operation.isCancelled && module == operation.module) {
                notify(if (submitted) SUBMITTED_TEXT else UNCONFIRMED_TEXT)
            }
        }
        if (cancellation != null) throw cancellation
    }

    private suspend fun runSession(
        operation: Operation,
        streamingPayload: ByteArray,
        deadline: Long,
    ): Boolean {
        val startPayload = simpleJson("record_start").encodeToByteArray()
        if (writeFrame(operation, startPayload, deadline) !is IdcWriteResult.Written) return false
        clock.sleep(SESSION_GAP_MS)
        if (writeFrame(operation, streamingPayload, deadline) !is IdcWriteResult.Written) {
            compensateStop(operation)
            return false
        }
        clock.sleep(SESSION_GAP_MS)
        val stopPayload = simpleJson("record_stop").encodeToByteArray()
        if (clock.nowMillis() >= deadline) {
            compensateStop(operation)
            return false
        }
        val stopOutcome = writeFrame(operation, stopPayload, deadline)
        if (stopOutcome is IdcWriteResult.NotWritten) compensateStop(operation)
        return stopOutcome is IdcWriteResult.Written
    }

    private suspend fun compensateStop(operation: Operation) {
        if (operation.isCancelled) return
        writeFrame(
            operation,
            simpleJson("record_stop").encodeToByteArray(),
            clock.nowMillis() + COMPENSATION_TIMEOUT_MS,
        )
    }

    private suspend fun writeFrame(
        operation: Operation,
        payload: ByteArray,
        deadline: Long,
    ): IdcWriteResult {
        if (operation.isCancelled) return IdcWriteResult.NotWritten("Cancelled")
        val remaining = deadline - clock.nowMillis()
        if (remaining <= 0) return IdcWriteResult.NotWritten("Timeout")
        val handle =
            when (val admission = writeModule(operation.module, payload)) {
                is IdcFrameAdmission.Accepted -> admission.handle
                IdcFrameAdmission.Unavailable -> return IdcWriteResult.NotWritten("Unavailable")
            }
        operation.currentHandle = handle
        try {
            return withTimeoutOrNull(remaining) { handle.result.await() } ?: run {
                handle.revoke()
                withTimeoutOrNull(SETTLE_GRACE_MS) { handle.result.await() }
                    ?: IdcWriteResult.Uncertain("Timeout")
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
        val MODULE_KEY = ModuleKey(name = "com.yunos.tv.asr", category = "etao")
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
                """{"result_code":0,"device":"TVLink","question":${JsonPrimitive(text)},"finish":"true"}}}"""

        internal fun simpleJson(type: String): String =
            """{"asr_name":"$MODULE_NAME","asr_data":{"pk_type":"$type","pk_content":{}}}"""
    }
}
