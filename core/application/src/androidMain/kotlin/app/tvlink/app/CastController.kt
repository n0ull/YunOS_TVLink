package app.tvlink.app

import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * YunOS cast control channel: HTTP/1.1-style text over one persistent TCP connection
 * (docs/re/04). Requests are serialized; a 10 s timeout or I/O error kills the channel.
 */
internal class CastController(
    private val host: String,
    private val port: Int,
) {
    enum class Reply { ACCEPTED, REJECTED, UNCERTAIN, NOT_SENT }

    data class PlaybackInfo(
        val name: String = "",
        val duration: Long = 0,
        val position: Long = 0,
        val volume: Int = 0,
        val rate: Int = 0,
        val state: String = "",
    )

    var onEvent: ((state: String, duration: Long, position: Long, volume: Int, rate: Int) -> Unit)? = null
    var onDisconnected: () -> Unit = {}
    var permitsWrite: () -> Boolean = { true }

    private val sessionId: String = UUID.randomUUID().toString()
    private val lifetime = Any()
    private val sendLock = Any()
    private val reqLock = Any()
    private val respQueue = ArrayBlockingQueue<Pair<String, String>>(1)
    private val disconnectNotified = AtomicBoolean(false)

    private var socket: Socket? = null
    private var out: OutputStream? = null

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    private var isWaitingResp = false

    fun connect(timeoutMs: Int = CONNECT_TIMEOUT_MS): Boolean {
        val created = Socket().also { synchronized(lifetime) { socket = it } }
        return try {
            val address =
                if (host.contains(
                        ':',
                    )
                ) {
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

    fun setMedia(
        type: String,
        url: String,
        title: String,
        thumbnail: String?,
        canStart: () -> Boolean,
    ): Reply {
        val body =
            buildString {
                append("""{"content_url":${JsonPrimitive(url)},"content_name":${JsonPrimitive(title)},""")
                if (thumbnail != null) append(""""thumbnail_url":${JsonPrimitive(thumbnail)},""")
                append(""""exclusive":true,"start_position":0}""")
            }
        return postRequest("/setmedia", body, mapOf("yunos-mediatype" to type), canStart)
    }

    fun play(canStart: () -> Boolean = { true }): Reply = postRequest("/play", canStart = canStart)

    fun pause(canStart: () -> Boolean = { true }): Reply = postRequest("/pause", canStart = canStart)

    fun stop(): Reply = postRequest("/stop")

    fun seek(
        millis: Long,
        canStart: () -> Boolean = { true },
    ): Reply = postRequest("/seek?value=$millis", canStart = canStart)

    fun setVolume(value: Int): Reply = postRequest("/volume?value=$value")

    fun setRate(value: Int): Reply = postRequest("/rate?value=$value")

    fun playbackInfo(): PlaybackInfo? {
        val (code, body) = requestRaw("GET", "/playback-info", null) ?: return null
        if (!code.startsWith("200")) return null
        val fields = parseJson(body)
        return PlaybackInfo(
            name = fields.text("name"),
            duration = fields.long("duration"),
            position = fields.long("position"),
            volume = fields.long("volume").toInt(),
            rate = fields.long("rate").toInt(),
            state = fields.text("state"),
        )
    }

    fun serverInfo(): CastServerInfo? {
        val (code, body) = requestRaw("GET", "/server-info", null) ?: return null
        if (!code.startsWith("200")) return null
        val fields = parseJson(body)
        return CastServerInfo(
            features = fields.text("features"),
            protocolVers = fields.text("protocol_vers"),
            serverVers = fields.text("server_vers"),
            serverCode = fields.text("server_code"),
            displayName = fields.text("display_name"),
        )
    }

    private fun postRequest(
        uri: String,
        body: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        canStart: () -> Boolean = { true },
    ): Reply {
        var writeStarted = false
        val response = requestRaw("POST", uri, body, extraHeaders, canStart) { writeStarted = true }
        if (!writeStarted) return Reply.NOT_SENT
        return when (val code = response?.first) {
            null, "" -> Reply.UNCERTAIN
            "200" -> Reply.ACCEPTED
            else -> if (code.toIntOrNull() in 100..599) Reply.REJECTED else Reply.UNCERTAIN
        }
    }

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
                val output = synchronized(lifetime) { if (isConnected) out else null } ?: return@synchronized null
                if (!permitsWrite() || !canStart()) return@synchronized null
                val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
                val headBytes =
                    buildString {
                        append(method).append(' ').append(uri).append(" HTTP/1.1\r\n")
                        append("yunos-device-id: tvlink\r\n")
                        append("yunos-session-id: ").append(sessionId).append("\r\n")
                        for ((k, v) in extraHeaders) append(k).append(": ").append(v).append("\r\n")
                        append("Content-Length: ").append(bodyBytes.size).append("\r\n\r\n")
                    }.toByteArray(Charsets.UTF_8)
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
        if (response == null) disconnect()
        return response
    }

    private fun writeRequest(
        output: OutputStream,
        headBytes: ByteArray,
        bodyBytes: ByteArray,
        canStart: () -> Boolean,
        onWriteStarted: () -> Unit,
    ): Boolean =
        synchronized(sendLock) {
            val stillCurrent = synchronized(lifetime) { isConnected && out === output }
            if (!stillCurrent || !permitsWrite() || !canStart()) {
                false
            } else {
                onWriteStarted()
                output.write(headBytes)
                if (bodyBytes.isNotEmpty()) output.write(bodyBytes)
                output.flush()
                true
            }
        }

    private fun runReader(created: Socket) {
        try {
            val reader = BufferedReader(InputStreamReader(created.inputStream, Charsets.ISO_8859_1))
            while (isConnected) {
                if (!readMessage(reader)) break
            }
        } catch (_: Exception) {
            // Fall through to disconnect.
        } finally {
            disconnect()
        }
    }

    private fun readMessage(reader: BufferedReader): Boolean {
        val startLine = readLine(reader) ?: return false
        if (startLine.isBlank()) return true
        val rawLength = readContentLength(reader) ?: return false
        val body = readBody(reader, rawLength.coerceAtMost(MAX_BODY_CHARS), rawLength) ?: return false
        when {
            startLine.startsWith("HTTP/1.1") -> {
                val code = startLine.split(' ').getOrNull(1).orEmpty()
                if (isWaitingResp) respQueue.offer(code to body)
            }

            startLine.startsWith("POST /event") -> {
                handleEvent(startLine)
            }
        }
        return rawLength <= MAX_BODY_CHARS
    }

    private fun handleEvent(startLine: String) {
        val params =
            startLine
                .substringAfter('?', "")
                .substringBefore(' ')
                .split('&')
                .mapNotNull { part ->
                    val sep = part.indexOf('=')
                    if (sep > 0) part.substring(0, sep) to part.substring(sep + 1) else null
                }.toMap()
        onEvent?.invoke(
            params["state"].orEmpty(),
            params["duration"]?.toLongOrNull() ?: 0L,
            params["position"]?.toLongOrNull() ?: 0L,
            params["volume"]?.toIntOrNull() ?: -1,
            0,
        )
        val output = synchronized(lifetime) { if (isConnected) out else null } ?: return
        synchronized(sendLock) {
            val stillCurrent = synchronized(lifetime) { isConnected && out === output }
            if (stillCurrent && permitsWrite()) {
                runCatching {
                    output.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.UTF_8))
                    output.flush()
                }
            }
        }
    }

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
            if (colon <= 0 || !line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)) continue
            for (value in line.substring(colon + 1).splitToSequence(',')) {
                val digits = value.trim(' ', '\t')
                val length = digits.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }?.toIntOrNull() ?: return null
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

    private fun parseJson(body: String): JsonObject =
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: JsonObject(emptyMap())

    private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.long(key: String): Long = (this[key] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0L

    private companion object {
        val json = Json { isLenient = true }
        const val CONNECT_TIMEOUT_MS = 10_000
        const val RESPONSE_TIMEOUT_SECONDS = 10L
        const val MAX_BODY_CHARS = 64 * 1024
        const val MAX_LINE_CHARS = 8 * 1024
        const val DISCARD_CHUNK_CHARS = 8 * 1024
    }
}
