package app.tvlink.device

import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.parseJsonObject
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

enum class DongleDisruption(
    val messageType: String,
) {
    REBOOT("reboot"),
    FACTORY_RESET("factoryReset"),
    RECONNECT("reconnect"),
}

data class DongleConfirmation(
    val id: Long,
    val command: DongleDisruption,
)

class DongleSettingService(
    private val idc: IdcAccess,
    private val connection: StateFlow<ConnectionChange>,
    private val clock: MonotonicClock = SystemMonotonicClock,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    data class SysInfo(
        val ip: String = "",
        val mac: String = "",
        val sn: String = "",
        val uuid: String = "",
        val firmware: String = "",
        val current: String = "",
        val resolutions: List<String> = emptyList(),
    )

    data class View(
        val module: ModuleRef? = null,
        val info: SysInfo? = null,
        val isSubmitted: Boolean? = null,
    )

    private class Write(
        val source: ModuleRef,
        val writer: IdcWriter,
    ) {
        var job: Job? = null

        fun revoke() {
            writer.revoke()
            job?.cancel()
        }
    }

    private data class Confirmation(
        val token: DongleConfirmation,
        val source: ModuleRef,
        val deadline: Long,
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val modules = linkedSetOf<ModuleRef>()
    private val state = MutableStateFlow(View())
    val view: StateFlow<View> = state
    private var source: IdcSessionRef? = null
    private var active: Write? = null
    private var confirmation: Confirmation? = null
    private var nextConfirmId = 0L
    private var nextRequest = 1L
    private var hasInfoDemand = false
    private var isClosed = false
    private val plainSubscription = idc.observeModule(IdcModuleKey(MODULE_NAME), ::observe)
    private val namedSubscription = idc.observeModule(IdcModuleKey(MODULE_NAME, CATEGORY), ::observe)

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            connection.collect { synchronized(lock) { reconcile(connection.value.context.session) } }
        }
    }

    fun adjustResolution(
        expected: ModuleRef,
        index: Int,
    ): Boolean =
        synchronized(lock) {
            val resolutions =
                state.value.info
                    ?.resolutions
                    .orEmpty()
            if (index !in resolutions.indices) return false
            send(expected, "adjustResolution", ""","resolution":$index""")
        }

    fun netDiagnosis(expected: ModuleRef): Boolean = synchronized(lock) { send(expected, "netDiagnosis") }

    fun ask(
        expected: ModuleRef,
        command: DongleDisruption,
    ): DongleConfirmation? =
        synchronized(lock) {
            if (!isCurrent(expected)) return null
            val token = DongleConfirmation(++nextConfirmId, command)
            confirmation = Confirmation(token, expected, clock.now() + 30_000)
            token
        }

    fun confirm(id: Long): Boolean =
        synchronized(lock) {
            val pending = confirmation?.takeIf { it.token.id == id } ?: return false
            confirmation = null
            if (clock.now() >= pending.deadline) return false
            send(pending.source, pending.token.command.messageType)
        }

    fun dismiss(id: Long) {
        synchronized(lock) { if (confirmation?.token?.id == id) confirmation = null }
    }

    private fun isCurrent(expected: ModuleRef) =
        !isClosed && expected == state.value.module && connection.value.context.session == expected.session

    private fun send(
        expected: ModuleRef,
        messageType: String,
        extra: String = "",
    ): Boolean {
        if (!isCurrent(expected) || active != null || nextRequest > Int.MAX_VALUE) return false
        val writer = (idc.writer(expected.session) as? WriterAdmission.Created)?.writer ?: return false
        val sending = Write(expected, writer)
        active = sending
        val isManual = messageType != "getSysInfo"
        if (isManual) state.value = state.value.copy(isSubmitted = null)
        val requestId = nextRequest++
        val payload = """{"category":"$CATEGORY","messageType":"$messageType","requestId":$requestId$extra}"""
        val operation =
            scope.launch(start = CoroutineStart.LAZY) {
                val receipt =
                    withTimeoutOrNull(5_000) { writer.writeModule(expected, payload.toByteArray(Charsets.UTF_8)) }
                synchronized(lock) {
                    if (isManual && isCurrent(expected)) {
                        state.value = state.value.copy(isSubmitted = receipt is IdcConnection.WriteResult.Written)
                    }
                }
            }
        sending.job = operation
        operation.invokeOnCompletion {
            writer.revoke()
            synchronized(lock) {
                if (active === sending) active = null
                requestInfo()
            }
        }
        operation.start()
        return true
    }

    private fun requestInfo() {
        val module = state.value.module ?: return
        if (hasInfoDemand && send(module, "getSysInfo")) hasInfoDemand = false
    }

    private fun observe(observation: ModuleObservation) {
        if (observation is ModuleObservation.Payload) {
            observation.use { observePayload(it) }
            return
        }
        synchronized(lock) {
            val current = connection.value.context.session
            reconcile(current)
            if (isClosed || observation.ref.session != current) return
            when (observation) {
                is ModuleObservation.Online -> {
                    modules.add(observation.ref)
                    if (state.value.module == null) changeModule(observation.ref)
                }

                is ModuleObservation.Offline -> {
                    modules.remove(observation.ref)
                    if (state.value.module == observation.ref) changeModule(modules.firstOrNull())
                }

                else -> {
                    Unit
                }
            }
        }
    }

    private fun observePayload(payload: ModuleObservation.Payload) {
        val info = parseResponse(String(payload.copyBytes(), Charsets.UTF_8)) ?: return
        synchronized(lock) {
            if (isCurrent(payload.ref)) state.value = state.value.copy(info = info)
        }
    }

    private fun changeModule(module: ModuleRef?) {
        state.value = View(module)
        confirmation = null
        hasInfoDemand = module != null
        active?.revoke()
        requestInfo()
    }

    private fun reconcile(session: IdcSessionRef?) {
        if (source == session) return
        source = session
        modules.clear()
        changeModule(null)
    }

    fun destroy() {
        synchronized(lock) {
            isClosed = true
            reconcile(null)
        }
        plainSubscription.close()
        namedSubscription.close()
        scope.cancel()
    }

    suspend fun awaitStopped() = scope.coroutineContext.job.join()

    companion object {
        const val MODULE_NAME = "com.ali.ott.dongle.setting"
        private const val CATEGORY = "immersive"

        internal fun parseResponse(json: String): SysInfo? {
            val parsed = parseJsonObject(json)
            if (parsed.str("messageType") != "SysInfo") return null
            return SysInfo(
                ip = parsed.str("ip"),
                mac = parsed.str("mac"),
                sn = parsed.str("sn"),
                uuid = parsed.str("uuid"),
                firmware = parsed.str("firmware"),
                current = parsed.str("current"),
                resolutions = parsed.strArray("resolution"),
            )
        }
    }
}
