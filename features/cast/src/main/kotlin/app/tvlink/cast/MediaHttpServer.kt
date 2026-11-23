package app.tvlink.cast

import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

/**
 * Embedded HTTP server the TV pulls media from (NanoHTTPD-style).
 * Binds from 8192 upward; serves only registered ids; supports Range / 206.
 * See docs/re/04.
 */
internal class MediaHttpServer {
    private data class Entry(
        val media: PreparedCastMedia,
        val mime: String,
    ) {
        val file get() = media.file
        val readers = mutableSetOf<Socket>()
    }

    private class Listener(
        val server: ServerSocket,
        val allowedClientIp: String?,
        val permitsRead: () -> Boolean,
    ) {
        val clients = mutableSetOf<Socket>()
        val pool =
            ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(4)) { task ->
                Thread(task, "media-http-io").apply { isDaemon = true }
            }
        lateinit var acceptor: Thread

        @Volatile var isOpen = true
    }

    private val registry = mutableMapOf<String, Entry>()
    private val clientSlots = Semaphore(8)
    private var listener: Listener? = null
    private val retiring = mutableListOf<Listener>()

    @Volatile
    var port = 0
        private set

    @Volatile
    var baseUrl: String = ""
        private set

    /** Register [file] under [id] (e.g. "video-item-12"); returns the URL path segment. */
    fun register(
        id: String,
        file: File,
        mime: String = mimeOf(file.name),
    ): String = register(id, PreparedCastMedia(file), mime)

    fun register(
        id: String,
        media: PreparedCastMedia,
        mime: String = mimeOf(media.title),
    ): String {
        val previous =
            synchronized(registry) {
                registry.put(id, Entry(media, mime))?.let { it to it.readers.toList() }
            }
        previous?.let { (entry, readers) -> retire(entry, readers) }
        return id
    }

    fun unregister(id: String) {
        val removed =
            synchronized(registry) {
                val entry = registry.remove(id) ?: return
                entry to entry.readers.toList()
            }
        retire(removed.first, removed.second)
    }

    fun clear() {
        val removed =
            synchronized(registry) {
                registry.values.map { it to it.readers.toList() }.also { registry.clear() }
            }
        removed.forEach { (entry, readers) -> retire(entry, readers) }
    }

    private fun retire(
        entry: Entry,
        readers: List<Socket>,
    ) {
        readers.forEach(::close)
        entry.media.close()
    }

    fun urlFor(id: String) = "$baseUrl/$id"

    @Synchronized
    fun start(
        localIp: String,
        startPort: Int = 8192,
        allowedClientIp: String? = null,
        permitsRead: () -> Boolean = { true },
    ): Boolean {
        stop()
        if (retiring.size >= 2) return false
        var p = startPort
        var ss: ServerSocket? = null
        while (p < startPort + 100) {
            try {
                ss = ServerSocket(p)
                break
            } catch (e: Exception) {
                System.err.println("MediaHttpServer: bind port $p failed: ${e.message}")
                p++
            }
        }
        if (ss == null) return false
        val current = Listener(ss, allowedClientIp, permitsRead)
        listener = current
        port = ss.localPort
        baseUrl = "http://$localIp:$port"
        current.acceptor =
            Thread({ acceptLoop(current) }, "media-http").apply {
                isDaemon = true
            }
        current.acceptor.start()
        return true
    }

    @Synchronized
    fun stop() {
        val old = listener
        listener = null
        port = 0
        baseUrl = ""
        if (old != null) {
            val clients =
                synchronized(old) {
                    old.isOpen = false
                    old.clients.toList().also { old.clients.clear() }
                }
            runCatching { old.server.close() }
            clients.forEach(::close)
            old.pool.shutdown()
            retiring.add(old)
        }
        clear()
        retiring.removeAll { it.pool.isTerminated && !it.acceptor.isAlive }
    }

    suspend fun awaitStopped() {
        while (hasRetiringListeners()) delay(10)
    }

    @Synchronized
    private fun hasRetiringListeners(): Boolean {
        retiring.removeAll { it.pool.isTerminated && !it.acceptor.isAlive }
        return retiring.isNotEmpty()
    }

    private fun acceptLoop(current: Listener) {
        var backoffMs = 0L
        while (current.isOpen) {
            try {
                val client = current.server.accept()
                backoffMs = 0
                admit(current, client)
            } catch (e: Exception) {
                if (!current.isOpen) return
                System.err.println("MediaHttpServer: accept failed: ${e.message}")
                backoffMs = sleepBackoff(current, backoffMs)
            }
        }
    }

    /** Exponential accept-failure backoff (10ms doubling to 1s); no-op once stopped. */
    private fun sleepBackoff(
        current: Listener,
        backoffMs: Long,
    ): Long {
        if (!current.isOpen) return backoffMs
        val next = if (backoffMs == 0L) 10L else minOf(backoffMs * 2, 1000)
        Thread.sleep(next)
        return next
    }

    private fun admit(
        current: Listener,
        client: Socket,
    ) {
        synchronized(current) {
            if (!current.isOpen || !clientSlots.tryAcquire()) return close(client)
            current.clients.add(client)
            try {
                current.pool.execute {
                    try {
                        if (current.isOpen) serve(current, client)
                    } finally {
                        synchronized(current) { current.clients.remove(client) }
                        close(client)
                        clientSlots.release()
                    }
                }
            } catch (_: RejectedExecutionException) {
                current.clients.remove(client)
                close(client)
                clientSlots.release()
            }
        }
    }

    private fun serve(
        current: Listener,
        client: Socket,
    ) {
        try {
            client.soTimeout = 10_000
            val allowed = current.allowedClientIp
            if (allowed != null && client.inetAddress.hostAddress != allowed) {
                // 拒绝须留痕（实际源 vs 期望）：双网卡 TV 从另一接口回拉被误拒时可排障
                System.err.println("MediaHttpServer: rejected ${client.inetAddress.hostAddress} (allowed: $allowed)")
                return close(client)
            }
            val inp = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
            val requestLine = readLimitedLine(inp, MAX_LINE_CHARS) ?: return close(client)
            val parts = requestLine.split(' ')
            if (parts.size < 2) return close(client)
            val path = parts[1].removePrefix("/")
            val range = readRange(inp) ?: return
            if (path.contains("..")) return close(client)
            val selected =
                synchronized(registry) {
                    if (!current.isOpen || !current.permitsRead()) return
                    val entry = registry[path] ?: return
                    val lease = entry.media.acquire() ?: return
                    entry.readers.add(client)
                    entry to lease
                }
            val (entry, lease) = selected
            try {
                lease.use { serveEntry(client, entry, range) }
            } finally {
                synchronized(registry) { entry.readers.remove(client) }
            }
        } catch (e: Exception) {
            System.err.println("MediaHttpServer: serve failed: ${e.message}")
            close(client)
        }
    }

    private fun serveEntry(
        client: Socket,
        entry: Entry,
        range: HttpRange,
    ) {
        if (!entry.file.exists()) return
        val total = entry.file.length()
        val span = resolveRange(range, total)
        if (!range.isPresent || span.first <= span.last) {
            writeResponse(client, entry, total, range.isPresent, span)
            return
        }
        val out = client.getOutputStream()
        out.write(
            "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                .toByteArray(Charsets.ISO_8859_1),
        )
        out.flush()
    }

    /** Parsed `Range: bytes=a-b` header; absent/invalid yields [isPresent] = false. */
    private class HttpRange(
        val isPresent: Boolean,
        val start: Long,
        val end: Long,
    )

    /** 读取一行，最多 [limit] 个字符，超限时立即返回 null。
     *  逐字符读取（请求行通常 < 200 字符，开销可忽略），避免 readLine() 先分配整行再检查长度。
     *  恰好 limit 字符的行予以接受（与原 `length > limit` 语义一致）。 */
    private fun readLimitedLine(
        inp: BufferedReader,
        limit: Int,
    ): String? {
        val sb = StringBuilder()
        while (sb.length < limit) {
            val c = inp.read()
            if (c == -1) return if (sb.isEmpty()) null else sb.toString()
            if (c.toChar() == '\n') return sb.toString()
            if (c.toChar() == '\r' && isLineEndAfterCr(inp)) return sb.toString()
            sb.append(c.toChar())
        }
        // 达到 limit 字符：peek 下一字符，若是行尾则接受（恰好 limit 字符）
        if (isLineEndAhead(inp)) return sb.toString()
        return null
    }

    /** \r 之后 peek：\n 或 EOF 则行结束（消费之）；否则 mark/reset 回退（\r 视为行内字符，由调用方 append）。 */
    private fun isLineEndAfterCr(inp: BufferedReader): Boolean {
        inp.mark(1)
        val next = inp.read()
        if (next == -1 || next.toChar() == '\n') return true
        inp.reset()
        return false
    }

    /** 恰好读满 limit 后的行尾判定：\n / \r\n / EOF 接受；判否时消费的字符等同于超限丢弃的前缀。 */
    private fun isLineEndAhead(inp: BufferedReader): Boolean {
        val next = inp.read()
        if (next == -1 || next.toChar() == '\n') return true
        if (next.toChar() == '\r') {
            val afterCr = inp.read()
            if (afterCr == -1 || afterCr.toChar() == '\n') return true
        }
        return false
    }

    private fun readRange(inp: BufferedReader): HttpRange? {
        var rangeStart = -1L
        var rangeEnd = -1L
        var hasRange = false
        var headerChars = 0
        while (true) {
            val line = readLimitedLine(inp, MAX_LINE_CHARS) ?: return null
            headerChars += line.length + 2
            if (headerChars > MAX_HEADER_CHARS) return null
            if (line.isEmpty()) return HttpRange(hasRange, rangeStart, rangeEnd)
            if (line.startsWith("Range:", ignoreCase = true)) {
                val m = BYTE_RANGE.find(line)
                if (m != null) {
                    hasRange = true
                    rangeStart = m.groupValues[1].toLongOrNull() ?: -1
                    rangeEnd = m.groupValues[2].toLongOrNull() ?: -1
                }
            }
        }
    }

    /** Resolve [range] against [total] bytes into an inclusive from..to span. */
    private fun resolveRange(
        range: HttpRange,
        total: Long,
    ): LongRange {
        // Suffix range "bytes=-N": last N bytes of the file.
        val isSuffix = range.isPresent && range.start < 0 && range.end >= 0
        val rangeStart = if (isSuffix) maxOf(0, total - range.end) else range.start
        val rangeEnd = if (isSuffix) -1L else range.end
        val from = if (range.isPresent) maxOf(rangeStart, 0) else 0
        val to = if (rangeEnd >= 0 && rangeEnd < total) rangeEnd else total - 1
        return from..to
    }

    private fun writeResponse(
        client: Socket,
        entry: Entry,
        total: Long,
        partial: Boolean,
        span: LongRange,
    ) {
        val from = span.first
        val to = span.last
        val out: OutputStream = client.getOutputStream()
        val status = if (partial) "206 Partial Content" else "200 OK"
        val headers =
            StringBuilder()
                .append("HTTP/1.1 ")
                .append(status)
                .append("\r\n")
                .append("Content-Type: ")
                .append(entry.mime)
                .append("\r\n")
                .append("Accept-Ranges: bytes\r\n")
                .append("Content-Length: ")
                .append(to - from + 1)
                .append("\r\n")
        if (partial) {
            headers
                .append(
                    "Content-Range: bytes ",
                ).append(from)
                .append('-')
                .append(to)
                .append('/')
                .append(total)
                .append("\r\n")
        }
        headers.append("Connection: close\r\n\r\n")
        out.write(headers.toString().toByteArray(Charsets.ISO_8859_1))
        pumpFile(out, entry.file, from, to)
        out.flush()
    }

    /**
     * 把 [file] 的 from..to 字节写入 [out]。优先 FileChannel.transferTo(sendfile 零拷贝,
     * 大文件吞吐显著优于流拷贝)；内核/平台不支持时从断点回退到 256KB 缓冲拷贝。
     */
    private fun pumpFile(
        out: OutputStream,
        file: File,
        from: Long,
        to: Long,
    ) {
        FileInputStream(file).use { fis ->
            val resume = tryZeroCopy(fis, out, from, to) ?: return
            bufferCopy(fis, out, resume.first, resume.last - resume.first + 1)
        }
    }

    /** 零拷贝泵 [from]..[to]；返回 null = 全部发完，否则返回未发区间（断点续传给缓冲拷贝，不重发已发字节）。 */
    private fun tryZeroCopy(
        fis: FileInputStream,
        out: OutputStream,
        from: Long,
        to: Long,
    ): LongRange? {
        var pos = from
        var remaining = to - from + 1
        return try {
            val dest =
                java.nio.channels.Channels
                    .newChannel(out)
            while (remaining > 0) {
                val n = fis.channel.transferTo(pos, remaining, dest)
                if (n <= 0L) throw java.io.IOException("transferTo returned $n")
                pos += n
                remaining -= n
            }
            null
        } catch (e: Exception) {
            System.err.println("MediaHttpServer: zero-copy failed, fallback to buffer copy: ${e.message}")
            pos..(pos + remaining - 1)
        }
    }

    /** 缓冲拷贝兜底：从 [pos] 起续传 [remaining] 字节到 [out]。 */
    private fun bufferCopy(
        fis: FileInputStream,
        out: OutputStream,
        pos: Long,
        remaining: Long,
    ) {
        fis.channel.position(pos)
        val buf = ByteArray(COPY_BUFFER_SIZE)
        var left = remaining
        while (left > 0) {
            val n = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
            left -= n
        }
    }

    private fun close(c: Socket) {
        try {
            c.close()
        } catch (_: Exception) {
            // 关闭客户端 socket 时忽略异常
        }
    }

    companion object {
        private const val COPY_BUFFER_SIZE = 256 * 1024

        /** 请求行字符上限：防对端伪造超长请求行强制大分配（allowedClientIp 已兜底，仅 TV 可访问）。 */
        private const val MAX_LINE_CHARS = 8 * 1024
        private const val MAX_HEADER_CHARS = 32 * 1024
        private val BYTE_RANGE = Regex("bytes=(\\d*)-(\\d*)")

        private val mimeTypes =
            mapOf(
                "jpg" to "image/jpeg",
                "jpeg" to "image/jpeg",
                "png" to "image/png",
                "gif" to "image/gif",
                "webp" to "image/webp",
                "mp4" to "video/mp4",
                "mkv" to "video/x-matroska",
                "avi" to "video/x-msvideo",
                "mov" to "video/quicktime",
                "mp3" to "audio/mpeg",
                "flac" to "audio/flac",
                "wav" to "audio/wav",
                "m4a" to "audio/mp4",
                "aac" to "audio/aac",
            )

        fun mimeOf(name: String): String =
            mimeTypes[name.substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"
    }
}
