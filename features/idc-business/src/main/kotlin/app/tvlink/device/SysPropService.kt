package app.tvlink.device

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.WriterAdmission
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.SysPropReq
import app.tvlink.proto.idc.SysPropResp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

sealed interface PropertyQuery {
    data object Idle : PropertyQuery

    data object Loading : PropertyQuery

    data object Unconfirmed : PropertyQuery

    data class Result(
        val key: String,
        val value: String,
    ) : PropertyQuery
}

class SysPropService(
    private val idc: IdcAccess,
    private val connection: StateFlow<ConnectionChange>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Request(
        val source: IdcSessionRef,
        val wireId: Int,
        val key: String,
        val writer: IdcWriter,
        val reply: CompletableDeferred<String> = CompletableDeferred(),
        var worker: Job? = null,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val query = MutableStateFlow<PropertyQuery>(PropertyQuery.Idle)
    val state: StateFlow<PropertyQuery> = query
    private var source: IdcSessionRef? = null
    private var request: Request? = null
    private var nextWireId = 1L
    private var isClosed = false
    private val subscription = idc.observeCommands(setOf(IdcConst.ID_CMD_SYSPROP_RESP), ::observe)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.collect {
                synchronized(lock) { reconcile(connection.value.context.session) }
            }
        }
    }

    fun getProp(
        key: String,
        expectedSelectionId: Long,
    ): Boolean =
        synchronized(lock) {
            if (!key.isValid()) return false
            val session = connection.value.context.session ?: return false
            reconcile(session)
            if (isClosed || session.selectionId != expectedSelectionId) return false
            if (request != null || nextWireId > Int.MAX_VALUE) return false
            val admission = idc.writer(session) as? WriterAdmission.Created ?: return false
            val pending = Request(session, nextWireId++.toInt(), key, admission.writer)
            request = pending
            query.value = PropertyQuery.Loading
            pending.worker = scope.launch { execute(pending) }
            true
        }

    private fun String.isValid() =
        isNotBlank() && length <= 1024 && '\u0000' !in this && toByteArray(Charsets.UTF_8).size <= 1024

    private suspend fun execute(pending: Request) {
        val value =
            try {
                withTimeoutOrNull(5_000) {
                    val packet = SysPropReq(propKey = pending.key, cmdReqId = pending.wireId)
                    if (pending.writer.writeCommand(
                            packet,
                        ) !is IdcConnection.WriteResult.Written
                    ) {
                        return@withTimeoutOrNull null
                    }
                    pending.reply.await()
                }
            } finally {
                pending.writer.revoke()
            }
        synchronized(lock) {
            if (request !== pending || isClosed) return
            request = null
            query.value =
                when {
                    connection.value.context.session != pending.source -> PropertyQuery.Idle
                    value == null -> PropertyQuery.Unconfirmed
                    else -> PropertyQuery.Result(pending.key, value)
                }
        }
    }

    private fun observe(observation: CommandObservation) {
        observation.use {
            val packet = observation.packet as? SysPropResp ?: return
            synchronized(lock) {
                val pending = request ?: return
                if (isClosed || pending.source != connection.value.context.session) return
                if (observation.session == pending.source && packet.cmdReqId == pending.wireId) {
                    pending.reply.complete(packet.propVal)
                }
            }
        }
    }

    private fun reconcile(session: IdcSessionRef?) {
        if (source == session) return
        source = session
        request?.let {
            it.writer.revoke()
            it.worker?.cancel()
        }
        request = null
        query.value = PropertyQuery.Idle
    }

    fun destroy() {
        synchronized(lock) {
            isClosed = true
            reconcile(null)
        }
        subscription.close()
        scope.cancel()
    }

    suspend fun awaitStopped() = scope.coroutineContext.job.join()
}
