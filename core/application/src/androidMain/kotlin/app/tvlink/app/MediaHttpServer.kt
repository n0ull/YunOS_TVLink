package app.tvlink.app

import app.tvlink.protocol.IpAddresses
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Embedded HTTP server the TV pulls cast media from.
 *
 * Binds the current route's local address (address-family faithful: an IPv6 route binds
 * IPv6 and formats bracketed URLs) scanning ports from 8192 upward, at most 100 tries.
 * Only registered unguessable ids are served, and only to the connected TV's canonical
 * source address. One request per connection: GET/HEAD, ignored query, single-range
 * requests answered 206, unsatisfiable ranges 416, unknown paths 404, foreign sources 403,
 * other methods 405. Every header/body write runs under a per-write deadline
 * ([writeTimeoutMillis]): a slow client that stops reading gets its socket closed, which
 * ends the handler, returns its reader lease and its global slot.
 *
 * Lifecycle: [start]/[stop]/[shutdown] never block the caller on socket work. A single
 * lifecycle lock owns the terminal seal, the listener generation and every detach, so a
 * [stop] landing while a worker is still binding only bumps the generation — the worker
 * re-checks its token after the bind and closes the freshly bound socket itself when the
 * turn already rejected it (no late listener can leak). [stop] detaches and hands the
 * close work to the lifecycle thread; [shutdown] additionally seals the instance so no
 * later [start] can bind again. Every accepted socket is tracked from [Listener.admit]
 * (before headers are read or the handler queued) until its handler finishes, and
 * [unsettledHandlers] reports all of it: active handlers, accepted-but-unfinished
 * connections, retiring listeners and pending retirement/writes timer work.
 */
internal class MediaHttpServer(
    @Volatile
    var writeTimeoutMillis: Long = DEFAULT_CAST_WRITE_TIMEOUT_MS,
) {
    /**
     * One registered medium. Sealing, the reader lease and the in-flight socket set are
     * guarded by this entry's own lock: [acquire] checks the seal, opens the lease outside
     * the lock (a blocking cache open must not stall a retire), then re-checks the seal
     * while recording the socket, and [seal] flips the flag and hands out every recorded
     * socket inside the same section. A retire racing a just-admitted read therefore
     * either refuses the read or closes its socket, never leaves it serving.
     */
    private class Entry(
        val mime: String,
        val size: Long,
        val openReader: () -> CastCacheReader?,
    ) {
        private val sockets = mutableSetOf<Socket>()
        private var isSealed = false

        fun acquire(client: Socket): CastCacheReader? {
            synchronized(this) {
                if (isSealed) return null
            }
            val lease = openReader() ?: return null
            val admitted =
                synchronized(this) {
                    if (isSealed) {
                        false
                    } else {
                        sockets += client
                        true
                    }
                }
            if (!admitted) {
                runCatching { lease.close() }
                return null
            }
            return lease
        }

        fun release(client: Socket) {
            synchronized(this) { sockets -= client }
        }

        /** Seals the entry and returns the sockets that must be closed outside this lock. */
        fun seal(): List<Socket> =
            synchronized(this) {
                isSealed = true
                sockets.toList().also { sockets.clear() }
            }
    }

    private class Listener(
        val server: ServerSocket,
        val allowedClientIp: String?,
        /** Bind token of the [start] call that installed this listener. */
        val generation: Long,
    ) {
        @Volatile
        var isOpen = true

        var isRetireScheduled = false

        val clients = mutableSetOf<Socket>()
        val pool =
            ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, java.util.concurrent.ArrayBlockingQueue(4)) { task ->
                Thread(task, "media-http-io").apply { isDaemon = true }
            }

        @Volatile
        var acceptor: Thread? = null
    }

    private sealed interface RangeOutcome {
        data object Full : RangeOutcome

        data class Span(
            val from: Long,
            val to: Long,
        ) : RangeOutcome

        data object Unsatisfiable : RangeOutcome
    }

    private val registryLock = Any()
    private val registry = mutableMapOf<String, Entry>()
    private val clientSlots = Semaphore(MAX_READERS)
    private val timer: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "media-http-timer").apply { isDaemon = true }
        }
    private val activeHandlers = AtomicInteger(0)
    private val lifecycleExecutor =
        Executors.newSingleThreadExecutor { task ->
            Thread(task, "media-http-lifecycle").apply { isDaemon = true }
        }

    private val lifecycleLock = Any()
    private var isSealedInstance = false
    private var generation = 0L
    private var retirementTasksPending = 0
    private var listener: Listener? = null
    private val retiring = mutableListOf<Listener>()

    @Volatile
    var port: Int = 0
        private set

    @Volatile
    var baseUrl: String = ""
        private set

    /** Test barrier: runs on the binding worker after a successful bind, before install. */
    internal var beforeBindInstall: (boundPort: Int) -> Unit = {}

    val isRunning: Boolean
        get() = synchronized(lifecycleLock) { listener?.isOpen == true }

    /**
     * Everything not yet settled: active handlers, accepted-but-unfinished connections
     * (including queued and still-reading-headers ones), retiring listeners whose
     * acceptor/workers have not exited, pending retirement tasks, and — once sealed —
     * a write timer that has not terminated. Zero only when the server is fully quiet.
     */
    val unsettledHandlers: Int
        get() {
            var count = activeHandlers.get()
            synchronized(lifecycleLock) {
                pruneRetiringLocked()
                count += retirementTasksPending
                count += retiring.size
                count += acceptedClientCountLocked()
                if (isSealedInstance && !timer.isTerminated) count += 1
            }
            // A prune here may have dropped the last terminated retiring listener.
            shutdownLifecycleExecutorIfIdle()
            return count
        }

    /** Accepted connections not yet finished, across current and retiring listeners. */
    internal val acceptedClientCount: Int
        get() = synchronized(lifecycleLock) { acceptedClientCountLocked() }

    private fun acceptedClientCountLocked(): Int {
        var total = 0
        listener?.let { total += synchronized(it) { it.clients.size } }
        for (retiredListener in retiring) {
            total += synchronized(retiredListener) { retiredListener.clients.size }
        }
        return total
    }

    fun register(
        id: String,
        mime: String,
        size: Long,
        openReader: () -> CastCacheReader?,
    ) {
        val previous =
            synchronized(registryLock) {
                registry.put(id, Entry(mime, size, openReader))
            }
        previous?.let { closeEntrySockets(it) }
    }

    fun unregister(id: String) {
        val removed = synchronized(registryLock) { registry.remove(id) } ?: return
        closeEntrySockets(removed)
    }

    private fun closeEntrySockets(entry: Entry) {
        val sockets = entry.seal()
        if (sockets.isEmpty()) return
        enqueueLifecycleTask {
            sockets.forEach { runCatching { it.close() } }
        }
    }

    /**
     * (Re)binds to [localBindHost] on the first free port from 8192, allowing only
     * [allowedClientIp] (compared canonically) as the source. [urlHost] is the canonical
     * address advertised to the TV; it defaults to the canonical form of the bind host,
     * so a scoped binding address never leaks a phone-local `%zone` into the URL.
     * False when every candidate port is taken, too many retired listeners are still
     * draining, this instance is sealed, or a concurrent [stop]/[shutdown] rejected the
     * bind while it was in flight (the worker then closes the bound socket itself).
     */
    fun start(
        localBindHost: String,
        allowedClientIp: String?,
        urlHost: String = IpAddresses.canonicalLiteral(localBindHost),
    ): Boolean = startWithToken(localBindHost, allowedClientIp, urlHost) != null

    /**
     * Like [start] but returns the installed listener's bind token (null on failure).
     * The caller keeps the token so a late rejection can stop exactly its own listener
     * via [stopIfCurrent] without ever touching a newer generation's listener.
     */
    fun startWithToken(
        localBindHost: String,
        allowedClientIp: String?,
        urlHost: String = IpAddresses.canonicalLiteral(localBindHost),
    ): Long? {
        val token: Long
        val previous: Listener?
        synchronized(lifecycleLock) {
            if (isSealedInstance) return null
            pruneRetiringLocked()
            // The current listener would become one more retiring listener on rebind.
            val retiringAfterRebind = retiring.size + if (listener != null) 1 else 0
            if (retiringAfterRebind >= MAX_RETIRING && listener != null) return null
            if (retiring.size >= MAX_RETIRING) return null
            token = ++generation
            previous = listener
            listener = null
            port = 0
            baseUrl = ""
            synchronized(registryLock) { registry.clear() }
        }
        previous?.let { retireListenerAsync(it) }
        val bindAddress = runCatching { InetAddress.getByName(localBindHost) }.getOrNull() ?: return null
        val server = bindFirstAvailable(bindAddress) ?: return null
        beforeBindInstall(server.localPort)
        val current = Listener(server, allowedClientIp?.let { IpAddresses.canonicalLiteral(it) }, token)
        if (!installBoundListener(current, token, urlHost)) {
            // Rejected after binding (stop/shutdown/another start won): this worker owns
            // the socket and closes it here, so no listener can appear after the seal.
            runCatching { server.close() }
            return null
        }
        current.acceptor =
            Thread({ acceptLoop(current) }, "media-http").apply {
                isDaemon = true
                start()
            }
        return token
    }

    /**
     * Stops the current listener only when it is the one installed under [token];
     * a newer generation's listener (and its registry) is never touched. The caller
     * uses this to reject its own late bind result after its generation expired.
     * Detaching is non-blocking; socket closes run on the lifecycle thread.
     */
    fun stopIfCurrent(token: Long) {
        val old: Listener?
        synchronized(lifecycleLock) {
            old = listener?.takeIf { it.generation == token }
            if (old != null) {
                listener = null
                port = 0
                baseUrl = ""
                synchronized(registryLock) { registry.clear() }
            }
        }
        old?.let { retireListenerAsync(it) }
    }

    /** First free port from [FIRST_PORT] on [bindAddress], or null when all are taken. */
    private fun bindFirstAvailable(bindAddress: InetAddress): ServerSocket? {
        var bound: ServerSocket? = null
        var candidate = FIRST_PORT
        while (bound == null && candidate < FIRST_PORT + PORT_TRIES) {
            val server = ServerSocket()
            try {
                server.bind(InetSocketAddress(bindAddress, candidate), 50)
                bound = server
            } catch (_: Exception) {
                runCatching { server.close() }
                candidate++
            }
        }
        return bound
    }

    /** Installs [current] iff its bind token is still the live generation. Caller thread. */
    private fun installBoundListener(
        current: Listener,
        token: Long,
        urlHost: String,
    ): Boolean =
        synchronized(lifecycleLock) {
            if (isSealedInstance || generation != token) {
                false
            } else {
                listener = current
                port = current.server.localPort
                baseUrl =
                    if (IpAddresses.isIpv6Literal(urlHost)) "http://[$urlHost]:$port" else "http://$urlHost:$port"
                true
            }
        }

    /**
     * Detaches the current listener and clears the registry without blocking: the
     * generation bump rejects any in-flight [start], and socket closes run on the
     * lifecycle thread. The instance stays usable for a later [start].
     */
    fun stop() {
        val old: Listener?
        synchronized(lifecycleLock) {
            generation++
            old = listener
            listener = null
            port = 0
            baseUrl = ""
            synchronized(registryLock) { registry.clear() }
        }
        old?.let { retireListenerAsync(it) }
    }

    /** [stop] plus sealing this instance terminally and releasing the write timer. */
    fun shutdown() {
        val old: Listener?
        synchronized(lifecycleLock) {
            if (isSealedInstance) {
                old = null
            } else {
                isSealedInstance = true
                generation++
                old = listener
                listener = null
                port = 0
                baseUrl = ""
                synchronized(registryLock) { registry.clear() }
            }
        }
        old?.let { retireListenerAsync(it) }
        timer.shutdownNow()
        shutdownLifecycleExecutorIfIdle()
    }

    private fun retireListenerAsync(retiringListener: Listener) {
        val clients =
            synchronized(retiringListener) {
                if (retiringListener.isRetireScheduled) {
                    emptyList()
                } else {
                    retiringListener.isRetireScheduled = true
                    retiringListener.isOpen = false
                    retiringListener.clients.toList().also { retiringListener.clients.clear() }
                }
            }
        synchronized(lifecycleLock) {
            if (retiringListener !in retiring) retiring += retiringListener
        }
        enqueueLifecycleTask {
            runCatching { retiringListener.server.close() }
            clients.forEach { runCatching { it.close() } }
            retiringListener.pool.shutdown()
        }
    }

    private fun enqueueLifecycleTask(task: () -> Unit) {
        synchronized(lifecycleLock) { retirementTasksPending++ }
        try {
            lifecycleExecutor.execute {
                try {
                    task()
                } finally {
                    finishLifecycleTask()
                }
            }
        } catch (_: RejectedExecutionException) {
            // The executor was already shut down because the instance sealed idle;
            // run the retirement on a fresh daemon instead of dropping it.
            Thread({
                try {
                    task()
                } finally {
                    finishLifecycleTask()
                }
            }, "media-http-lifecycle-late").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun finishLifecycleTask() {
        synchronized(lifecycleLock) {
            retirementTasksPending--
            pruneRetiringLocked()
        }
        shutdownLifecycleExecutorIfIdle()
    }

    private fun shutdownLifecycleExecutorIfIdle() {
        val shouldShutdown =
            synchronized(lifecycleLock) {
                pruneRetiringLocked()
                isSealedInstance && retirementTasksPending == 0 && retiring.isEmpty()
            }
        if (shouldShutdown) lifecycleExecutor.shutdown()
    }

    private fun pruneRetiringLocked() {
        retiring.removeAll { listener ->
            val acceptor = listener.acceptor
            listener.pool.isTerminated && (acceptor == null || !acceptor.isAlive)
        }
    }

    /** Waits (bounded, real time) for retired listeners and retirement tasks to settle. */
    fun awaitStopped(timeoutMillis: Long): Boolean {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceAtLeast(0))
        while (true) {
            val snapshot =
                synchronized(lifecycleLock) {
                    pruneRetiringLocked()
                    retiring.toList() to retirementTasksPending
                }
            val listeners = snapshot.first
            val pending = snapshot.second
            if (listeners.isEmpty() && pending == 0) {
                shutdownLifecycleExecutorIfIdle()
                return true
            }
            if (System.nanoTime() >= deadline) return false
            for (current in listeners) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                current.acceptor?.join(TimeUnit.NANOSECONDS.toMillis(remaining).coerceAtLeast(1))
            }
            for (current in listeners) {
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) return false
                current.pool.awaitTermination(remaining, TimeUnit.NANOSECONDS)
            }
            Thread.sleep(2)
        }
    }

    private fun acceptLoop(current: Listener) {
        while (current.isOpen) {
            val client =
                try {
                    current.server.accept()
                } catch (_: Exception) {
                    if (!current.isOpen) return
                    Thread.sleep(10)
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
                    activeHandlers.incrementAndGet()
                    try {
                        if (current.isOpen) serve(current, client)
                    } catch (_: Exception) {
                        // A handler failure only ends its own connection.
                    } finally {
                        activeHandlers.decrementAndGet()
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
        client.soTimeout = REQUEST_READ_TIMEOUT_MS.toInt()
        val allowed = current.allowedClientIp
        if (!isAllowedSource(client.inetAddress, allowed)) {
            writeSimple(client, 403, "Forbidden")
            return
        }
        val reader = BufferedReader(InputStreamReader(client.inputStream, Charsets.ISO_8859_1))
        val requestLine = readLimitedLine(reader, MAX_LINE_CHARS) ?: return
        val parts = requestLine.split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val target = parts[1]
        val rangeResult = readRangeHeader(reader) ?: return
        val rangeHeader = rangeResult.value
        if (method != "GET" && method != "HEAD") {
            writeSimple(client, 405, "Method Not Allowed")
            return
        }
        val path = target.substringBefore('?').removePrefix("/")
        val entry =
            synchronized(registryLock) { registry[path] } ?: run {
                writeSimple(client, 404, "Not Found")
                return
            }
        // Admission is one atomic step with sealing: a retired entry either refuses the
        // lease here or has this socket registered for its seal-time close.
        val mediaReader =
            entry.acquire(client) ?: run {
                writeSimple(client, 404, "Not Found")
                return
            }
        try {
            serveEntry(client, entry, method == "HEAD", rangeHeader, mediaReader)
        } finally {
            entry.release(client)
            mediaReader.close()
        }
    }

    private fun serveEntry(
        client: Socket,
        entry: Entry,
        isHead: Boolean,
        rangeHeader: String?,
        mediaReader: CastCacheReader,
    ) {
        val total = entry.size
        when (val outcome = resolveRange(rangeHeader, total)) {
            RangeOutcome.Unsatisfiable -> {
                writeHeaders(
                    client,
                    "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Type: ${entry.mime}\r\n" +
                        "Content-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n",
                )
            }

            is RangeOutcome.Span -> {
                writeHeaders(
                    client,
                    "HTTP/1.1 206 Partial Content\r\nContent-Type: ${entry.mime}\r\nAccept-Ranges: bytes\r\n" +
                        "Content-Range: bytes ${outcome.from}-${outcome.to}/$total\r\n" +
                        "Content-Length: ${outcome.to - outcome.from + 1}\r\nConnection: close\r\n\r\n",
                )
                if (!isHead) pump(client, mediaReader, outcome.from, outcome.to - outcome.from + 1)
            }

            RangeOutcome.Full -> {
                writeHeaders(
                    client,
                    "HTTP/1.1 200 OK\r\nContent-Type: ${entry.mime}\r\nAccept-Ranges: bytes\r\n" +
                        "Content-Length: $total\r\nConnection: close\r\n\r\n",
                )
                if (!isHead && total > 0) pump(client, mediaReader, 0, total)
            }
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
        val headers =
            "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        runCatching { timedWrite(client, headers.toByteArray(Charsets.ISO_8859_1), 0, headers.length) }
    }

    /**
     * One bounded write: a timer closes the socket when this chunk cannot be flushed within
     * [writeTimeoutMillis], unblocking the writer with an exception. Steady progress across
     * chunks is fine; only a stalled chunk trips the deadline.
     */
    private fun timedWrite(
        client: Socket,
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) {
        if (length == 0) return
        val finished = AtomicBoolean(false)
        val killer =
            try {
                timer.schedule(
                    {
                        if (!finished.get()) runCatching { client.close() }
                    },
                    writeTimeoutMillis.coerceAtLeast(1),
                    TimeUnit.MILLISECONDS,
                )
            } catch (_: RejectedExecutionException) {
                null
            }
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
                line.append('\r')
                line.append(following.toChar())
                continue
            }
            line.append(next.toChar())
        }
        return null
    }

    /** Present-but-absent distinction: a completed header block whose Range may be absent. */
    private data class RangeHeader(
        val value: String?,
    )

    private fun readRangeHeader(reader: BufferedReader): RangeHeader? {
        var range: String? = null
        var totalChars = 0
        while (true) {
            val line = readLimitedLine(reader, MAX_LINE_CHARS) ?: return null
            totalChars += line.length + 2
            if (totalChars > MAX_HEADER_CHARS) return null
            if (line.isEmpty()) return RangeHeader(range)
            val colon = line.indexOf(':')
            if (colon > 0 && line.substring(0, colon).trim().equals("Range", ignoreCase = true)) {
                range = line.substring(colon + 1).trim(' ', '\t')
            }
        }
    }

    private fun resolveRange(
        rangeHeader: String?,
        total: Long,
    ): RangeOutcome {
        if (rangeHeader == null) return RangeOutcome.Full
        val match = RANGE_REGEX.matchEntire(rangeHeader.trim()) ?: return RangeOutcome.Unsatisfiable
        val startText = match.groupValues[1]
        val endText = match.groupValues[2]
        if (startText.isEmpty() && endText.isEmpty()) return RangeOutcome.Unsatisfiable
        if (total <= 0) return RangeOutcome.Unsatisfiable
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull() ?: return RangeOutcome.Unsatisfiable
            if (suffix <= 0) return RangeOutcome.Unsatisfiable
            return RangeOutcome.Span(maxOf(0, total - suffix), total - 1)
        }
        val from = startText.toLongOrNull() ?: return RangeOutcome.Unsatisfiable
        if (from >= total) return RangeOutcome.Unsatisfiable
        val requestedEnd =
            if (endText.isEmpty()) {
                total - 1
            } else {
                endText.toLongOrNull() ?: return RangeOutcome.Unsatisfiable
            }
        if (requestedEnd < from) return RangeOutcome.Unsatisfiable
        return RangeOutcome.Span(from, minOf(requestedEnd, total - 1))
    }

    fun urlFor(id: String): String = "$baseUrl/$id"

    companion object {
        /**
         * Whether [client] may pull media: an unset [allowedClientIp] admits everyone,
         * otherwise the client's canonical address must equal the allowed canonical
         * address, so textual spellings of one IPv6 address compare equal. Internal for
         * unit tests: a single-loopback host cannot originate a second IPv6 source, so
         * the mismatch half of this predicate is verified here rather than over a socket.
         */
        internal fun isAllowedSource(
            client: InetAddress,
            allowedClientIp: String?,
        ): Boolean =
            allowedClientIp == null || IpAddresses.canonical(client) == IpAddresses.canonicalLiteral(allowedClientIp)

        const val FIRST_PORT = 8192
        const val PORT_TRIES = 100
        const val MAX_READERS = 8
        const val MAX_RETIRING = 2
        const val COPY_BUFFER_SIZE = 256 * 1024
        const val MAX_LINE_CHARS = 8 * 1024
        const val MAX_HEADER_CHARS = 32 * 1024
        const val REQUEST_READ_TIMEOUT_MS = 10_000L
        val RANGE_REGEX = Regex("""bytes=(\d*)-(\d*)""")

        /** Content-Type from a display name's extension; the fallback is octet-stream. */
        fun mimeOf(displayName: String): String =
            MIME_TYPES[displayName.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"

        val MIME_TYPES =
            mapOf(
                "mp4" to "video/mp4",
                "mkv" to "video/x-matroska",
                "ts" to "video/mp2t",
                "webm" to "video/webm",
                "mov" to "video/quicktime",
                "m4v" to "video/x-m4v",
                "avi" to "video/x-msvideo",
                "mp3" to "audio/mpeg",
                "aac" to "audio/aac",
                "flac" to "audio/flac",
                "wav" to "audio/wav",
                "ogg" to "audio/ogg",
                "m4a" to "audio/mp4",
                "jpg" to "image/jpeg",
                "jpeg" to "image/jpeg",
                "png" to "image/png",
                "webp" to "image/webp",
                "gif" to "image/gif",
            )
    }
}
