package app.tvlink.device

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.connection.SelectedTarget
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlAccess
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.IdcPacket
import app.tvlink.proto.idc.LoginReq
import app.tvlink.proto.idc.VConnData
import app.tvlink.proto.idc.VConnFin
import app.tvlink.proto.idc.VConnSyn
import app.tvlink.proto.idc.parseJsonObject
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal sealed interface IdcInput : ConnectionInput

/** The concrete IDC session, recovery and multiplexing owner within Connection. */
internal class IdcLane(
    private val control: ControlAccess,
    private val emit: (ConnectionInput) -> Boolean,
    private val clock: MonotonicClock,
    dispatcher: CoroutineDispatcher,
    private val port: Int,
) : IdcAccess {
    private companion object {
        const val FIRST_RETRY_MS = 5_000L
        const val RETRY_INTERVAL_MS = 15_000L
        const val MAX_RECONNECT = 2
    }

    private data class Candidate(
        val session: Session,
        val isConnected: Boolean,
        val observedAt: Long,
    ) : IdcInput

    private data class Died(
        val session: Session,
        val observedAt: Long,
    ) : IdcInput

    private data class RetryDue(
        val selectionId: Long,
        val retryId: Long,
    ) : IdcInput

    private data object SlotReleased : IdcInput

    private data class Drain(
        val inbox: IdcInbound.Session,
    ) : IdcInput

    private class Session(
        val bound: IdcBinding,
        val origin: AttemptOrigin,
    ) {
        lateinit var inbox: IdcInbound.Session
        var isCreatorStopped = true
        var isDeadReported = false
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val closeExecutor =
        Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "idc-close").apply {
                isDaemon =
                    true
            }
        }
    private val lifecycleLock = Any()
    private val retainedConnections = mutableMapOf<IdcConnection, Session>()
    private val closingConnections = mutableSetOf<IdcConnection>()
    private val writers = mutableSetOf<BoundWriter>()
    private val healthChecks = mutableSetOf<IdcSessionRef>()
    private var isDestroyed = false
    private val inbound = IdcInbound(control) { emit(Drain(it)) }
    internal val retainedInboxes get() = inbound.retainedSessions
    private var selected: SelectionBinding? = null

    @Volatile private var currentIdcBinding: IdcBinding? = null
    internal val connection: IdcConnection? get() = currentIdcBinding?.connection
    private var connectionCounter = 0L
    private var retries = 0
    private var retryCounter = 0L
    private var retryId: Long? = null
    private var reconnectJob: Job? = null
    private var connectJob: Job? = null
    private val connectMutex = Mutex()
    private var attempt: Session? = null
    private var accepted: Session? = null
    private var waitingForSlot: AttemptOrigin? = null
    var status = ChannelStatus()
        private set
    internal var beforeConnectedPublish: (selectionId: Long) -> Unit = {}
    internal var beforeCloseSubmission: () -> Unit = {}

    fun select(
        binding: SelectionBinding,
        work: MutableList<() -> Unit>,
    ) {
        control.requireTurn()
        selected = binding
        status = ChannelStatus(initialResult = InitialResult.PENDING)
        startAttempt(AttemptOrigin.AUTOMATIC, work)
    }

    fun clear(work: MutableList<() -> Unit>) {
        control.requireTurn()
        connectJob?.cancel()
        reconnectJob?.cancel()
        retryId = null
        attempt = null
        accepted = null
        selected = null
        retries = 0
        waitingForSlot = null
        status = ChannelStatus()
        synchronized(lifecycleLock) { currentIdcBinding = null }
        synchronized(lifecycleLock) { retainedConnections.values.toList() }.forEach { retire(it, work) }
    }

    fun handle(
        input: IdcInput,
        work: MutableList<() -> Unit>,
    ): DeviceTarget? {
        control.requireTurn()
        when (input) {
            is Candidate -> {
                return candidate(input, work)
            }

            is Died -> {
                died(input.session, input.observedAt, work)
            }

            is RetryDue -> {
                if (input.selectionId == selected?.lease?.selectionId && input.retryId == retryId) {
                    retryId = null
                    startAttempt(AttemptOrigin.AUTOMATIC, work)
                }
            }

            SlotReleased -> {
                waitingForSlot?.let { startAttempt(it, work) }
            }

            is Drain -> {
                if (accepted?.inbox === input.inbox) inbound.drain(input.inbox, work) else inbound.discard(input.inbox)
            }
        }
        return null
    }

    fun retry(work: MutableList<() -> Unit>): RetryOutcome {
        control.requireTurn()
        return when (status.phase) {
            ChannelPhase.READY -> {
                RetryOutcome.ALREADY_READY
            }

            ChannelPhase.CONNECTING, ChannelPhase.RETIRING -> {
                RetryOutcome.BUSY
            }

            ChannelPhase.WAITING_TO_RETRY -> {
                reconnectJob?.cancel()
                retryId = null
                startAttempt(AttemptOrigin.AUTOMATIC, work)
                RetryOutcome.STARTED
            }

            ChannelPhase.IDLE, ChannelPhase.UNAVAILABLE -> {
                retries = 0
                startAttempt(AttemptOrigin.MANUAL_RETRY, work)
                RetryOutcome.STARTED
            }
        }
    }

    fun context(target: SelectedTarget?): IdcContext {
        control.requireTurn()
        val bound = accepted?.bound
        val ref = bound?.let { IdcSessionRef(it.targetLease.selectionId, it.connectionId) }
        return IdcContext(target, ref, bound?.connection?.deviceInfo?.rcsVersion)
    }

    private fun startAttempt(
        origin: AttemptOrigin,
        work: MutableList<() -> Unit>,
    ) {
        val binding = selected ?: return
        if (!binding.lease.isActive || synchronized(lifecycleLock) { isDestroyed }) return
        status = status.copy(phase = ChannelPhase.CONNECTING, retryAt = null)
        val session =
            synchronized(lifecycleLock) {
                if (retainedConnections.size >= 2) {
                    null
                } else {
                    val id = ++connectionCounter
                    val channel = ChannelLease()
                    val conn =
                        IdcConnection(
                            binding.target.ip,
                            port,
                            writerGuard = { binding.lease.acquire(channel) },
                            monotonicMillis = clock::now,
                        )
                    Session(IdcBinding(id, binding.lease, channel, conn), origin).also {
                        it.inbox = inbound.open(it.bound) { physicalDeath(it) }
                        retainedConnections[conn] = it
                        wireCallbacks(it)
                    }
                }
            }
        waitingForSlot = if (session == null) origin else null
        if (session == null) {
            status = status.copy(phase = ChannelPhase.RETIRING)
            return
        }
        attempt = session
        work.add { connect(session) }
    }

    private fun connect(session: Session) {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                connectMutex.withLock {
                    if (!session.bound.isActive) return@withLock
                    val isResponsive = session.bound.connection.connect(LoginReq(devName = "TVLink-Client"))
                    if (isResponsive) beforeConnectedPublish(session.bound.targetLease.selectionId)
                    if (!emit(
                            Candidate(session, isResponsive, clock.now()),
                        )
                    ) {
                        closeInBackground(session.bound.connection)
                    }
                }
            }
        synchronized(lifecycleLock) {
            if (isDestroyed || !session.bound.isActive) {
                job.cancel()
                closeInBackground(session.bound.connection)
                return
            }
            session.isCreatorStopped = false
            connectJob = job
        }
        job.invokeOnCompletion {
            synchronized(lifecycleLock) { session.isCreatorStopped = true }
            if (!session.bound.isActive) closeInBackground(session.bound.connection)
        }
        job.start()
    }

    private fun candidate(
        input: Candidate,
        work: MutableList<() -> Unit>,
    ): DeviceTarget? {
        val session = input.session
        if (session !== attempt) {
            retire(session, work)
            return null
        }
        attempt = null
        val bound = session.bound
        val isUsable = input.isConnected && bound.isActive && bound.connection.state == IdcConnection.State.ESTABLISHED
        if (!isUsable) {
            retire(session, work)
            status =
                status.copy(
                    phase = ChannelPhase.UNAVAILABLE,
                    retryAt = null,
                    initialResult = status.initialResult.settle(false),
                )
            if (session.origin != AttemptOrigin.MANUAL_RETRY && retries in 1 until MAX_RECONNECT) {
                scheduleReconnect(work, input.observedAt)
            }
            return null
        }
        val target = buildConnectedTarget(bound.connection, checkNotNull(selected).target)
        synchronized(lifecycleLock) { currentIdcBinding = bound }
        accepted = session
        retries = 0
        status =
            status.copy(
                phase = ChannelPhase.READY,
                initialResult = status.initialResult.settle(true),
                hasBeenReady = true,
                retryAt = null,
            )
        work.add { inbound.accept(session.inbox) }
        return target
    }

    private fun died(
        session: Session,
        observedAt: Long,
        work: MutableList<() -> Unit>,
    ) {
        if (accepted !== session) return
        accepted = null
        synchronized(lifecycleLock) { currentIdcBinding = null }
        retire(session, work)
        if (selected?.lease?.isActive == true) scheduleReconnect(work, observedAt)
    }

    private fun scheduleReconnect(
        work: MutableList<() -> Unit>,
        observedAt: Long,
    ) {
        val lease = selected?.lease ?: return
        if (retries >= MAX_RECONNECT) {
            status = status.copy(phase = ChannelPhase.UNAVAILABLE, retryAt = null)
            return
        }
        val ordinal = ++retries
        val id = ++retryCounter
        retryId = id
        val selectionId = lease.selectionId
        val due = observedAt + if (ordinal == 1) FIRST_RETRY_MS else RETRY_INTERVAL_MS
        status = status.copy(phase = ChannelPhase.WAITING_TO_RETRY, retryAt = due)
        work.add {
            reconnectJob =
                scope.launch {
                    clock.waitUntil(due)
                    emit(RetryDue(selectionId, id))
                }
        }
    }

    private fun retire(
        session: Session,
        work: MutableList<() -> Unit>,
    ) {
        session.bound.targetLease.revoke(session.bound.channelLease)
        inbound.discard(session.inbox)
        work.add { closeInBackground(session.bound.connection) }
    }

    private fun closeInBackground(connection: IdcConnection) {
        synchronized(lifecycleLock) {
            if (connection !in retainedConnections && connection.resourcesStopped()) return
            if (!closingConnections.add(connection)) return
            beforeCloseSubmission()
            closeExecutor.execute {
                connection.shutdown()
                while (true) {
                    val isCreatorStopped =
                        synchronized(lifecycleLock) {
                            retainedConnections[connection]?.isCreatorStopped !=
                                false
                        }
                    if (isCreatorStopped && connection.resourcesStopped()) break
                    Thread.sleep(10)
                }
                synchronized(lifecycleLock) {
                    retainedConnections.remove(connection)
                    closingConnections.remove(connection)
                }
                emit(SlotReleased)
            }
        }
    }

    private fun wireCallbacks(session: Session) {
        val conn = session.bound.connection
        conn.onStateChanged = { if (it == IdcConnection.State.DISCONNECTED) physicalDeath(session) }
        conn.onModuleChanged = { id, name, online -> inbound.receiveModule(session.inbox, id, name, online) }
        conn.onPacket = { inbound.receivePacket(session.inbox, it) }
        conn.onVConnData = { id, bytes -> inbound.receivePayload(session.inbox, id, bytes) }
    }

    private fun physicalDeath(session: Session) {
        val isReportNeeded =
            synchronized(lifecycleLock) {
                session.bound.targetLease.revoke(session.bound.channelLease)
                if (session.isDeadReported) {
                    false
                } else {
                    session.isDeadReported = true
                    true
                }
            }
        inbound.discard(session.inbox)
        if (isReportNeeded) emit(Died(session, clock.now()))
        closeInBackground(session.bound.connection)
    }

    override fun observeCommands(
        types: Set<Int>,
        sink: (CommandObservation) -> Unit,
    ): AutoCloseable = inbound.observeCommands(types, sink)

    override fun observeModule(
        key: IdcModuleKey,
        sink: (ModuleObservation) -> Unit,
    ): AutoCloseable = inbound.observeModule(key, sink)

    override fun writer(session: IdcSessionRef): WriterAdmission =
        synchronized(lifecycleLock) {
            val bound = currentIdcBinding
            val isUsable =
                bound != null &&
                    bound.isActive &&
                    bound.connectionId == session.connectionId &&
                    bound.targetLease.selectionId == session.selectionId
            if (!isUsable) return@synchronized WriterAdmission.Unavailable
            if (writers.size >= 32) return@synchronized WriterAdmission.Busy
            val writer = BoundWriter(checkNotNull(bound), checkNotNull(accepted).inbox)
            writers.add(writer)
            WriterAdmission.Created(writer)
        }

    private inner class BoundWriter(
        val bound: IdcBinding,
        private val inbox: IdcInbound.Session,
    ) : IdcWriter {
        private val operation = OperationLease()
        private var isWriting = false
        val isWritingInProgress: Boolean get() = isWriting

        override suspend fun writeCommand(packet: IdcPacket): IdcConnection.WriteResult {
            val isModulePacket = packet is VConnSyn || packet is VConnData || packet is VConnFin
            if (isModulePacket) return IdcConnection.WriteResult.NotWritten("UseWriteModule")
            return write { bound.connection.send(packet) { acquire() } }
        }

        override suspend fun writeModule(
            module: ModuleRef,
            payload: ByteArray,
        ): IdcConnection.WriteResult {
            val channel =
                inbound.find(inbox, module) ?: return IdcConnection.WriteResult.NotWritten("ModuleUnavailable")
            return write { channel.send(payload) { acquire() } }
        }

        private fun acquire(): Boolean = bound.targetLease.acquire(bound.channelLease, operation)

        private suspend fun write(
            start: () -> CompletableDeferred<IdcConnection.WriteResult>,
        ): IdcConnection.WriteResult {
            synchronized(lifecycleLock) {
                if (!operation.isActive || !bound.isActive) return IdcConnection.WriteResult.NotWritten("Revoked")
                check(!isWriting) { "An IDC writer allows only one in-flight write" }
                isWriting = true
            }
            val result = start()
            result.invokeOnCompletion {
                synchronized(lifecycleLock) {
                    isWriting = false
                    if (!operation.isActive) writers.remove(this)
                }
            }
            return try {
                result.await()
            } catch (e: CancellationException) {
                revoke()
                throw e
            }
        }

        override fun revoke() {
            synchronized(lifecycleLock) {
                bound.targetLease.revoke(operation)
                if (!isWriting) writers.remove(this)
            }
        }
    }

    override fun suspectUnresponsive(session: IdcSessionRef) {
        val bound =
            synchronized(lifecycleLock) {
                val found = currentIdcBinding ?: return
                val isBindingCurrent =
                    found.isActive &&
                        found.connectionId == session.connectionId &&
                        found.targetLease.selectionId == session.selectionId
                if (!isBindingCurrent || !healthChecks.add(session)) return
                found
            }
        scope.launch {
            try {
                if (!bound.connection.ping() && bound.isActive) bound.connection.shutdown()
            } finally {
                synchronized(lifecycleLock) { healthChecks.remove(session) }
            }
        }
    }

    private fun buildConnectedTarget(
        conn: IdcConnection,
        selected: DeviceTarget,
    ): DeviceTarget {
        val info = conn.deviceInfo
        val ddhPort =
            info
                ?.ddhParams
                ?.get("mediaprojection")
                ?.let { parseJsonObject(String(it, Charsets.UTF_8)).int("projectionport") } ?: 0
        return selected.copy(
            name =
                info?.name?.ifEmpty { selected.name.ifEmpty { selected.ip } } ?: selected.name.ifEmpty { selected.ip },
            model = info?.model?.ifEmpty { selected.model } ?: selected.model,
            uuid = info?.uuid?.ifEmpty { selected.uuid } ?: selected.uuid,
            projectionPort = ddhPort.takeIf { it > 0 } ?: selected.projectionPort,
        )
    }

    fun beginClose() {
        inbound.seal()
        val resources =
            synchronized(lifecycleLock) {
                isDestroyed = true
                writers.toList().forEach { it.revoke() }
                retainedConnections.values.toList()
            }
        resources.forEach { session ->
            session.bound.targetLease.revoke(session.bound.channelLease)
            inbound.discard(session.inbox)
            closeInBackground(session.bound.connection)
        }
    }

    fun destroy() {
        beginClose()
        synchronized(lifecycleLock) {
            scope.coroutineContext[Job]?.cancel()
            closeExecutor.shutdown()
        }
    }

    suspend fun close(deadline: Long): CloseReport {
        destroy()
        while (true) {
            val count =
                synchronized(lifecycleLock) {
                    retainedConnections.size + writers.count { it.isWritingInProgress } + inbound.retainedFrames +
                        inbound.retainedSessions
                }
            val isStopped = count == 0 && scope.coroutineContext[Job]?.isCompleted == true && closeExecutor.isTerminated
            if (isStopped) return CloseReport.Closed
            if (clock.now() >= deadline) return CloseReport.Failed("Connection.IDC", count.coerceAtLeast(1))
            delay(10)
        }
    }

    suspend fun awaitStopped() {
        while (true) {
            val isEmpty =
                synchronized(lifecycleLock) {
                    retainedConnections.isEmpty() &&
                        writers.none { it.isWritingInProgress } &&
                        inbound.retainedSessions == 0
                }
            if (isEmpty && scope.coroutineContext[Job]?.isCompleted == true && closeExecutor.isTerminated) return
            delay(10)
        }
    }
}
