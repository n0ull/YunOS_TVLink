package app.tvlink.app

import app.tvlink.protocol.IpAddresses
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Embedded HTTP/1.1 server the TV pulls cast media from (S10).
 *
 * Serves only registered unguessable ids to the connected TV's canonical IP: GET/HEAD,
 * ignored query, single Range (206/416), 403 foreign IP, 404 unknown path, 405 other method,
 * and per-chunk write timeout so a slow client cannot hold sockets forever.
 */
internal class MediaHttpServer(
    @Volatile
    override var writeTimeoutMillis: Long = DEFAULT_CAST_WRITE_TIMEOUT_MS,
) : CastMediaServer {
    private class Entry(
        val mime: String,
        val size: Long,
        private val openReader: () -> CastCacheReader?,
        onDrained: () -> Unit,
    ) {
        private val leases = MediaReadLeases<Socket>(onDrained)

        fun acquire(client: Socket): CastCacheReader? {
            if (!synchronized(leases) { leases.reserve() }) return null
            val reader =
                try {
                    openReader()
                } catch (error: Throwable) {
                    finishInFlight()
                    throw error
                }
            if (reader != null && synchronized(leases) { leases.admit(client) }) return reader
            if (reader != null) runCatching { reader.close() }
            finishInFlight()
            return null
        }

        fun release(
            client: Socket,
            reader: CastCacheReader,
        ) {
            synchronized(leases) { leases.detach(client) }
            runCatching { reader.close() }
            finishInFlight()
        }

        fun closeAll() {
            val sockets = synchronized(leases) { leases.seal() }
            sockets.forEach { runCatching { it.close() } }
            val onDrained = synchronized(leases) { leases.takeDrainedCallback() }
            onDrained?.invoke()
        }

        private fun finishInFlight() {
            val onDrained = synchronized(leases) { leases.finish() }
            onDrained?.invoke()
        }
    }

    private class Listener(
        val server: ServerSocket,
        val allowedClientIp: String?,
    ) {
        @Volatile
        var isOpen = true
        val clients = mutableSetOf<Socket>()
        val pool =
            ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4)) { task ->
                Thread(task, "media-http-io").apply { isDaemon = true }
            }

        fun close() {
            val activeClients =
                synchronized(this) {
                    isOpen = false
                    clients.toList().also { clients.clear() }
                }
            runCatching { server.close() }
            activeClients.forEach { runCatching { it.close() } }
            pool.shutdownNow()
        }
    }

    private val lock = Any()
    private val registry = mutableMapOf<String, Entry>()
    private val clientSlots = Semaphore(MAX_READERS)
    private val timer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "media-http-timer").apply { isDaemon = true }
        }
    private var isShutdown = false
    private var listener: Listener? = null

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    override var baseUrl: String = ""
        private set

    override val isRunning: Boolean
        get() = synchronized(lock) { listener?.isOpen == true }

    override fun register(
        kind: String,
        mime: String,
        size: Long,
        onDrained: () -> Unit,
        openReader: () -> CastCacheReader?,
    ): String {
        val id = "$kind-${UUID.randomUUID()}"
        val entry = Entry(mime, size, openReader, onDrained)
        val previous = synchronized(lock) { registry.put(id, entry) }
        previous?.closeAll()
        return id
    }

    override fun unregister(id: String) {
        val removed = synchronized(lock) { registry.remove(id) }
        removed?.closeAll()
    }

    override fun start(
        localBindHost: String,
        allowedClientIp: String?,
        urlHost: String,
    ): Boolean {
        val previous = detachListener(seal = false)
        previous?.close()
        if (synchronized(lock) { isShutdown }) return false
        val bindAddress = runCatching { InetAddress.getByName(localBindHost) }.getOrNull() ?: return false
        val server = bindFirstAvailable(bindAddress) ?: return false
        val current = Listener(server, allowedClientIp?.let { IpAddresses.canonicalLiteral(it) })
        val installed =
            synchronized(lock) {
                if (isShutdown || listener != null) {
                    false
                } else {
                    listener = current
                    port = server.localPort
                    baseUrl =
                        if (IpAddresses.isIpv6Literal(urlHost)) "http://[$urlHost]:$port" else "http://$urlHost:$port"
                    true
                }
            }
        if (!installed) {
            runCatching { server.close() }
            return false
        }
        Thread({ acceptLoop(current) }, "media-http").apply {
            isDaemon = true
            start()
        }
        return true
    }

    override fun stop() {
        detachListener(seal = false)?.close()
    }

    override fun shutdown() {
        detachListener(seal = true)?.close()
        timer.shutdownNow()
    }

    private fun detachListener(seal: Boolean): Listener? {
        val entries: List<Entry>
        val old: Listener?
        synchronized(lock) {
            if (seal) isShutdown = true
            old = listener
            listener = null
            port = 0
            baseUrl = ""
            entries = registry.values.toList()
            registry.clear()
        }
        entries.forEach { it.closeAll() }
        return old
    }

    private fun bindFirstAvailable(bindAddress: InetAddress): ServerSocket? {
        for (candidate in FIRST_PORT until FIRST_PORT + PORT_TRIES) {
            val server = ServerSocket()
            try {
                server.bind(InetSocketAddress(bindAddress, candidate), 50)
                return server
            } catch (_: Exception) {
                runCatching { server.close() }
            }
        }
        return null
    }

    private fun acceptLoop(current: Listener) {
        while (current.isOpen) {
            val client =
                try {
                    current.server.accept()
                } catch (_: Exception) {
                    if (!current.isOpen) return
                    continue
                }
            admit(current, client)
        }
    }

    private fun admit(
        current: Listener,
        client: Socket,
    ) {
        synchronized(current) {
            if (!current.isOpen || !clientSlots.tryAcquire()) {
                runCatching { client.close() }
                return
            }
            current.clients += client
            try {
                current.pool.execute {
                    try {
                        if (current.isOpen) serve(current, client)
                    } catch (_: Exception) {
                        // A handler error only ends its own connection.
                    } finally {
                        synchronized(current) { current.clients.remove(client) }
                        runCatching { client.close() }
                        clientSlots.release()
                    }
                }
            } catch (_: RejectedExecutionException) {
                current.clients.remove(client)
                runCatching { client.close() }
                clientSlots.release()
            }
        }
    }

    private fun serve(
        current: Listener,
        client: Socket,
    ) {
        client.soTimeout = REQUEST_READ_TIMEOUT_MS
        if (!isAllowedSource(client.inetAddress, current.allowedClientIp)) {
            writeSimple(client, 403, "Forbidden")
            return
        }
        val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.ISO_8859_1))
        val request = MediaHttp.parseRequest { readLimitedLine(reader, MAX_LINE_CHARS) } ?: return
        if (!request.isSupported) {
            writeSimple(client, 405, "Method Not Allowed")
            return
        }
        val entry = synchronized(lock) { registry[request.path] }
        val mediaReader = entry?.acquire(client)
        if (entry == null || mediaReader == null) {
            writeSimple(client, 404, "Not Found")
            return
        }
        try {
            val response = MediaHttp.response(request, entry.mime, entry.size)
            writeHeaders(client, response.headers)
            if (response.bytesToSend > 0) {
                pump(client, mediaReader, response.from, response.bytesToSend)
            }
        } finally {
            entry.release(client, mediaReader)
        }
    }

    private fun pump(
        client: Socket,
        mediaReader: CastCacheReader,
        from: Long,
        length: Long,
    ) {
        val buffer = ByteArray(COPY_BUFFER_SIZE)
        var position = from
        var remaining = length
        while (remaining > 0) {
            val wanted = minOf(buffer.size.toLong(), remaining).toInt()
            val read = mediaReader.readAt(position, buffer, 0, wanted)
            if (read <= 0) return
            timedWrite(client, buffer, 0, read)
            position += read
            remaining -= read
        }
    }

    private fun writeHeaders(
        client: Socket,
        headers: String,
    ) = timedWrite(client, headers.toByteArray(Charsets.ISO_8859_1), 0, headers.length)

    private fun writeSimple(
        client: Socket,
        code: Int,
        reason: String,
    ) {
        val headers = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        runCatching { timedWrite(client, headers.toByteArray(Charsets.ISO_8859_1), 0, headers.length) }
    }

    private fun timedWrite(
        client: Socket,
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (length == 0) return
        val finished = AtomicBoolean(false)
        val killer =
            runCatching {
                timer.schedule(
                    { if (!finished.get()) runCatching { client.close() } },
                    writeTimeoutMillis.coerceAtLeast(1),
                    TimeUnit.MILLISECONDS,
                )
            }.getOrNull()
        try {
            val out = client.getOutputStream()
            out.write(bytes, offset, length)
            out.flush()
            finished.set(true)
        } finally {
            killer?.cancel(false)
            finished.set(true)
        }
    }

    private fun readLimitedLine(
        reader: BufferedReader,
        limit: Int,
    ): String? {
        val line = StringBuilder()
        while (line.length < limit) {
            val next = reader.read()
            if (next == -1) return line.takeIf { it.isNotEmpty() }?.toString()
            if (next == '\n'.code) return line.toString()
            if (next == '\r'.code) {
                val following = reader.read()
                if (following == -1 || following == '\n'.code) return line.toString()
                line.append('\r').append(following.toChar())
                continue
            }
            line.append(next.toChar())
        }
        return null
    }

    companion object {
        internal fun isAllowedSource(
            client: InetAddress,
            allowedClientIp: String?,
        ): Boolean = MediaHttp.isAllowedSource(IpAddresses.canonical(client), allowedClientIp)

        const val FIRST_PORT = 8192
        const val PORT_TRIES = 100
        const val MAX_READERS = 8
        const val COPY_BUFFER_SIZE = 256 * 1024
        const val MAX_LINE_CHARS = 8 * 1024
        const val REQUEST_READ_TIMEOUT_MS = 10_000
    }
}
