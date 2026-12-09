package app.tvlink.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * YunOS cast control channel: HTTP/1.1-style text over one TCP long connection to the TV
 * (see docs/re/04). Requests are serialized; the wait queue is armed *before* the request
 * is written so a fast reply can never be discarded. Response parsing is strict about
 * Content-Length (duplicates must agree, digits only, in Int range): a short body closes
 * the channel, an over-long body keeps its first 64 KiB for this reply and then closes.
 * Ten seconds without a response, or any I/O failure, kills the channel and wakes the
 * waiter — a half-open channel that stays "connected" would fail every later operation.
 *
 * [setMediaResult] and the ordinary control commands classify outcomes the same way
 * ([MediaReply]/[ControlReply]) so the caller never replays an uncertain send: NOT_SENT
 * (never written), ACCEPTED (200), REJECTED (other 100..599), UNCERTAIN (written but
 * unconfirmed or unreadable). `/rate` is an integer by type; the TV firmware hangs on
 * fractional rates. TV-pushed `POST /event` messages are dispatched and acked with 200 OK.
 */
internal class CastController(
    private val host: String,
    private val port: Int,
) {
    enum class MediaReply { ACCEPTED, REJECTED, UNCERTAIN, NOT_SENT }

    /** Outcome of one ordinary control POST; see [MediaReply] for the four states. */
    enum class ControlReply { ACCEPTED, REJECTED, UNCERTAIN, NOT_SENT }

    data class PlaybackInfo(
        val name: String = "",
        val duration: Long = 0,
        val position: Long = 0,
        val volume: Int = 0,
        val rate: Int = 0,
        val state: String = "",
    )

    /** (state, durationMs, positionMs, volumeOrMinusOne, rateOrZero) for /event and polls. */
    var onEvent: ((state: String, duration: Long, position: Long, volume: Int, rate: Int) -> Unit)? = null

    /** Fired once when this controller dies, after its locks are released. */
    var onDisconnected: () -> Unit = {}

    /** Checked before a request is written and before an event ack; the owner gates by generation. */
    var permitsWrite: () -> Boolean = { true }

    private val sessionId: String = UUID.randomUUID().toString()
    private val lifetime = Any()
    private val sendLock = Any()
    private val reqLock = Any()
    private val respQueue = ArrayBlockingQueue<Pair<String, String>>(1)
    private val disconnectNotified = AtomicBoolean(false)

    private var socket: Socket? = null
    private var out: java.io.OutputStream? = null
    private var readerThread: Thread? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    private var isWaitingResp = false

    fun connect(timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean {
        val created =
            Socket().also { candidate ->
                synchronized(lifetime) { socket = candidate }
            }
        return try {
            val address =
                if (host.contains(':')) {
                    InetSocketAddress(InetAddress.getByName(host), port)
                } else {
                    InetSocketAddress(host, port)
                }
            created.connect(address, timeoutMs)
            created.tcpNoDelay = true
            val output = created.getOutputStream()
            synchronized(lifetime) {
                if (socket !== created) {
                    runCatching { created.close() }
                    return false
                }
                out = output
                isConnected = true
                readerThread =
                    Thread({ runReader(created) }, "cast-reader").apply {
                        isDaemon = true
                        start()
                    }
            }
            true
        } catch (_: Exception) {
            disconnect()
            false
        }
    }

    /** Waits (bounded) for the reader thread to exit; never joins the calling thread. */
    fun awaitStopped(timeoutMs: Long = AWAIT_STOPPED_MS) {
        val reader =
            synchronized(lifetime) { readerThread }
        if (reader == null || reader === Thread.currentThread()) return
        runCatching { reader.join(timeoutMs.coerceAtLeast(0)) }
    }

    fun disconnect() {
        val closing =
            synchronized(lifetime) {
                if (!isConnected && socket == null) {
                    null
                } else {
                    isConnected = false
                    val current = socket
                    socket = null
                    out = null
                    current
                }
            }
        if (closing == null && !disconnectNotified.compareAndSet(false, true)) return
        runCatching { closing?.close() }
        if (isWaitingResp) respQueue.offer("" to "")
        if (disconnectNotified.compareAndSet(false, true)) onDisconnected()
    }

    fun setMediaResult(
        type: String,
        url: String,
        title: String,
        thumbnail: String?,
        canStart: () -> Boolean,
    ): MediaReply {
        val builder = StringBuilder()
        builder.append("{\"content_url\":\"").append(jsonEscape(url)).append("\",")
        builder.append("\"content_name\":\"").append(jsonEscape(title)).append("\",")
        if (thumbnail != null) builder.append("\"thumbnail_url\":\"").append(jsonEscape(thumbnail)).append("\",")
        builder.append("\"exclusive\":true,\"start_position\":0}")
        var writeStarted = false
        val response =
            requestRaw(
                method = "POST",
                uri = "/setmedia",
                body = builder.toString(),
                extraHeaders = mapOf("yunos-mediatype" to type),
                canStart = canStart,
            ) { writeStarted = true }
        if (!writeStarted) return MediaReply.NOT_SENT
        return when (val code = response?.first) {
            null, "" -> {
                MediaReply.UNCERTAIN
            }

            "200" -> {
                MediaReply.ACCEPTED
            }

            else -> {
                if (code.toIntOrNull()?.let { it in 100..599 } ==
                    true
                ) {
                    MediaReply.REJECTED
                } else {
                    MediaReply.UNCERTAIN
                }
            }
        }
    }

    fun play(canStart: () -> Boolean = { true }): ControlReply = controlRequest("POST", "/play", canStart)

    fun pause(canStart: () -> Boolean = { true }): ControlReply = controlRequest("POST", "/pause", canStart)

    fun stop(): ControlReply = controlRequest("POST", "/stop") { true }

    fun seek(
        millis: Long,
        canStart: () -> Boolean = { true },
    ): ControlReply = controlRequest("POST", "/seek?value=$millis", canStart)

    fun setVolume(value: Int): ControlReply = controlRequest("POST", "/volume?value=$value") { true }

    fun setRate(value: Int): ControlReply = controlRequest("POST", "/rate?value=$value") { true }

    fun playbackInfo(): PlaybackInfo? {
        val response = requestRaw("GET", "/playback-info", null) ?: return null
        if (!response.first.startsWith("200")) return null
        val body = response.second
        return PlaybackInfo(
            name = jsonStringField(body, "name"),
            duration = playbackMillis(jsonLongField(body, "duration")),
            position = playbackMillis(jsonLongField(body, "position")),
            volume = jsonLongField(body, "volume").toInt(),
            rate =
                Regex(""""rate"\s*:\s*"?([0-9]+)"?""")
                    .find(body)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull() ?: 0,
            state = jsonStringField(body, "state"),
        )
    }

    fun serverInfo(): CastServerInfo? {
        val response = requestRaw("GET", "/server-info", null) ?: return null
        if (!response.first.startsWith("200")) return null
        val body = response.second
        return CastServerInfo(
            features = jsonStringField(body, "features"),
            protocolVers = jsonStringField(body, "protocol_vers"),
            serverVers = jsonStringField(body, "server_vers"),
            serverCode = jsonStringField(body, "server_code"),
            displayName = jsonStringField(body, "display_name"),
        )
    }

    /**
     * TV-reported duration/position are already milliseconds on both the poll and the
     * `/event` paths (ori.apk only divides by 1000 to render second strings), so they
     * pass through unchanged — never scale them here.
     */
    private fun playbackMillis(reported: Long): Long = reported

    private fun controlRequest(
        method: String,
        uri: String,
        canStart: () -> Boolean,
    ): ControlReply {
        var writeStarted = false
        val response =
            requestRaw(method, uri, null, canStart = canStart) { writeStarted = true }
        if (!writeStarted) return ControlReply.NOT_SENT
        return when (val code = response?.first) {
            null,
            "",
            -> {
                ControlReply.UNCERTAIN
            }

            "200" -> {
                ControlReply.ACCEPTED
            }

            else -> {
                if (code.toIntOrNull()?.let { it in 100..599 } == true) {
                    ControlReply.REJECTED
                } else {
                    ControlReply.UNCERTAIN
                }
            }
        }
    }

    /**
     * One serialized request cycle. The response queue is armed before writing; a null
     * result (timeout or I/O) kills the channel after the request lock is released.
     */
    private fun requestRaw(
        method: String,
        uri: String,
        body: String?,
        extraHeaders: Map<String, String> = emptyMap(),
        canStart: () -> Boolean = { true },
        onWriteStarted: () -> Unit = {},
    ): Pair<String, String>? {
        val response =
            synchronized(reqLock) {
                val output =
                    synchronized(lifetime) { if (isConnected) out else null } ?: return@synchronized null
                if (!permitsWrite() || !canStart()) return@synchronized null
                val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
                val headBytes = buildRequestHead(method, uri, extraHeaders, bodyBytes.size)
                respQueue.clear()
                isWaitingResp = true
                try {
                    val written = writeRequest(output, headBytes, bodyBytes, canStart, onWriteStarted)
                    if (!written) return@synchronized null
                    respQueue.poll(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                } catch (_: Exception) {
                    null
                } finally {
                    isWaitingResp = false
                }
            }
        // No response (timeout or I/O) means a dead or wedged channel: kill it so the
        // owner's next operation rebuilds instead of failing forever against a corpse.
        if (response == null) disconnect()
        return response
    }

    private fun buildRequestHead(
        method: String,
        uri: String,
        extraHeaders: Map<String, String>,
        bodySize: Int,
    ): ByteArray =
        buildString {
            append(method).append(' ').append(uri).append(" HTTP/1.1\r\n")
            append("yunos-device-id: tvlink\r\n")
            append("yunos-session-id: ").append(sessionId).append("\r\n")
            for ((key, value) in extraHeaders) append(key).append(": ").append(value).append("\r\n")
            append("Content-Length: ").append(bodySize).append("\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)

    /** Writes one request under the send lock; false means rejected before any byte went out. */
    private fun writeRequest(
        output: java.io.OutputStream,
        headBytes: ByteArray,
        bodyBytes: ByteArray,
        canStart: () -> Boolean,
        onWriteStarted: () -> Unit,
    ): Boolean {
        var rejected = false
        synchronized(sendLock) {
            val stillCurrent = synchronized(lifetime) { isConnected && out === output }
            if (!stillCurrent || !permitsWrite() || !canStart()) {
                rejected = true
            } else {
                onWriteStarted()
                output.write(headBytes)
                if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
                output.flush()
            }
        }
        return !rejected
    }

    private fun runReader(created: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(created.inputStream, Charsets.ISO_8859_1))
            while (isConnected) {
                if (!readMessage(reader)) break
            }
        } catch (_: Exception) {
            // Socket closed or I/O error: fall through to the death notification.
        } finally {
            disconnect()
        }
    }

    private fun readMessage(reader: BufferedReader): Boolean {
        val startLine = readLine(reader) ?: return false
        if (startLine.isBlank()) return true
        val rawLength = readContentLength(reader) ?: return false
        val keptLength = rawLength.coerceAtMost(MAX_BODY_CHARS)
        val body = readBody(reader, keptLength, rawLength) ?: return false
        handleMessage(startLine, body)
        // An over-long body was truncated for this reply; the peer is not speaking our
        // framing any more, so the channel closes after delivering it.
        return rawLength <= MAX_BODY_CHARS
    }

    private fun handleMessage(
        startLine: String,
        body: String,
    ) {
        when {
            startLine.startsWith("HTTP/1.1") -> {
                val code = startLine.split(' ').getOrNull(1).orEmpty()
                if (isWaitingResp) respQueue.offer(code to body)
            }

            startLine.startsWith("POST /event") -> {
                handleEvent(startLine)
            }
        }
    }

    private fun handleEvent(startLine: String) {
        val query = startLine.substringAfter('?', "").substringBefore(' ')
        val params =
            query
                .split('&')
                .mapNotNull { part ->
                    val separator = part.indexOf('=')
                    if (separator > 0) part.substring(0, separator) to part.substring(separator + 1) else null
                }.toMap()
        val state = params["state"].orEmpty()
        onEvent?.invoke(
            state,
            playbackMillis(params["duration"]?.toLongOrNull() ?: 0L),
            playbackMillis(params["position"]?.toLongOrNull() ?: 0L),
            params["volume"]?.toIntOrNull() ?: -1,
            0, // /event pushes carry no rate; the owner keeps its current value.
        )
        ackEvent()
    }

    private fun ackEvent() {
        val output = synchronized(lifetime) { if (isConnected) out else null } ?: return
        synchronized(sendLock) {
            val stillCurrent = synchronized(lifetime) { isConnected && out === output }
            if (!stillCurrent || !permitsWrite()) return
            try {
                output.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.UTF_8))
                output.flush()
            } catch (_: Exception) {
                // The peer is gone; the reader loop will settle the death.
            }
        }
    }

    /** One CRLF/LF line, bounded: an over-long line is a broken peer, so the channel dies. */
    private fun readLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        while (true) {
            when (val next = reader.read()) {
                -1 -> {
                    return null
                }

                '\n'.code -> {
                    return line.toString()
                }

                '\r'.code -> {
                    return if (reader.read() == '\n'.code) line.toString() else null
                }

                else -> {
                    if (line.length >= MAX_LINE_CHARS) return null
                    line.append(next.toChar())
                }
            }
        }
    }

    private fun readContentLength(reader: BufferedReader): Int? {
        var contentLength: Int? = null
        while (true) {
            val line = readLine(reader) ?: return null
            if (line.isEmpty()) return contentLength ?: 0
            val colon = line.indexOf(':')
            val isLengthHeader =
                colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)
            if (!isLengthHeader) continue
            for (value in line.substring(colon + 1).splitToSequence(',')) {
                val digits = value.trim(' ', '\t')
                if (digits.isEmpty() || digits.any { it !in '0'..'9' }) return null
                val length = digits.toIntOrNull() ?: return null
                if (contentLength != null && length != contentLength) return null
                contentLength = length
            }
        }
    }

    private fun readBody(
        reader: BufferedReader,
        keep: Int,
        total: Int,
    ): String? {
        val bodyChars = CharArray(keep)
        var read = 0
        while (read < keep) {
            val count = reader.read(bodyChars, read, keep - read)
            if (count < 0) return null
            read += count
        }
        var left = total - keep
        if (left > 0) {
            val discard = CharArray(DISCARD_CHUNK_CHARS)
            while (left > 0) {
                val count = reader.read(discard, 0, minOf(discard.size, left))
                if (count < 0) return null
                left -= count
            }
        }
        return String(bodyChars, 0, read)
    }

    private fun jsonStringField(
        body: String,
        key: String,
    ): String {
        val raw =
            Regex(""""$key"\s*:\s*"((?:\\.|[^"\\])*)"""")
                .find(body)
                ?.groupValues
                ?.get(1)
                ?: return ""
        return unescapeJson(raw)
    }

    private fun jsonLongField(
        body: String,
        key: String,
    ): Long =
        Regex(""""$key"\s*:\s*"?(-?\d+)""")
            .find(body)
            ?.groupValues
            ?.get(1)
            ?.toLongOrNull()
            ?: 0L

    private fun unescapeJson(value: String): String =
        buildString(value.length) {
            var index = 0
            while (index < value.length) {
                val char = value[index]
                if (char == '\\' && index + 1 < value.length) {
                    when (val escaped = value[index + 1]) {
                        'n' -> {
                            append('\n')
                        }

                        'r' -> {
                            append('\r')
                        }

                        't' -> {
                            append('\t')
                        }

                        'u' -> {
                            val hex = value.substring(index + 2, minOf(value.length, index + 6))
                            val parsed = hex.toIntOrNull(16)
                            if (parsed != null && hex.length == 4) {
                                append(parsed.toChar())
                                index += 4
                            } else {
                                append(escaped)
                            }
                        }

                        else -> {
                            append(escaped)
                        }
                    }
                    index += 2
                } else {
                    append(char)
                    index++
                }
            }
        }

    private fun jsonEscape(value: String): String =
        buildString(value.length + 8) {
            for (char in value) {
                when (char) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (char < ' ') append("\\u%04x".format(Locale.ROOT, char.code)) else append(char)
                }
            }
        }

    private companion object {
        const val CONNECT_TIMEOUT_MS = 10_000
        const val RESPONSE_TIMEOUT_SECONDS = 10L
        const val AWAIT_STOPPED_MS = 1_000L
        const val MAX_BODY_CHARS = 64 * 1024
        const val MAX_LINE_CHARS = 8 * 1024
        const val DISCARD_CHUNK_CHARS = 8 * 1024
    }
}
