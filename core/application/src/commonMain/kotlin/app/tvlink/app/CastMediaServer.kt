package app.tvlink.app

import app.tvlink.protocol.IpLiterals

/** One listener per cast owner. An entry shares a positional reader until its final HTTP request finishes. */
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
     * then deliver onDrained exactly once after the last request finishes.
     */
    fun register(
        kind: String,
        mime: String,
        input: MediaInput,
        onDrained: () -> Unit,
    ): String

    fun unregister(id: String)

    fun urlFor(id: String): String = "$baseUrl/$id"
}

/** The platform serializes admission and release, and runs the close callback outside the lock. */
internal class MediaReadLeases<Client>(
    private var onDrained: (() -> Unit)?,
) {
    private val clients = mutableSetOf<Client>()
    private var isSealed = false

    fun admit(client: Client): Boolean = !isSealed && clients.add(client)

    fun finish(client: Client): (() -> Unit)? {
        clients.remove(client)
        return takeDrainedCallback()
    }

    fun seal(): List<Client> {
        isSealed = true
        return clients.toList()
    }

    fun takeDrainedCallback(): (() -> Unit)? {
        if (!isSealed || clients.isNotEmpty()) return null
        return onDrained.also { onDrained = null }
    }
}
