package app.tvlink.link

import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcLoginType
import app.tvlink.protocol.IdcTransport
import app.tvlink.protocol.ModuleAvailability
import app.tvlink.protocol.SessionEndpoints
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

enum class LanePhase { IDLE, CONNECTING, CONNECTED, RETRYING, UNAVAILABLE }

enum class LaneFailure { FIRST_CONNECT_FAILED, RETRIES_EXHAUSTED }

enum class RetryOutcome { STARTED, BUSY, STALE, ALREADY_CONNECTED }

/**
 * Owns device selection and the parallel IDC / IB lanes.
 *
 * Selection ids monotonically increase so stale retries and async handshake outcomes from
 * a replaced selection are ignored. A first-connection failure waits for manual retry; an
 * established session that drops retries after 5 s then 15 s (at most twice).
 */
@Suppress("LargeClass")
class DeviceSelection(
    private val ports: ConnectionPorts,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val retryScope: CoroutineScope = CoroutineScope(SupervisorJob()),
) {
    data class Target(
        val ip: String,
        val name: String = "",
        val model: String = "",
        val uuid: String = "",
        val mac: String = "",
        val projectionPort: Int = 0,
    )

    data class State(
        val selectionId: Long = 0,
        val target: Target? = null,
        val phase: LanePhase = LanePhase.IDLE,
        val failure: LaneFailure? = null,
        val ibPhase: LanePhase = LanePhase.IDLE,
        val ibFailure: LaneFailure? = null,
        val ibVersionCode: Int? = null,
        val ibVersionText: String? = null,
        val ibSessionId: Long = 0,
        val idcSessionId: Long = 0,
        val rcsVersion: Int? = null,
        val deviceName: String = "",
        val deviceModel: String = "",
        val deviceUuid: String = "",
        val retryAtMillis: Long? = null,
        val ibRetryAtMillis: Long? = null,
    )

    data class LaneContext(
        val idcReady: Boolean = false,
        val ibReady: Boolean = false,
        val ibVersionCode: Int? = null,
        val ibSessionId: Long = 0,
        val idcSessionId: Long = 0,
    )

    private enum class AttemptKind { FIRST_CONNECTION, RESTART_RECOVERY, FIRST_RETRY, SECOND_RETRY }

    private data class Attempt(
        val selectionId: Long,
        val control: ControlAccess,
        val onChange: (State) -> Unit,
        val kind: AttemptKind,
    )

    private sealed class Session(
        val attempt: Attempt,
    ) {
        @Volatile
        var isRetiring = false

        class Idc(
            attempt: Attempt,
            val sessionId: Long,
        ) : Session(attempt) {
            lateinit var transport: IdcTransport
            val modules = mutableMapOf<Int, ModuleInstance>()

            @Volatile
            var endpoints: SessionEndpoints? = null

            @Volatile
            var routeProjectionPort: Int = 0
        }

        class Ib(
            attempt: Attempt,
            val sessionId: Long,
        ) : Session(attempt) {
            lateinit var transport: IbTransport
        }

        fun isOpen(): Boolean =
            when (this) {
                is Idc -> transport.isOpen
                is Ib -> transport.isOpen
            }

        fun closeTransport() {
            when (this) {
                is Idc -> transport.close()
                is Ib -> transport.close()
            }
        }
    }

    private class ScheduledRetry(
        val attempt: Attempt,
    ) {
        lateinit var job: Job
    }

    private class Lane(
        val channel: Channel,
    ) {
        var current: Session? = null
        var retry: ScheduledRetry? = null
    }

    private class ModuleInstance(
        val ref: IdcModuleRef,
    ) {
        @Volatile
        var isRevoked: Boolean = false

        val synState = IdcTransport.ModuleSynState()
    }

    private data class ObserverEntry(
        val filter: IdcInboundFilter,
        val observer: IdcInboundObserver,
    )

    private sealed interface InboundBuild {
        data object Discard : InboundBuild

        data object Fault : InboundBuild

        data class Events(
            val events: List<IdcInboundEvent>,
        ) : InboundBuild
    }

    private val lock = Any()
    private val idc = Lane(Channel.IDC)
    private val ib = Lane(Channel.IB)
    private val idcObservers = mutableListOf<ObserverEntry>()
    private val activeIbWriters = mutableSetOf<IbWriterHandle>()
    private var selectionCounter = 0L
    private var ibSessionCounter = 0L
    private var idcSessionCounter = 0L
    private var moduleInstanceCounter = 0L
    private var isClosed = false

    @Volatile
    var state: State = State()
        private set

    fun currentSelectionId(): Long = synchronized(lock) { selectionCounter }

    fun hasSelection(): Boolean = synchronized(lock) { !isClosed && state.target != null }

    fun select(
        target: Target,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): State =
        synchronized(lock) {
            check(!isClosed) { "DeviceSelection is closed" }
            revokeLocked(idc)
            revokeLocked(ib)
            val attempt = Attempt(++selectionCounter, control, onChange, AttemptKind.FIRST_CONNECTION)
            state =
                State(
                    selectionId = attempt.selectionId,
                    target = target,
                    phase = LanePhase.CONNECTING,
                    ibPhase = LanePhase.CONNECTING,
                )
            startAttemptLocked(idc, attempt)
            startAttemptLocked(ib, attempt)
            state
        }

    fun retry(
        selectionId: Long,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): Pair<RetryOutcome, State?> = retry(idc, selectionId, control, onChange)

    fun retryIb(
        selectionId: Long,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): Pair<RetryOutcome, State?> = retry(ib, selectionId, control, onChange)

    private fun retry(
        lane: Lane,
        selectionId: Long,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): Pair<RetryOutcome, State?> =
        synchronized(lock) {
            if (isClosed || selectionCounter != selectionId || state.target == null) {
                return@synchronized RetryOutcome.STALE to null
            }
            val scheduled = lane.retry
            val failure = if (lane === idc) state.failure else state.ibFailure
            val freshKind =
                if (failure == LaneFailure.RETRIES_EXHAUSTED) {
                    AttemptKind.RESTART_RECOVERY
                } else {
                    AttemptKind.FIRST_CONNECTION
                }
            val kind =
                when (phaseOf(lane)) {
                    LanePhase.IDLE -> return@synchronized RetryOutcome.STALE to null
                    LanePhase.CONNECTING -> return@synchronized RetryOutcome.BUSY to state
                    LanePhase.CONNECTED -> return@synchronized RetryOutcome.ALREADY_CONNECTED to state
                    LanePhase.RETRYING -> scheduled?.attempt?.kind ?: return@synchronized RetryOutcome.BUSY to state
                    LanePhase.UNAVAILABLE -> freshKind
                }
            lane.retry = null
            scheduled?.job?.cancel()
            startAttemptLocked(lane, Attempt(selectionId, control, onChange, kind))
            RetryOutcome.STARTED to state
        }

    fun laneContext(selectionId: Long): LaneContext =
        synchronized(lock) {
            if (isClosed || selectionCounter != selectionId || state.target == null) {
                LaneContext()
            } else {
                LaneContext(
                    idcReady = state.phase == LanePhase.CONNECTED && idc.current?.isOpen() == true,
                    ibReady = state.ibPhase == LanePhase.CONNECTED && ib.current?.isOpen() == true,
                    ibVersionCode = state.ibVersionCode,
                    ibSessionId = (ib.current as? Session.Ib)?.sessionId ?: 0L,
                    idcSessionId = (idc.current as? Session.Idc)?.sessionId ?: 0L,
                )
            }
        }

    fun effectiveRoute(): EffectiveRoute? =
        synchronized(lock) {
            if (isClosed || state.target == null || state.phase != LanePhase.CONNECTED) {
                return@synchronized null
            }
            val session = idc.current as? Session.Idc ?: return@synchronized null
            if (session.isRetiring || session.attempt.selectionId != selectionCounter || !session.transport.isOpen) {
                return@synchronized null
            }
            val endpoints = session.endpoints ?: return@synchronized null
            EffectiveRoute(
                selectionId = selectionCounter,
                idcSessionId = session.sessionId,
                targetIp = checkNotNull(state.target).ip,
                localHost = endpoints.localHost,
                remoteHost = endpoints.remoteHost,
                isIpv6 = endpoints.isIpv6,
                projectionPort = session.routeProjectionPort,
                localBindHost = endpoints.localBindHost,
                remoteDialHost = endpoints.remoteDialHost,
            )
        }

    fun writeIb(
        selectionId: Long,
        ibSessionId: Long,
        commands: List<IbCommand>,
    ): IbWriteAdmission =
        synchronized(lock) {
            if (!isCurrentSelectionLocked(selectionId)) return@synchronized IbWriteAdmission.Unavailable
            val session =
                (ib.current as? Session.Ib)?.takeIf {
                    state.ibPhase == LanePhase.CONNECTED && it.sessionId == ibSessionId
                } ?: return@synchronized IbWriteAdmission.Unavailable
            val transport = session.transport.takeIf { it.isOpen } ?: return@synchronized IbWriteAdmission.Unavailable
            if (activeIbWriters.size >= MAX_IB_WRITERS) {
                return@synchronized IbWriteAdmission.Busy
            }
            val revoked = AtomicBoolean()
            val deferred =
                transport.writeBatch(commands) {
                    !revoked.get() && !session.isRetiring && transport.isOpen
                }
            lateinit var handle: IbWriterHandle
            handle =
                DeviceIbWriterHandle(deferred, revoked, session.sessionId) {
                    synchronized(lock) { activeIbWriters.remove(handle) }
                }
            activeIbWriters += handle
            IbWriteAdmission.Accepted(handle)
        }

    fun writeIdcKey(
        selectionId: Long,
        keyCode: Int,
    ): IdcFrameAdmission =
        synchronized(lock) {
            if (!isCurrentSelectionLocked(selectionId)) return@synchronized IdcFrameAdmission.Unavailable
            val session =
                (idc.current as? Session.Idc)?.takeIf { state.phase == LanePhase.CONNECTED }
                    ?: return@synchronized IdcFrameAdmission.Unavailable
            val transport = session.transport.takeIf { it.isOpen } ?: return@synchronized IdcFrameAdmission.Unavailable
            val revoked = AtomicBoolean()
            val body = IdcCodec.encodeOpCmdKeyBody(keyCode)
            val deferred =
                transport.enqueue(IdcConst.ID_OPCMD_KEY, body) {
                    !revoked.get() && !session.isRetiring && transport.isOpen
                }
            IdcFrameAdmission.Accepted(DeviceIdcFrameWriterHandle(deferred, revoked, selectionId, session.sessionId))
        }

    fun writeIdcFrame(
        selectionId: Long,
        idcSessionId: Long,
        packetId: Int,
        body: ByteArray,
    ): IdcFrameAdmission =
        synchronized(lock) {
            if (IdcCodec.isVConnPacket(packetId)) return@synchronized IdcFrameAdmission.Unavailable
            val (session, transport) =
                writableIdcSessionLocked(selectionId, idcSessionId)
                    ?: return@synchronized IdcFrameAdmission.Unavailable
            val revoked = AtomicBoolean()
            val deferred =
                transport.enqueue(packetId, body) {
                    !revoked.get() && !session.isRetiring && transport.isOpen
                }
            IdcFrameAdmission.Accepted(DeviceIdcFrameWriterHandle(deferred, revoked, selectionId, session.sessionId))
        }

    fun writeIdcModule(
        module: IdcModuleRef,
        payload: ByteArray,
    ): IdcFrameAdmission =
        synchronized(lock) {
            val (session, transport) =
                writableIdcSessionLocked(module.selectionId, module.idcSessionId)
                    ?: return@synchronized IdcFrameAdmission.Unavailable
            val instance =
                session.modules[module.moduleId]?.takeIf { it.ref == module && !it.isRevoked }
                    ?: return@synchronized IdcFrameAdmission.Unavailable
            if (payload.size > IdcConst.MAX_VCONN_PAYLOAD_BYTES) {
                val rejected =
                    CompletableDeferred<IdcTransport.WriteResult>(
                        IdcTransport.WriteResult.NotWritten("PayloadTooLarge"),
                    )
                return@synchronized IdcFrameAdmission.Accepted(
                    DeviceIdcFrameWriterHandle(rejected, AtomicBoolean(true), module.selectionId, session.sessionId),
                )
            }
            val revoked = AtomicBoolean()
            val deferred =
                transport.enqueueModuleData(
                    moduleId = module.moduleId,
                    payload = payload,
                    permission = {
                        !revoked.get() && !session.isRetiring && !instance.isRevoked && transport.isOpen
                    },
                    synState = instance.synState,
                )
            IdcFrameAdmission.Accepted(
                DeviceIdcFrameWriterHandle(deferred, revoked, module.selectionId, session.sessionId),
            )
        }

    fun observeIdcInbound(observer: IdcInboundObserver): AutoCloseable =
        observeIdcInboundFiltered(IdcInboundFilter(), observer)

    fun observeIdcInboundFiltered(
        filter: IdcInboundFilter,
        observer: IdcInboundObserver,
    ): AutoCloseable {
        val entry = ObserverEntry(filter, observer)
        synchronized(lock) {
            if (isClosed) return AutoCloseable {}
            idcObservers += entry
        }
        return AutoCloseable { synchronized(lock) { idcObservers.remove(entry) } }
    }

    fun disconnect(): State = synchronized(lock) { clearSelectionLocked() }

    fun close() {
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            idcObservers.clear()
            clearSelectionLocked()
        }
    }

    private fun isCurrentSelectionLocked(selectionId: Long): Boolean =
        !isClosed && selectionCounter == selectionId && state.target != null

    private fun writableIdcSessionLocked(
        selectionId: Long,
        idcSessionId: Long,
    ): Pair<Session.Idc, IdcTransport>? {
        val session = (idc.current as? Session.Idc)?.takeIf { it.sessionId == idcSessionId }
        val transport = session?.transport?.takeIf { it.isOpen && state.phase == LanePhase.CONNECTED }
        return if (isCurrentSelectionLocked(selectionId) && session != null && transport != null) {
            session to transport
        } else {
            null
        }
    }

    private fun clearSelectionLocked(): State {
        revokeLocked(idc)
        revokeLocked(ib)
        state = State(selectionId = ++selectionCounter)
        return state
    }

    private fun revokeLocked(lane: Lane) {
        lane.retry?.job?.cancel()
        lane.retry = null
        lane.current?.let { retireLocked(lane, it) }
    }

    private fun startAttemptLocked(
        lane: Lane,
        attempt: Attempt,
    ) {
        val phase = if (attempt.kind == AttemptKind.FIRST_CONNECTION) LanePhase.CONNECTING else LanePhase.RETRYING
        updateLaneLocked(lane, phase)
        if (lane === ib) state = state.copy(ibVersionCode = null, ibVersionText = null)

        val newSessionId =
            when (lane.channel) {
                Channel.IB -> ++ibSessionCounter
                Channel.IDC -> ++idcSessionCounter
            }
        val session = createSession(lane, attempt, checkNotNull(state.target), newSessionId)
        state =
            when (lane.channel) {
                Channel.IB -> state.copy(ibSessionId = newSessionId)
                Channel.IDC -> state.copy(idcSessionId = newSessionId)
            }
        lane.current = session
        Thread({ runHandshake(lane, session) }, "link-${lane.channel.name.lowercase()}").apply {
            isDaemon = true
            start()
        }
    }

    private fun createSession(
        lane: Lane,
        attempt: Attempt,
        target: Target,
        sessionId: Long,
    ): Session =
        when (lane.channel) {
            Channel.IDC -> {
                val port = ports.idcPortFor(target.ip) ?: ports.idc
                Session.Idc(attempt, sessionId).also { session ->
                    session.transport =
                        IdcTransport(
                            target.ip,
                            port,
                            onFrame = { frame -> onInboundFrame(session, frame) },
                            onStopped = { sessionStopped(lane, session) },
                            monotonicMillis = clock::nowMillis,
                        )
                }
            }

            Channel.IB -> {
                val port = ports.ibPortFor(target.ip) ?: ports.ib
                Session.Ib(attempt, sessionId).also { session ->
                    session.transport =
                        IbTransport(
                            target.ip,
                            port,
                            onStopped = { sessionStopped(lane, session) },
                            monotonicMillis = clock::nowMillis,
                        )
                }
            }
        }

    private fun runHandshake(
        lane: Lane,
        session: Session,
    ) {
        val canConnect = { !session.isRetiring }
        val connected: ((State) -> State)? =
            when (session) {
                is Session.Idc -> {
                    val info =
                        session.transport.connectAndLogin(
                            HANDSHAKE_TIMEOUT_MS,
                            IdcLoginType.NORMAL,
                            startReader = false,
                            permission = canConnect,
                        )
                    val endpoints = if (info == null) null else session.transport.sessionEndpoints()
                    if (info == null) {
                        null
                    } else {
                        { current ->
                            val target = checkNotNull(current.target)
                            session.endpoints = endpoints
                            session.routeProjectionPort = info.projectionPort ?: target.projectionPort
                            current.copy(
                                target =
                                    target.copy(
                                        name = info.name.ifBlank { target.name },
                                        model = info.model.ifBlank { target.model },
                                        uuid = info.uuid.ifBlank { target.uuid },
                                        projectionPort = info.projectionPort ?: target.projectionPort,
                                    ),
                                deviceName = info.name,
                                deviceModel = info.model,
                                deviceUuid = info.uuid,
                                rcsVersion = info.rcsVersion,
                            )
                        }
                    }
                }

                is Session.Ib -> {
                    val info = session.transport.connect(IB_HANDSHAKE_TIMEOUT_MS, permission = canConnect)
                    if (info == null) {
                        null
                    } else {
                        { current -> current.copy(ibVersionCode = info.versionCode, ibVersionText = info.versionText) }
                    }
                }
            }
        settleSession(lane, session, connected)
    }

    private fun sessionStopped(
        lane: Lane,
        session: Session,
    ) {
        if (!session.isRetiring) settleSession(lane, session, connected = null)
    }

    private fun settleSession(
        lane: Lane,
        session: Session,
        connected: ((State) -> State)?,
    ) {
        val observedAt = clock.nowMillis()
        val attempt = session.attempt
        val timer =
            attempt.control.turn {
                val (settled, nextTimer) =
                    synchronized(lock) {
                        val isCurrent = lane.current === session && attempt.selectionId == selectionCounter
                        if (isClosed || !isCurrent) return@turn null
                        val retry =
                            if (connected != null && session.isOpen()) {
                                state = connected(state)
                                updateLaneLocked(lane, LanePhase.CONNECTED)
                                null
                            } else {
                                loseSessionLocked(lane, session, observedAt)
                            }
                        state to retry
                    }
                attempt.onChange(settled)
                if (connected != null && session is Session.Idc) {
                    deliverSessionAcceptedAndStartReader(session)
                }
                nextTimer
            }
        timer?.start()
    }

    private fun deliverSessionAcceptedAndStartReader(session: Session.Idc) {
        val entries =
            synchronized(lock) {
                if (isClosed || idc.current !== session || session.isRetiring) return
                idcObservers.toList()
            }
        val accepted = IdcInboundEvent.SessionAccepted(session.attempt.selectionId, session.sessionId)
        for (entry in entries) {
            entry.observer.onEvent(accepted)
        }
        val shouldStart =
            synchronized(lock) { !isClosed && idc.current === session && !session.isRetiring }
        if (shouldStart) {
            session.transport.startReader()
        }
    }

    private fun loseSessionLocked(
        lane: Lane,
        session: Session,
        observedAt: Long,
    ): Job? {
        val wasConnected = phaseOf(lane) == LanePhase.CONNECTED
        val attempt = session.attempt
        retireLocked(lane, session)
        val next =
            if (wasConnected) {
                AttemptKind.FIRST_RETRY
            } else {
                when (attempt.kind) {
                    AttemptKind.RESTART_RECOVERY -> AttemptKind.FIRST_RETRY
                    AttemptKind.FIRST_RETRY -> AttemptKind.SECOND_RETRY
                    AttemptKind.FIRST_CONNECTION, AttemptKind.SECOND_RETRY -> null
                }
            }
        if (next != null) return scheduleRetryLocked(lane, attempt.copy(kind = next), observedAt)
        val failure =
            if (attempt.kind == AttemptKind.FIRST_CONNECTION) {
                LaneFailure.FIRST_CONNECT_FAILED
            } else {
                LaneFailure.RETRIES_EXHAUSTED
            }
        updateLaneLocked(lane, LanePhase.UNAVAILABLE, failure = failure)
        return null
    }

    private fun scheduleRetryLocked(
        lane: Lane,
        attempt: Attempt,
        observedAt: Long,
    ): Job {
        val interval = if (attempt.kind == AttemptKind.FIRST_RETRY) FIRST_RETRY_DELAY_MS else SECOND_RETRY_DELAY_MS
        val retryAt = observedAt + interval
        val retry = ScheduledRetry(attempt)
        lane.retry = retry
        updateLaneLocked(lane, LanePhase.RETRYING, retryAt = retryAt)
        retry.job =
            retryScope.launch(start = CoroutineStart.LAZY) {
                var remaining = retryAt - clock.nowMillis()
                while (remaining > 0) {
                    clock.sleep(remaining)
                    remaining = retryAt - clock.nowMillis()
                }
                attempt.control.turn {
                    val connecting =
                        synchronized(lock) {
                            val isCurrent = lane.retry === retry && selectionCounter == attempt.selectionId
                            if (isClosed || !isCurrent) return@turn
                            lane.retry = null
                            startAttemptLocked(lane, retry.attempt)
                            state
                        }
                    attempt.onChange(connecting)
                }
            }
        return retry.job
    }

    private fun retireLocked(
        lane: Lane,
        session: Session,
    ) {
        session.isRetiring = true
        lane.current = null
        if (session is Session.Idc) {
            session.modules.values.forEach { it.isRevoked = true }
            session.modules.clear()
        }
        if (lane === ib) {
            activeIbWriters.forEach { it.revoke() }
            activeIbWriters.clear()
        }
        session.closeTransport()
    }

    private fun phaseOf(lane: Lane): LanePhase = if (lane === idc) state.phase else state.ibPhase

    private fun updateLaneLocked(
        lane: Lane,
        phase: LanePhase,
        failure: LaneFailure? = null,
        retryAt: Long? = null,
    ) {
        state =
            when (lane.channel) {
                Channel.IDC -> {
                    state.copy(
                        phase = phase,
                        failure = failure,
                        retryAtMillis = retryAt,
                        rcsVersion = if (phase == LanePhase.CONNECTED) state.rcsVersion else null,
                    )
                }

                Channel.IB -> {
                    state.copy(ibPhase = phase, ibFailure = failure, ibRetryAtMillis = retryAt)
                }
            }
    }

    private fun onInboundFrame(
        session: Session.Idc,
        frame: IdcCodec.Frame,
    ) {
        session.attempt.control.turn {
            val build =
                synchronized(lock) {
                    if (isClosed || session.isRetiring || idc.current !== session) {
                        InboundBuild.Discard
                    } else {
                        buildInboundLocked(session, frame)
                    }
                }
            when (build) {
                InboundBuild.Discard -> {
                    Unit
                }

                InboundBuild.Fault -> {
                    session.transport.close()
                }

                is InboundBuild.Events -> {
                    val entries = synchronized(lock) { idcObservers.toList() }
                    for (event in build.events) {
                        for (entry in entries) {
                            if (entry.filter.matches(event)) {
                                entry.observer.onEvent(event)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun buildInboundLocked(
        session: Session.Idc,
        frame: IdcCodec.Frame,
    ): InboundBuild =
        when (frame.packetId) {
            IdcConst.ID_MODULE_AVAILABILITY -> {
                val availability =
                    runCatching { IdcCodec.decodeModuleAvailability(frame.body) }.getOrNull()
                        ?: return InboundBuild.Discard
                if (availability.online) {
                    moduleOnlineLocked(session, availability)
                } else {
                    moduleOfflineLocked(session, availability.moduleId)
                }
            }

            IdcConst.ID_VCONN_FIN -> {
                val moduleId =
                    runCatching { IdcCodec.decodeVConnModuleIdBody(frame.body) }.getOrNull()
                        ?: return InboundBuild.Discard
                moduleOfflineLocked(session, moduleId)
            }

            IdcConst.ID_VCONN_DATA -> {
                val data =
                    runCatching { IdcCodec.decodeVConnDataBody(frame.body) }.getOrNull()
                        ?: return InboundBuild.Discard
                val instance =
                    session.modules[data.moduleId]?.takeIf { !it.isRevoked }
                        ?: return InboundBuild.Discard
                InboundBuild.Events(listOf(IdcInboundEvent.ModulePayload(instance.ref, data.payload)))
            }

            IdcConst.ID_VCONN_SYN -> {
                InboundBuild.Discard
            }

            else -> {
                InboundBuild.Events(
                    listOf(
                        IdcInboundEvent.Command(
                            selectionId = session.attempt.selectionId,
                            idcSessionId = session.sessionId,
                            packetId = frame.packetId,
                            body = frame.body.copyOf(),
                        ),
                    ),
                )
            }
        }

    private fun moduleOnlineLocked(
        session: Session.Idc,
        availability: ModuleAvailability,
    ): InboundBuild {
        val moduleKey = ModuleKey(availability.name, availability.category)
        val existing = session.modules[availability.moduleId]
        if (existing == null && session.modules.size >= MAX_MODULES_PER_SESSION) {
            return InboundBuild.Fault
        }
        if (existing != null && !existing.isRevoked && existing.ref.key == moduleKey) {
            return InboundBuild.Discard
        }
        val events = mutableListOf<IdcInboundEvent>()
        if (existing != null) {
            existing.isRevoked = true
            events += IdcInboundEvent.ModuleOffline(existing.ref)
        }
        val instance =
            ModuleInstance(
                IdcModuleRef(
                    selectionId = session.attempt.selectionId,
                    idcSessionId = session.sessionId,
                    moduleId = availability.moduleId,
                    instanceId = ++moduleInstanceCounter,
                    key = moduleKey,
                ),
            )
        session.modules[availability.moduleId] = instance
        events += IdcInboundEvent.ModuleOnline(instance.ref)
        return InboundBuild.Events(events)
    }

    private fun moduleOfflineLocked(
        session: Session.Idc,
        moduleId: Int,
    ): InboundBuild {
        val instance = session.modules.remove(moduleId) ?: return InboundBuild.Discard
        instance.isRevoked = true
        return InboundBuild.Events(listOf(IdcInboundEvent.ModuleOffline(instance.ref)))
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 3000
        const val IB_HANDSHAKE_TIMEOUT_MS = 6000
        const val FIRST_RETRY_DELAY_MS = 5_000L
        const val SECOND_RETRY_DELAY_MS = 15_000L
        const val MAX_IB_WRITERS = 8
        const val MAX_MODULES_PER_SESSION = 64
    }
}
