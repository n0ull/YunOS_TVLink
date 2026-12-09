package app.tvlink.link

import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcLoginType
import app.tvlink.protocol.IdcTransport
import app.tvlink.protocol.ModuleAvailability
import app.tvlink.protocol.SessionEndpoints
import java.util.concurrent.TimeUnit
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
 * The IDC and IB lanes behind device selection: one target lease, one accepted session per
 * lane at a time. The two lanes connect independently in parallel; either one reaching
 * CONNECTED is enough for the caller to enter the main screen.
 *
 * The selection id only ever increases and is the target lease: acquiring a new selection and
 * revoking the old one happen under the same lock, and every asynchronous result re-checks
 * the id inside the control turn that would publish it, so a disconnect or reselection that
 * wins the turn race cannot be overwritten by a stale CONNECTED. At most two transports are
 * retained per lane. A closing transport keeps its slot until both the handshake and the
 * protocol threads exit. Each lane keeps at most one intent waiting for a slot.
 *
 * A first connection failure waits for a manual retry. An established session that drops
 * gets two recovery attempts with the same schedule on either lane.
 */
@Suppress("LargeClass") // 双通道选台、连接槽、模块实例与入站分发同属 DeviceLink 的这一所有者。
class DeviceSelection internal constructor(
    private val ports: ConnectionPorts,
    private val clock: MonotonicClock,
    private val retryScope: CoroutineScope,
    private val workerThread: (name: String, task: Runnable) -> Thread,
) {
    constructor(
        ports: ConnectionPorts,
        clock: MonotonicClock = SystemMonotonicClock,
        retryScope: CoroutineScope = CoroutineScope(SupervisorJob()),
    ) : this(ports, clock, retryScope, { name, task -> Thread(task, name).apply { isDaemon = true } })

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
        /** IDC lane phase; the IB lane is published separately as [ibPhase]. */
        val phase: LanePhase = LanePhase.IDLE,
        val failure: LaneFailure? = null,
        val ibPhase: LanePhase = LanePhase.IDLE,
        val ibFailure: LaneFailure? = null,
        val ibVersionCode: Int? = null,
        val ibVersionText: String? = null,
        /** Identity of the current IB session attempt; increases on every new IB session. */
        val ibSessionId: Long = 0,
        /** Identity of the current IDC session attempt; increases on every new IDC session. */
        val idcSessionId: Long = 0,
        /**
         * IDC login version of the current session (the first login int), or null when the
         * TV reported none. Only the accepted handshake sets it; discovery hints never do.
         */
        val rcsVersion: Int? = null,
        val deviceName: String = "",
        val deviceModel: String = "",
        val deviceUuid: String = "",
        val retryAtMillis: Long? = null,
        val ibRetryAtMillis: Long? = null,
    )

    /** What key routing needs to know about both lanes for one selection. */
    data class LaneContext(
        val idcReady: Boolean = false,
        val ibReady: Boolean = false,
        val ibVersionCode: Int? = null,
        /** Identity of the IB session currently admitted for writes; 0 when there is none. */
        val ibSessionId: Long = 0,
        /** Identity of the IDC session currently admitted for writes; 0 when there is none. */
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
        lateinit var handshake: Thread

        @Volatile
        var isRetiring = false

        class Idc(
            attempt: Attempt,
            val sessionId: Long,
        ) : Session(attempt) {
            lateinit var transport: IdcTransport
            val modules = mutableMapOf<Int, ModuleInstance>()

            /**
             * Set in the acceptance turn once the accepted state has been published
             * to the application. Inbound events built before this point only update
             * the module directory; they are replayed as the initial directory
             * instead of being delivered ahead of the session they belong to.
             */
            @Volatile
            var isAcceptedPublished: Boolean = false

            /** Actual socket endpoints of this session, captured when its login was accepted. */
            @Volatile
            var endpoints: SessionEndpoints? = null

            /** Cast port reported by this session's login (ddh fallback: the target's). */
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
    }

    private class ScheduledRetry(
        val attempt: Attempt,
    ) {
        lateinit var job: Job
    }

    private class Lane(
        val channel: Channel,
    ) {
        val slots = mutableSetOf<Session>()
        var current: Session? = null
        var pending: Attempt? = null
        var retry: ScheduledRetry? = null
    }

    private class Closing(
        val deadlineMillis: Long,
        val deadlineNanos: Long,
    ) {
        var report: CloseReport? = null
    }

    /**
     * One live module instance on an IDC session. Its [synState] is consulted and flipped by
     * Protocol's single writer thread at execution time, never claimed at enqueue time, so a
     * write revoked before it runs cannot consume the SYN and a write already sending it
     * cannot cause a duplicate.
     */
    private class ModuleInstance(
        val ref: IdcModuleRef,
    ) {
        @Volatile
        var isRevoked: Boolean = false

        val synState = IdcTransport.ModuleSynState()
    }

    private sealed interface InboundBuild {
        data object Discard : InboundBuild

        data object Fault : InboundBuild

        data class Events(
            val events: List<IdcInboundEvent>,
        ) : InboundBuild
    }

    private class ObserverEntry(
        val filter: IdcInboundFilter,
        val observer: IdcInboundObserver,
    ) {
        /** Session whose accepted directory this entry already claimed; guarded by [lock]. */
        var acceptanceClaimedSessionId: Long = 0L
    }

    private data class AcceptedSnapshot(
        val selectionId: Long,
        val idcSessionId: Long,
        val moduleRefs: List<IdcModuleRef>,
    )

    private val lock = Any()
    private var ibSessionCounter = 0L
    private var idcSessionCounter = 0L
    private var moduleInstanceCounter = 0L
    private val idcObservers = mutableListOf<ObserverEntry>()

    /** The most recent control this owner was handed; late subscriptions replay through it. */
    private var lastControl: ControlAccess? = null
    private val idcHandshakeLock = Any()
    private val inboundQuota = InboundQuota()
    private val idc = Lane(Channel.IDC)
    private val ib = Lane(Channel.IB)
    private var selectionCounter = 0L
    private val activeIbWriters = mutableSetOf<IbWriterHandle>()
    private var closing: Closing? = null
    private val isClosed: Boolean get() = closing != null

    @Volatile
    var state: State = State()
        private set

    fun currentSelectionId(): Long = synchronized(lock) { selectionCounter }

    /** True while a target is selected (connecting, connected or retrying); false once cleared. */
    fun hasSelection(): Boolean =
        synchronized(lock) {
            !isClosed && state.target != null
        }

    /** The target lease check: true only while [selectionId] is the live, unrevoked selection. */
    internal fun permits(selectionId: Long): Boolean =
        synchronized(lock) {
            !isClosed && selectionCounter == selectionId && state.target != null
        }

    /**
     * Starts the IDC handshake off the calling thread. The returned CONNECTING state is
     * applied by the caller, who is already inside its control turn; the async outcome
     * is delivered through [onChange] when the handshake settles.
     */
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
            val freshAttempt =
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
                    LanePhase.UNAVAILABLE -> freshAttempt
                }
            lane.retry = null
            scheduled?.job?.cancel()
            startAttemptLocked(lane, Attempt(selectionId, control, onChange, kind))
            RetryOutcome.STARTED to state
        }

    /** Lane readiness for key routing; a stale or revoked selection reads as fully unavailable. */
    fun laneContext(selectionId: Long): LaneContext =
        synchronized(lock) {
            val isCurrentSelection = !isClosed && selectionCounter == selectionId && state.target != null
            if (!isCurrentSelection) {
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

    /**
     * The effective route of the currently accepted IDC session, or null when there is none:
     * no selection, IDC not connected, the session replaced or retiring, or DeviceLink
     * closed. Reselection, disconnect and Wi-Fi invalidation all replace or clear the
     * current session, so a route handed out here can never outlive its session.
     */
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

    /**
     * Admits one IB batch on the exact IB session the caller observed. Both identities are
     * checked explicitly: a batch addressed to a replaced session under the same selection
     * is refused here instead of silently landing on the new session. The batch permission
     * is evaluated at write time from volatile session state, so a revocation landing while
     * the batch waits in the transport queue still keeps it off the wire.
     */
    fun writeIb(
        selectionId: Long,
        ibSessionId: Long,
        commands: List<IbCommand>,
    ): IbWriteAdmission =
        synchronized(lock) {
            val session =
                (ib.current as? Session.Ib)?.takeIf {
                    state.ibPhase == LanePhase.CONNECTED && it.sessionId == ibSessionId
                }
            val transport = session?.transport?.takeIf { it.isOpen }
            val isSelectionCurrent = !isClosed && selectionCounter == selectionId && state.target != null
            if (!isSelectionCurrent || session == null || transport == null) {
                return@synchronized IbWriteAdmission.Unavailable
            }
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
                IbWriterHandle(deferred, revoked, session.sessionId) {
                    synchronized(lock) { activeIbWriters.remove(handle) }
                }
            activeIbWriters += handle
            IbWriteAdmission.Accepted(handle)
        }

    /** Admits one IDC key click on the current IDC session; permission is checked at write time. */
    fun writeIdcKey(
        selectionId: Long,
        keyCode: Int,
    ): IdcWriteAdmission =
        synchronized(lock) {
            val session = (idc.current as? Session.Idc)?.takeIf { state.phase == LanePhase.CONNECTED }
            val transport = session?.transport?.takeIf { it.isOpen }
            val isSelectionCurrent = !isClosed && selectionCounter == selectionId && state.target != null
            if (!isSelectionCurrent || session == null || transport == null) {
                return@synchronized IdcWriteAdmission.Unavailable
            }
            val revoked = AtomicBoolean()
            val body = IdcCodec.encodeOpCmdKeyBody(keyCode)
            val deferred =
                transport.enqueue(IdcConst.ID_OPCMD_KEY, body) {
                    !revoked.get() && !session.isRetiring && transport.isOpen
                }
            IdcWriteAdmission.Accepted(IdcWriterHandle(deferred, revoked))
        }

    /** The live IDC session and transport for one write, or null when the caller's lease is stale. */
    private fun writableIdcSessionLocked(
        selectionId: Long,
        idcSessionId: Long,
    ): Pair<Session.Idc, IdcTransport>? {
        val session = (idc.current as? Session.Idc)?.takeIf { it.sessionId == idcSessionId }
        val transport = session?.transport?.takeIf { it.isOpen && state.phase == LanePhase.CONNECTED }
        val isSelectionCurrent = !isClosed && selectionCounter == selectionId && state.target != null
        return if (isSelectionCurrent && session != null && transport != null) session to transport else null
    }

    /**
     * Admits one raw IDC command frame on the current IDC session. The body is encoded by
     * Protocol at the caller; permission is re-evaluated at write time like every other lane.
     * VConn packet ids are refused outright: SYN, DATA and FIN are module-instance traffic
     * and must enter through [writeIdcModule], which owns the SYN edge.
     */
    fun writeIdcFrame(
        selectionId: Long,
        idcSessionId: Long,
        packetId: Int,
        body: ByteArray,
    ): IdcFrameAdmission =
        synchronized(lock) {
            if (transportIsVConnPacket(packetId)) {
                return@synchronized IdcFrameAdmission.Unavailable
            }
            val (session, transport) =
                writableIdcSessionLocked(selectionId, idcSessionId)
                    ?: return@synchronized IdcFrameAdmission.Unavailable
            val revoked = AtomicBoolean()
            val deferred =
                transport.enqueue(packetId, body) {
                    !revoked.get() && !session.isRetiring && transport.isOpen
                }
            IdcFrameAdmission.Accepted(
                DeviceIdcFrameWriterHandle(deferred, revoked, selectionId, session.sessionId),
            )
        }

    private fun transportIsVConnPacket(packetId: Int): Boolean =
        packetId == IdcConst.ID_VCONN_SYN || packetId == IdcConst.ID_VCONN_DATA || packetId == IdcConst.ID_VCONN_FIN

    /**
     * Admits one module payload on the exact module instance the caller observed; the
     * selection and session identities come from the ref itself, never from parallel
     * parameters that could disagree with it. The SYN edge is settled inside Protocol's
     * FIFO task at execution time against the instance's syn state: a task revoked before
     * it runs writes zero frames and leaves the SYN for the next queued task, and a task
     * whose SYN already landed never causes a second one. A replaced or offline instance
     * refuses the write.
     */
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
                return@synchronized IdcFrameAdmission.Accepted(
                    oversizedModuleHandle(module.selectionId, session.sessionId),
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

    private fun oversizedModuleHandle(
        selectionId: Long,
        idcSessionId: Long,
    ): IdcFrameWriterHandle {
        val deferred =
            CompletableDeferred<IdcTransport.WriteResult>().apply {
                complete(IdcTransport.WriteResult.NotWritten("PayloadTooLarge"))
            }
        return DeviceIdcFrameWriterHandle(deferred, AtomicBoolean(true), selectionId, idcSessionId)
    }

    /**
     * Subscribes to inbound IDC events (module lifetimes, module payloads and command
     * frames) for the current and future sessions. Events are delivered synchronously
     * inside the control turn while the frame holds one global inbound quota slot.
     * A module broadcast that arrives before its session is accepted is not lost:
     * it lands in the session directory and is replayed right after the accepted
     * state is published, in the same turn.
     */
    fun observeIdcInbound(observer: IdcInboundObserver): AutoCloseable =
        observeIdcInboundFiltered(IdcInboundFilter(), observer)

    /**
     * Subscribes to the inbound events matching [filter]. Registration and the
     * initial directory replay happen inside one control turn, in this order:
     * the accepted session (when one is already live), then every module of the
     * filter that is already online on it. Live events follow after the replay,
     * so a late subscriber cannot miss a module that was broadcast only once,
     * before it subscribed. When no session has ever been selected there is no
     * turn to replay through yet; the acceptance delivery covers the subscription
     * instead. A caller already inside a turn replays inline in that same turn.
     */
    fun observeIdcInboundFiltered(
        filter: IdcInboundFilter,
        observer: IdcInboundObserver,
    ): AutoCloseable {
        val entry = ObserverEntry(filter, observer)
        // Registration, the close check, the replay snapshot and the replay delivery
        // are one step inside a single control turn. The control to replay through
        // is read under the lock first (an accepted session implies an attempt
        // already stored it); the turn then either runs inline when the caller
        // already holds it (isInTurn) or is opened here. Holding the turn across
        // snapshot and delivery means no live module event can take a turn in
        // between and overtake the accepted directory replay. Registration and
        // the snapshot stay atomic under the same lock the acceptance publisher
        // flips isAcceptedPublished under, and the exactly-once claim in
        // deliverAccepted makes the acceptance path and this replay path meet
        // with neither a duplicate nor a miss, including a subscription made
        // from inside an acceptance callback.
        val control = synchronized(lock) { lastControl }
        val isRegistered =
            when {
                control == null -> registerAndReplay(entry)
                control.isInTurn -> registerAndReplay(entry)
                else -> control.turn { registerAndReplay(entry) }
            }
        if (!isRegistered) return AutoCloseable {}
        return AutoCloseable {
            synchronized(lock) { idcObservers.remove(entry) }
        }
    }

    /**
     * Registers [entry], captures its accepted-directory snapshot and replays it.
     * Must run inside a control turn (inline or freshly opened) whenever a session
     * may be replayed; with no control ever stored no session can exist, the
     * snapshot is always null, and only the registration itself takes effect.
     * Returns false without registering when this owner is already closed.
     */
    private fun registerAndReplay(entry: ObserverEntry): Boolean {
        var snapshot: AcceptedSnapshot? = null
        var isRegistered = false
        synchronized(lock) {
            if (!isClosed) {
                check(idcObservers.size < MAX_IDC_OBSERVERS) { "Too many IDC inbound observers" }
                idcObservers += entry
                isRegistered = true
                snapshot =
                    (idc.current as? Session.Idc)
                        ?.takeIf { it.isAcceptedPublished }
                        ?.let { acceptedSnapshotLocked() }
            }
        }
        snapshot?.let { deliverAccepted(entry, it) }
        return isRegistered
    }

    /** The live accepted IDC session and its online modules, or null outside one. Caller holds [lock]. */
    private fun acceptedSnapshotLocked(): AcceptedSnapshot? {
        if (isClosed || state.phase != LanePhase.CONNECTED) return null
        val session = idc.current as? Session.Idc ?: return null
        if (session.isRetiring || !session.transport.isOpen) return null
        return AcceptedSnapshot(
            selectionId = session.attempt.selectionId,
            idcSessionId = session.sessionId,
            moduleRefs =
                session.modules.values
                    .filter { !it.isRevoked }
                    .map { it.ref },
        )
    }

    /**
     * Delivers one accepted session and its initial directory to one subscriber,
     * in that order. Must run inside the control turn; the frame quota of the
     * events that built the directory has already been returned by their turns.
     */
    private fun deliverAccepted(
        entry: ObserverEntry,
        snapshot: AcceptedSnapshot,
    ) {
        // Exactly-once per entry per session, claimed atomically: whichever path
        // (acceptance publish or late replay) claims first delivers, the other
        // stands down. A snapshot whose session is no longer the live accepted
        // one is stale and dropped; its replacement session delivers afresh.
        val shouldDeliver =
            synchronized(lock) {
                val isCurrent =
                    !isClosed &&
                        entry in idcObservers &&
                        entry.acceptanceClaimedSessionId != snapshot.idcSessionId &&
                        acceptedSnapshotLocked()?.idcSessionId == snapshot.idcSessionId
                if (isCurrent) entry.acceptanceClaimedSessionId = snapshot.idcSessionId
                isCurrent
            }
        if (!shouldDeliver) return
        entry.observer.onEvent(
            IdcInboundEvent.SessionAccepted(snapshot.selectionId, snapshot.idcSessionId),
        )
        for (moduleRef in snapshot.moduleRefs) {
            val online = IdcInboundEvent.ModuleOnline(moduleRef)
            if (entry.filter.matches(online)) {
                entry.observer.onEvent(online)
            }
        }
    }

    /** Revokes the selection in its turn. Socket teardown runs on the retiring slot's worker. */
    fun disconnect(): State = synchronized(lock) { clearSelectionLocked() }

    /** Seals the owner before the app leaves its closing turn. Socket waits use actual elapsed time. */
    fun beginClose(deadlineMillis: Long? = null) {
        synchronized(lock) {
            if (isClosed) return
            val startedAt = clock.nowMillis()
            val deadline = deadlineMillis ?: (startedAt + CLOSE_JOIN_MS)
            val waitMillis = (deadline - startedAt).coerceIn(0, CLOSE_JOIN_MS)
            val request = Closing(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis))
            closing = request
            idcObservers.clear()
            clearSelectionLocked()
            if (unsettledSlotsLocked() == 0) finishCloseLocked(request, CloseReport(closed = true))
        }
    }

    /** Reports the owner's settlement without waiting for socket work in the application turn. */
    fun closeResult(): CloseReport? =
        synchronized(lock) {
            expireCloseLocked(clock.nowMillis(), System.nanoTime())
            closing?.report
        }

    /** Concurrent close callers share the report of which slots actually settled by the deadline. */
    fun close(): CloseReport {
        beginClose()
        return synchronized(lock) {
            val request = checkNotNull(closing)
            while (request.report == null) {
                val nowMillis = clock.nowMillis()
                val nowNanos = System.nanoTime()
                expireCloseLocked(nowMillis, nowNanos)
                if (request.report == null) TimeUnit.NANOSECONDS.timedWait(lock, request.deadlineNanos - nowNanos)
            }
            checkNotNull(request.report)
        }
    }

    private fun expireCloseLocked(
        observedAtMillis: Long,
        observedAtNanos: Long,
    ) {
        val request = closing ?: return
        val appDeadlinePassed = observedAtMillis >= request.deadlineMillis
        val realDeadlinePassed = request.deadlineNanos - observedAtNanos <= 0
        if (appDeadlinePassed || realDeadlinePassed) {
            finishCloseLocked(request, CloseReport(false, "DeviceLink", unsettledSlotsLocked()))
        }
    }

    private fun finishCloseLocked(
        request: Closing,
        report: CloseReport,
    ) {
        if (request.report != null) return
        request.report = report
        (lock as java.lang.Object).notifyAll()
    }

    private fun unsettledSlotsLocked(): Int = idc.slots.size + ib.slots.size

    private fun clearSelectionLocked(): State {
        revokeLocked(idc)
        revokeLocked(ib)
        state = State(selectionId = ++selectionCounter)
        return state
    }

    private fun revokeLocked(lane: Lane) {
        lane.retry?.job?.cancel()
        lane.retry = null
        lane.pending = null
        lane.current?.let { retireLocked(lane, it) }
    }

    private fun startAttemptLocked(
        lane: Lane,
        attempt: Attempt,
    ) {
        val phase = if (attempt.kind == AttemptKind.FIRST_CONNECTION) LanePhase.CONNECTING else LanePhase.RETRYING
        lastControl = attempt.control
        updateLaneLocked(lane, phase)
        if (lane === ib) state = state.copy(ibVersionCode = null, ibVersionText = null)
        if (lane.slots.size >= MAX_RETAINED_TRANSPORTS) {
            lane.pending = attempt
            return
        }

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
        lane.pending = null
        lane.current = session
        lane.slots += session
        session.handshake = workerThread("link-${lane.channel.name.lowercase()}") { runHandshake(lane, session) }
        session.handshake.start()
    }

    private fun createSession(
        lane: Lane,
        attempt: Attempt,
        target: Target,
        sessionId: Long,
    ): Session =
        when (lane.channel) {
            Channel.IDC -> {
                val (host, port) = ports.sessionEndpoint(target.ip, ports.idc)
                Session.Idc(attempt, sessionId).also { session ->
                    session.transport =
                        IdcTransport(
                            host,
                            port,
                            onFrame = { frame -> onInboundFrame(session, frame) },
                            onStopped = { sessionStopped(lane, session) },
                            monotonicMillis = clock::nowMillis,
                        )
                }
            }

            Channel.IB -> {
                val (host, port) = ports.sessionEndpoint(target.ip, ports.ib)
                Session.Ib(attempt, sessionId).also { session ->
                    session.transport =
                        IbTransport(
                            host,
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
                    // The replaced handshake may still be unwinding after its socket was closed.
                    val info =
                        synchronized(idcHandshakeLock) {
                            session.transport.connectAndLogin(
                                HANDSHAKE_TIMEOUT_MS,
                                IdcLoginType.NORMAL,
                                permission = canConnect,
                            )
                        }
                    // Capture the accepted socket's actual endpoints with the login, so the
                    // route published in this same settle turn is the real one.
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
                        // EOF can race a login result. Only the current session may settle the lane.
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
                // The application publishes the accepted selection first, so its
                // domain owners already track this session when the directory
                // lands. The directory delivery still belongs to this same turn,
                // ahead of every live event the reader thread queued behind it.
                attempt.onChange(settled)
                if (connected != null) {
                    publishAcceptedSession(session)
                }
                nextTimer
            }
        // An overdue timer may run immediately, so start it after this turn ends.
        timer?.start()
    }

    /**
     * Marks an IDC session accepted-published and delivers its initial directory
     * to every subscriber, still inside the acceptance turn. Modules broadcast
     * between login and this point are in the directory and arrive here exactly
     * once; live builds after this point deliver normally.
     */
    private fun publishAcceptedSession(session: Session) {
        val idcSession = session as? Session.Idc ?: return
        val prepared =
            synchronized(lock) {
                if (isClosed || idc.current !== idcSession || idcSession.isRetiring) {
                    return
                }
                idcSession.isAcceptedPublished = true
                val snapshot = acceptedSnapshotLocked() ?: return
                snapshot to idcObservers.toList()
            }
        val (snapshot, entries) = prepared
        for (entry in entries) {
            val isStillSubscribed = synchronized(lock) { entry in idcObservers }
            if (isStillSubscribed) {
                deliverAccepted(entry, snapshot)
            }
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
        // This revokes dial and write admission even if the closing worker has yet to run.
        session.isRetiring = true
        lane.current = null
        if (session is Session.Idc) {
            session.modules.values.forEach { instance ->
                instance.isRevoked = true
            }
            session.modules.clear()
        }
        if (lane === ib) {
            activeIbWriters.forEach { it.revoke() }
            activeIbWriters.clear()
        }
        workerThread("link-retire") { settleSlot(lane, session) }.start()
    }

    private fun settleSlot(
        lane: Lane,
        session: Session,
    ) {
        val awaitStopped =
            when (session) {
                is Session.Idc -> {
                    session.transport.close()
                    session.transport::awaitStopped
                }

                is Session.Ib -> {
                    session.transport.close()
                    session.transport::awaitStopped
                }
            }
        // An expired shutdown deadline reports the occupied slot. It never frees the slot early.
        while (session.handshake.isAlive) session.handshake.join(CLOSE_JOIN_MS)
        var stopped = awaitStopped(CLOSE_JOIN_MS)
        while (!stopped) {
            stopped = awaitStopped(CLOSE_JOIN_MS)
        }
        val stoppedAtMillis = clock.nowMillis()
        val stoppedAtNanos = System.nanoTime()
        val hasPendingAttempt =
            synchronized(lock) {
                // Count a late slot at the deadline before releasing its physical resources from the table.
                expireCloseLocked(stoppedAtMillis, stoppedAtNanos)
                lane.slots.remove(session)
                val request = closing
                if (request != null && unsettledSlotsLocked() == 0) {
                    finishCloseLocked(request, CloseReport(closed = true))
                }
                !isClosed && lane.pending != null
            }
        if (!hasPendingAttempt) return
        session.attempt.control.turn {
            val started =
                synchronized(lock) {
                    val waiting = lane.pending
                    if (isClosed || waiting == null || waiting.selectionId != selectionCounter) {
                        null
                    } else {
                        startAttemptLocked(lane, waiting)
                        waiting to state
                    }
                }
            // Publish after releasing the lock (still in the turn): the new session ids
            // must reach the application before any frame of the started session does.
            started?.let { (waiting, startedState) -> waiting.onChange(startedState) }
        }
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
                // A version reported by a dead session must not survive into the next one.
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

    /**
     * Fans one inbound frame out to the registered observers. The frame holds one global
     * quota slot from receipt until the delivery turn has processed or discarded it; when
     * no slot is free the session is faulted instead of silently dropping the frame.
     * Frames of a retired session are discarded (and their slot returned) without delivery.
     */
    private fun onInboundFrame(
        session: Session.Idc,
        frame: IdcCodec.Frame,
    ) {
        if (!inboundQuota.tryAcquire()) {
            // Global inbound budget exhausted: fault this session instead of dropping silently.
            session.transport.close()
            return
        }
        try {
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
                    InboundBuild.Discard -> {}

                    InboundBuild.Fault -> {
                        session.transport.close()
                    }

                    is InboundBuild.Events -> {
                        val entries =
                            synchronized(lock) { idcObservers.toList() }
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
        } finally {
            inboundQuota.release()
        }
    }

    /** Decodes one frame into observer events; a body that fails to decode is skipped, never fatal. */
    private fun buildInboundLocked(
        session: Session.Idc,
        frame: IdcCodec.Frame,
    ): InboundBuild =
        when (frame.packetId) {
            IdcConst.ID_MODULE_AVAILABILITY -> {
                val availability =
                    try {
                        IdcCodec.decodeModuleAvailability(frame.body)
                    } catch (_: Exception) {
                        return InboundBuild.Discard
                    }
                val build =
                    if (availability.online) {
                        moduleOnlineLocked(session, availability)
                    } else {
                        moduleOfflineLocked(session, availability.moduleId)
                    }
                gateBeforeAcceptance(session, build)
            }

            IdcConst.ID_VCONN_FIN -> {
                val moduleId =
                    try {
                        IdcCodec.decodeVConnModuleIdBody(frame.body)
                    } catch (_: Exception) {
                        null
                    }
                if (moduleId == null) {
                    InboundBuild.Discard
                } else {
                    gateBeforeAcceptance(session, moduleOfflineLocked(session, moduleId))
                }
            }

            IdcConst.ID_VCONN_DATA -> {
                if (!session.isAcceptedPublished) {
                    // No subscriber can have written to this module before the
                    // acceptance turn, so a payload this early belongs to no
                    // request; the directory replay carries the module itself.
                    InboundBuild.Discard
                } else {
                    val data =
                        try {
                            IdcCodec.decodeVConnDataBody(frame.body)
                        } catch (_: Exception) {
                            return InboundBuild.Discard
                        }
                    val instance = session.modules[data.moduleId]?.takeIf { !it.isRevoked }
                    if (instance == null) {
                        InboundBuild.Discard
                    } else {
                        InboundBuild.Events(listOf(IdcInboundEvent.ModulePayload(instance.ref, data.payload)))
                    }
                }
            }

            IdcConst.ID_VCONN_SYN -> {
                InboundBuild.Discard
            }

            else -> {
                if (!session.isAcceptedPublished) {
                    // Replies can only arrive after a request, and no request can
                    // precede acceptance; dropping here keeps the early window
                    // to the module directory alone.
                    InboundBuild.Discard
                } else {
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
        }

    /**
     * Before acceptance, a lifetime build has already updated the directory; only
     * its delivery waits for the replay. A fault is a fault at any point.
     */
    private fun gateBeforeAcceptance(
        session: Session.Idc,
        build: InboundBuild,
    ): InboundBuild {
        if (session.isAcceptedPublished || build is InboundBuild.Fault) return build
        return InboundBuild.Discard
    }

    private fun moduleOnlineLocked(
        session: Session.Idc,
        availability: ModuleAvailability,
    ): InboundBuild {
        // The structured key is the identity: a bare name containing a colon stays a bare
        // name with an empty category and never merges with a name/category pair.
        val moduleKey = ModuleKey(availability.name, availability.category)
        val metadataSize = availability.name.length + availability.category.length + availability.extProp.length
        val existing = session.modules[availability.moduleId]
        val isNewModule = existing == null || existing.ref.key != moduleKey
        if (metadataSize > MAX_MODULE_METADATA_CHARS) return InboundBuild.Fault
        if (isNewModule && existing == null && session.modules.size >= MAX_MODULES_PER_SESSION) {
            return InboundBuild.Fault
        }
        if (existing != null && !existing.isRevoked && existing.ref.key == moduleKey) {
            // A repeated broadcast of the same instance keeps its SYN state and identity.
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
        const val CLOSE_JOIN_MS = 5000L
        const val MAX_RETAINED_TRANSPORTS = 2
        const val MAX_IB_WRITERS = 8
        const val MAX_IDC_OBSERVERS = 16
        const val MAX_MODULES_PER_SESSION = 64
        const val MAX_MODULE_METADATA_CHARS = 2_048
    }
}
