package app.tvlink.app

import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcWriteResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the single-flight read-only system-property query (5 s timeout, reply matched by
 * selection, IDC session, and monotonically increasing `cmdReqID`).
 */
internal class SysPropService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: AppTurn,
    observeInboundFiltered: (IdcInboundFilter, IdcInboundObserver) -> AutoCloseable,
    private val writeFrame: (
        selectionId: Long,
        idcSessionId: Long,
        packetId: Int,
        body: ByteArray,
    ) -> IdcFrameAdmission,
    private val notify: (text: String) -> Unit,
) {
    private class Request(
        val selectionId: Long,
        val idcSessionId: Long,
        val wireId: Int,
        val key: String,
        val handle: IdcFrameWriterHandle,
        var background: Boolean,
        val reply: CompletableDeferred<String> = CompletableDeferred(),
    ) {
        var job: Job? = null
    }

    private val subscription =
        observeInboundFiltered(IdcInboundFilter(packetId = IdcConst.ID_CMD_SYSPROP_RESP)) { event ->
            onInbound(event)
        }

    var view = PropertyView()
        private set

    var details: Map<DeviceProperty, String> = emptyMap()
        private set
    private val remaining = mutableSetOf<DeviceProperty>()
    val loadingDetails: Boolean get() = remaining.isNotEmpty()

    private var trackedSelectionId = 0L
    private var trackedIdcSessionId = 0L
    private var isConnected = false
    private var pending: Request? = null
    private var nextWireId = 1
    private var isClosed = false

    fun loadDetails(selectionId: Long) {
        control.requireTurn()
        if (isClosed || !isConnected || selectionId != trackedSelectionId) return
        remaining.addAll(DETAIL_FIELDS - details.keys)
        readNextDetail()
    }

    private fun readNextDetail() {
        if (pending != null) return
        val field = remaining.firstOrNull() ?: return
        if (!start(field.key, background = true)) remaining.clear()
    }

    fun query(
        key: String,
        selectionId: Long,
    ) {
        control.requireTurn()
        if (isClosed) return
        if (selectionId != trackedSelectionId || !isConnected || trackedIdcSessionId == 0L) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        val current = pending
        if (current != null && !current.background) {
            notify(BUSY_TEXT)
            return
        }
        if (!key.isValidKey()) {
            view = PropertyView(key = key, errorText = INVALID_KEY_TEXT)
            notify(INVALID_KEY_TEXT)
            return
        }
        view = PropertyView(key = key, pending = true)
        // Reuse an identical read. A different explicit query takes priority over the remaining details.
        if (current != null && current.key == key) {
            current.background = false
        } else {
            cancelPending()
            if (!start(key, background = false)) {
                remaining.clear()
                view = PropertyView(key = key, errorText = UNAVAILABLE_TEXT)
                notify(UNAVAILABLE_TEXT)
            }
        }
    }

    private fun start(
        key: String,
        background: Boolean,
    ): Boolean {
        val wireId = nextWireId++
        val body = IdcCodec.encodeSysPropRequestBody(key, wireId)
        val admission = writeFrame(trackedSelectionId, trackedIdcSessionId, IdcConst.ID_CMD_SYSPROP_REQ, body)
        if (admission !is IdcFrameAdmission.Accepted) return false
        val request = Request(trackedSelectionId, trackedIdcSessionId, wireId, key, admission.handle, background)
        pending = request
        request.job = scope.launch { execute(request) }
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
        if (changed || dropped) clearSession()
    }

    fun reset() {
        control.requireTurn()
        isClosed = true
        subscription.close()
        clearSession()
    }

    private fun clearSession() {
        cancelPending()
        remaining.clear()
        details = emptyMap()
        view = PropertyView()
    }

    private fun String.isValidKey(): Boolean =
        isNotBlank() &&
            length <= MAX_KEY_BYTES &&
            '\u0000' !in this &&
            encodeToByteArray().size <= MAX_KEY_BYTES

    private suspend fun execute(request: Request) {
        val deadline = clock.nowMillis() + QUERY_TIMEOUT_MS
        var value: String? = null
        var cancellation: CancellationException? = null
        try {
            val writeOutcome =
                (deadline - clock.nowMillis()).takeIf { it > 0 }?.let {
                    withTimeoutOrNull(it) { request.handle.result.await() }
                }
            if (writeOutcome is IdcWriteResult.Written) {
                value =
                    (deadline - clock.nowMillis()).takeIf { it > 0 }?.let {
                        withTimeoutOrNull(it) { request.reply.await() }
                    }
            }
        } catch (error: CancellationException) {
            cancellation = error
        } finally {
            request.handle.revoke()
            request.handle.release()
        }
        control.turn { finish(request, value) }
        if (cancellation != null) throw cancellation
    }

    private fun finish(
        request: Request,
        value: String?,
    ) {
        if (pending !== request) return
        pending = null
        val detail = DETAIL_FIELDS.firstOrNull { it.key == request.key }
        if (detail != null) {
            remaining.remove(detail)
            if (value != null) details = details + (detail to value)
        }
        if (!request.background) {
            val result = value?.let { PropertyResult.Value(request.key, it) } ?: PropertyResult.Unconfirmed
            view = PropertyView(key = request.key, result = result)
        }
        readNextDetail()
    }

    private fun onInbound(event: IdcInboundEvent) {
        control.requireTurn()
        if (isClosed) return
        val command = event as? IdcInboundEvent.Command ?: return
        val request = pending ?: return
        if (command.packetId != IdcConst.ID_CMD_SYSPROP_RESP) return
        if (command.selectionId != request.selectionId || command.idcSessionId != request.idcSessionId) return
        val response = runCatching { IdcCodec.decodeSysPropResponseBody(command.body) }.getOrNull() ?: return
        if (response.cmdReqId == request.wireId) {
            request.reply.complete(response.propValue)
        }
    }

    private fun cancelPending() {
        val request = pending ?: return
        pending = null
        request.handle.revoke()
        request.job?.cancel()
    }

    private companion object {
        val DETAIL_FIELDS = listOf(DeviceProperty.BRAND, DeviceProperty.SYSTEM_VERSION, DeviceProperty.BUILD_ID)
        const val MAX_KEY_BYTES = 1024
        const val QUERY_TIMEOUT_MS = 5_000L
        const val INVALID_KEY_TEXT = "属性键无效"
        const val UNAVAILABLE_TEXT = "电视控制通道不可用"
        const val BUSY_TEXT = "上一次属性查询仍在进行"
    }
}
