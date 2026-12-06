package app.tvlink.link

import app.tvlink.protocol.IdcDeviceInfo
import app.tvlink.protocol.IdcLoginType
import app.tvlink.protocol.IdcTransport

enum class LanePhase { IDLE, CONNECTING, CONNECTED, UNAVAILABLE }

enum class LaneFailure { FIRST_CONNECT_FAILED }

enum class RetryOutcome { STARTED, BUSY, STALE, ALREADY_CONNECTED }

/**
 * The IDC lane behind device selection: one target lease, one accepted session at a time.
 *
 * The selection id only ever increases and is the target lease: acquiring a new selection and
 * revoking the old one happen under the same lock, and every asynchronous result re-checks
 * the id inside the control turn that would publish it, so a disconnect or reselection that
 * wins the turn race cannot be overwritten by a stale CONNECTED. At most two transports are
 * retained at once and a transport being closed still occupies its slot until its session
 * stops or its superseded handshake cleans up; a selection that cannot get a slot waits as
 * the single pending intent. A new attempt aborts the previous transport and supersedes it
 * by session identity plus selection id — establishment is not queued behind a dead peer,
 * and the retained-transport bound is what limits overlap.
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
        val phase: LanePhase = LanePhase.IDLE,
        val failure: LaneFailure? = null,
        val deviceName: String = "",
        val deviceModel: String = "",
        val deviceUuid: String = "",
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
    private val handshakeThreads = mutableSetOf<Thread>()
    private var pending: PendingAttempt? = null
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
        val transportsToClose: List<IdcTransport>
        val connecting: State
        synchronized(lock) {
            check(!isClosed) { "DeviceSelection is closed" }
            selectionCounter++
            val mySelection = selectionCounter
            transportsToClose = revokeAllLocked()
            state = State(selectionId = mySelection, target = target, phase = LanePhase.CONNECTING)
            connecting = state
            if (sessions.size >= MAX_RETAINED_TRANSPORTS) {
                pending = PendingAttempt(mySelection, target, control, onChange)
            } else {
                startAttemptLocked(mySelection, target, control, onChange)
            }
        }
        transportsToClose.forEach { it.close() }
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
                    state = State(selectionId = selectionId, target = target, phase = LanePhase.CONNECTING)
                    if (sessions.size >= MAX_RETAINED_TRANSPORTS) {
                        pending = PendingAttempt(selectionId, target, control, onChange)
                    } else {
                        startAttemptLocked(selectionId, target, control, onChange)
                    }
                    RetryOutcome.STARTED to state
                }
            }
        }

    /** Revokes the current selection; the IDLE result is for the caller to apply in its turn. */
    fun disconnect(): State {
        val transportsToClose: List<IdcTransport>
        val idle: State
        synchronized(lock) {
            selectionCounter++
            transportsToClose = revokeAllLocked()
            state = State(selectionId = selectionCounter)
            idle = state
        }
        transportsToClose.forEach { it.close() }
        return idle
    }

    /**
     * Seals the selection, revokes the session, then waits (bounded) for every started
     * handshake and session thread to actually stop. Concurrent callers share the one report.
     */
    fun close(): CloseReport {
        val transportsToAwait: List<IdcTransport>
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
            val transportsToClose = revokeAllLocked()
            transportsToAwait = transportsToClose
            threadsToJoin = handshakeThreads.toList()
            state = State(selectionId = selectionCounter)
        }
        transportsToAwait.forEach { it.close() }
        threadsToJoin.forEach { it.interrupt() }
        val deadlineNanos = System.nanoTime() + CLOSE_JOIN_MS * 1_000_000L
        for (thread in threadsToJoin) {
            val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
            if (remainingMs > 0) thread.join(remainingMs)
        }
        var unsettled = threadsToJoin.count { it.isAlive }
        for (transport in transportsToAwait) {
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
    private fun revokeAllLocked(): List<IdcTransport> {
        pending = null
        sessions.forEach { it.intentionalClose = true }
        return sessions.mapNotNull { it.transport }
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
                                )
                            state =
                                State(
                                    selectionId = session.selectionId,
                                    target = enriched,
                                    phase = LanePhase.CONNECTED,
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
                                State(
                                    selectionId = session.selectionId,
                                    target = session.target,
                                    phase = LanePhase.UNAVAILABLE,
                                    failure = LaneFailure.FIRST_CONNECT_FAILED,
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
                            State(
                                selectionId = session.selectionId,
                                target = state.target,
                                phase = LanePhase.UNAVAILABLE,
                                failure = null,
                                deviceName = state.deviceName,
                                deviceModel = state.deviceModel,
                                deviceUuid = state.deviceUuid,
                            )
                        } else {
                            State(
                                selectionId = session.selectionId,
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
                    State(
                        selectionId = candidate.selectionId,
                        target = candidate.target,
                        phase = LanePhase.CONNECTING,
                    )
                candidate to state
            }
        if (started != null) {
            started.first.onChange(started.second)
        }
    }

    private companion object {
        const val HANDSHAKE_TIMEOUT_MS = 3000
        const val CLOSE_JOIN_MS = 5000L
        const val MAX_RETAINED_TRANSPORTS = 2
    }
}
