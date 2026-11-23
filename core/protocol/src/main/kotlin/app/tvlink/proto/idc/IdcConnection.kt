package app.tvlink.proto.idc

import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One IDC control session to a TV/box (TCP 13510).
 * Blocking socket + reader thread; callbacks are invoked on the reader thread —
 * implementations must hop to a UI/IO dispatcher as needed.
 */
class IdcConnection(
    val host: String,
    val port: Int = IdcConst.TCP_PORT,
    private val writeQueueCapacity: Int = 64,
    private val writerGuard: () -> Boolean = { true },
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    sealed interface WriteResult {
        data class Written(
            val completedAt: Long,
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
        private val release: () -> Unit,
        val write: () -> WriteResult,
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

        private fun settle() {
            if (settled.compareAndSet(false, true)) release()
        }

        fun discard() {
            settle()
            result.complete(WriteResult.NotWritten("Closed"))
        }
    }

    private companion object {
        /** 单帧总长上限（防对端伪造 totalLen 强制大分配；16MB→1MB 收紧见 R 系列修复）。 */
        const val MAX_FRAME_BYTES = 1024 * 1024
    }

    enum class State { DISCONNECTED, CONNECTING, ESTABLISHED }

    data class ModuleInfo(
        val id: Int,
        val name: String,
        val ver: Int,
        val extProp: String,
        @Suppress("BooleanPropertyNaming") val online: Boolean,
        val category: String = "",
    )

    data class DeviceInfo(
        val ip: String,
        val name: String = "",
        val model: String = "",
        val uuid: String = "",
        val os: String = "",
        val osVer: String = "",
        val udpPort: Int = 0,
        val ddhParams: MutableMap<String, ByteArray> = mutableMapOf(),
        val rcsVersion: Int? = null,
    )

    @Volatile
    var state = State.DISCONNECTED
        private set

    @Volatile
    var deviceInfo: DeviceInfo? = null
        private set

    /** module id -> info, as reported by the TV. Concurrent because reader thread writes and UI threads read. */
    val modules = java.util.concurrent.ConcurrentHashMap<Int, ModuleInfo>()

    var onStateChanged: ((State) -> Unit)? = null
    var onModulesChanged: (() -> Unit)? = null

    /**
     * 单个 module 的在线状态变化。[online]=true 表示上线(含模块 ID 与名称),
     * =false 表示下线([moduleId] 此时无意义)。
     */
    var onModuleChanged: ((moduleId: Int, name: String, online: Boolean) -> Unit)? = null

    /** unmatched packets: IME events, screenshot resp, dev-name updates */
    var onPacket: ((IdcPacket) -> Unit)? = null
    var onVConnData: ((moduleId: Int, payload: ByteArray) -> Unit)? = null

    private val moduleChannels = java.util.concurrent.ConcurrentHashMap<Int, IdcVConn>()

    fun moduleChannel(moduleId: Int): IdcVConn? = moduleChannels[moduleId]?.takeIf { it.isActive }

    private var socket: Socket? = null
    private var out: OutputStream? = null
    private var dataIn: DataInputStream? = null

    @Volatile
    private var connKey = IdcConst.UNASSIGNED_KEY
    private val lifecycleLock = Any()

    @Volatile private var isClosing = false
    private val sendLock = Any()
    private val ordinaryWrites = Semaphore(writeQueueCapacity)
    private val managementWrites = Semaphore(2)

    @Volatile
    private var sendExecutor: ExecutorService? = null
    private var scheduler: ScheduledExecutorService? = null
    private var hbFuture: ScheduledFuture<*>? = null

    @Volatile private var retiredWriter: ExecutorService? = null

    @Volatile private var retiredScheduler: ScheduledExecutorService? = null

    @Volatile private var isTerminated = false
    private val hbSeq = AtomicInteger(1)
    private val heartbeatLock = Any()

    private class Probe(
        val sequence: Int,
        val acknowledgement: CompletableDeferred<Long?> = CompletableDeferred(),
    )

    private var pendingProbe: Probe? = null

    @Volatile
    private var lastHbAck = 0

    /** Connect and perform the login handshake. Returns true on ESTABLISHED. */
    fun connect(
        login: LoginReq,
        timeoutMs: Int = 8000,
    ): Boolean {
        if (!writerGuard()) return false
        val s = beginConnect() ?: return false
        return try {
            onStateChanged?.invoke(State.CONNECTING)
            if (isTerminated || !writerGuard()) {
                s.close()
                close()
                return false
            }
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.tcpNoDelay = true
            s.soTimeout = timeoutMs
            val output = s.getOutputStream()
            val input = DataInputStream(s.getInputStream())
            synchronized(lifecycleLock) {
                if (isTerminated) return false
                out = output
                dataIn = input
            }

            if (isTerminated || !writerGuard()) {
                close()
                return false
            }

            sendRaw(login)
            if (!awaitLogin(System.currentTimeMillis() + timeoutMs)) {
                close()
                return false
            }
            s.soTimeout = 0
            if (!setState(State.ESTABLISHED)) return false
            startHeartbeat()
            startReader()
            !isTerminated && state == State.ESTABLISHED
        } catch (e: Exception) {
            System.err.println("IdcConnection: connect failed: ${e.message}")
            close()
            false
        }
    }

    private fun beginConnect(): Socket? =
        synchronized(lifecycleLock) {
            if (isTerminated || state != State.DISCONNECTED) return@synchronized null
            state = State.CONNECTING
            sendExecutor =
                ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.MILLISECONDS,
                    ArrayBlockingQueue(writeQueueCapacity + 2),
                    { r -> Thread(r, "idc-send").apply { isDaemon = true } },
                )
            Socket().also { socket = it }
        }

    /** Read packets until a LoginResp arrives or [deadline] passes; returns true once the login handshake completed. */
    private fun awaitLogin(deadline: Long): Boolean {
        while (System.currentTimeMillis() < deadline) {
            val p = readPacket() ?: return false
            when (p) {
                is LoginEncryptionResp -> {
                    // ver=0 sessions shouldn't get this; ignore and keep waiting for LoginResp
                    // ponytail: 固定 ver=0 明文会话；ver=1 的 seed 封装依赖闭源 native 不可还原（body AES 可复刻，
                    // KDF 见 docs/re/01 §2.3），出现强制 ver=1 的设备再议
                }

                is LoginResp -> {
                    applyLoginResp(p)
                    return true
                }

                else -> {
                    dispatch(p)
                }
            }
        }
        return false
    }

    private fun applyLoginResp(p: LoginResp) {
        connKey = p.connKey
        deviceInfo =
            DeviceInfo(
                ip = host,
                name = p.devName,
                model = p.devModel,
                uuid = p.devUuid,
                os = p.devOs,
                osVer = p.devOsVer,
                udpPort = p.udpPort,
                ddhParams = p.ddhParams,
                rcsVersion = p.ver,
            )
    }

    /** Lightweight DETECT probe (used by discovery): login DETECT, read LoginResp, disconnect. */
    fun detect(timeoutMs: Int = 1500): DeviceInfo? {
        val req = LoginReq(loginType = IdcLoginType.DETECT)
        return if (connect(req, timeoutMs)) {
            val info = deviceInfo
            close()
            info
        } else {
            null
        }
    }

    /**
     * Queue a packet for sending. Writes run on a single background thread (FIFO preserved) —
     * socket IO on the Android main thread crashes with NetworkOnMainThreadException.
     */
    fun send(
        packet: IdcPacket,
        permission: () -> Boolean = { true },
    ): CompletableDeferred<WriteResult> =
        enqueue(packet is HeartBeat) { result ->
            if (writePacket(packet) { !result.isCancelled && permission() }) {
                WriteResult.Written(monotonicMillis())
            } else {
                WriteResult.NotWritten("Revoked")
            }
        }

    internal fun sendModule(
        channel: IdcVConn,
        payload: ByteArray,
        permission: () -> Boolean,
    ): CompletableDeferred<WriteResult> =
        enqueue(false) { result ->
            if (channel.writePayload(payload) { !result.isCancelled && permission() }) {
                WriteResult.Written(monotonicMillis())
            } else {
                WriteResult.NotWritten("Revoked")
            }
        }

    private fun enqueue(
        isManagement: Boolean,
        write: (CompletableDeferred<WriteResult>) -> WriteResult,
    ): CompletableDeferred<WriteResult> {
        val result = CompletableDeferred<WriteResult>()
        val executor = sendExecutor
        if (isTerminated || state != State.ESTABLISHED || executor == null) {
            result.complete(WriteResult.NotWritten("ClosedOrNotEstablished"))
            return result
        }
        val slots = if (isManagement) managementWrites else ordinaryWrites
        if (!slots.tryAcquire()) {
            result.complete(WriteResult.NotWritten("QueueFull"))
            return result
        }
        val task =
            WriteTask(result, { slots.release() }) {
                try {
                    write(result)
                } catch (error: Exception) {
                    close()
                    WriteResult.Failed(error.javaClass.simpleName)
                }
            }
        try {
            executor.execute(task)
        } catch (_: RejectedExecutionException) {
            task.discard()
        }
        return result
    }

    internal fun writePacket(
        packet: IdcPacket,
        permission: () -> Boolean,
    ): Boolean {
        if (isTerminated || !writerGuard() || !permission()) return false
        packet.key = connKey
        sendRaw(packet)
        return true
    }

    private fun sendRaw(packet: IdcPacket) {
        val o = checkNotNull(out) { "IDC output is closed" }
        val buf = packet.encode()
        synchronized(sendLock) {
            val arr = ByteArray(buf.remaining())
            buf.get(arr)
            o.write(arr)
            o.flush()
        }
    }

    fun openVConn(moduleId: Int) = send(VConnSyn(moduleId))

    fun sendVConnData(
        moduleId: Int,
        payload: ByteArray,
    ) = send(VConnData(moduleId, payload))

    fun closeVConn(moduleId: Int) = send(VConnFin(moduleId))

    fun moduleIdByName(name: String): Int? = modules.values.firstOrNull { it.name == name && it.online }?.id

    // TODO(compatibility): 原版登录后立即发首包，再按 ACK 调度（docs/re/01 §2）。
    // TVLink 使用固定周期，尚未确认是否有固件依赖原版节奏。调整前需真机验证。
    private fun startHeartbeat() =
        synchronized(lifecycleLock) {
            if (isTerminated || state != State.ESTABLISHED) return
            val sched =
                Executors.newSingleThreadScheduledExecutor { r ->
                    Thread(r, "idc-hb").apply { isDaemon = true }
                }
            scheduler = sched
            hbFuture =
                sched.scheduleWithFixedDelay(
                    {
                        try {
                            val seq =
                                synchronized(heartbeatLock) {
                                    hbSeq.getAndIncrement().also { send(HeartBeat(it)) }
                                }
                            // TV echoes the same seq; if it lags 2 beats behind, consider the link dead
                            if (seq - lastHbAck > 2) close()
                        } catch (e: Exception) {
                            System.err.println("IdcConnection: heartbeat failed: ${e.message}")
                            close()
                        }
                    },
                    20,
                    20,
                    TimeUnit.SECONDS,
                )
        }

    @Volatile
    private var readerThread: Thread? = null

    private fun startReader() =
        synchronized(lifecycleLock) {
            if (isTerminated || state != State.ESTABLISHED) return
            val t =
                Thread(
                    {
                        try {
                            while (state == State.ESTABLISHED) {
                                val p = readPacket() ?: break
                                dispatch(p)
                            }
                        } catch (e: Exception) {
                            // socket closed or IO error -> fall through to close
                            System.err.println("IdcConnection: reader failed: ${e.message}")
                        }
                        if (state != State.DISCONNECTED) close()
                    },
                    "idc-reader",
                )
            t.isDaemon = true
            readerThread = t
            t.start()
        }

    private fun dispatch(p: IdcPacket) {
        when (p) {
            // maxOf 防回退:周期心跳与 ping() 并发时 ACK 可能乱序到达,
            // 旧值回写会放大 lag 计数,把健康连接误判死亡
            is HeartBeat -> {
                synchronized(heartbeatLock) {
                    lastHbAck = maxOf(lastHbAck, p.seq)
                    pendingProbe?.let { probe ->
                        if (p.seq >= probe.sequence) probe.acknowledgement.complete(monotonicMillis())
                    }
                }
            }

            is ModuleAvailability -> {
                updateModule(p)
            }

            is VConnSyn -> {
                Unit
            }

            is VConnFin -> {
                removeModule(p.moduleId)
            }

            is VConnData -> {
                onVConnData?.invoke(p.moduleId, p.payload)
            }

            is DevNameUpdate -> {
                deviceInfo = deviceInfo?.copy(name = p.devName)
            }

            else -> {
                System.err.println("IdcConnection: unhandled packet id=${p.packetId} (${p.javaClass.simpleName})")
                onPacket?.invoke(p)
            }
        }
    }

    private fun updateModule(packet: ModuleAvailability) {
        if (!packet.online) {
            removeModule(packet.moduleId, packet.moduleName)
            return
        }
        val previous = moduleChannels[packet.moduleId]
        val key = IdcModuleKey(packet.moduleName, packet.moduleCategory)
        val isSameLifetime = previous != null && previous.isActive && previous.key == key
        if (!isSameLifetime) previous?.revoke()
        synchronized(lifecycleLock) {
            if (isTerminated) return
            if (!isSameLifetime) moduleChannels[packet.moduleId] = IdcVConn(this, packet.moduleId, key)
            modules[packet.moduleId] =
                ModuleInfo(
                    packet.moduleId,
                    packet.moduleName,
                    packet.moduleVer,
                    packet.moduleExtProp,
                    true,
                    packet.moduleCategory,
                )
        }
        onModulesChanged?.invoke()
        onModuleChanged?.invoke(packet.moduleId, packet.moduleName, true)
    }

    private fun removeModule(
        moduleId: Int,
        fallbackName: String? = null,
    ) {
        moduleChannels[moduleId]?.revoke()
        val previous =
            synchronized(lifecycleLock) {
                moduleChannels.remove(moduleId)
                modules.remove(moduleId)
            }
        val name = previous?.name ?: fallbackName ?: return
        onModulesChanged?.invoke()
        onModuleChanged?.invoke(moduleId, name, false)
    }

    /** Read one full frame from the socket. Null on EOF/stream corruption.
     *  单帧 decode 失败（body 解析异常）跳过该帧继续读——帧边界完整（total 已校验并整帧
     *  读出），TV 重发怪包不应撕毁整条会话（旧行为 → 重连风暴）。 */
    private fun readPacket(): IdcPacket? {
        val inp = dataIn ?: return null
        try {
            while (true) {
                val header = ByteArray(IdcConst.HEADER_LEN)
                inp.readFully(header)
                val hb = java.nio.ByteBuffer.wrap(header)
                val magic = hb.int
                if (magic != IdcConst.MAGIC) return null // 流失步：帧边界已不可信，拆连
                hb.int // key
                hb.int // packetId
                val total = hb.int
                if (total < IdcConst.HEADER_LEN || total > MAX_FRAME_BYTES) return null
                val body = ByteArray(total - IdcConst.HEADER_LEN)
                if (body.isNotEmpty()) inp.readFully(body)
                val frame = java.nio.ByteBuffer.allocate(total)
                frame.put(header)
                frame.put(body)
                frame.flip()
                val p =
                    try {
                        IdcPacket.decode(frame)
                    } catch (e: Exception) {
                        System.err.println("IdcConnection: frame decode failed, skipped: ${e.message}")
                        null
                    }
                if (p != null) return p
            }
        } catch (e: Exception) {
            System.err.println("IdcConnection: read failed: ${e.message}")
            return null
        }
    }

    private fun setState(s: State): Boolean {
        synchronized(lifecycleLock) {
            if (isTerminated && s != State.DISCONNECTED) return false
            state = s
        }
        onStateChanged?.invoke(s)
        return s == State.DISCONNECTED || !isTerminated
    }

    /**
     * 主动活性探测：业务应答超时（截图等）疑似 TCP 半开僵尸时快速判死——发一次心跳，
     * 本地写入与新ACK各有[timeoutMs]预算，旧ACK不完成本次检查。调用方据此 close() 走正常重连，
     * 不必等心跳周期（20s×2 拍,最坏 ~60s）才发现连接已死。
     */
    suspend fun ping(timeoutMs: Long = 3_000): Boolean {
        val (probe, ticket) =
            synchronized(heartbeatLock) {
                if (state != State.ESTABLISHED || pendingProbe != null || timeoutMs <= 0) return false
                val probe = Probe(hbSeq.getAndIncrement())
                pendingProbe = probe
                probe to send(HeartBeat(probe.sequence)) { synchronized(heartbeatLock) { pendingProbe === probe } }
            }
        try {
            val written = withTimeoutOrNull(timeoutMs) { ticket.await() }
            if (written !is WriteResult.Written) return false
            val deadline = written.completedAt + timeoutMs
            val acknowledgement =
                if (probe.acknowledgement.isCompleted) {
                    probe.acknowledgement.await()
                } else {
                    withTimeoutOrNull((deadline - monotonicMillis()).coerceAtLeast(0)) { probe.acknowledgement.await() }
                }
            return acknowledgement != null && acknowledgement <= deadline
        } finally {
            synchronized(heartbeatLock) { if (pendingProbe === probe) pendingProbe = null }
        }
    }

    fun close() {
        synchronized(lifecycleLock) {
            isTerminated = true
            if (isClosing) return
            val hasResources = socket != null || scheduler != null || sendExecutor != null
            if (state == State.DISCONNECTED && !hasResources) return
            isClosing = true
        }
        try {
            finishClose()
        } finally {
            isClosing = false
        }
    }

    private fun finishClose() {
        // shutdownNow 与 scheduler 一致：close 后不再执行排队发送（socket 正在关闭，
        // 排队任务写出无意义；send() 侧已有 RejectedExecutionException 防护）
        retiredWriter = sendExecutor ?: retiredWriter
        sendExecutor?.shutdownNow()?.forEach { (it as? WriteTask)?.discard() }
        sendExecutor = null
        hbFuture?.cancel(false)
        hbFuture = null
        retiredScheduler = scheduler ?: retiredScheduler
        scheduler?.shutdownNow()
        scheduler = null
        try {
            dataIn?.close()
        } catch (_: Exception) {
        }
        dataIn = null
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        out = null
        moduleChannels.values.forEach { it.revoke() }
        moduleChannels.clear()
        modules.clear()
        connKey = IdcConst.UNASSIGNED_KEY
        try {
            setState(State.DISCONNECTED)
        } finally {
            synchronized(heartbeatLock) { pendingProbe?.acknowledgement?.complete(null) }
        }
    }

    /** Alias for [close] — retained for call-site clarity when discarding the connection permanently. */
    fun shutdown() {
        isTerminated = true
        close()
    }

    fun resourcesStopped(): Boolean =
        !isClosing &&
            state == State.DISCONNECTED &&
            sendExecutor?.isTerminated != false &&
            scheduler?.isTerminated != false &&
            readerThread?.isAlive != true &&
            retiredWriter?.isTerminated != false &&
            retiredScheduler?.isTerminated != false
}
