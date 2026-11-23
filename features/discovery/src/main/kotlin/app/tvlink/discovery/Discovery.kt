package app.tvlink.discovery

import app.tvlink.proto.ib.probeIbHello
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import java.net.Inet4Address
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class DiscoveryState(
    val isScanning: Boolean = false,
    val devices: List<Discovery.FoundDevice> = emptyList(),
)

/**
 * Dual-channel device discovery (mirrors DevmgrBizBu.search):
 *  A) mDNS multicast query for _alitv_remote_control._tcp.local
 *  B) bounded subnet sweep for IDC DETECT and IB HELLO.
 */
class Discovery(
    network: DiscoveryNetwork? = null,
) {
    data class FoundDevice(
        val ip: String,
        val name: String = "",
        val mac: String = "",
        val model: String = "",
        val uuid: String = "",
        val projectionPort: Int = 0,
        val source: String = "",
        /** IB 服务器版本(如 "3.29"),由 3988 探测响应 body 解析;IDC/mDNS 探测不产出。 */
        val ibVer: String = "",
        /** IB hello 响应中的 sid(会话标识),3988 探测产出;IDC/mDNS 探测不产出。 */
        val ibSid: String = "",
        internal val scanId: Int = 0,
    )

    private val _state = MutableStateFlow(DiscoveryState())
    val state: StateFlow<DiscoveryState> = _state
    private val stateLock = Any()

    /** Test fixture for the blocking mDNS worker; production uses the real probe. */
    internal var mdnsProber: (epoch: Int, address: Inet4Address?, onResult: (Mdns.MdnsDevice) -> Unit) -> Unit =
        { epoch, address, onResult -> runMdns(epoch, address, onResult) }

    /** Observes worker joins in race tests; not a public scan-completion callback. */
    internal var joinFinished: (epoch: Int) -> Unit = { }

    /** 测试注入点:单 host 探测动作,默认走真实网络(probeIdc + probeIb)。 */
    internal var hostProber: (ip: String, epoch: Int) -> Unit = { ip, epoch -> probeHost(ip, epoch) }

    @Volatile
    private var isRunning = false
    private val epoch =
        java.util.concurrent.atomic
            .AtomicInteger(0)
    private val probed = mutableMapOf<String, FoundDevice>()
    private val mdnsBySource = linkedMapOf<String, FoundDevice>()

    private data class Request(
        val id: Int,
        val isSubnetScan: Boolean,
    )

    private var workers = emptyList<Thread>()
    private var pending: Request? = null
    private var isClosed = false
    private var observedNetwork = network?.let { DiscoveryNetworkUpdate() }
    private var networkSubscription = network?.observe(::updateNetwork)

    private fun updateNetwork(update: DiscoveryNetworkUpdate) {
        synchronized(stateLock) {
            if (isClosed) return
            val hasEnteredWifi = observedNetwork?.hasWifi != true && update.hasWifi
            observedNetwork = update
            if (!update.isWifiInvalidated && !hasEnteredWifi) return
            epoch.incrementAndGet()
            clearCandidates()
            cancelScan()
            _state.value = DiscoveryState()
        }
    }

    fun start(scanSubnet: Boolean = true) {
        synchronized(stateLock) {
            if (isClosed) return
            clearCandidates()
            isRunning = true
            val request = Request(epoch.incrementAndGet(), scanSubnet)
            _state.value = DiscoveryState(isScanning = true)
            if (workers.isEmpty()) {
                launch(request)
            } else {
                pending = request
                workers.forEach(Thread::interrupt)
            }
        }
    }

    private fun launch(request: Request) {
        val myEpoch = request.id
        val network = observedNetwork
        val subnet by lazy {
            if (network == null) {
                localLanAddress()?.let { DiscoverySubnet(it, prefixLength = 24) }
            } else {
                network.subnet
            }
        }
        val tMdns =
            Thread(
                {
                    val isDiscoverable = network?.hasWifi != true || subnet != null
                    if (isDiscoverable) mdnsProber(myEpoch, subnet?.address) { reportMdns(it, myEpoch) }
                },
                "disc-mdns",
            ).apply {
                isDaemon = true
            }
        val group =
            if (request.isSubnetScan) {
                listOf(
                    tMdns,
                    Thread({ subnet?.let { runSubnetScan(myEpoch, it) } }, "disc-scan"),
                )
            } else {
                listOf(tMdns)
            }
        workers = group
        group.forEach {
            it.isDaemon = true
            it.start()
        }
        Thread({
            group.forEach(Thread::join)
            try {
                joinFinished(myEpoch)
            } finally {
                finish(myEpoch)
            }
        }, "disc-join").apply {
            isDaemon = true
            start()
        }
    }

    private fun finish(myEpoch: Int) {
        synchronized(stateLock) {
            workers = emptyList()
            val next = pending
            pending = null
            if (isRunning && next != null) {
                launch(next)
            } else if (active(myEpoch)) {
                isRunning = false
                _state.value = _state.value.copy(isScanning = false)
            }
        }
    }

    fun stop() {
        synchronized(stateLock) {
            cancelScan()
            _state.value = _state.value.copy(isScanning = false)
        }
    }

    private fun clearCandidates() {
        probed.clear()
        mdnsBySource.clear()
    }

    private fun cancelScan() {
        isRunning = false
        pending = null
        workers.forEach(Thread::interrupt)
    }

    fun destroy() {
        synchronized(stateLock) {
            if (isClosed) return
            isClosed = true
            stop()
        }
        networkSubscription?.close()
        synchronized(stateLock) { networkSubscription = null }
    }

    suspend fun awaitStopped() {
        while (synchronized(stateLock) { workers.isNotEmpty() || (isClosed && networkSubscription != null) }) delay(10)
    }

    fun resolve(candidate: FoundDevice): FoundDevice? =
        synchronized(stateLock) {
            if (isClosed || candidate.scanId != epoch.get()) return null
            _state.value.devices.firstOrNull { it.ip == candidate.ip }
        }

    private fun reportMdns(
        device: Mdns.MdnsDevice,
        myEpoch: Int,
    ) {
        synchronized(stateLock) {
            if (!active(myEpoch)) return
            if (device.sourceIp !in mdnsBySource && mdnsBySource.size >= MAX_CANDIDATES) return
            mdnsBySource[device.sourceIp] =
                FoundDevice(
                    ip = device.ip,
                    name = device.name,
                    mac = device.mac,
                    projectionPort = device.projectionPort,
                    source = "mdns",
                    scanId = myEpoch,
                )
            publishCandidates()
        }
    }

    internal fun reportProbe(
        d: FoundDevice,
        myEpoch: Int,
    ) {
        synchronized(stateLock) {
            if (!active(myEpoch)) return
            if (d.ip !in probed && probed.size >= MAX_CANDIDATES) return
            val previous = probed[d.ip]
            val source = if (previous?.source == "scan") previous.source else d.source
            probed[d.ip] = combine(previous, d.copy(source = source, scanId = myEpoch))
            publishCandidates()
        }
    }

    private fun publishCandidates() {
        val candidates = probed.toMutableMap()
        for (hint in mdnsBySource.values) {
            val direct = candidates[hint.ip]
            if (direct == null && candidates.size >= MAX_CANDIDATES) continue
            candidates[hint.ip] = if (direct == null) hint else combine(hint, direct)
        }
        _state.value = _state.value.copy(devices = candidates.values.sortedBy { it.ip })
    }

    private fun combine(
        previous: FoundDevice?,
        preferred: FoundDevice,
    ): FoundDevice {
        if (previous == null) return preferred
        return preferred.copy(
            name = preferred.name.ifEmpty { previous.name },
            mac = preferred.mac.ifEmpty { previous.mac },
            model = preferred.model.ifEmpty { previous.model },
            uuid = preferred.uuid.ifEmpty { previous.uuid },
            projectionPort = if (preferred.projectionPort != 0) preferred.projectionPort else previous.projectionPort,
            ibVer = preferred.ibVer.ifEmpty { previous.ibVer },
            ibSid = preferred.ibSid.ifEmpty { previous.ibSid },
        )
    }

    private fun runMdns(
        myEpoch: Int,
        address: Inet4Address?,
        onResult: (Mdns.MdnsDevice) -> Unit,
    ) {
        if (!active(myEpoch)) return
        try {
            Mdns.discoverOnce(listenMs = 5000, bindAddr = address) { md ->
                if (active(myEpoch)) onResult(md)
            }
        } catch (e: Exception) {
            // no multicast on this network — subnet scan still runs
            System.err.println("Discovery: mDNS scan failed: ${e.message}")
        }
    }

    private fun active(myEpoch: Int) = isRunning && epoch.get() == myEpoch

    private fun runSubnetScan(
        myEpoch: Int,
        subnet: DiscoverySubnet,
    ) {
        val pool = Executors.newFixedThreadPool(24) { r -> Thread(r, "disc-probe").apply { isDaemon = true } }
        try {
            submitProbes(pool, subnet, myEpoch)
        } finally {
            // 正常路径必须 shutdown()(排队任务全部跑完);shutdownNow() 会丢弃未启动的
            // 排队探测——submitProbes 仅入队即返回,/24 将只剩前 ~24 个地址被扫(e7940d2 回归)。
            // 取消路径:stop() interrupt 使 awaitTermination 抛 InterruptedException,
            // 此时再 shutdownNow() 丢弃队列并中断在跑探测,保留 M-2 的快速取消语义。
            pool.shutdown()
            try {
                if (!pool.awaitTermination(30, TimeUnit.SECONDS)) pool.shutdownNow()
            } catch (_: InterruptedException) {
                pool.shutdownNow()
            }
            while (!pool.isTerminated) {
                try {
                    pool.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    pool.shutdownNow()
                }
            }
        }
    }

    private fun submitProbes(
        pool: ExecutorService,
        subnet: DiscoverySubnet,
        myEpoch: Int,
    ) {
        for (ip in subnet.probeHosts(MAX_PROBES)) {
            if (!active(myEpoch)) return
            pool.execute { hostProber(ip, myEpoch) }
        }
    }

    /**
     * 对单个 host 顺序探测 IDC(13511) 与 IB(3988)。某型号 TV 不监听 13511 时会漏扫,
     * 此时 IB 通道仍开放,可作为兜底发现路径。直接探测按 IP 合并,双通时 IDC 的
     * 来源保留 scan，IB 补充版本和 SID。
     * 两者各自已有超时(1200ms)，在池线程内顺序执行即可，无需再启内层 Thread。
     */
    private fun probeHost(
        ip: String,
        myEpoch: Int,
    ) {
        if (!active(myEpoch)) return
        probeIdc(ip, myEpoch)
        if (!active(myEpoch)) return
        probeIb(ip, myEpoch)
    }

    private fun probeIdc(
        ip: String,
        myEpoch: Int,
    ) {
        if (!active(myEpoch)) return
        val conn = IdcConnection(ip, IdcConst.TCP_PORT_DETECT)
        try {
            val info = conn.detect(timeoutMs = 1200)
            if (info != null && active(myEpoch)) {
                reportProbe(
                    FoundDevice(
                        ip = ip,
                        name = info.name,
                        model = info.model,
                        uuid = info.uuid,
                        source = "scan",
                    ),
                    myEpoch,
                )
            }
        } finally {
            conn.shutdown()
        }
    }

    private fun probeIb(
        ip: String,
        myEpoch: Int,
    ) {
        if (!active(myEpoch)) return
        val hello = probeIbHello(ip, timeoutMs = 1200) { active(myEpoch) } ?: return
        reportProbe(FoundDevice(ip = ip, source = "ib-scan", ibVer = hello.version, ibSid = hello.sessionId), myEpoch)
    }

    private companion object {
        const val MAX_CANDIDATES = 256
        const val MAX_PROBES = 254
    }
}
