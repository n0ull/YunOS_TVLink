package app.tvlink.protocol

import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred

/**
 * The actual endpoints of an accepted session socket. [localHost]/[remoteHost] are the
 * canonical, zone-stripped text form for source comparison and for URLs handed to the TV;
 * [localBindHost]/[remoteDialHost] keep an IPv6 `%zone` so a later dial/bind on that
 * interface works for link-local peers. [isIpv6] describes the remote (TV) address
 * family, which the local address shares on a LAN link.
 */
data class SessionEndpoints(
    val localHost: String,
    val remoteHost: String,
    val isIpv6: Boolean,
    val localBindHost: String = localHost,
    val remoteDialHost: String = remoteHost,
)

data class IdcDeviceInfo(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val uuid: String = "",
    val os: String = "",
    val osVer: String = "",
    val udpPort: Int = 0,
    val ddhParams: Map<String, ByteArray> = emptyMap(),
    val rcsVersion: Int? = null,
    val connKey: Int = 0,
    val projectionPort: Int? = null,
)

/**
 * Blocking IDC socket owned by whoever holds this transport.
 *
 * The handshake runs with a socket timeout so it cannot block forever; once logged in the
 * timeout is cleared because an idle steady-state link is normal, not a failure. After login
 * the transport owns a single writer thread (FIFO, ordinary quota 64 plus management quota 2
 * so heartbeats are not starved by a business burst) and a reader thread. Every write is
 * stamped with the session connKey at write time, and [enqueue]'s permission is only evaluated
 * when the packet is actually written, so a revocation that lands while the packet waits in
 * the queue still keeps it off the wire. Closing discards queued writes as not written.
 *
 * The reader reports a lost frame boundary (bad magic or out-of-range total) as session loss:
 * after desync the next frame start is unknowable. Heartbeat echoes stay in the transport.
 * Other complete frames are delivered raw, so a garbled business packet cannot tear down a
 * healthy session. A login body that fails to decode is skipped during the handshake.
 */
class IdcTransport internal constructor(
    private val host: String,
    private val port: Int,
    private val onFrame: (IdcCodec.Frame) -> Unit,
    private val onStopped: () -> Unit,
    private val monotonicMillis: () -> Long,
    private val heartbeatIntervalMillis: Long,
) : AutoCloseable {
    constructor(
        host: String,
        port: Int,
        onFrame: (IdcCodec.Frame) -> Unit = {},
        onStopped: () -> Unit = {},
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) : this(host, port, onFrame, onStopped, monotonicMillis, HEARTBEAT_INTERVAL_MS)

    /**
     * Settlement of one write, in three states: [Written] is certain to have reached the
     * wire, [NotWritten] is certain never to have been written (revoked before the write,
     * queue full, oversized here, or the session already closed), and [Uncertain] covers a
     * write that failed or timed out while it may already be on the wire. An [Uncertain]
     * outcome must never be replayed automatically.
     */
    sealed interface WriteResult {
        data class Written(
            val completedAtMillis: Long,
        ) : WriteResult

        data class NotWritten(
            val reason: String,
        ) : WriteResult

        data class Uncertain(
            val reason: String,
        ) : WriteResult
    }

    /**
     * SYN state of one module instance, owned by DeviceLink and consulted by the single
     * writer thread at execution time. [isWritten] flips only after this transport has
     * actually written the instance's VConnSyn, so a task revoked before writing leaves it
     * false for the next queued task to compensate, while a task whose SYN write already
     * started can never cause a second SYN.
     */
    class ModuleSynState {
        @Volatile
        var isWritten: Boolean = false
            internal set
    }

    private class WriteTask(
        val result: CompletableDeferred<WriteResult>,
        private val releaseSlot: () -> Unit,
        private val write: () -> WriteResult,
    ) : Runnable {
        private val settled = AtomicBoolean()

        override fun run() {
            var outcome: WriteResult = WriteResult.Uncertain("Stopped")
            try {
                outcome = write()
            } finally {
                settle()
                result.complete(outcome)
            }
        }

        fun discard() {
            settle()
            result.complete(WriteResult.NotWritten("Closed"))
        }

        private fun settle() {
            if (settled.compareAndSet(false, true)) releaseSlot()
        }
    }

    private val lifecycleLock = Any()
    private val sendLock = Any()
    private val ordinaryWrites = Semaphore(ORDINARY_WRITE_QUOTA)
    private val managementWrites = Semaphore(MANAGEMENT_WRITE_QUOTA)
    private val heartbeat =
        IdcHeartbeat(monotonicMillis) { sequence, permission ->
            enqueue(
                IdcConst.ID_HEARTBEAT,
                IdcCodec.encodeHeartbeatBody(sequence),
                management = true,
                permission = permission,
            )
        }

    private var socket: Socket? = null
    private var isTerminated = false

    @Volatile
    private var connKey = IdcConst.UNASSIGNED_KEY
    private var writer: ThreadPoolExecutor? = null
    private var readerThread: Thread? = null
    private var heartbeatThread: Thread? = null

    @Volatile
    var isOpen: Boolean = false
        private set

    @Volatile
    private var acceptedEndpoints: SessionEndpoints? = null

    /**
     * The accepted socket's actual local and remote endpoints, or null while this transport
     * has no live session. Captured from the admitted socket at login, never from the
     * configured dial string, so a loopback alias in tests reports the real address.
     */
    fun sessionEndpoints(): SessionEndpoints? = if (isOpen) acceptedEndpoints else null

    fun connectAndLogin(
        timeoutMs: Int,
        loginType: IdcLoginType,
        startSession: Boolean = true,
        permission: () -> Boolean = { true },
    ): IdcDeviceInfo? {
        val deadline = HandshakeDeadline(timeoutMs)
        val established = Socket()
        val ownsSocket =
            synchronized(lifecycleLock) {
                if (isTerminated || socket != null || !permission()) {
                    false
                } else {
                    // Admission publishes this exact socket so a concurrent close can abort it.
                    socket = established
                    true
                }
            }
        if (!ownsSocket) {
            runCatching { established.close() }
            return null
        }
        try {
            val endpoint = InetSocketAddress(host, port)
            val connectTimeout = deadline.remainingMillis()
            if (!permission()) return fail()
            established.connect(endpoint, connectTimeout)
            established.tcpNoDelay = true
            val output = established.getOutputStream()
            output.write(IdcCodec.encodeLogin(loginType))
            output.flush()
            val info = awaitLoginResponse(established, deadline) ?: return fail()
            established.soTimeout = 0
            val isAccepted =
                synchronized(lifecycleLock) {
                    if (isTerminated || !permission() || !deadline.hasTime()) {
                        false
                    } else {
                        connKey = info.connKey
                        acceptedEndpoints =
                            SessionEndpoints(
                                localHost = IpAddresses.canonical(established.localAddress),
                                remoteHost = IpAddresses.canonical(established.inetAddress),
                                isIpv6 = established.inetAddress is java.net.Inet6Address,
                                localBindHost = IpAddresses.endpointHost(established.localAddress),
                                remoteDialHost = IpAddresses.endpointHost(established.inetAddress),
                            )
                        isOpen = true
                        if (startSession) startSessionThreads(established)
                        true
                    }
                }
            return if (isAccepted) info else fail()
        } catch (_: Exception) {
            return fail()
        }
    }

    /** One DETECT login, then immediate close: discovery needs the device info, not a session. */
    fun detect(timeoutMs: Int): IdcDeviceInfo? {
        val info = connectAndLogin(timeoutMs, IdcLoginType.DETECT, startSession = false)
        close()
        return info
    }

    /** Sends one probe with separate write and echo budgets. A false result leaves closing to the holder. */
    suspend fun ping(timeoutMillis: Long = 3_000): Boolean = isOpen && heartbeat.ping(timeoutMillis)

    /** One frame of a multi-frame write; the frames of one call share a single FIFO task. */
    data class PendingFrame(
        val packetId: Int,
        val body: ByteArray,
    )

    /**
     * Queues one frame for the single writer thread. [management] writes draw on the small
     * reserved quota instead of the ordinary one. [permission] is checked at write time.
     */
    fun enqueue(
        packetId: Int,
        body: ByteArray,
        management: Boolean = false,
        permission: () -> Boolean = { true },
    ): CompletableDeferred<WriteResult> = enqueueFrames(listOf(PendingFrame(packetId, body)), management, permission)

    /** VConn packet ids that only the module-write path may emit; the generic command path refuses them. */
    fun isVConnPacket(packetId: Int): Boolean =
        packetId == IdcConst.ID_VCONN_SYN || packetId == IdcConst.ID_VCONN_DATA || packetId == IdcConst.ID_VCONN_FIN

    /**
     * Queues several frames as one FIFO task. [permission] is re-checked before every frame.
     * One ordinary quota slot covers the whole task, released when the task settles or is
     * discarded. VConn packet ids are refused here: they must go through [enqueueModuleData],
     * which owns the SYN edge, never the generic command entry.
     */
    fun enqueueFrames(
        frames: List<PendingFrame>,
        management: Boolean = false,
        permission: () -> Boolean = { true },
    ): CompletableDeferred<WriteResult> {
        if (frames.any { isVConnPacket(it.packetId) }) {
            return CompletableDeferred(WriteResult.NotWritten("VConnModuleOnly"))
        }
        if (frames.isEmpty()) {
            return CompletableDeferred(WriteResult.NotWritten("EmptyWrite"))
        }
        val payloads = frames.map { it.packetId to it.body.copyOf() }
        return enqueueTask(management) task@{
            var outcome: WriteResult = WriteResult.Written(monotonicMillis())
            var index = 0
            while (index < payloads.size && outcome is WriteResult.Written) {
                val frame = payloads[index]
                outcome =
                    if (permission()) {
                        writeFrame(frame.first, frame.second)
                    } else if (index == 0) {
                        WriteResult.NotWritten("Revoked")
                    } else {
                        WriteResult.Uncertain("RevokedAfterPartialWrite")
                    }
                index++
            }
            outcome
        }
    }

    /**
     * Queues one module payload as a single FIFO task whose SYN edge is settled at execution
     * time, on the writer thread. Permission is checked first: a task revoked before it runs
     * writes zero frames and leaves [synState] untouched, so the next queued task for the same
     * instance still sends the SYN when its own turn comes. When permission holds and the SYN
     * has not been written yet, the SYN is written first and [synState] flips only after that
     * write lands; a revocation landing after the SYN but before the data leaves the payload
     * [WriteResult.NotWritten] while the SYN stays consumed, so no later task repeats it.
     */
    fun enqueueModuleData(
        moduleId: Int,
        payload: ByteArray,
        permission: () -> Boolean = { true },
        synState: ModuleSynState,
    ): CompletableDeferred<WriteResult> {
        val payloadCopy = payload.copyOf()
        val synBody = IdcCodec.encodeVConnSynBody(moduleId)
        val dataBody = IdcCodec.encodeVConnDataBody(moduleId, payloadCopy)
        return enqueueTask(management = false) {
            if (!permission()) {
                WriteResult.NotWritten("Revoked")
            } else {
                var outcome: WriteResult = WriteResult.Written(monotonicMillis())
                if (!synState.isWritten) {
                    outcome = writeFrame(IdcConst.ID_VCONN_SYN, synBody)
                    if (outcome is WriteResult.Written) {
                        synState.isWritten = true
                    }
                }
                if (outcome is WriteResult.Written) {
                    outcome =
                        if (permission()) {
                            writeFrame(IdcConst.ID_VCONN_DATA, dataBody)
                        } else {
                            WriteResult.NotWritten("Revoked")
                        }
                }
                outcome
            }
        }
    }

    /** Queues one FIFO task on the writer thread; quota and lifecycle refusals settle as NotWritten. */
    private fun enqueueTask(
        management: Boolean,
        write: () -> WriteResult,
    ): CompletableDeferred<WriteResult> {
        val result = CompletableDeferred<WriteResult>()
        val slots = if (management) managementWrites else ordinaryWrites
        val sendExecutor =
            synchronized(lifecycleLock) {
                if (isOpen) writer else null
            } ?: run {
                result.complete(WriteResult.NotWritten("ClosedOrNotEstablished"))
                return result
            }
        if (!slots.tryAcquire()) {
            result.complete(WriteResult.NotWritten("QueueFull"))
            return result
        }
        val task =
            WriteTask(
                result,
                { slots.release() },
                {
                    if (result.isCancelled) {
                        WriteResult.NotWritten("Revoked")
                    } else {
                        write()
                    }
                },
            )
        try {
            sendExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
            task.discard()
        }
        return result
    }

    /** Waits (bounded) for the reader, heartbeat and writer threads to actually exit. */
    fun awaitStopped(timeoutMs: Long): Boolean {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        val (reader, heartbeats, sendExecutor) =
            synchronized(lifecycleLock) { Triple(readerThread, heartbeatThread, writer) }
        val isReaderStopped = joinBounded(reader, deadlineNanos)
        val isHeartbeatStopped = joinBounded(heartbeats, deadlineNanos)
        val isWriterStopped =
            sendExecutor?.awaitTermination(remainingMillis(deadlineNanos).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                ?: true
        return isReaderStopped && isHeartbeatStopped && isWriterStopped
    }

    override fun close() {
        val sendExecutor: ThreadPoolExecutor?
        val currentSocket: Socket?
        val heartbeats: Thread?
        synchronized(lifecycleLock) {
            if (isTerminated) return
            isTerminated = true
            isOpen = false
            acceptedEndpoints = null
            sendExecutor = writer
            currentSocket = socket
            socket = null
            heartbeats = heartbeatThread
        }
        runCatching { currentSocket?.close() }
        heartbeats?.takeUnless { it === Thread.currentThread() }?.interrupt()
        sendExecutor?.shutdownNow()?.forEach { queued -> (queued as? WriteTask)?.discard() }
        heartbeat.stopped()
    }

    private fun writeFrame(
        packetId: Int,
        body: ByteArray,
    ): WriteResult {
        val currentSocket =
            synchronized(lifecycleLock) { if (isOpen) socket else null }
                ?: return WriteResult.NotWritten("Closed")
        return try {
            val frame = IdcCodec.encodeFrame(packetId, connKey, body)
            synchronized(sendLock) {
                currentSocket.getOutputStream().write(frame)
                currentSocket.getOutputStream().flush()
            }
            WriteResult.Written(monotonicMillis())
        } catch (error: Exception) {
            // The frame may already be partly on the wire; the caller must not replay it.
            close()
            WriteResult.Uncertain(error.javaClass.simpleName)
        }
    }

    private fun startSessionThreads(established: Socket) {
        writer =
            ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(ORDINARY_WRITE_QUOTA + MANAGEMENT_WRITE_QUOTA),
            ) { runnable -> Thread(runnable, "idc-send").apply { isDaemon = true } }
        // Start under the lifecycle lock so close cannot miss a thread about to start.
        readerThread =
            Thread({ runReaderLoop(established) }, "idc-reader").apply {
                isDaemon = true
                start()
            }
        heartbeatThread =
            Thread({ runHeartbeatLoop() }, "idc-heartbeat").apply {
                isDaemon = true
                start()
            }
    }

    private fun runReaderLoop(established: Socket) {
        try {
            val reader = IdcCodec.FrameReader(established.getInputStream())
            while (isOpen) {
                // A null frame means EOF or a lost frame boundary: the session is gone.
                val frame = reader.readFrame() ?: break
                if (frame.packetId == IdcConst.ID_HEARTBEAT) {
                    IdcCodec.decodeHeartbeatSequence(frame.body)?.let(heartbeat::acknowledge)
                } else {
                    onFrame(frame)
                }
            }
        } catch (_: Exception) {
            // Socket closed or IO error: fall through to the stopped notification.
        } finally {
            close()
            onStopped()
        }
    }

    private fun runHeartbeatLoop() {
        try {
            while (isOpen) {
                Thread.sleep(heartbeatIntervalMillis)
                if (!isOpen) return
                if (!heartbeat.beat()) {
                    close()
                    return
                }
            }
        } catch (_: InterruptedException) {
            // Closing wakes the heartbeat thread so it cannot keep a slot occupied for a full interval.
        }
    }

    private fun awaitLoginResponse(
        established: Socket,
        deadline: HandshakeDeadline,
    ): IdcDeviceInfo? {
        val reader = IdcCodec.FrameReader(deadline.input(established))
        var response: LoginResponse? = null
        while (response == null && deadline.hasTime()) {
            // Frame boundary already proven by the reader; a body that fails to decode leaves
            // response null and the loop reads the next frame, so one garbled packet from the
            // TV does not tear down a healthy handshake. A null frame ends the loop below.
            val frame = reader.readFrame() ?: break
            val isLoginResponse = frame.packetId == IdcConst.ID_LOGIN_RESP
            if (isLoginResponse) {
                response =
                    try {
                        IdcCodec.decodeLoginResponse(frame.body)
                    } catch (_: Exception) {
                        null
                    }
            }
        }
        val loginResponse = response ?: return null
        return IdcDeviceInfo(
            ip = host,
            name = loginResponse.devName,
            model = loginResponse.devModel,
            uuid = loginResponse.devUuid,
            os = loginResponse.devOs,
            osVer = loginResponse.devOsVer,
            udpPort = loginResponse.udpPort,
            ddhParams = loginResponse.ddhParams,
            // A login ver of 0 reports no rcs version; a positive value is the reported
            // version even when it falls below the screenshot gate.
            rcsVersion = loginResponse.ver.takeIf { it > 0 },
            connKey = loginResponse.connKey,
            projectionPort = IdcCodec.decodeProjectionPort(loginResponse.ddhParams),
        )
    }

    private fun remainingMillis(deadlineNanos: Long): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L

    private fun joinBounded(
        thread: Thread?,
        deadlineNanos: Long,
    ): Boolean {
        if (thread == null || thread === Thread.currentThread()) return true
        val remainingMs = remainingMillis(deadlineNanos)
        if (remainingMs > 0) thread.join(remainingMs)
        return !thread.isAlive
    }

    private fun fail(): IdcDeviceInfo? {
        close()
        return null
    }

    private companion object {
        const val ORDINARY_WRITE_QUOTA = 64
        const val MANAGEMENT_WRITE_QUOTA = 2
        const val HEARTBEAT_INTERVAL_MS = 20_000L
    }
}
