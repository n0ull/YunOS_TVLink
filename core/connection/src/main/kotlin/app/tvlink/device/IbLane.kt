package app.tvlink.device

import app.tvlink.connection.IbAccess
import app.tvlink.connection.IbAppObservation
import app.tvlink.connection.IbContext
import app.tvlink.connection.IbSessionRef
import app.tvlink.connection.IbWriteResult
import app.tvlink.connection.IbWriteResult.NoWrite
import app.tvlink.connection.IbWriter
import app.tvlink.connection.IbWriterAdmission
import app.tvlink.connection.IbWriterAvailability
import app.tvlink.connection.SelectedTarget
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlAccess
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.ib.IbChannel
import app.tvlink.proto.ib.IbCommand
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select

internal sealed interface IbInput : ConnectionInput

/** Connection's concrete IB branch; business transitions run only in the parent's control turn. */
internal class IbLane(
    private val control: ControlAccess,
    private val emit: (ConnectionInput) -> Boolean,
    private val clock: MonotonicClock,
    dispatcher: CoroutineDispatcher,
    private val port: Int,
) : IbAccess {
    private class Session(
        val ref: IbSessionRef,
        val target: TargetLease,
        val channel: ChannelLease,
        val connection: IbChannel,
        val origin: AttemptOrigin,
    ) {
        var isCreatorStopped = true
        var isDeadReported = false
        var isAppQueued = false
        var appSequence = 0L
        var lastApp: IbAppObservation? = null
        val isActive: Boolean get() = target.isActive && channel.isActive
    }

    private data class Candidate(
        val session: Session,
        val isConnected: Boolean,
        val observedAt: Long,
    ) : IbInput

    private data class Died(
        val session: Session,
        val observedAt: Long,
    ) : IbInput

    private data class AppChanged(
        val session: Session,
    ) : IbInput

    private data class RetryDue(
        val selectionId: Long,
        val retryId: Long,
    ) : IbInput

    private data object SlotReleased : IbInput

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val lock = Any()
    private val closers =
        Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "ib-close").apply { isDaemon = true }
        }
    private val retained = mutableMapOf<IbChannel, Session>()
    private val closing = mutableSetOf<IbChannel>()
    private val writers = mutableSetOf<BoundWriter>()
    private val observers = CopyOnWriteArrayList<(IbAppObservation) -> Unit>()

    @Volatile internal var beforeFrame: () -> Unit = {}
    private var isDestroyed = false
    private var selected: SelectedTarget? = null
    private var targetLease: TargetLease? = null
    private var attempt: Session? = null
    private var accepted: Session? = null
    private var currentSession: Session? = null
    private var connectionSequence = 0L
    private var retrySequence = 0L
    private var retryId: Long? = null
    private var timer: Job? = null
    private var creator: Job? = null
    private var waitingForSlot: AttemptOrigin? = null
    var status = ChannelStatus()
        private set

    fun select(
        target: SelectedTarget,
        lease: TargetLease,
        work: MutableList<() -> Unit>,
    ) {
        control.requireTurn()
        selected = target
        targetLease = lease
        status = ChannelStatus(initialResult = InitialResult.PENDING)
        start(AttemptOrigin.AUTOMATIC, work)
    }

    fun clear(work: MutableList<() -> Unit>) {
        control.requireTurn()
        timer?.cancel()
        creator?.cancel()
        retryId = null
        selected = null
        targetLease = null
        attempt = null
        accepted = null
        waitingForSlot = null
        status = ChannelStatus()
        val resources =
            synchronized(lock) {
                currentSession = null
                writers.toList().forEach { it.revoke() }
                retained.values.toList()
            }
        resources.forEach { retire(it, work) }
    }

    fun handle(
        input: IbInput,
        work: MutableList<() -> Unit>,
    ): Boolean {
        control.requireTurn()
        when (input) {
            is Candidate -> {
                return candidate(input, work)
            }

            is Died -> {
                if (accepted === input.session) {
                    accepted = null
                    synchronized(lock) { currentSession = null }
                    retire(input.session, work)
                    schedule(input.observedAt + 1_000, work)
                }
            }

            is RetryDue -> {
                if (input.selectionId == selected?.selectionId && input.retryId == retryId) {
                    retryId = null
                    start(AttemptOrigin.AUTOMATIC, work)
                }
            }

            is AppChanged -> {
                deliverApp(input.session, work)
            }

            SlotReleased -> {
                waitingForSlot?.let { start(it, work) }
            }
        }
        return false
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
                timer?.cancel()
                retryId = null
                start(AttemptOrigin.AUTOMATIC, work)
                RetryOutcome.STARTED
            }

            ChannelPhase.IDLE, ChannelPhase.UNAVAILABLE -> {
                start(AttemptOrigin.MANUAL_RETRY, work)
                RetryOutcome.STARTED
            }
        }
    }

    fun context(target: SelectedTarget?): IbContext {
        control.requireTurn()
        return IbContext(target, accepted?.ref, accepted?.connection?.serverVersion)
    }

    private fun start(
        origin: AttemptOrigin,
        work: MutableList<() -> Unit>,
    ) {
        val target = selected ?: return
        val lease = targetLease?.takeIf { it.isActive } ?: return
        status = status.copy(phase = ChannelPhase.CONNECTING, retryAt = null)
        val session =
            synchronized(lock) {
                if (isDestroyed || retained.size >= 2) {
                    null
                } else {
                    val ref = IbSessionRef(target.selectionId, ++connectionSequence)
                    val channel = ChannelLease()
                    lateinit var connection: IbChannel
                    connection =
                        IbChannel(
                            target.description.ip,
                            port,
                            writerGuard = {
                                if (connection.state == IbChannel.State.READY) beforeFrame()
                                lease.acquire(channel)
                            },
                            monotonicMillis = clock::now,
                        )
                    Session(ref, lease, channel, connection, origin).also {
                        retained[connection] = it
                        wire(it)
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
                if (!session.isActive) return@launch
                val isConnected = session.connection.connect()
                if (!emit(Candidate(session, isConnected, clock.now()))) closeLater(session.connection)
            }
        synchronized(lock) {
            if (isDestroyed || !session.isActive) {
                job.cancel()
                closeLater(session.connection)
                return
            }
            session.isCreatorStopped = false
            creator = job
        }
        job.invokeOnCompletion {
            synchronized(lock) { session.isCreatorStopped = true }
            if (!session.isActive) closeLater(session.connection)
        }
        job.start()
    }

    private fun candidate(
        input: Candidate,
        work: MutableList<() -> Unit>,
    ): Boolean {
        val session = input.session
        if (attempt !== session) {
            retire(session, work)
            return false
        }
        attempt = null
        val isUsable = input.isConnected && session.isActive && session.connection.state == IbChannel.State.READY
        if (!isUsable) {
            retire(session, work)
            status =
                status.copy(
                    phase = ChannelPhase.UNAVAILABLE,
                    initialResult = status.initialResult.settle(false),
                    retryAt = null,
                )
            if (status.hasBeenReady && session.origin != AttemptOrigin.MANUAL_RETRY) {
                schedule(input.observedAt + 5_000, work)
            }
            return false
        }
        accepted = session
        status =
            status.copy(
                phase = ChannelPhase.READY,
                initialResult = status.initialResult.settle(true),
                hasBeenReady = true,
                retryAt = null,
            )
        synchronized(lock) { currentSession = session }
        deliverApp(session, work)
        return true
    }

    private fun schedule(
        due: Long,
        work: MutableList<() -> Unit>,
    ) {
        val target = selected ?: return
        targetLease?.takeIf { it.isActive } ?: return
        val id = ++retrySequence
        retryId = id
        status = status.copy(phase = ChannelPhase.WAITING_TO_RETRY, retryAt = due)
        work.add {
            timer =
                scope.launch {
                    clock.waitUntil(due)
                    emit(RetryDue(target.selectionId, id))
                }
        }
    }

    private fun wire(session: Session) {
        session.connection.onStateChanged = { if (it == IbChannel.State.DISCONNECTED) died(session) }
        session.connection.onCurrentApp = app@{ app ->
            val isDeliveryNeeded =
                synchronized(lock) {
                    if (!session.isActive) return@app
                    session.lastApp = IbAppObservation(session.ref, ++session.appSequence, app)
                    if (session.isAppQueued) {
                        false
                    } else {
                        session.isAppQueued = true
                        true
                    }
                }
            if (isDeliveryNeeded) emit(AppChanged(session))
        }
    }

    private fun deliverApp(
        session: Session,
        work: MutableList<() -> Unit>,
    ) {
        val observation =
            synchronized(lock) {
                session.isAppQueued = false
                if (accepted === session && session.isActive) session.lastApp else null
            } ?: return
        work.add { observers.forEach { it(observation) } }
    }

    override fun observeCurrentApp(sink: (IbAppObservation) -> Unit): AutoCloseable {
        val last =
            synchronized(lock) {
                if (isDestroyed) return AutoCloseable { }
                check(observers.size < 16) { "Too many IB subscriptions" }
                observers.add(sink)
                currentSession?.takeIf { it.isActive }?.lastApp
            }
        if (last != null) sink(last)
        return AutoCloseable { observers.remove(sink) }
    }

    override fun reportInputLoss(session: IbSessionRef) {
        val current = synchronized(lock) { currentSession?.takeIf { it.ref == session && it.isActive } } ?: return
        died(current)
    }

    override fun writer(session: IbSessionRef): IbWriterAdmission =
        synchronized(lock) {
            val current =
                currentSession?.takeIf { it.ref == session && it.isUsable() }
                    ?: return@synchronized IbWriterAdmission.Unavailable
            if (writers.size >= 8) return@synchronized IbWriterAdmission.Busy
            val writer = BoundWriter(current)
            writers.add(writer)
            IbWriterAdmission.Created(writer)
        }

    private fun Session.isUsable(): Boolean = !isDestroyed && isActive && connection.state == IbChannel.State.READY

    private class Batch(
        val deadline: Long,
    ) {
        var hasPermit = false
        var isTimedOut = false
    }

    private inner class BoundWriter(
        val session: Session,
    ) : IbWriter {
        private val operation = OperationLease()
        private var activeBatch: Batch? = null
        val isWritingInProgress: Boolean get() = activeBatch != null

        override fun availability(): IbWriterAvailability =
            synchronized(lock) {
                when {
                    !session.isUsable() -> IbWriterAvailability.SESSION_UNAVAILABLE
                    !operation.isActive -> IbWriterAvailability.WRITER_REVOKED
                    else -> IbWriterAvailability.READY
                }
            }

        override suspend fun writeBatch(
            commands: List<IbCommand>,
            timeoutMillis: Long,
        ): IbWriteResult {
            require(timeoutMillis >= 0)
            currentCoroutineContext().ensureActive()
            val batch =
                synchronized(lock) {
                    if (!session.isUsable()) return IbWriteResult.NotWritten(NoWrite.SESSION_UNAVAILABLE)
                    if (!operation.isActive) return IbWriteResult.NotWritten(NoWrite.WRITER_REVOKED)
                    check(activeBatch == null) { "An IB writer allows one in-flight batch" }
                    if (timeoutMillis == 0L) {
                        revoke()
                        return IbWriteResult.NotWritten(NoWrite.TIMED_OUT)
                    }
                    val now = clock.now()
                    val deadline = if (now > Long.MAX_VALUE - timeoutMillis) Long.MAX_VALUE else now + timeoutMillis
                    Batch(deadline).also { activeBatch = it }
                }
            val receipt =
                try {
                    session.connection.writeBatch(commands) { acquire(batch) }
                } catch (failure: Exception) {
                    release(batch)
                    throw failure
                }
            receipt.invokeOnCompletion { release(batch) }
            return try {
                awaitReceipt(batch, receipt)
            } catch (failure: Exception) {
                val abandoned = abandonPending(batch, receipt)
                revoke()
                if (abandoned == IbWriteResult.Unconfirmed) died(session)
                throw failure
            }
        }

        private fun acquire(batch: Batch): Boolean =
            synchronized(lock) {
                if (!session.isUsable()) return@synchronized false
                if (!session.target.acquire(session.channel, operation)) return@synchronized false
                // The timer may resume late while the writer is ready to admit the next frame.
                if (clock.now() >= batch.deadline) {
                    batch.isTimedOut = true
                    revokeBatch(batch)
                    return@synchronized false
                }
                batch.hasPermit = true
                true
            }

        private suspend fun awaitReceipt(
            batch: Batch,
            receipt: Deferred<IbChannel.WriteResult>,
        ): IbWriteResult =
            coroutineScope {
                val timer = async(start = CoroutineStart.UNDISPATCHED) { clock.waitUntil(batch.deadline) }
                try {
                    select {
                        receipt.onAwait { settleReceipt(batch, it) }
                        timer.onAwait {
                            val timeout = abandonPending(batch, receipt)
                            if (timeout == IbWriteResult.Unconfirmed) died(session)
                            timeout ?: settleReceipt(batch, receipt.await())
                        }
                    }
                } finally {
                    timer.cancel()
                }
            }

        private fun settleReceipt(
            batch: Batch,
            receipt: IbChannel.WriteResult,
        ): IbWriteResult {
            release(batch)
            return when (receipt) {
                is IbChannel.WriteResult.Written -> {
                    IbWriteResult.Written
                }

                is IbChannel.WriteResult.NotWritten -> {
                    IbWriteResult.NotWritten(noWriteReason(batch, receipt.noWrite))
                }

                is IbChannel.WriteResult.Failed -> {
                    died(session)
                    if (synchronized(lock) { batch.hasPermit }) {
                        IbWriteResult.Unconfirmed
                    } else {
                        IbWriteResult.NotWritten(NoWrite.SESSION_UNAVAILABLE)
                    }
                }
            }
        }

        private fun noWriteReason(
            batch: Batch,
            reason: IbChannel.WriteResult.NoWrite,
        ): NoWrite =
            when (reason) {
                IbChannel.WriteResult.NoWrite.QUEUE_FULL -> {
                    NoWrite.QUEUE_FULL
                }

                IbChannel.WriteResult.NoWrite.INVALID_BATCH -> {
                    NoWrite.INVALID_BATCH
                }

                IbChannel.WriteResult.NoWrite.UNUSABLE -> {
                    synchronized(lock) {
                        when {
                            batch.isTimedOut -> NoWrite.TIMED_OUT
                            session.isUsable() && !operation.isActive -> NoWrite.WRITER_REVOKED
                            else -> NoWrite.SESSION_UNAVAILABLE
                        }
                    }
                }
            }

        private fun abandonPending(
            batch: Batch,
            receipt: Deferred<IbChannel.WriteResult>,
        ): IbWriteResult? =
            synchronized(lock) {
                if (receipt.isCompleted) return@synchronized null
                revokeBatch(batch)
                if (batch.hasPermit) {
                    IbWriteResult.Unconfirmed
                } else {
                    val reason = if (session.isUsable()) NoWrite.TIMED_OUT else NoWrite.SESSION_UNAVAILABLE
                    IbWriteResult.NotWritten(reason)
                }
            }

        private fun revokeBatch(batch: Batch) {
            revoke()
            if (batch.hasPermit) session.target.revoke(session.channel)
        }

        private fun release(batch: Batch) {
            synchronized(lock) {
                if (activeBatch === batch) activeBatch = null
                if (activeBatch == null && !operation.isActive) writers.remove(this)
            }
        }

        override fun revoke() {
            synchronized(lock) {
                session.target.revoke(operation)
                if (activeBatch == null) writers.remove(this)
            }
        }
    }

    private fun died(session: Session) {
        val isReportNeeded =
            synchronized(lock) {
                session.target.revoke(session.channel)
                if (session.isDeadReported) {
                    false
                } else {
                    session.isDeadReported = true
                    true
                }
            }
        if (isReportNeeded) emit(Died(session, clock.now()))
        closeLater(session.connection)
    }

    private fun retire(
        session: Session,
        work: MutableList<() -> Unit>,
    ) {
        session.target.revoke(session.channel)
        work.add { closeLater(session.connection) }
    }

    private fun closeLater(connection: IbChannel) {
        synchronized(lock) {
            if (connection !in retained && connection.resourcesStopped()) return
            if (!closing.add(connection)) return
            closers.execute {
                connection.close()
                while (true) {
                    val isCreatorStopped = synchronized(lock) { retained[connection]?.isCreatorStopped != false }
                    if (isCreatorStopped && connection.resourcesStopped()) break
                    Thread.sleep(10)
                }
                synchronized(lock) {
                    retained.remove(connection)
                    closing.remove(connection)
                }
                emit(SlotReleased)
            }
        }
    }

    fun beginClose() {
        val resources =
            synchronized(lock) {
                isDestroyed = true
                writers.toList().forEach { it.revoke() }
                retained.values.toList()
            }
        resources.forEach {
            it.target.revoke(it.channel)
            closeLater(it.connection)
        }
    }

    fun destroy() {
        beginClose()
        synchronized(lock) {
            scope.coroutineContext[Job]?.cancel()
            closers.shutdown()
        }
    }

    suspend fun close(deadline: Long): CloseReport {
        destroy()
        while (true) {
            if (isStopped()) return CloseReport.Closed
            if (clock.now() >=
                deadline
            ) {
                return CloseReport.Failed("Connection.IB", synchronized(lock) { retained.size }.coerceAtLeast(1))
            }
            delay(10)
        }
    }

    private fun isStopped(): Boolean =
        synchronized(lock) {
            retained.isEmpty() &&
                writers.none { it.isWritingInProgress } &&
                scope.coroutineContext[Job]?.isCompleted == true &&
                closers.isTerminated
        }

    suspend fun awaitStopped() {
        while (!isStopped()) delay(10)
    }
}
