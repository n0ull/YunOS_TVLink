package app.tvlink.link

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

enum class DiscoveredSource { MDNS, SCAN, IB_SCAN }

/** A probe result with no scan identity yet; [Discovery] stamps the current scan onto it. */
data class RawCandidate(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val mac: String = "",
    val uuid: String = "",
    val projectionPort: Int = 0,
    val source: DiscoveredSource,
    val ibVersion: String = "",
    /** Identity of the sender for mDNS reports (packet source IP); blank for direct probes. */
    val originKey: String = "",
)

data class DiscoveredDevice(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val mac: String = "",
    val uuid: String = "",
    val projectionPort: Int = 0,
    val source: DiscoveredSource,
    val ibVersion: String = "",
    /** Scan generation this card belongs to; a card from an older scan must not connect. */
    val scanId: Long = 0,
)

fun interface DiscoveryHandle {
    fun stop()

    /** Waits up to [timeoutMs] for started workers to actually exit; false means still running. */
    fun awaitStopped(timeoutMs: Long): Boolean = true
}

/**
 * One controllable discovery run. Production uses real mDNS/subnet sockets;
 * tests substitute a scripted source implementing this same interface.
 */
interface DiscoveryInput {
    fun start(
        onCandidate: (RawCandidate) -> Unit,
        onMdnsFailed: () -> Unit,
        onFinished: () -> Unit,
    ): DiscoveryHandle
}

/**
 * Owns scan state: generations, candidate merging and the 256-card cap.
 *
 * Callbacks are tagged with the epoch that started them, because a blocked socket worker
 * from an older scan can still report late; those reports must never land in a newer scan.
 */
class Discovery(
    private val input: DiscoveryInput,
) {
    data class State(
        val scanning: Boolean = false,
        val devices: List<DiscoveredDevice> = emptyList(),
        val scanId: Long = 0,
        val mdnsFailed: Boolean = false,
    )

    private val mutableState = MutableStateFlow(State())
    val state: StateFlow<State> = mutableState

    private val lock = Any()
    private var epoch = 0L
    private var scanIdCounter = 0L
    private val directByIp = linkedMapOf<String, DiscoveredDevice>()
    private val mdnsByOriginKey = linkedMapOf<String, DiscoveredDevice>()
    private var handle: DiscoveryHandle? = null

    /** Every started input not yet awaited to exit; stopped scans stay here until close settles them. */
    private val unsettledHandles = mutableSetOf<DiscoveryHandle>()
    private var startsInFlight = 0
    private var isClosed = false
    private var isClosing = false
    private var closeReport: CloseReport? = null

    /**
     * Starting a scan always clears the previous cards and stops the previous input first.
     * Unlike the old single-slot pending model, a still-exiting worker may overlap briefly;
     * the epoch tag is what keeps its late reports out of the new scan.
     */
    fun start() {
        val myEpoch: Long
        val previousHandle: DiscoveryHandle?
        synchronized(lock) {
            if (isClosed) return
            epoch++
            myEpoch = epoch
            scanIdCounter++
            startsInFlight++
            directByIp.clear()
            mdnsByOriginKey.clear()
            previousHandle = handle
            handle = null
            mutableState.value = State(scanning = true, scanId = scanIdCounter)
        }
        previousHandle?.stop()
        val newHandle =
            try {
                input.start(
                    onCandidate = { report(it, myEpoch) },
                    onMdnsFailed = { reportMdnsFailed(myEpoch) },
                    onFinished = { finish(myEpoch) },
                )
            } catch (_: Exception) {
                // A failed start must still release close() waiters: reclaim the in-flight
                // slot and end this scan instead of leaving startsInFlight stuck above zero.
                synchronized(lock) {
                    startsInFlight--
                    if (!isClosed && epoch == myEpoch) {
                        mutableState.value = mutableState.value.copy(scanning = false)
                    }
                    (lock as java.lang.Object).notifyAll()
                }
                return
            }
        var lateHandleToStop: DiscoveryHandle? = null
        synchronized(lock) {
            startsInFlight--
            unsettledHandles += newHandle
            if (!isClosed && epoch == myEpoch) {
                handle = newHandle
            } else {
                lateHandleToStop = newHandle
            }
            (lock as java.lang.Object).notifyAll()
        }
        lateHandleToStop?.stop()
    }

    /** Stopping keeps the cards (they stay clickable) but makes late worker reports stale. */
    fun stop() {
        val staleHandle: DiscoveryHandle?
        synchronized(lock) {
            epoch++
            staleHandle = handle
            handle = null
            mutableState.value = mutableState.value.copy(scanning = false)
        }
        staleHandle?.stop()
    }

    /** Wi-Fi route invalidation: old candidates are meaningless on a new network. */
    fun invalidateNetwork() {
        val staleHandle: DiscoveryHandle?
        synchronized(lock) {
            epoch++
            directByIp.clear()
            mdnsByOriginKey.clear()
            staleHandle = handle
            handle = null
            mutableState.value = State(scanning = false, scanId = mutableState.value.scanId)
        }
        staleHandle?.stop()
    }

    /** The card must still belong to the current scan; anything else has expired. */
    fun resolve(
        scanId: Long,
        ip: String,
    ): DiscoveredDevice? =
        synchronized(lock) {
            if (isClosed || scanId != mutableState.value.scanId) {
                null
            } else {
                mutableState.value.devices.firstOrNull { it.ip == ip }
            }
        }

    /**
     * Seals the scan, stops its input, then waits for the started workers to actually exit.
     * Concurrent callers share the one report instead of racing ahead of the workers.
     */
    fun close(): CloseReport {
        val staleHandle: DiscoveryHandle?
        synchronized(lock) {
            val settled = closeReport
            if (settled != null) return settled
            if (isClosing) {
                while (closeReport == null) (lock as java.lang.Object).wait()
                return closeReport as CloseReport
            }
            isClosing = true
            isClosed = true
            epoch++
            staleHandle = handle
            handle = null
            mutableState.value = mutableState.value.copy(scanning = false)
        }
        val report =
            try {
                staleHandle?.stop()
                awaitAllHandlesSettled()
            } catch (e: Exception) {
                if (e is InterruptedException) Thread.currentThread().interrupt()
                CloseReport(closed = false, failedOwner = "DeviceLink", unsettled = 1)
            }
        synchronized(lock) {
            closeReport = report
            (lock as java.lang.Object).notifyAll()
        }
        return report
    }

    /**
     * Waits until every started input has actually exited, including scans that were
     * already stopped or replaced and a start that was still in flight when close began.
     */
    @Throws(InterruptedException::class)
    private fun awaitAllHandlesSettled(): CloseReport {
        val deadlineNanos = System.nanoTime() + CLOSE_TIMEOUT_MS * 1_000_000L
        var isSettled = false
        while (!isSettled && System.nanoTime() < deadlineNanos) {
            val handlesToAwait =
                synchronized(lock) {
                    while (startsInFlight > 0) {
                        val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                        if (remainingMs <= 0) break
                        (lock as java.lang.Object).wait(remainingMs)
                    }
                    unsettledHandles.toList()
                }
            var allStopped = true
            for (handleToAwait in handlesToAwait) {
                val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                val shouldAwait = remainingMs > 0
                val isStopped = shouldAwait && handleToAwait.awaitStopped(remainingMs)
                if (isStopped) {
                    synchronized(lock) { unsettledHandles -= handleToAwait }
                } else {
                    allStopped = false
                }
            }
            isSettled =
                synchronized(lock) {
                    startsInFlight == 0 && unsettledHandles.isEmpty() && allStopped
                }
        }
        return if (isSettled) {
            CloseReport(closed = true)
        } else {
            val unsettledCount =
                synchronized(lock) { unsettledHandles.count { !it.awaitStopped(0) } }
            CloseReport(closed = false, failedOwner = "DeviceLink", unsettled = unsettledCount.coerceAtLeast(1))
        }
    }

    private fun report(
        raw: RawCandidate,
        myEpoch: Long,
    ) {
        synchronized(lock) {
            if (isClosed || epoch != myEpoch || !mutableState.value.scanning) return
            val stamped =
                DiscoveredDevice(
                    ip = raw.ip,
                    name = raw.name,
                    model = raw.model,
                    mac = raw.mac,
                    uuid = raw.uuid,
                    projectionPort = raw.projectionPort,
                    source = raw.source,
                    ibVersion = raw.ibVersion,
                    scanId = mutableState.value.scanId,
                )
            if (raw.source == DiscoveredSource.MDNS) {
                // Keyed by packet source: a sender that changes address replaces its own
                // previous announcement instead of leaving a stale clickable card behind.
                // Direct probe results for the old address are kept separately.
                val originKey = raw.originKey.ifBlank { raw.ip }
                val isNewOrigin = originKey !in mdnsByOriginKey
                if (!isNewOrigin || mdnsByOriginKey.size < MAX_CANDIDATES) {
                    mdnsByOriginKey[originKey] = stamped
                }
            } else {
                val isKnownIp = raw.ip in directByIp || mdnsByOriginKey.values.any { it.ip == raw.ip }
                if (isKnownIp || directByIp.size < MAX_CANDIDATES) {
                    directByIp[raw.ip] = merge(directByIp[raw.ip], stamped)
                }
            }
            publishLocked()
        }
    }

    /** Rebuilds the published cards from direct results plus current mDNS hints. */
    private fun publishLocked() {
        val merged = linkedMapOf<String, DiscoveredDevice>()
        merged.putAll(directByIp)
        for (hint in mdnsByOriginKey.values) {
            val direct = merged[hint.ip]
            if (direct == null && merged.size >= MAX_CANDIDATES) continue
            merged[hint.ip] = if (direct == null) hint else merge(direct, hint)
        }
        val published = merged.values.sortedBy { it.ip }
        mutableState.value = mutableState.value.copy(devices = published.take(MAX_CANDIDATES))
    }

    private fun reportMdnsFailed(myEpoch: Long) {
        synchronized(lock) {
            if (isClosed || epoch != myEpoch) return
            if (mutableState.value.mdnsFailed) return
            mutableState.value = mutableState.value.copy(mdnsFailed = true)
        }
    }

    private fun finish(myEpoch: Long) {
        synchronized(lock) {
            if (isClosed || epoch != myEpoch) return
            mutableState.value = mutableState.value.copy(scanning = false)
            // The input reports finish only after its workers joined, so the handle is settled.
            handle?.let { unsettledHandles -= it }
        }
    }

    /**
     * Direct IDC evidence outranks hints. The winner keeps its source; the loser only
     * fills blank fields, so an IB-only sighting never downgrades an IDC-probed card.
     */
    private fun merge(
        existing: DiscoveredDevice?,
        incoming: DiscoveredDevice,
    ): DiscoveredDevice {
        if (existing == null) return incoming
        val preferred =
            if (incoming.source.priority > existing.source.priority) incoming else existing
        val filler = if (preferred === incoming) existing else incoming
        return preferred.copy(
            name = preferred.name.ifEmpty { filler.name },
            model = preferred.model.ifEmpty { filler.model },
            mac = preferred.mac.ifEmpty { filler.mac },
            uuid = preferred.uuid.ifEmpty { filler.uuid },
            projectionPort = if (preferred.projectionPort != 0) preferred.projectionPort else filler.projectionPort,
            ibVersion = preferred.ibVersion.ifEmpty { filler.ibVersion },
        )
    }

    private val DiscoveredSource.priority: Int
        get() =
            when (this) {
                DiscoveredSource.SCAN -> 3
                DiscoveredSource.MDNS -> 2
                DiscoveredSource.IB_SCAN -> 1
            }

    private companion object {
        const val MAX_CANDIDATES = 256
        const val CLOSE_TIMEOUT_MS = 5000L
    }
}
