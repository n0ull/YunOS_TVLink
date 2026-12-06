package app.tvlink.link

import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcTransport
import java.net.Inet4Address
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Real discovery input: one mDNS query plus a bounded subnet sweep, in parallel.
 *
 * mDNS is best-effort. When it cannot even start, the subnet sweep still runs and the
 * failure is reported once so the UI can say so without blocking on it.
 */
class SocketDiscovery(
    private val ports: ConnectionPorts = ConnectionPorts(),
    private val localAddress: () -> Inet4Address? = { LanAddress.local() },
    private val prefixLength: () -> Int? = { 24 },
) : DiscoveryInput {
    /** Test seam recording which hosts a scan would probe for the actual local subnet. */
    internal var probeHostsProvider: (Inet4Address, Int) -> List<String> =
        { address, prefix -> LanAddress.probeHosts(address, prefix, MAX_PROBES) }

    override fun start(
        onCandidate: (RawCandidate) -> Unit,
        onMdnsFailed: () -> Unit,
        onFinished: () -> Unit,
    ): DiscoveryHandle {
        val isActive = AtomicBoolean(true)
        val local = runCatching { localAddress() }.getOrNull()
        val mdnsThread =
            Thread({ runMdns(local, isActive, onCandidate, onMdnsFailed) }, "link-mdns").apply { isDaemon = true }
        val workers = mutableListOf(mdnsThread)
        val actualPrefixLength = runCatching { prefixLength() }.getOrNull()
        if (local != null && actualPrefixLength != null) {
            val subnetThread =
                Thread(
                    { runSubnetScan(local, actualPrefixLength, isActive, onCandidate) },
                    "link-scan",
                ).apply { isDaemon = true }
            workers += subnetThread
        }
        workers.forEach { it.start() }
        Thread({
            workers.forEach { worker ->
                try {
                    worker.join()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
            if (isActive.get()) onFinished()
        }, "link-join").apply {
            isDaemon = true
            start()
        }
        return object : DiscoveryHandle {
            override fun stop() {
                isActive.set(false)
                workers.forEach { it.interrupt() }
            }

            override fun awaitStopped(timeoutMs: Long): Boolean {
                val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
                var wasInterrupted = false
                for (worker in workers) {
                    val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                    val shouldJoin = remainingMs > 0 && !wasInterrupted
                    if (shouldJoin) {
                        try {
                            worker.join(remainingMs)
                        } catch (_: InterruptedException) {
                            wasInterrupted = true
                        }
                    }
                }
                if (wasInterrupted) Thread.currentThread().interrupt()
                return workers.none { it.isAlive }
            }
        }
    }

    private fun runMdns(
        local: Inet4Address?,
        isActive: AtomicBoolean,
        onCandidate: (RawCandidate) -> Unit,
        onMdnsFailed: () -> Unit,
    ) {
        try {
            Mdns.discoverOnce(listenMs = MDNS_LISTEN_MS, bindAddr = local, isActive = { isActive.get() }) { device ->
                if (isActive.get()) {
                    onCandidate(
                        RawCandidate(
                            ip = device.ip,
                            name = device.name,
                            mac = device.mac,
                            projectionPort = device.projectionPort,
                            source = DiscoveredSource.MDNS,
                            originKey = device.sourceIp,
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            System.err.println("SocketDiscovery: mDNS scan failed: ${e.message}")
            if (isActive.get()) onMdnsFailed()
        }
    }

    private fun runSubnetScan(
        local: Inet4Address,
        actualPrefixLength: Int,
        isActive: AtomicBoolean,
        onCandidate: (RawCandidate) -> Unit,
    ) {
        val pool =
            Executors.newFixedThreadPool(PROBE_THREADS) { runnable ->
                Thread(runnable, "link-probe").apply { isDaemon = true }
            }
        try {
            // Sweep the window around the actual local address for the interface prefix the
            // host read from link properties; the window stays bounded on large subnets.
            for (ip in probeHostsProvider(local, actualPrefixLength)) {
                if (!isActive.get()) break
                pool.execute { probeHost(ip, isActive, onCandidate) }
            }
        } finally {
            // Normal path must be shutdown(): shutdownNow() would drop queued probes and
            // only the first pool-width addresses would ever be scanned. Interruption is
            // the only signal that asks for shutdownNow() instead.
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

    /** Sequential IDC then IB per host; each probe has its own 1200ms budget. */
    private fun probeHost(
        ip: String,
        isActive: AtomicBoolean,
        onCandidate: (RawCandidate) -> Unit,
    ) {
        if (!isActive.get()) return
        val transport = IdcTransport(ip, ports.idcDetect)
        val info =
            try {
                transport.detect(PROBE_TIMEOUT_MS)
            } finally {
                transport.close()
            }
        if (info != null && isActive.get()) {
            onCandidate(
                RawCandidate(
                    ip = ip,
                    name = info.name,
                    model = info.model,
                    uuid = info.uuid,
                    source = DiscoveredSource.SCAN,
                ),
            )
        }
        if (!isActive.get()) return
        val hello = IbTransport.probeIbHello(ip, ports.ib, PROBE_TIMEOUT_MS) { isActive.get() } ?: return
        if (isActive.get()) {
            onCandidate(
                RawCandidate(
                    ip = ip,
                    source = DiscoveredSource.IB_SCAN,
                    ibVersion = hello.version,
                ),
            )
        }
    }

    private companion object {
        const val MDNS_LISTEN_MS = 5000L
        const val PROBE_THREADS = 24
        const val PROBE_TIMEOUT_MS = 1200
        const val MAX_PROBES = 254
    }
}
