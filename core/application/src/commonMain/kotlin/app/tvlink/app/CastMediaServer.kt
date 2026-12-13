package app.tvlink.app

import app.tvlink.protocol.IpLiterals

/** One listener per cast owner. Reader leases include time spent opening and closing the cache. */
internal interface CastMediaServer {
    var writeTimeoutMillis: Long
    val isRunning: Boolean
    val baseUrl: String

    fun start(
        localBindHost: String,
        allowedClientIp: String?,
        urlHost: String = IpLiterals.canonicalLiteral(localBindHost),
    ): Boolean

    fun stop()

    fun shutdown()

    /**
     * Returns an unguessable path id. Both unregister and listener shutdown seal the entry,
     * then deliver onDrained exactly once after every pending and active reader has closed.
     */
    fun register(
        kind: String,
        mime: String,
        size: Long,
        onDrained: () -> Unit,
        openReader: () -> CastCacheReader?,
    ): String

    fun unregister(id: String)

    fun urlFor(id: String): String = "$baseUrl/$id"
}

/**
 * The platform serializes these transitions and runs callbacks outside its lock.
 * Blocking reader opens are reserved before they begin, so a concurrent stop cannot
 * delete a file while its reader is being acquired.
 */
internal class MediaReadLeases<Client>(
    private var onDrained: (() -> Unit)?,
) {
    private val clients = mutableSetOf<Client>()
    private var isSealed = false
    private var inFlight = 0

    fun reserve(): Boolean {
        if (isSealed) return false
        inFlight++
        return true
    }

    fun admit(client: Client): Boolean {
        if (isSealed) return false
        clients += client
        return true
    }

    fun detach(client: Client) {
        clients -= client
    }

    fun seal(): List<Client> {
        isSealed = true
        return clients.toList().also { clients.clear() }
    }

    fun finish(): (() -> Unit)? {
        check(inFlight > 0)
        inFlight--
        return takeDrainedCallback()
    }

    fun takeDrainedCallback(): (() -> Unit)? {
        if (!isSealed || inFlight > 0) return null
        return onDrained.also { onDrained = null }
    }
}
