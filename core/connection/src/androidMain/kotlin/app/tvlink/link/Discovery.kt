package app.tvlink.link

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Owns scan state: scan generations, candidate merging, Wi-Fi route invalidation and
 * the 256-card cap.
 *
 * When [discoveryInput] is null (production), this class assembles real socket discovery
 * backed by its own [WifiIdentityTracker]. Callbacks are tagged with the epoch that started
 * them so late reports from a stopped scan cannot land in a newer scan.
 */
class Discovery(
    discoveryInput: DiscoveryInput?,
    ports: ConnectionPorts = ConnectionPorts(),
) {
    private val wifiTracker = WifiIdentityTracker()
    private val input: DiscoveryInput = discoveryInput ?: productionDiscoveryInput(wifiTracker, ports)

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
    private var isClosed = false

    fun start() {
        val myEpoch: Long
        val previousHandle: DiscoveryHandle?
        synchronized(lock) {
            if (isClosed) return
            myEpoch = ++epoch
            scanIdCounter++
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
                synchronized(lock) {
                    if (!isClosed && epoch == myEpoch) {
                        mutableState.value = mutableState.value.copy(scanning = false)
                    }
                }
                return
            }
        var lateHandleToStop: DiscoveryHandle? = null
        synchronized(lock) {
            if (!isClosed && epoch == myEpoch) {
                handle = newHandle
            } else {
                lateHandleToStop = newHandle
            }
        }
        lateHandleToStop?.stop()
    }

    /** Stopping keeps the cards (they stay clickable) while invalidating late worker reports. */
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

    /**
     * Merges one platform Wi-Fi observation into DeviceLink's single valid identity.
     * Returns true exactly once per route invalidation so the caller can disconnect,
     * prompt and rescan.
     */
    fun onWifiObservation(observation: WifiObservation): Boolean {
        val hadUsableIdentity = wifiTracker.current().isUsable()
        if (wifiTracker.onObservation(observation)) {
            invalidateNetwork()
            return true
        }
        if (observation is WifiObservation.Available && !hadUsableIdentity && wifiTracker.current().isUsable()) {
            val shouldRestart = synchronized(lock) { !isClosed && mutableState.value.scanning }
            if (shouldRestart) start()
        }
        return false
    }

    private fun WifiIdentity?.isUsable(): Boolean = this != null && address != null && prefixLength != null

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

    fun close() {
        val staleHandle: DiscoveryHandle?
        synchronized(lock) {
            if (isClosed) return
            isClosed = true
            epoch++
            staleHandle = handle
            handle = null
            mutableState.value = mutableState.value.copy(scanning = false)
        }
        staleHandle?.stop()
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
                val originKey = raw.originKey.ifBlank { raw.ip }
                if (originKey in mdnsByOriginKey || mdnsByOriginKey.size < MAX_CANDIDATES) {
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

    private fun publishLocked() {
        val merged = linkedMapOf<String, DiscoveredDevice>()
        merged.putAll(directByIp)
        for (hint in mdnsByOriginKey.values) {
            val direct = merged[hint.ip]
            if (direct == null && merged.size >= MAX_CANDIDATES) continue
            merged[hint.ip] = if (direct == null) hint else merge(direct, hint)
        }
        mutableState.value = mutableState.value.copy(devices = merged.values.sortedBy { it.ip }.take(MAX_CANDIDATES))
    }

    private fun reportMdnsFailed(myEpoch: Long) {
        synchronized(lock) {
            if (isClosed || epoch != myEpoch || mutableState.value.mdnsFailed) return
            mutableState.value = mutableState.value.copy(mdnsFailed = true)
        }
    }

    private fun finish(myEpoch: Long) {
        synchronized(lock) {
            if (isClosed || epoch != myEpoch) return
            mutableState.value = mutableState.value.copy(scanning = false)
        }
    }

    private fun merge(
        existing: DiscoveredDevice?,
        incoming: DiscoveredDevice,
    ): DiscoveredDevice {
        if (existing == null) return incoming
        val preferred = if (incoming.source.priority > existing.source.priority) incoming else existing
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
    }
}
