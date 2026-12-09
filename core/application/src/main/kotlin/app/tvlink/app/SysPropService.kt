package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Owns the one read-only system-property query in flight. The request wire format is
 * Protocol's Cmd_SysProp codec; this service owns only key validation, the single-flight
 * 5 second budget, and reply matching. A reply counts only when it arrives on the same
 * selection and IDC session with the request's `cmdReqID` (ids increase monotonically
 * across sessions and are never reused); the echoed property key is not trusted, the
 * result is published under the requested key. Late replies of a retired session or
 * request are discarded, and a session change clears the published result.
 */
internal class SysPropService(
    private val scope: CoroutineScope,
    private val clock: MonotonicClock,
    private val control: ControlAccess,
    private val requireTurn: () -> Unit,
    observeInboundFiltered: (IdcInboundFilter, IdcInboundObserver) -> AutoCloseable,
    private val writeFrame: (
        selectionId: Long,
        idcSessionId: Long,
        packetId: Int,
        body: ByteArray,
    ) -> IdcFrameAdmission,
    private val notify: (text: String) -> Unit,
    private val onStateChanged: () -> Unit = {},
) {
    private class Request(
        val selectionId: Long,
        val idcSessionId: Long,
        val wireId: Int,
        val key: String,
        val handle: IdcFrameWriterHandle,
        val reply: CompletableDeferred<String> = CompletableDeferred(),
    ) {
        var job: Job? = null
    }

    private val subscription =
        observeInboundFiltered(IdcInboundFilter(packetId = IdcConst.ID_CMD_SYSPROP_RESP)) { event ->
            onInbound(event)
        }

    var result: PropertyResult? = null
        private set

    /** Inline validation error for the settings card; set only by a locally rejected key. */
    var errorText: String? = null
        private set

    private var trackedSelectionId = 0L
    private var trackedIdcSessionId = 0L
    private var isConnected = false
    private var pending: Request? = null
    private var nextWireId = 1L
    private var isClosed = false

    fun query(
        key: String,
        selectionId: Long,
    ) {
        requireTurn()
        if (isClosed) return
        if (!key.isValidKey()) {
            // Inline error in the card itself, in addition to the transient notice.
            errorText = INVALID_KEY_TEXT
            onStateChanged()
            notify(INVALID_KEY_TEXT)
            return
        }
        if (errorText != null) {
            errorText = null
            onStateChanged()
        }
        if (selectionId != trackedSelectionId || !isConnected || trackedIdcSessionId == 0L) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        if (pending != null) {
            notify(BUSY_TEXT)
            return
        }
        if (nextWireId > Int.MAX_VALUE) {
            notify(UNAVAILABLE_TEXT)
            return
        }
        val wireId = nextWireId++.toInt()
        val body = IdcCodec.encodeSysPropRequestBody(key, wireId)
        val admission =
            writeFrame(trackedSelectionId, trackedIdcSessionId, IdcConst.ID_CMD_SYSPROP_REQ, body)
        val handle =
            when (admission) {
                is IdcFrameAdmission.Accepted -> {
                    admission.handle
                }

                IdcFrameAdmission.Unavailable -> {
                    notify(UNAVAILABLE_TEXT)
                    return
                }
            }
        val request = Request(trackedSelectionId, trackedIdcSessionId, wireId, key, handle)
        pending = request
        result = null
        onStateChanged()
        request.job = scope.launch { execute(request) }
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
            cancelPending()
            if (result != null || errorText != null) {
                result = null
                errorText = null
                onStateChanged()
            }
        }
    }

    fun reset() {
        requireTurn()
        isClosed = true
        cancelPending()
        result = null
        errorText = null
        subscription.close()
        onStateChanged()
    }

    private fun String.isValidKey(): Boolean =
        isNotBlank() &&
            length <= MAX_KEY_CHARS &&
            '\u0000' !in this &&
            toByteArray(Charsets.UTF_8).size <= MAX_KEY_BYTES

    private suspend fun execute(request: Request) {
        val deadlineMillis = clock.nowMillis() + QUERY_TIMEOUT_MS
        var value: String? = null
        var cancellation: CancellationException? = null
        try {
            val remainingForWrite = deadlineMillis - clock.nowMillis()
            val writeOutcome =
                if (remainingForWrite <= 0) {
                    null
                } else {
                    withTimeoutOrNull(remainingForWrite) { request.handle.result.await() }
                }
            if (writeOutcome is IdcTransport.WriteResult.Written) {
                val remainingForReply = deadlineMillis - clock.nowMillis()
                value =
                    if (remainingForReply <= 0) {
                        null
                    } else {
                        withTimeoutOrNull(remainingForReply) { request.reply.await() }
                    }
            }
        } catch (error: CancellationException) {
            cancellation = error
        } finally {
            request.handle.revoke()
            request.handle.release()
        }
        val cancelled = cancellation
        control.turn {
            if (pending === request) {
                pending = null
                result =
                    if (value != null) {
                        PropertyResult.Value(request.key, value)
                    } else {
                        PropertyResult.Unconfirmed
                    }
                onStateChanged()
            }
        }
        if (cancelled != null) throw cancelled
    }

    private fun onInbound(event: IdcInboundEvent) {
        requireTurn()
        if (isClosed) return
        val command = event as? IdcInboundEvent.Command ?: return
        if (command.packetId != IdcConst.ID_CMD_SYSPROP_RESP) return
        val request = pending ?: return
        if (command.selectionId != request.selectionId || command.idcSessionId != request.idcSessionId) return
        val response =
            try {
                IdcCodec.decodeSysPropResponseBody(command.body)
            } catch (_: Exception) {
                return
            }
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
        const val MAX_KEY_CHARS = 1024
        const val MAX_KEY_BYTES = 1024
        const val QUERY_TIMEOUT_MS = 5_000L
        const val INVALID_KEY_TEXT = "属性键无效"
        const val UNAVAILABLE_TEXT = "电视控制通道不可用"
        const val BUSY_TEXT = "上一次属性查询仍在进行"
    }
}
