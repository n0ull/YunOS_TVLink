package app.tvlink.protocol

import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Blocking IB socket owned by whoever holds this transport.
 *
 * The handshake order is fixed: HELLO, then MODULEINFO with an empty body, then CHANGETYPE
 * "[32]". The socket timeout covers the handshake only and is cleared once the session is
 * ready, because an idle steady-state link is normal. Batches go through a single writer
 * thread (bounded queue): a batch revoked before its first frame writes nothing and leaves
 * the session usable, while a batch revoked after some frames already reached the TV closes
 * the session instead of leaving the TV in an unknown half-pressed state. Keepalive frames
 * bypass that queue but share the send lock, so bytes never interleave.
 */
class IbTransport internal constructor(
    private val host: String,
    private val port: Int,
    private val onStopped: () -> Unit,
    private val monotonicMillis: () -> Long,
    private val firstKeepaliveDelayMillis: Long,
    private val keepaliveIntervalMillis: Long,
) : IbChannel {
    constructor(
        host: String,
        port: Int,
        onStopped: () -> Unit = {},
        monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) : this(host, port, onStopped, monotonicMillis, FIRST_KEEPALIVE_DELAY_MS, KEEPALIVE_INTERVAL_MS)

    private class WriteTask(
        val frames: List<IbCodec.Frame>,
        private val permission: () -> Boolean,
        private val result: CompletableDeferred<IbWriteResult>,
        private val onSettled: () -> Unit,
        private val sendFrame: (type: Int, body: ByteArray, permission: () -> Boolean) -> Boolean,
        private val onPartialFailure: () -> Unit,
        private val completedAtMillis: () -> Long,
    ) : Runnable {
        private val settled = AtomicBoolean()
        private var completedFrames = 0

        override fun run() {
            var outcome: IbWriteResult = IbWriteResult.Failed(0, "Stopped")
            try {
                outcome = writeFrames()
            } catch (error: Exception) {
                outcome = IbWriteResult.Failed(completedFrames, error.javaClass.simpleName)
                onPartialFailure()
            } finally {
                finish(outcome)
            }
        }

        private fun writeFrames(): IbWriteResult {
            for ((type, bytes) in frames) {
                val isFrameWritten = sendFrame(type, bytes) { result.isActive && permission() }
                if (!isFrameWritten) {
                    if (completedFrames == 0) {
                        return IbWriteResult.NotWritten("Revoked", IbWriteResult.NoWrite.UNUSABLE)
                    }
                    onPartialFailure()
                    return IbWriteResult.Failed(completedFrames, "Revoked")
                }
                completedFrames++
            }
            return IbWriteResult.Written(completedFrames, completedAtMillis())
        }

        fun finish(outcome: IbWriteResult) {
            if (!settled.compareAndSet(false, true)) return
            onSettled()
            result.complete(outcome)
        }
    }

    private val lifecycleLock = Any()
    private val sendLock = Any()
    private val isTerminated = AtomicBoolean()
    private val isEstablished = AtomicBoolean()
    private val stoppedNotified = AtomicBoolean()
    private val unansweredKeepalives = AtomicInteger()
    private val reserve = Random().nextInt()

    private var socket: Socket? = null
    private var output: OutputStream? = null
    private var frameReader: IbFrameReader? = null
    private var helloId = 0
    private var sendExecutor: ThreadPoolExecutor? = null
    private var readerThread: Thread? = null
    private var keepaliveThread: Thread? = null
    private var pendingWrites = 0

    @Volatile
    override var isOpen: Boolean = false
        private set

    @Volatile
    var versionCode: Int? = null
        private set

    override fun connect(
        timeoutMs: Int,
        permission: () -> Boolean,
    ): IbSessionInfo? =
        try {
            val deadline = HandshakeDeadline(timeoutMs)
            val ownedSocket = openSocket(deadline, permission) ?: return failConnect()
            val reader = IbFrameReader(deadline.input(ownedSocket))
            val hello = readHello(reader) ?: return failConnect()
            if (!deadline.hasTime() || !permission()) return failConnect()
            if (!announceDefaultMode()) return failConnect()
            if (!publishSession(ownedSocket, deadline, permission)) return failConnect()
            startReader()
            startKeepalive()
            val info =
                IbSessionInfo(
                    versionText = hello.version,
                    versionCode = versionCode,
                    sessionId = helloId,
                )
            if (isOpen) info else failConnect()
        } catch (_: IOException) {
            failConnect()
        }

    /** Admission publishes the socket so close() can abort the same socket during the handshake. */
    private fun openSocket(
        deadline: HandshakeDeadline,
        permission: () -> Boolean,
    ): Socket? {
        val ownedSocket = Socket()
        val isPublishableSocket =
            synchronized(lifecycleLock) {
                if (isTerminated.get() || socket != null || !permission()) {
                    false
                } else {
                    socket = ownedSocket
                    true
                }
            }
        if (!isPublishableSocket) {
            runCatching { ownedSocket.close() }
            return null
        }
        return try {
            val endpoint = InetSocketAddress(host, port)
            val connectTimeout = deadline.remainingMillis()
            if (!permission()) return null
            ownedSocket.connect(endpoint, connectTimeout)
            ownedSocket.tcpNoDelay = true
            synchronized(lifecycleLock) {
                if (isTerminated.get()) {
                    null
                } else {
                    output = ownedSocket.getOutputStream()
                    ownedSocket
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Runs the HELLO exchange and records the signed sid and parsed version code. */
    private fun readHello(reader: IbFrameReader): IbHello? {
        if (!sendFrameDirect(IbConst.REQ_HELLO, ByteArray(0))) return null
        val helloFrame = reader.readFrame() ?: return null
        val isHelloResponse = helloFrame.type == (IbConst.RSP_MASK or IbConst.REQ_HELLO)
        if (!isHelloResponse) return null
        val hello = IbCodec.parseHello(helloFrame.body) ?: return null
        helloId = hello.sessionId.toInt()
        versionCode = IbCodec.parseVer(hello.version)
        return hello
    }

    /** Sends the fixed post-HELLO frames: empty MODULEINFO, then CHANGETYPE default mode. */
    private fun announceDefaultMode(): Boolean {
        if (!sendFrameDirect(IbConst.REQ_MODULEINFO, ByteArray(0))) return false
        val defaultModeBody = IbCodec.changeTypeCommand(IbConst.CHANGETYPE_DEFAULT).body.toByteArray(Charsets.UTF_8)
        return sendFrameDirect(IbConst.REQ_CHANGETYPE, defaultModeBody)
    }

    /** Clears the handshake timeout and starts accepting batches on the writer thread. */
    private fun publishSession(
        ownedSocket: Socket,
        deadline: HandshakeDeadline,
        permission: () -> Boolean,
    ): Boolean {
        ownedSocket.soTimeout = 0
        val reader = IbFrameReader(ownedSocket.getInputStream())
        return synchronized(lifecycleLock) {
            if (isTerminated.get() || !permission() || !deadline.hasTime()) {
                false
            } else {
                frameReader = reader
                sendExecutor =
                    ThreadPoolExecutor(
                        1,
                        1,
                        0,
                        TimeUnit.MILLISECONDS,
                        ArrayBlockingQueue(WRITE_QUEUE_CAPACITY),
                    ) { runnable -> Thread(runnable, "ib-send").apply { isDaemon = true } }
                isOpen = true
                isEstablished.set(true)
                true
            }
        }
    }

    override fun writeBatch(
        commands: List<IbCommand>,
        permission: () -> Boolean,
    ): Deferred<IbWriteResult> {
        val frames = IbCodec.encodeBatch(commands)
        if (frames == null) {
            return CompletableDeferred(IbWriteResult.NotWritten("InvalidBatch", IbWriteResult.NoWrite.INVALID_BATCH))
        }

        val result = CompletableDeferred<IbWriteResult>()
        synchronized(lifecycleLock) {
            val executor = sendExecutor
            val isUsableSession = !isTerminated.get() && isOpen && executor != null
            if (!isUsableSession) {
                result.complete(IbWriteResult.NotWritten("Unavailable", IbWriteResult.NoWrite.UNUSABLE))
                return result
            }
            if (pendingWrites >= WRITE_QUEUE_CAPACITY) {
                result.complete(IbWriteResult.NotWritten("QueueFull", IbWriteResult.NoWrite.QUEUE_FULL))
                return result
            }
            pendingWrites++
            val task =
                WriteTask(
                    frames = frames,
                    permission = permission,
                    result = result,
                    onSettled = {
                        synchronized(lifecycleLock) { pendingWrites-- }
                    },
                    sendFrame = { type, body, framePermission -> sendFrameDirect(type, body, framePermission) },
                    onPartialFailure = { close() },
                    completedAtMillis = monotonicMillis,
                )
            try {
                executor.execute(task)
            } catch (_: RejectedExecutionException) {
                task.finish(IbWriteResult.NotWritten("Closed", IbWriteResult.NoWrite.UNUSABLE))
            }
        }
        return result
    }

    /** Waits (bounded) for the reader, keepalive and writer threads to actually exit. */
    fun awaitStopped(timeoutMs: Long): Boolean {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        val captured =
            synchronized(lifecycleLock) {
                Triple(readerThread, keepaliveThread, sendExecutor)
            }
        val (reader, keepalive, executor) = captured
        val isReaderStopped = joinBounded(reader, deadlineNanos)
        val isKeepaliveStopped = joinBounded(keepalive, deadlineNanos)
        val remainingMs = remainingMillis(deadlineNanos).coerceAtLeast(0)
        val isWriterStopped = executor?.awaitTermination(remainingMs, TimeUnit.MILLISECONDS) ?: true
        val isQueueDrained = synchronized(lifecycleLock) { pendingWrites == 0 }
        val areThreadsStopped = isReaderStopped && isKeepaliveStopped
        return areThreadsStopped && isWriterStopped && isQueueDrained
    }

    private fun joinBounded(
        thread: Thread?,
        deadlineNanos: Long,
    ): Boolean {
        if (thread == null || thread === Thread.currentThread()) return true
        val remainingMs = remainingMillis(deadlineNanos)
        if (remainingMs > 0) thread.join(remainingMs)
        return !thread.isAlive
    }

    override fun close() {
        val executor: ThreadPoolExecutor?
        val ownedSocket: Socket?
        val keepalive: Thread?
        synchronized(lifecycleLock) {
            if (isTerminated.get()) return
            isTerminated.set(true)
            isOpen = false
            // Keep the executor reachable until a writer delivering its receipt has exited.
            executor = sendExecutor
            ownedSocket = socket
            socket = null
            output = null
            keepalive = keepaliveThread
        }
        runCatching { ownedSocket?.close() }
        executor?.shutdownNow()?.filterIsInstance<WriteTask>()?.forEach { queued ->
            queued.finish(IbWriteResult.NotWritten("Closed", IbWriteResult.NoWrite.UNUSABLE))
        }
        keepalive?.interrupt()
    }

    private fun failConnect(): IbSessionInfo? {
        close()
        return null
    }

    private fun sendFrameDirect(
        type: Int,
        body: ByteArray,
        permission: () -> Boolean = { true },
    ): Boolean =
        synchronized(sendLock) {
            val stream =
                synchronized(lifecycleLock) {
                    if (isTerminated.get()) null else output
                } ?: return false
            if (!permission()) return false
            stream.write(IbCodec.encodeFrame(type, body, reserve, helloId))
            stream.flush()
            true
        }

    private fun startReader() {
        synchronized(lifecycleLock) {
            if (isTerminated.get() || frameReader == null) return
            readerThread =
                Thread({ runReaderLoop() }, "ib-reader").apply {
                    isDaemon = true
                    start()
                }
        }
    }

    private fun runReaderLoop() {
        try {
            val reader = synchronized(lifecycleLock) { frameReader } ?: return
            while (isOpen) {
                // A null frame means EOF or a lost frame boundary: the session is gone.
                val frame = reader.readFrame() ?: break
                if (frame.type == (IbConst.RSP_MASK or IbConst.REQ_KEEPALIVE)) {
                    // IB has no heartbeat sequence number. A late reply proves liveness for this session.
                    unansweredKeepalives.set(0)
                }
            }
        } catch (_: Exception) {
            // Socket closed or IO error: fall through to the stopped notification.
        } finally {
            close()
            notifyStoppedIfEstablished()
        }
    }

    private fun startKeepalive() {
        synchronized(lifecycleLock) {
            if (isTerminated.get() || !isOpen) return
            keepaliveThread =
                Thread({ runKeepaliveLoop() }, "ib-keepalive").apply {
                    isDaemon = true
                    start()
                }
        }
    }

    private fun runKeepaliveLoop() {
        try {
            Thread.sleep(firstKeepaliveDelayMillis)
            while (isOpen) {
                // Count before writing so a fast reply cannot be lost between flush and increment.
                if (unansweredKeepalives.getAndIncrement() >= MAX_UNANSWERED_KEEPALIVES) return
                if (!sendFrameDirect(IbConst.REQ_KEEPALIVE, ByteArray(0))) break
                Thread.sleep(keepaliveIntervalMillis)
            }
        } catch (_: InterruptedException) {
            // close() interrupted the sleep because the session is ending anyway.
        } catch (_: Exception) {
            // A failed keepalive write means the socket is gone: close falls through below.
        } finally {
            close()
            notifyStoppedIfEstablished()
        }
    }

    private fun notifyStoppedIfEstablished() {
        val shouldNotify = isEstablished.get() && stoppedNotified.compareAndSet(false, true)
        if (shouldNotify) onStopped()
    }

    private fun remainingMillis(deadlineNanos: Long): Long = (deadlineNanos - System.nanoTime()) / 1_000_000L

    companion object {
        /** Single HELLO probe with no session, reader, writer or keepalive behind it. */
        fun probeIbHello(
            host: String,
            port: Int = IbConst.PORT,
            timeoutMs: Int,
            isActive: () -> Boolean = { true },
        ): IbHello? =
            try {
                Socket().use { socket ->
                    val deadline = HandshakeDeadline(timeoutMs)
                    socket.connect(InetSocketAddress(host, port), deadline.remainingMillis())
                    socket.tcpNoDelay = true
                    val output = socket.getOutputStream()
                    output.write(IbCodec.encodeHello(Random().nextInt()))
                    output.flush()
                    val reader = IbFrameReader(deadline.input(socket), IbCodec.MAX_PROBE_BODY_SIZE)
                    val (type, body) = reader.readFrame() ?: return null
                    val isHelloResponse = type == (IbConst.RSP_MASK or IbConst.REQ_HELLO)
                    if (!isHelloResponse || !isActive()) return null
                    val hello = IbCodec.parseHello(body)
                    if (deadline.hasTime()) hello else null
                }
            } catch (_: Exception) {
                null
            }

        private const val MAX_UNANSWERED_KEEPALIVES = 2
        const val WRITE_QUEUE_CAPACITY = 8
        const val FIRST_KEEPALIVE_DELAY_MS = 10_000L
        const val KEEPALIVE_INTERVAL_MS = 15_000L
    }
}
