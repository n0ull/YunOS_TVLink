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
 * after desync the next frame start is unknowable. A frame that was read whole is delivered
 * raw; body decoding belongs to the holder, and unknown packet ids stay raw frames instead of
 * failures, so one garbled packet cannot tear down a healthy session. During the handshake a
 * login body that fails to decode is skipped and the next frame is read instead.
 */
class IdcTransport(
    private val host: String,
    private val port: Int,
    private val onFrame: (IdcCodec.Frame) -> Unit = {},
    private val onStopped: () -> Unit = {},
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) : AutoCloseable {
    sealed interface WriteResult {
        data class Written(
            val completedAtMillis: Long,
        ) : WriteResult

        data class NotWritten(
            val reason: String,
        ) : WriteResult

        data class Failed(
            val reason: String,
        ) : WriteResult
    }

    private class WriteTask(
        val result: CompletableDeferred<WriteResult>,
        private val releaseSlot: () -> Unit,
        private val write: () -> WriteResult,
    ) : Runnable {
        private val settled = AtomicBoolean()

        override fun run() {
            var outcome: WriteResult = WriteResult.Failed("Stopped")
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
    private val stoppedNotified = AtomicBoolean()

    private var socket: Socket? = null

    @Volatile
    private var connKey = IdcConst.UNASSIGNED_KEY
    private var writer: ThreadPoolExecutor? = null
    private var retiredWriter: ThreadPoolExecutor? = null
    private var readerThread: Thread? = null
    private var isSessionStarted = false

    @Volatile
    var isOpen: Boolean = false
        private set

    fun connectAndLogin(
        timeoutMs: Int,
        loginType: IdcLoginType,
        startSession: Boolean = true,
    ): IdcDeviceInfo? {
        try {
            val established = Socket()
            // Publish the socket before connecting so close() from another thread can abort the attempt.
            socket = established
            established.connect(InetSocketAddress(host, port), timeoutMs)
            established.tcpNoDelay = true
            established.soTimeout = timeoutMs
            val output = established.getOutputStream()
            output.write(IdcCodec.encodeLogin(loginType))
            output.flush()
            val info = awaitLoginResponse(timeoutMs) ?: return fail()
            connKey = info.connKey
            established.soTimeout = 0
            isOpen = true
            if (startSession) {
                startSessionThreads(established)
            }
            return info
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

    /**
     * Queues one frame for the single writer thread. [management] writes draw on the small
     * reserved quota instead of the ordinary one. [permission] is checked at write time.
     */
    fun enqueue(
        packetId: Int,
        body: ByteArray,
        management: Boolean = false,
        permission: () -> Boolean = { true },
    ): CompletableDeferred<WriteResult> {
        val result = CompletableDeferred<WriteResult>()
        val slots = if (management) managementWrites else ordinaryWrites
        val sendExecutor =
            synchronized(lifecycleLock) {
                if (!isOpen || !isSessionStarted) null else writer
            } ?: run {
                result.complete(WriteResult.NotWritten("ClosedOrNotEstablished"))
                return result
            }
        if (!slots.tryAcquire()) {
            result.complete(WriteResult.NotWritten("QueueFull"))
            return result
        }
        val payload = body.copyOf()
        val task =
            WriteTask(result, { slots.release() }) {
                val isPermitted = !result.isCancelled && permission()
                val outcome =
                    if (!isPermitted) {
                        WriteResult.NotWritten("Revoked")
                    } else {
                        writeFrame(packetId, payload)
                    }
                outcome
            }
        try {
            sendExecutor.execute(task)
        } catch (_: RejectedExecutionException) {
            task.discard()
        }
        return result
    }

    /** Waits (bounded) for the reader and writer threads to actually exit. */
    fun awaitStopped(timeoutMs: Long): Boolean {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        val currentThread = Thread.currentThread()
        val reader =
            synchronized(lifecycleLock) { readerThread }
        if (reader != null && reader !== currentThread && reader.isAlive) {
            val remainingMs = remainingMillis(deadlineNanos)
            if (remainingMs > 0) reader.join(remainingMs)
        }
        val sendExecutor =
            synchronized(lifecycleLock) { writer ?: retiredWriter }
        val isWriterStopped =
            sendExecutor?.awaitTermination(remainingMillis(deadlineNanos).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                ?: true
        val isReaderStopped = reader == null || !reader.isAlive || reader === currentThread
        return isReaderStopped && isWriterStopped
    }

    override fun close() {
        val sendExecutor: ThreadPoolExecutor?
        val currentSocket: Socket?
        synchronized(lifecycleLock) {
            if (!isOpen && socket == null && writer == null) return
            isOpen = false
            sendExecutor = writer
            retiredWriter = writer ?: retiredWriter
            writer = null
            currentSocket = socket
            socket = null
        }
        // Queued writes are discarded as not written; the socket close unblocks the reader.
        sendExecutor?.shutdownNow()?.forEach { queued -> (queued as? WriteTask)?.discard() }
        runCatching { currentSocket?.close() }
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
            close()
            WriteResult.Failed(error.javaClass.simpleName)
        }
    }

    private fun startSessionThreads(established: Socket) {
        val sendExecutor =
            ThreadPoolExecutor(
                1,
                1,
                0,
                TimeUnit.MILLISECONDS,
                ArrayBlockingQueue(ORDINARY_WRITE_QUOTA + MANAGEMENT_WRITE_QUOTA),
            ) { runnable -> Thread(runnable, "idc-send").apply { isDaemon = true } }
        val reader =
            Thread({ runReaderLoop(established) }, "idc-reader").apply { isDaemon = true }
        synchronized(lifecycleLock) {
            writer = sendExecutor
            readerThread = reader
            isSessionStarted = true
        }
        reader.start()
    }

    private fun runReaderLoop(established: Socket) {
        try {
            val reader = IdcCodec.FrameReader(established.getInputStream())
            while (isOpen) {
                // A null frame means EOF or a lost frame boundary: the session is gone.
                val frame = reader.readFrame() ?: break
                onFrame(frame)
            }
        } catch (_: Exception) {
            // Socket closed or IO error: fall through to the stopped notification.
        } finally {
            close()
            if (stoppedNotified.compareAndSet(false, true)) onStopped()
        }
    }

    private fun awaitLoginResponse(timeoutMs: Int): IdcDeviceInfo? {
        val established = socket ?: return null
        val reader = IdcCodec.FrameReader(established.getInputStream())
        val deadlineNanos = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
        var response: LoginResponse? = null
        while (response == null && System.nanoTime() < deadlineNanos) {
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
            rcsVersion = loginResponse.ver,
            connKey = loginResponse.connKey,
            projectionPort = IdcCodec.decodeProjectionPort(loginResponse.ddhParams),
        )
    }

    private fun remainingMillis(deadlineNanos: Long): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L

    private fun fail(): IdcDeviceInfo? {
        close()
        return null
    }

    private companion object {
        const val ORDINARY_WRITE_QUOTA = 64
        const val MANAGEMENT_WRITE_QUOTA = 2
    }
}
