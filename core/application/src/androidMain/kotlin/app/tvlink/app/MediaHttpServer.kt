package app.tvlink.app

import app.tvlink.protocol.IpAddresses
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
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
    var writeTimeoutMillis: Long = DEFAULT_CAST_WRITE_TIMEOUT_MS,
) {
    private class Entry(
        val mime: String,
        val size: Long,
        val openReader: () -> CastCacheReader?,
    ) {
        private val sockets = mutableSetOf<Socket>()
        private var isSealed = false
        private var inFlight = 0
        private var onDrained: (() -> Unit)? = null

        fun acquire(client: Socket): CastCacheReader? {
            val entered =
                synchronized(this) {
                    if (isSealed) {
                        false
                    } else {
                        inFlight++
                        true
                    }
                }
            if (!entered) return null
            val reader =
                try {
                    openReader()
                } catch (error: Throwable) {
                    finishInFlight()
                    throw error
                }
            val admitted =
                reader != null &&
                    synchronized(this) {
                        if (isSealed) {
                            false
                        } else {
                            sockets += client
                            true
                        }
                    }
            if (!admitted) {
                if (reader != null) runCatching { reader.close() }
                finishInFlight()
                return null
            }
            return reader
        }

        fun release(
            client: Socket,
            reader: CastCacheReader,
        ) {
            synchronized(this) { sockets -= client }
            runCatching { reader.close() }
            finishInFlight()
        }

        fun closeAll(onDrained: (() -> Unit)? = null): List<Socket> {
            val socketsToClose: List<Socket>
            val drainNow: (() -> Unit)?
            synchronized(this) {
                isSealed = true
                socketsToClose = sockets.toList().also { sockets.clear() }
                if (onDrained != null) {
                    val previous = this.onDrained
                    this.onDrained =
                        if (previous == null) {
                            onDrained
                        } else {
                            {
                                previous()
                                onDrained()
                            }
                        }
                }
                drainNow = if (inFlight == 0) this.onDrained.also { this.onDrained = null } else null
            }
            drainNow?.invoke()
            return socketsToClose
        }

        private fun finishInFlight() {
            val drainNow =
                synchronized(this) {
                    inFlight--
                    if (isSealed && inFlight == 0) onDrained.also { onDrained = null } else null
                }
            drainNow?.invoke()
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

    private sealed interface RangeOutcome {
        data object Full : RangeOutcome

        data class Span(
            val from: Long,
            val to: Long,
        ) : RangeOutcome

        data object Unsatisfiable : RangeOutcome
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
    var baseUrl: String = ""
        private set

    val isRunning: Boolean
        get() = synchronized(lock) { listener?.isOpen == true }

    fun register(
        id: String,
        mime: String,
        size: Long,
        openReader: () -> CastCacheReader?,
    ) {
        val previous = synchronized(lock) { registry.put(id, Entry(mime, size, openReader)) }
        previous?.closeAll()?.forEach { runCatching { it.close() } }
    }

    fun unregister(
        id: String,
        onDrained: (() -> Unit)? = null,
    ) {
        val removed = synchronized(lock) { registry.remove(id) }
        if (removed == null) {
            onDrained?.invoke()
            return
        }
        removed.closeAll(onDrained).forEach { runCatching { it.close() } }
    }

    fun start(
        localBindHost: String,
        allowedClientIp: String?,
        urlHost: String = IpAddresses.canonicalLiteral(localBindHost),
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

    fun stop() {
        detachListener(seal = false)?.close()
    }

    fun shutdown() {
        detachListener(seal = true)?.close()
        timer.shutdownNow()
    }

    fun urlFor(id: String): String = "$baseUrl/$id"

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
        entries.forEach { entry -> entry.closeAll().forEach { runCatching { it.close() } } }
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
        val parts = (readLimitedLine(reader, MAX_LINE_CHARS) ?: return).split(' ')
        if (parts.size < 2) return
        val method = parts[0]
        val target = parts[1]
        val rangeHeader = readRangeHeader(reader) ?: return
        if (method != "GET" && method != "HEAD") {
            writeSimple(client, 405, "Method Not Allowed")
            return
        }
        val path = target.substringBefore('?').removePrefix("/")
        val entry = synchronized(lock) { registry[path] }
        val mediaReader = entry?.acquire(client)
        if (entry == null || mediaReader == null) {
            writeSimple(client, 404, "Not Found")
            return
        }
        try {
            serveEntry(client, entry, method == "HEAD", rangeHeader.value, mediaReader)
        } finally {
            entry.release(client, mediaReader)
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
        if ((startText.isEmpty() && endText.isEmpty()) || total <= 0) return RangeOutcome.Unsatisfiable
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull()?.takeIf { it > 0 } ?: return RangeOutcome.Unsatisfiable
            return RangeOutcome.Span(maxOf(0, total - suffix), total - 1)
        }
        val from = startText.toLongOrNull()?.takeIf { it < total } ?: return RangeOutcome.Unsatisfiable
        val end = if (endText.isEmpty()) total - 1 else endText.toLongOrNull() ?: return RangeOutcome.Unsatisfiable
        return if (end < from) RangeOutcome.Unsatisfiable else RangeOutcome.Span(from, minOf(end, total - 1))
    }

    companion object {
        internal fun isAllowedSource(
            client: InetAddress,
            allowedClientIp: String?,
        ): Boolean =
            allowedClientIp == null || IpAddresses.canonical(client) == IpAddresses.canonicalLiteral(allowedClientIp)

        const val FIRST_PORT = 8192
        const val PORT_TRIES = 100
        const val MAX_READERS = 8
        const val COPY_BUFFER_SIZE = 256 * 1024
        const val MAX_LINE_CHARS = 8 * 1024
        const val MAX_HEADER_CHARS = 32 * 1024
        const val REQUEST_READ_TIMEOUT_MS = 10_000
        val RANGE_REGEX = Regex("""bytes=(\d*)-(\d*)""")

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
