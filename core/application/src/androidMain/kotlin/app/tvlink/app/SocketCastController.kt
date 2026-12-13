package app.tvlink.app

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * YunOS cast control channel: HTTP/1.1-style text over one persistent TCP connection
 * (docs/re/04). Requests are serialized; a 10 s timeout or I/O error kills the channel.
 */
internal class SocketCastController(
    private val host: String,
    private val port: Int,
) : CastController {
    override var onEvent: ((state: String, duration: Long, position: Long, volume: Int, rate: Int) -> Unit)? = null
    override var onDisconnected: () -> Unit = {}
    override var permitsWrite: () -> Boolean = { true }

    override val sessionId: String = UUID.randomUUID().toString()
    private val lifetime = Any()
    private val sendLock = Any()
    private val reqLock = Any()
    private val respQueue = ArrayBlockingQueue<Pair<String, String>>(1)
    private val disconnectNotified = AtomicBoolean(false)

    private var socket: Socket? = null
    private var out: OutputStream? = null

    @Volatile
    override var isConnected: Boolean = false
        private set

    @Volatile
    private var isWaitingResp = false

    override fun connect(timeoutMs: Int): Boolean {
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

    override fun disconnect() {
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

    override fun exchange(
        headBytes: ByteArray,
        bodyBytes: ByteArray,
        canStart: () -> Boolean,
        onWriteStarted: () -> Unit,
    ): Pair<String, String>? {
        val response =
            synchronized(reqLock) {
                val output = synchronized(lifetime) { if (isConnected) out else null } ?: return@synchronized null
                if (!permitsWrite() || !canStart()) return@synchronized null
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
            val input = BufferedInputStream(created.inputStream)
            while (isConnected) {
                if (!readMessage(input)) break
            }
        } catch (_: Exception) {
            // Fall through to disconnect.
        } finally {
            disconnect()
        }
    }

    private fun readMessage(input: InputStream): Boolean {
        val startLine = readLine(input) ?: return false
        if (startLine.isBlank()) return true
        val rawLength = readContentLength(input) ?: return false
        val body = readBody(input, rawLength.coerceAtMost(MAX_BODY_BYTES), rawLength) ?: return false
        when {
            startLine.startsWith("HTTP/1.1") -> {
                val code = startLine.split(' ').getOrNull(1).orEmpty()
                if (isWaitingResp) respQueue.offer(code to body)
            }

            startLine.startsWith("POST /event") -> {
                handleEvent(startLine)
            }
        }
        return rawLength <= MAX_BODY_BYTES
    }

    private fun handleEvent(startLine: String) {
        dispatchEvent(startLine)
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

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            when (val next = input.read()) {
                -1 -> {
                    return null
                }

                '\n'.code -> {
                    return line.toString()
                }

                '\r'.code -> {
                    return if (input.read() == '\n'.code) line.toString() else null
                }

                else -> {
                    if (line.length >= MAX_LINE_BYTES) return null
                    line.append(next.toChar())
                }
            }
        }
    }

    private fun readContentLength(input: InputStream): Int? {
        var contentLength: Int? = null
        while (true) {
            val line = readLine(input) ?: return null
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
        input: InputStream,
        keep: Int,
        total: Int,
    ): String? {
        val bodyBytes = ByteArray(keep)
        var read = 0
        while (read < keep) {
            val count = input.read(bodyBytes, read, keep - read)
            if (count < 0) return null
            read += count
        }
        var left = total - keep
        if (left > 0) {
            val discard = ByteArray(DISCARD_CHUNK_BYTES)
            while (left > 0) {
                val count = input.read(discard, 0, minOf(discard.size, left))
                if (count < 0) return null
                left -= count
            }
        }
        return String(bodyBytes, 0, read, Charsets.UTF_8)
    }

    private companion object {
        const val RESPONSE_TIMEOUT_SECONDS = 10L
        const val MAX_BODY_BYTES = 64 * 1024
        const val MAX_LINE_BYTES = 8 * 1024
        const val DISCARD_CHUNK_BYTES = 8 * 1024
    }
}
