package app.tvlink.proto.ib

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.Random
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

private const val FRAME_HEADER_SIZE = 20
private const val MAX_FRAME_BODY_SIZE = 1024 * 1024
private const val MAX_PROBE_BODY_SIZE = 1024

data class IbHello(
    val version: String,
    val sessionId: String,
)

/** One HELLO exchange with no steady-state reader, writer or keepalive. */
fun probeIbHello(
    host: String,
    timeoutMs: Int,
    port: Int = IbConst.PORT,
    isActive: () -> Boolean = { true },
): IbHello? {
    return try {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), timeoutMs)
            socket.tcpNoDelay = true
            socket.soTimeout = timeoutMs
            val output = socket.getOutputStream()
            output.write(encodeFrame(IbConst.REQ_HELLO, ByteArray(0), Random().nextInt(), helloId = 0))
            output.flush()

            val input = DataInputStream(socket.getInputStream())
            val header = readHeader(input, MAX_PROBE_BODY_SIZE) ?: return null
            if (header.type != (IbConst.RSP_MASK or IbConst.REQ_HELLO) || !isActive()) return null
            parseHello(readBody(input, header.bodySize))
        }
    } catch (_: IOException) {
        null
    }
}

/**
 * IB (InputBoost) fast input channel — TCP 3988, 20-byte big-endian header + text body.
 * See docs/re/02-remote-control.md.
 */

data class IbCommand(
    val type: Int,
    val body: String,
)

class IbChannel(
    private val host: String,
    private val port: Int = IbConst.PORT,
    private val writerGuard: () -> Boolean = { true },
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    enum class State { DISCONNECTED, CONNECTING, READY }

    sealed interface WriteResult {
        data class Written(
            val completedFrames: Int,
            val completedAt: Long,
        ) : WriteResult

        /** 零帧写出的原因；调用方据此判断这一批是否只差一次重排。 */
        enum class NoWrite {
            /** 写队列已满：通道仍然健康，这一批只是没有排上。 */
            QUEUE_FULL,

            /** 命令集合非法：通道健康，但这一批不会被接受。 */
            INVALID_BATCH,

            /** 通道或 writer 已经不可用。 */
            UNUSABLE,
        }

        data class NotWritten(
            val reason: String,
            val noWrite: NoWrite,
        ) : WriteResult

        data class Failed(
            val completedFrames: Int,
            val reason: String,
        ) : WriteResult
    }

    @Volatile var state = State.DISCONNECTED
        private set

    @Volatile var serverVersion: Int? = null
        private set
    var onStateChanged: ((State) -> Unit)? = null
    var onCurrentApp: ((String) -> Unit)? = null

    private val lifecycleLock = Any()
    private val sendLock = Any()
    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var dataIn: DataInputStream? = null
    private var helloId = 0
    private val reserve = Random().nextInt()
    private var isStarted = false
    private var isTerminated = false
    private var isConnecting = false
    private var isClosing = false
    private var pendingWrites = 0
    private var sendExecutor: ThreadPoolExecutor? = null
    private var readerThread: Thread? = null
    private var keepaliveThread: Thread? = null

    internal var beforeSocketConnect: () -> Unit = {}

    fun connect(timeoutMs: Int = 6000): Boolean {
        val owned = beginConnect() ?: return false
        return try {
            if (!setState(State.CONNECTING)) return false
            beforeSocketConnect()
            owned.connect(InetSocketAddress(host, port), timeoutMs)
            owned.tcpNoDelay = true
            owned.soTimeout = timeoutMs
            synchronized(lifecycleLock) {
                if (isTerminated) return false
                out = owned.getOutputStream()
                dataIn = DataInputStream(owned.getInputStream())
            }
            if (!sendFrame(IbConst.REQ_HELLO, ByteArray(0))) return failedConnect()
            val response = readFrame()
            if (response?.first != (IbConst.RSP_MASK or IbConst.REQ_HELLO)) return failedConnect()
            val hello = parseHello(response.second) ?: return failedConnect()
            helloId = hello.sessionId.toInt()
            serverVersion = parseVer(hello.version)
            if (!sendFrame(IbConst.REQ_MODULEINFO, ByteArray(0))) return failedConnect()
            val mode = "[${IbConst.CHANGETYPE_DEFAULT}]".toByteArray(Charsets.UTF_8)
            if (!sendFrame(IbConst.REQ_CHANGETYPE, mode)) return failedConnect()
            owned.soTimeout = 0
            synchronized(lifecycleLock) {
                if (isTerminated) return false
                sendExecutor =
                    ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8)) { runnable ->
                        Thread(runnable, "ib-send").apply { isDaemon = true }
                    }
            }
            if (!setState(State.READY)) return false
            startReader()
            startKeepalive()
            synchronized(lifecycleLock) { !isTerminated && state == State.READY }
        } catch (_: Exception) {
            failedConnect()
        } finally {
            synchronized(lifecycleLock) { isConnecting = false }
        }
    }

    private fun beginConnect(): Socket? =
        synchronized(lifecycleLock) {
            if (isStarted || isTerminated) return null
            isStarted = true
            isConnecting = true
            Socket().also { socket = it }
        }

    private fun failedConnect(): Boolean {
        close()
        return false
    }

    fun writeBatch(
        commands: List<IbCommand>,
        permission: () -> Boolean = { true },
    ): Deferred<WriteResult> {
        val isBatchSizeValid = commands.size in 1..32
        if (!isBatchSizeValid) {
            return CompletableDeferred(WriteResult.NotWritten("InvalidBatch", WriteResult.NoWrite.INVALID_BATCH))
        }
        val snapshot = commands.toList()
        val allowed =
            setOf(
                IbConst.PROTO_MOUSE,
                IbConst.PROTO_JOYSTICK,
                IbConst.PROTO_G_SENSOR,
                IbConst.PROTO_GYRO_SENSOR,
                IbConst.REQ_CHANGETYPE,
            )
        val isValid = snapshot.size in 1..32 && snapshot.all { it.type in allowed && it.body.length <= 4_096 }
        if (!isValid) {
            return CompletableDeferred(
                WriteResult.NotWritten("InvalidBatch", WriteResult.NoWrite.INVALID_BATCH),
            )
        }
        val frames = snapshot.map { it.type to it.body.toByteArray(Charsets.UTF_8) }
        val isFrameSizeValid = frames.sumOf { it.second.size } <= 65_536
        if (!isFrameSizeValid) {
            return CompletableDeferred(WriteResult.NotWritten("InvalidBatch", WriteResult.NoWrite.INVALID_BATCH))
        }
        val result = CompletableDeferred<WriteResult>()
        synchronized(lifecycleLock) {
            val executor = sendExecutor
            if (isTerminated || state != State.READY || executor == null) {
                result.complete(WriteResult.NotWritten("Unavailable", WriteResult.NoWrite.UNUSABLE))
                return result
            }
            if (pendingWrites >= 8) {
                result.complete(WriteResult.NotWritten("QueueFull", WriteResult.NoWrite.QUEUE_FULL))
                return result
            }
            pendingWrites++
            val task = WriteTask(frames, permission, result)
            try {
                executor.execute(task)
            } catch (_: RejectedExecutionException) {
                task.finish(WriteResult.NotWritten("Closed", WriteResult.NoWrite.UNUSABLE))
            }
        }
        return result
    }

    private inner class WriteTask(
        val frames: List<Pair<Int, ByteArray>>,
        val permission: () -> Boolean,
        val result: CompletableDeferred<WriteResult>,
    ) : Runnable {
        private val isFinished = AtomicBoolean()

        private var completedFrames = 0

        override fun run() {
            var outcome: WriteResult = WriteResult.Failed(0, "Stopped")
            try {
                outcome = writeFrames()
            } catch (error: Exception) {
                outcome = WriteResult.Failed(completedFrames, error.javaClass.simpleName)
                close()
            } finally {
                finish(outcome)
            }
        }

        private fun writeFrames(): WriteResult {
            for ((type, bytes) in frames) {
                val isWritten = sendFrame(type, bytes) { result.isActive && permission() }
                if (!isWritten) {
                    if (completedFrames == 0) return WriteResult.NotWritten("Revoked", WriteResult.NoWrite.UNUSABLE)
                    close()
                    return WriteResult.Failed(completedFrames, "Revoked")
                }
                completedFrames++
            }
            return WriteResult.Written(completedFrames, monotonicMillis())
        }

        fun finish(outcome: WriteResult) {
            if (!isFinished.compareAndSet(false, true)) return
            synchronized(lifecycleLock) { pendingWrites-- }
            result.complete(outcome)
        }
    }

    private fun sendFrame(
        type: Int,
        body: ByteArray,
        permission: () -> Boolean = { true },
    ): Boolean =
        synchronized(sendLock) {
            val output = synchronized(lifecycleLock) { out.takeUnless { isTerminated } } ?: return false
            if (!writerGuard() || !permission()) return false
            output.write(encodeFrame(type, body, reserve, helloId))
            output.flush()
            true
        }

    private fun readFrame(): Pair<Int, ByteArray>? {
        val input = synchronized(lifecycleLock) { dataIn } ?: return null
        return try {
            val header = readHeader(input, MAX_FRAME_BODY_SIZE) ?: return null
            header.type to readBody(input, header.bodySize)
        } catch (_: IOException) {
            null
        }
    }

    private fun startReader() {
        synchronized(lifecycleLock) {
            if (isTerminated || state != State.READY) return
            readerThread =
                Thread({
                    try {
                        while (state == State.READY) {
                            val frame = readFrame() ?: break
                            receive(frame)
                        }
                    } finally {
                        close()
                    }
                }, "ib-reader").apply {
                    isDaemon = true
                    start()
                }
        }
    }

    private fun receive(frame: Pair<Int, ByteArray>) {
        if (frame.first != IbConst.PROTO_CURRENTAPP) return
        val app = currentApp.find(String(frame.second, Charsets.UTF_8))?.groupValues?.get(1) ?: return
        if (app.length <= 512) onCurrentApp?.invoke(app)
    }

    private fun startKeepalive() {
        synchronized(lifecycleLock) {
            if (isTerminated || state != State.READY) return
            keepaliveThread =
                Thread({
                    try {
                        Thread.sleep(10_000)
                        while (state == State.READY) {
                            if (!sendFrame(IbConst.REQ_KEEPALIVE, ByteArray(0))) break
                            Thread.sleep(15_000)
                        }
                    } catch (_: InterruptedException) {
                    } catch (_: IOException) {
                    } finally {
                        close()
                    }
                }, "ib-keepalive").apply {
                    isDaemon = true
                    start()
                }
        }
    }

    private fun setState(next: State): Boolean {
        synchronized(lifecycleLock) {
            if (isTerminated) return false
            state = next
        }
        onStateChanged?.invoke(next)
        return true
    }

    fun resourcesStopped(): Boolean =
        synchronized(lifecycleLock) {
            val areThreadsStopped = readerThread?.isAlive != true && keepaliveThread?.isAlive != true
            val isWriterStopped = sendExecutor?.isTerminated != false && pendingWrites == 0
            !isConnecting && !isClosing && areThreadsStopped && isWriterStopped
        }

    fun disconnect() = close()

    fun close() {
        val resources =
            synchronized(lifecycleLock) {
                if (isTerminated) return
                isTerminated = true
                isClosing = true
                // Queued receipts can settle before the physical close callback runs.
                state = State.DISCONNECTED
                val resources = Triple(socket, dataIn, sendExecutor)
                socket = null
                dataIn = null
                out = null
                resources
            }
        try {
            runCatching { resources.first?.close() }
            runCatching { resources.second?.close() }
            resources.third?.shutdownNow()?.filterIsInstance<WriteTask>()?.forEach {
                it.finish(WriteResult.NotWritten("Closed", WriteResult.NoWrite.UNUSABLE))
            }
            keepaliveThread?.interrupt()
        } finally {
            try {
                onStateChanged?.invoke(State.DISCONNECTED)
            } finally {
                synchronized(lifecycleLock) { isClosing = false }
            }
        }
    }

    private fun parseVer(version: String): Int? {
        if (version.isBlank()) return null
        val parts = version.split('.')
        if (parts.size !in 1..2) return null
        if (parts.last().isEmpty()) return null
        val major = parts.first().toIntOrNull() ?: return null
        val minor =
            parts
                .getOrNull(1)
                ?.padEnd(2, '0')
                ?.take(2)
                ?.toIntOrNull() ?: 0
        if (major < 0 || major > (Int.MAX_VALUE - minor) / 100) return null
        return major * 100 + minor
    }
}

private val currentApp = Regex("\"cur_app\"\\s*:\\s*\"([^\"]*)\"")

private data class IbFrameHeader(
    val type: Int,
    val bodySize: Int,
)

private fun encodeFrame(
    type: Int,
    body: ByteArray,
    reserve: Int,
    helloId: Int,
): ByteArray {
    val frame = ByteBuffer.allocate(FRAME_HEADER_SIZE + body.size)
    frame.putInt(IbConst.MAGIC)
    frame.putInt(body.size)
    frame.putInt(type)
    frame.putInt(reserve)
    frame.putInt((body.size + reserve) xor helloId)
    frame.put(body)
    return frame.array()
}

private fun readHeader(
    input: DataInputStream,
    maxBodySize: Int,
): IbFrameHeader? {
    val bytes = ByteArray(FRAME_HEADER_SIZE)
    input.readFully(bytes)
    val header = ByteBuffer.wrap(bytes)
    if (header.int != IbConst.MAGIC) return null
    val bodySize = header.int
    if (bodySize !in 0..maxBodySize) return null
    // The tested TV sends zero reserve and checksum on inbound frames (docs/re/02 §2.2).
    return IbFrameHeader(type = header.int, bodySize = bodySize)
}

private fun readBody(
    input: DataInputStream,
    size: Int,
): ByteArray = ByteArray(size).also { input.readFully(it) }

private fun parseHello(bytes: ByteArray): IbHello? {
    val body = String(bytes, Charsets.UTF_8).trimEnd('\u0000')
    val fields = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
    val sessionId = (fields["sid"] as? JsonPrimitive)?.intOrNull ?: return null
    val version = (fields["ver"] as? JsonPrimitive)?.contentOrNull.orEmpty()
    return IbHello(version, sessionId.toString())
}
