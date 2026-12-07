package app.tvlink.link

import app.tvlink.protocol.IbCommand
import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcDeviceInfo
import app.tvlink.protocol.IdcLoginType
import app.tvlink.protocol.IdcTransport
import java.util.concurrent.atomic.AtomicBoolean

enum class LanePhase { IDLE, CONNECTING, CONNECTED, UNAVAILABLE }

enum class LaneFailure { FIRST_CONNECT_FAILED }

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
 * retained per lane and a transport being closed still occupies its slot until its session
 * stops or its superseded handshake cleans up; a selection that cannot get a slot waits as
 * the single pending intent per lane. A new attempt aborts the previous transport and
 * supersedes it by session identity plus selection id — establishment is not queued behind
 * a dead peer, and the retained-transport bound is what limits overlap.
 *
 * First-connection failure settles as UNAVAILABLE with [LaneFailure.FIRST_CONNECT_FAILED] and
 * is never retried automatically; automatic recovery after an established session drops is a
 * later slice, so here a drop settles as UNAVAILABLE with no failure kind and manual retry
 * is the way back.
 */
class DeviceSelection(
    private val ports: ConnectionPorts,
    private val clock: MonotonicClock = SystemMonotonicClock,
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
        /** IDC lane phase; the IB lane is published separately as [ibPhase]. */
        val phase: LanePhase = LanePhase.IDLE,
        val failure: LaneFailure? = null,
        val ibPhase: LanePhase = LanePhase.IDLE,
        val ibFailure: LaneFailure? = null,
        val ibVersionCode: Int? = null,
        val ibVersionText: String? = null,
        val deviceName: String = "",
        val deviceModel: String = "",
        val deviceUuid: String = "",
    )

    /** What key routing needs to know about both lanes for one selection. */
    data class LaneContext(
        val idcReady: Boolean = false,
        val ibReady: Boolean = false,
        val ibVersionCode: Int? = null,
    )

    private class Session(
        val selectionId: Long,
        val target: Target,
        val control: ControlAccess,
        val onChange: (State) -> Unit,
    ) {
        var transport: IdcTransport? = null

        @Volatile
        var intentionalClose = false

        @Volatile
        var wasConnected = false

        var failurePublished = false
    }

    private class IbSession(
        val selectionId: Long,
        val target: Target,
        val control: ControlAccess,
        val onChange: (State) -> Unit,
    ) {
        var transport: IbTransport? = null

        @Volatile
        var intentionalClose = false

        @Volatile
        var wasConnected = false

        var failurePublished = false
    }

    private class PendingAttempt(
        val selectionId: Long,
        val target: Target,
        val control: ControlAccess,
        val onChange: (State) -> Unit,
    )

    private val lock = Any()
    private val inboundQuota = InboundQuota()
    private var selectionCounter = 0L
    private val sessions = mutableSetOf<Session>()
    private val ibSessions = mutableSetOf<IbSession>()
    private val activeIbWriters = mutableSetOf<IbWriterHandle>()
    private var currentIbSession: IbSession? = null
    private val handshakeThreads = mutableSetOf<Thread>()
    private var pending: PendingAttempt? = null
    private var ibPending: PendingAttempt? = null
    private var isClosed = false
    private var isClosing = false
    private var closeReport: CloseReport? = null

    @Volatile
    var state: State = State()
        private set

    fun currentSelectionId(): Long = synchronized(lock) { selectionCounter }

    /** The target lease check: true only while [selectionId] is the live, unrevoked selection. */
    fun permits(selectionId: Long): Boolean =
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
    ): State {
        val transportsToClose: Pair<List<IdcTransport>, List<IbTransport>>
        val connecting: State
        synchronized(lock) {
            check(!isClosed) { "DeviceSelection is closed" }
            selectionCounter++
            val mySelection = selectionCounter
            transportsToClose = revokeAllLocked()
            state =
                State(
                    selectionId = mySelection,
                    target = target,
                    phase = LanePhase.CONNECTING,
                    ibPhase = LanePhase.CONNECTING,
                )
            connecting = state
            if (sessions.size >= MAX_RETAINED_TRANSPORTS) {
                pending = PendingAttempt(mySelection, target, control, onChange)
            } else {
                startAttemptLocked(mySelection, target, control, onChange)
            }
            if (ibSessions.size >= MAX_RETAINED_TRANSPORTS) {
                ibPending = PendingAttempt(mySelection, target, control, onChange)
            } else {
                startIbAttemptLocked(mySelection, target, control, onChange)
            }
        }
        transportsToClose.first.forEach { it.close() }
        transportsToClose.second.forEach { it.close() }
        return connecting
    }

    /**
     * Manual retry of the IDC lane for the selection the caller saw. The owner checks the
     * selection id here, under the lease lock, before any attempt starts.
     */
    fun retry(
        selectionId: Long,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): Pair<RetryOutcome, State?> =
        synchronized(lock) {
            if (isClosed || selectionCounter != selectionId || state.target == null) {
                return@synchronized RetryOutcome.STALE to null
            }
            when (state.phase) {
                LanePhase.CONNECTING -> {
                    RetryOutcome.BUSY to state
                }

                LanePhase.CONNECTED -> {
                    RetryOutcome.ALREADY_CONNECTED to state
                }

                LanePhase.IDLE -> {
                    RetryOutcome.STALE to null
                }

                LanePhase.UNAVAILABLE -> {
                    val target = checkNotNull(state.target)
                    state = state.copy(phase = LanePhase.CONNECTING, failure = null)
                    if (sessions.size >= MAX_RETAINED_TRANSPORTS) {
                        pending = PendingAttempt(selectionId, target, control, onChange)
                    } else {
                        startAttemptLocked(selectionId, target, control, onChange)
                    }
                    RetryOutcome.STARTED to state
                }
            }
        }

    /**
     * Manual retry of the IB lane for the selection the caller saw; same owner checks as the
     * IDC retry, applied to the IB lane's own phase.
     */
    fun retryIb(
        selectionId: Long,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): Pair<RetryOutcome, State?> =
        synchronized(lock) {
            if (isClosed || selectionCounter != selectionId || state.target == null) {
                return@synchronized RetryOutcome.STALE to null
            }
            when (state.ibPhase) {
                LanePhase.CONNECTING -> {
                    RetryOutcome.BUSY to state
                }

                LanePhase.CONNECTED -> {
                    RetryOutcome.ALREADY_CONNECTED to state
                }

                LanePhase.IDLE -> {
                    RetryOutcome.STALE to null
                }

                LanePhase.UNAVAILABLE -> {
                    val target = checkNotNull(state.target)
                    state =
                        state.copy(
                            ibPhase = LanePhase.CONNECTING,
                            ibFailure = null,
                            ibVersionCode = null,
                            ibVersionText = null,
                        )
                    if (ibSessions.size >= MAX_RETAINED_TRANSPORTS) {
                        ibPending = PendingAttempt(selectionId, target, control, onChange)
                    } else {
                        startIbAttemptLocked(selectionId, target, control, onChange)
                    }
                    RetryOutcome.STARTED to state
                }
            }
        }

    /** Lane readiness for key routing; a stale or revoked selection reads as fully unavailable. */
    fun laneContext(selectionId: Long): LaneContext =
        synchronized(lock) {
            val isCurrentSelection = !isClosed && selectionCounter == selectionId && state.target != null
            if (!isCurrentSelection) {
                LaneContext()
            } else {
                LaneContext(
                    idcReady = state.phase == LanePhase.CONNECTED,
                    ibReady = state.ibPhase == LanePhase.CONNECTED && currentIbSession?.transport?.isOpen == true,
                    ibVersionCode = state.ibVersionCode,
                )
            }
        }

    /**
     * Admits one IB batch on the current IB session. The batch permission is evaluated at
     * write time from volatile session state, so a revocation landing while the batch waits
     * in the transport queue still keeps it off the wire.
     */
    fun writeIb(
        selectionId: Long,
        commands: List<IbCommand>,
    ): IbWriteAdmission =
        synchronized(lock) {
            val session =
                currentIbSession?.takeIf { candidate ->
                    candidate.selectionId == selectionId && !candidate.intentionalClose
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
                    !revoked.get() && !session.intentionalClose && transport.isOpen
                }
            lateinit var handle: IbWriterHandle
            handle =
                IbWriterHandle(deferred, revoked) {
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
            val session =
                sessions.firstOrNull { candidate ->
                    candidate.selectionId == selectionId &&
                        candidate.wasConnected &&
                        !candidate.intentionalClose
                }
            val transport = session?.transport?.takeIf { it.isOpen }
            val isSelectionCurrent = !isClosed && selectionCounter == selectionId && state.target != null
            if (!isSelectionCurrent || session == null || transport == null) {
                return@synchronized IdcWriteAdmission.Unavailable
            }
            val revoked = AtomicBoolean()
            val body = IdcCodec.encodeOpCmdKeyBody(keyCode)
            val deferred =
                transport.enqueue(IdcConst.ID_OPCMD_KEY, body) {
                    !revoked.get() && !session.intentionalClose && transport.isOpen
                }
            IdcWriteAdmission.Accepted(IdcWriterHandle(deferred, revoked))
        }

    /** Revokes the current selection; the IDLE result is for the caller to apply in its turn. */
    fun disconnect(): State {
        val transportsToClose: Pair<List<IdcTransport>, List<IbTransport>>
        val idle: State
        synchronized(lock) {
            selectionCounter++
            transportsToClose = revokeAllLocked()
            state = State(selectionId = selectionCounter)
            idle = state
        }
        transportsToClose.first.forEach { it.close() }
        transportsToClose.second.forEach { it.close() }
        return idle
    }

    /**
     * Seals the selection, revokes the session, then waits (bounded) for every started
     * handshake and session thread to actually stop. Concurrent callers share the one report.
     */
    fun close(): CloseReport {
        val idcTransportsToAwait: List<IdcTransport>
        val ibTransportsToAwait: List<IbTransport>
        val threadsToJoin: List<Thread>
        synchronized(lock) {
            val settled = closeReport
            if (settled != null) return settled
            if (isClosing) {
                while (closeReport == null) (lock as java.lang.Object).wait()
                return closeReport as CloseReport
            }
            isClosing = true
            isClosed = true
            selectionCounter++
            pending = null
            ibPending = null
            val transportsToClose = revokeAllLocked()
            idcTransportsToAwait = transportsToClose.first
            ibTransportsToAwait = transportsToClose.second
            threadsToJoin = handshakeThreads.toList()
            state = State(selectionId = selectionCounter)
        }
        idcTransportsToAwait.forEach { it.close() }
        ibTransportsToAwait.forEach { it.close() }
        threadsToJoin.forEach { it.interrupt() }
        val deadlineNanos = System.nanoTime() + CLOSE_JOIN_MS * 1_000_000L
        for (thread in threadsToJoin) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs > 0) thread.join(remainingMs)
        }
        var unsettled = threadsToJoin.count { it.isAlive }
        for (transport in idcTransportsToAwait) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            val isStopped = transport.awaitStopped(remainingMs.coerceAtLeast(0))
            if (!isStopped) unsettled++
        }
        for (transport in ibTransportsToAwait) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            val isStopped = transport.awaitStopped(remainingMs.coerceAtLeast(0))
            if (!isStopped) unsettled++
        }
        val report =
            if (unsettled == 0) {
                CloseReport(closed = true)
            } else {
                CloseReport(closed = false, failedOwner = "DeviceLink", unsettled = unsettled)
            }
        synchronized(lock) {
            closeReport = report
            (lock as java.lang.Object).notifyAll()
        }
        return report
    }

    // Caller holds the lock. Revokes every retained session as intentional and returns their
    // transports for closing outside the lock; a session leaves the retained set when its
    // transport stops or its superseded handshake cleans up, whichever lands first.
    private fun revokeAllLocked(): Pair<List<IdcTransport>, List<IbTransport>> {
        pending = null
        ibPending = null
        sessions.forEach { it.intentionalClose = true }
        ibSessions.forEach { it.intentionalClose = true }
        val writersToRevoke = activeIbWriters.toList()
        activeIbWriters.clear()
        currentIbSession = null
        writersToRevoke.forEach { it.revoke() }
        return sessions.mapNotNull { it.transport } to ibSessions.mapNotNull { it.transport }
    }

    // Caller holds the lock and has verified a slot is free.
    private fun startAttemptLocked(
        selectionId: Long,
        target: Target,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): Session {
        val session = Session(selectionId, target, control, onChange)
        val (host, port) = ports.sessionEndpoint(target.ip, ports.idc)
        val transport =
            IdcTransport(
                host,
                port,
                onFrame = { onInboundFrame(session) },
                onStopped = { onSessionStopped(session) },
                monotonicMillis = clock::nowMillis,
            )
        session.transport = transport
        sessions += session
        val thread =
            Thread({ runHandshake(session, transport) }, "link-idc").apply { isDaemon = true }
        handshakeThreads += thread
        thread.start()
        return session
    }

    private fun runHandshake(
        session: Session,
        transport: IdcTransport,
    ) {
        try {
            val info: IdcDeviceInfo? =
                transport.connectAndLogin(HANDSHAKE_TIMEOUT_MS, IdcLoginType.NORMAL)
            // Validate and commit inside the same turn that publishes: checking generation
            // before entering the turn would let a disconnect or reselection that wins the
            // turn race in between still be overwritten by this stale CONNECTED result.
            session.control.turn {
                var toPublish: State? = null
                var shouldCloseTransport = false
                synchronized(lock) {
                    val isCurrent =
                        !isClosed && selectionCounter == session.selectionId && session in sessions
                    when {
                        session.failurePublished -> {
                            sessions -= session
                            shouldCloseTransport = true
                        }

                        !isCurrent -> {
                            sessions -= session
                            shouldCloseTransport = true
                        }

                        info != null && transport.isOpen -> {
                            session.wasConnected = true
                            val enriched =
                                session.target.copy(
                                    name = info.name.ifBlank { session.target.name },
                                    model = info.model.ifBlank { session.target.model },
                                    uuid = info.uuid.ifBlank { session.target.uuid },
                                    projectionPort = info.projectionPort ?: session.target.projectionPort,
                                )
                            state =
                                state.copy(
                                    target = enriched,
                                    phase = LanePhase.CONNECTED,
                                    failure = null,
                                    deviceName = info.name,
                                    deviceModel = info.model,
                                    deviceUuid = info.uuid,
                                )
                            toPublish = state
                        }

                        else -> {
                            sessions -= session
                            session.failurePublished = true
                            shouldCloseTransport = true
                            state =
                                state.copy(
                                    target = session.target,
                                    phase = LanePhase.UNAVAILABLE,
                                    failure = LaneFailure.FIRST_CONNECT_FAILED,
                                    deviceName = "",
                                    deviceModel = "",
                                    deviceUuid = "",
                                )
                            toPublish = state
                        }
                    }
                }
                if (shouldCloseTransport) transport.close()
                toPublish?.let { session.onChange(it) }
                startPendingIfPossible()
            }
        } finally {
            synchronized(lock) { handshakeThreads -= Thread.currentThread() }
        }
    }

    // Caller holds the lock and has verified a slot is free.
    private fun startIbAttemptLocked(
        selectionId: Long,
        target: Target,
        control: ControlAccess,
        onChange: (State) -> Unit,
    ): IbSession {
        val session = IbSession(selectionId, target, control, onChange)
        val (host, port) = ports.sessionEndpoint(target.ip, ports.ib)
        val transport =
            IbTransport(
                host,
                port,
                onFrame = { onIbFrame() },
                onStopped = { onIbSessionStopped(session) },
                monotonicMillis = clock::nowMillis,
            )
        session.transport = transport
        ibSessions += session
        val thread =
            Thread({ runIbHandshake(session, transport) }, "link-ib").apply { isDaemon = true }
        handshakeThreads += thread
        thread.start()
        return session
    }

    private fun runIbHandshake(
        session: IbSession,
        transport: IbTransport,
    ) {
        try {
            val info = transport.connect(IB_HANDSHAKE_TIMEOUT_MS)
            // Same publish discipline as the IDC lane: validate and commit inside the turn
            // that publishes, so a disconnect winning the race cannot be overwritten.
            session.control.turn {
                var toPublish: State? = null
                var shouldCloseTransport = false
                synchronized(lock) {
                    val isCurrent =
                        !isClosed && selectionCounter == session.selectionId && session in ibSessions
                    when {
                        session.failurePublished -> {
                            ibSessions -= session
                            shouldCloseTransport = true
                        }

                        !isCurrent -> {
                            ibSessions -= session
                            shouldCloseTransport = true
                        }

                        info != null && transport.isOpen -> {
                            session.wasConnected = true
                            currentIbSession = session
                            state =
                                state.copy(
                                    ibPhase = LanePhase.CONNECTED,
                                    ibFailure = null,
                                    ibVersionCode = info.versionCode,
                                    ibVersionText = info.versionText,
                                )
                            toPublish = state
                        }

                        else -> {
                            ibSessions -= session
                            session.failurePublished = true
                            shouldCloseTransport = true
                            state =
                                state.copy(
                                    ibPhase = LanePhase.UNAVAILABLE,
                                    ibFailure = LaneFailure.FIRST_CONNECT_FAILED,
                                    ibVersionCode = null,
                                    ibVersionText = null,
                                )
                            toPublish = state
                        }
                    }
                }
                if (shouldCloseTransport) transport.close()
                toPublish?.let { session.onChange(it) }
                startIbPendingIfPossible()
            }
        } finally {
            synchronized(lock) { handshakeThreads -= Thread.currentThread() }
        }
    }

    private fun onIbFrame() {
        // Steady-state IB frames (current-app pushes) have no consumer in this slice; the
        // reader still drains them so the session stays alive. Consumers arrive with the
        // continuous-input slice.
    }

    private fun onIbSessionStopped(session: IbSession) {
        session.control.turn {
            var toPublish: State? = null
            synchronized(lock) {
                ibSessions -= session
                if (currentIbSession === session) {
                    currentIbSession = null
                    val writersToRevoke = activeIbWriters.toList()
                    activeIbWriters.clear()
                    writersToRevoke.forEach { it.revoke() }
                }
                val isCurrent = !isClosed && selectionCounter == session.selectionId
                if (isCurrent && !session.intentionalClose && !session.failurePublished) {
                    session.failurePublished = true
                    val failureKind =
                        if (session.wasConnected) null else LaneFailure.FIRST_CONNECT_FAILED
                    state =
                        state.copy(
                            ibPhase = LanePhase.UNAVAILABLE,
                            ibFailure = failureKind,
                        )
                    toPublish = state
                }
            }
            toPublish?.let { session.onChange(it) }
            startIbPendingIfPossible()
        }
    }

    private fun onInboundFrame(session: Session) {
        if (!inboundQuota.tryAcquire()) {
            // Global inbound budget exhausted: fault this session instead of dropping silently.
            session.transport?.close()
            return
        }
        try {
            // No retained consumers exist in this slice. The frame is accounted against the
            // global quota while delivered and released with it; module observers that keep
            // frames alive arrive with the slices that consume them.
        } finally {
            inboundQuota.release()
        }
    }

    private fun onSessionStopped(session: Session) {
        session.control.turn {
            var toPublish: State? = null
            synchronized(lock) {
                sessions -= session
                val isCurrent = !isClosed && selectionCounter == session.selectionId
                if (isCurrent && !session.intentionalClose && !session.failurePublished) {
                    session.failurePublished = true
                    state =
                        if (session.wasConnected) {
                            state.copy(phase = LanePhase.UNAVAILABLE, failure = null)
                        } else {
                            state.copy(
                                target = session.target,
                                phase = LanePhase.UNAVAILABLE,
                                failure = LaneFailure.FIRST_CONNECT_FAILED,
                            )
                        }
                    toPublish = state
                }
            }
            toPublish?.let { session.onChange(it) }
            startPendingIfPossible()
        }
    }

    // Caller is inside a control turn. Starts the single pending intent once a slot frees.
    private fun startPendingIfPossible() {
        val started: Pair<PendingAttempt, State>? =
            synchronized(lock) {
                val candidate = pending ?: return@synchronized null
                if (isClosed || candidate.selectionId != selectionCounter) {
                    pending = null
                    return@synchronized null
                }
                if (sessions.size >= MAX_RETAINED_TRANSPORTS) return@synchronized null
                pending = null
                startAttemptLocked(
                    candidate.selectionId,
                    candidate.target,
                    candidate.control,
                    candidate.onChange,
                )
                state =
                    state.copy(
                        target = candidate.target,
                        phase = LanePhase.CONNECTING,
                        failure = null,
                    )
                candidate to state
            }
        if (started != null) {
            started.first.onChange(started.second)
        }
    }

    // Caller is inside a control turn. Starts the single IB pending intent once a slot frees.
    private fun startIbPendingIfPossible() {
        val started: Pair<PendingAttempt, State>? =
            synchronized(lock) {
                val candidate = ibPending ?: return@synchronized null
                if (isClosed || candidate.selectionId != selectionCounter) {
                    ibPending = null
                    return@synchronized null
                }
                if (ibSessions.size >= MAX_RETAINED_TRANSPORTS) return@synchronized null
                ibPending = null
                startIbAttemptLocked(
                    candidate.selectionId,
                    candidate.target,
                    candidate.control,
                    candidate.onChange,
                )
                state =
                    state.copy(
                        ibPhase = LanePhase.CONNECTING,
                        ibFailure = null,
                        ibVersionCode = null,
                        ibVersionText = null,
                    )
                candidate to state
            }
        if (started != null) {
            started.first.onChange(started.second)
        }
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 3000
        const val IB_HANDSHAKE_TIMEOUT_MS = 6000
        const val CLOSE_JOIN_MS = 5000L
        const val MAX_RETAINED_TRANSPORTS = 2
        const val MAX_IB_WRITERS = 8
    }
}
