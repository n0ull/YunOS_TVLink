package app.tvlink.device

import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.connection.WriterAdmission
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.jsonEscape
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class TextSubmission { ACCEPTED, BUSY, UNAVAILABLE, INVALID_INPUT }

data class TextDelivery(
    val source: ModuleRef,
    val isSubmitted: Boolean,
)

class AsrTextService(
    private val idc: IdcAccess,
    private val connection: StateFlow<ConnectionChange>,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private class Operation(
        val module: ModuleRef,
        val writer: IdcWriter,
    ) {
        var job: Job? = null

        fun revoke() {
            writer.revoke()
            job?.cancel()
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val modules = linkedSetOf<ModuleRef>()
    private val outcome = MutableStateFlow<TextDelivery?>(null)
    val delivery: StateFlow<TextDelivery?> = outcome
    private var source: IdcSessionRef? = null
    private var active: Operation? = null
    private var isClosed = false
    private val subscription = idc.observeModule(IdcModuleKey(MODULE_NAME), ::observe)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.collect { synchronized(lock) { reconcile(connection.value.context.session) } }
        }
    }

    fun sendText(
        text: String,
        expectedSelectionId: Long,
    ): TextSubmission =
        synchronized(lock) {
            if (!text.isValidText()) return TextSubmission.INVALID_INPUT
            val current = connection.value.context.session ?: return TextSubmission.UNAVAILABLE
            reconcile(current)
            if (isClosed || current.selectionId != expectedSelectionId) return TextSubmission.UNAVAILABLE
            if (active != null) return TextSubmission.BUSY
            val module = modules.firstOrNull() ?: return TextSubmission.UNAVAILABLE
            val writer =
                when (val admission = idc.writer(current)) {
                    is WriterAdmission.Created -> admission.writer
                    WriterAdmission.Busy -> return TextSubmission.BUSY
                    WriterAdmission.Unavailable -> return TextSubmission.UNAVAILABLE
                }
            val operation = Operation(module, writer)
            active = operation
            outcome.value = null
            val job = scope.launch(start = CoroutineStart.LAZY) { execute(operation, text) }
            operation.job = job
            job.invokeOnCompletion {
                writer.revoke()
                synchronized(lock) { if (active === operation) active = null }
            }
            job.start()
            TextSubmission.ACCEPTED
        }

    private fun String.isValidText() = isNotBlank() && length <= 16_384 && toByteArray(Charsets.UTF_8).size <= 16_384

    private suspend fun execute(
        operation: Operation,
        text: String,
    ) {
        val isSubmitted =
            withTimeoutOrNull(5_000) {
                if (!operation.write(simpleJson("record_start"))) return@withTimeoutOrNull false
                delay(SESSION_GAP_MS)
                if (!operation.write(streamingJson(text))) return@withTimeoutOrNull false
                delay(SESSION_GAP_MS)
                operation.write(simpleJson("record_stop"))
            } == true
        synchronized(lock) {
            if (active !== operation || isClosed || operation.module !in modules) return
            if (connection.value.context.session == operation.module.session) {
                outcome.value = TextDelivery(operation.module, isSubmitted)
            }
        }
    }

    private suspend fun Operation.write(json: String) =
        writer.writeModule(module, json.toByteArray(Charsets.UTF_8)) is IdcConnection.WriteResult.Written

    private fun observe(observation: ModuleObservation) {
        if (observation is ModuleObservation.Payload) {
            observation.close()
            return
        }
        synchronized(lock) {
            val current = connection.value.context.session
            reconcile(current)
            if (isClosed || observation.ref.session != current) return
            when (observation) {
                is ModuleObservation.Online -> {
                    modules.add(observation.ref)
                }

                is ModuleObservation.Offline -> {
                    modules.remove(observation.ref)
                    active?.takeIf { it.module == observation.ref }?.revoke()
                    if (outcome.value?.source == observation.ref) outcome.value = null
                }

                else -> {
                    Unit
                }
            }
        }
    }

    private fun reconcile(session: IdcSessionRef?) {
        if (source == session) return
        source = session
        modules.clear()
        active?.revoke()
        outcome.value = null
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

    companion object {
        const val MODULE_NAME = "com.yunos.tv.asr:etao"
        private const val SESSION_GAP_MS = 150L

        internal fun streamingJson(text: String): String =
            """{"asr_name":"$MODULE_NAME","asr_data":{"pk_type":"asr_streaming","pk_content":""" +
                """{"result_code":0,"device":"TVLink","question":"${jsonEscape(text)}","finish":"true"}}}"""

        internal fun simpleJson(type: String): String =
            """{"asr_name":"$MODULE_NAME","asr_data":{"pk_type":"$type","pk_content":{}}}"""
    }
}
