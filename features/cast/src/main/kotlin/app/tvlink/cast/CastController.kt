package app.tvlink.cast

import app.tvlink.proto.idc.jsonEscape
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.delay

/**
 * YunOS media-projection control channel — HTTP/1.1-style text over a TCP long
 * connection to the TV (default port 13520). See docs/re/04.
 */
internal class CastController internal constructor(
    private val host: String,
    private val port: Int,
    private val createSocket: () -> Socket,
) {
    constructor(
        host: String,
        port: Int = DEFAULT_PORT,
    ) : this(host, port, ::Socket)

    companion object {
        /** 投屏控制通道默认端口（ddh/mDNS 均未提供时 AppViewModel 兜底依次试 DEFAULT_PORT/13521）。 */
        const val DEFAULT_PORT = 13520

        /** 控制通道报文体保留上限（字符）：防对端伪造 content-length 强制大分配。 */
        private const val MAX_BODY_CHARS = 64 * 1024

        /** 超出保留上限部分的丢弃读取块大小。 */
        private const val DISCARD_CHUNK_CHARS = 8 * 1024
    }

    enum class State { DISCONNECTED, CONNECTED }

    enum class MediaReply { ACCEPTED, REJECTED, UNKNOWN, NOT_SENT }

    data class PlaybackInfo(
        val name: String = "",
        val duration: Long = 0,
        val position: Long = 0,
        val volume: Int = 0,
        val rate: Int = 0,
        val state: String = "",
    )

    @Volatile
    var state = State.DISCONNECTED
        private set

    /** (state, durationMs, positionMs, volume, rate);事件推送缺音量/倍速时为 -1/0(调用方保持旧值)。 */
    var onEvent: ((CastPlayState, duration: Long, position: Long, volume: Int, rate: Int) -> Unit)? = null
    private val sessionId: String = UUID.randomUUID().toString()
    private val lifetime = Any()
    private var socket: Socket? = null
    private var isClosed = false
    private var reader: Thread? = null
    private var poller: Thread? = null

    @Volatile private var isPolling = false

    @Volatile private var out: OutputStream? = null
    private val sendLock = Any()
    var permitsWrite: () -> Boolean = { true }

    fun connect(timeoutMs: Int = 10_000): Boolean {
        return try {
            val s =
                synchronized(lifetime) {
                    if (isClosed || socket != null) return false
                    createSocket().also { socket = it }
                }
            s.connect(InetSocketAddress(host, port), timeoutMs)
            s.tcpNoDelay = true
            val output = s.getOutputStream()
            synchronized(lifetime) {
                if (isClosed) return false
                out = output
                state = State.CONNECTED
                startReader(s)
                true
            }
        } catch (e: Exception) {
            disconnect()
            System.err.println("CastController: connect failed: ${e.message}")
            false
        }
    }

    fun setMedia(
        type: String,
        url: String,
        title: String,
        thumbnail: String? = null,
        startPosition: Long = 0,
    ): Boolean = setMediaResult(type, url, title, thumbnail, startPosition) == MediaReply.ACCEPTED

    fun setMediaResult(
        type: String,
        url: String,
        title: String,
        thumbnail: String? = null,
        startPosition: Long = 0,
        canStart: () -> Boolean = { true },
    ): MediaReply {
        val body =
            buildString {
                append("{\"content_url\":\"").append(jsonEscape(url)).append("\",")
                append("\"content_name\":\"").append(jsonEscape(title)).append("\",")
                if (thumbnail != null) append("\"thumbnail_url\":\"").append(jsonEscape(thumbnail)).append("\",")
                append("\"exclusive\":true,\"start_position\":").append(startPosition).append("}")
            }
        var isStarted = false
        val response =
            requestRaw("POST", "/setmedia", body, mapOf("yunos-mediatype" to type), canStart) { isStarted = true }
        if (!isStarted) return MediaReply.NOT_SENT
        return when (val code = response?.first) {
            null, "" -> MediaReply.UNKNOWN
            "200" -> MediaReply.ACCEPTED
            else -> if (code.toIntOrNull()?.let { it in 100..599 } == true) MediaReply.REJECTED else MediaReply.UNKNOWN
        }
    }

    fun play(canStart: () -> Boolean = { true }) = request("POST", "/play", canStart).also { if (it) startPolling() }

    fun pause(canStart: () -> Boolean = { true }) = request("POST", "/pause", canStart)

    fun stop() = request("POST", "/stop") { true }.also { if (it) stopPolling() }

    fun seek(
        ms: Long,
        canStart: () -> Boolean = { true },
    ) = request("POST", "/seek?value=$ms", canStart)

    fun volume(v: Int) = request("POST", "/volume?value=$v") { true }

    /** 倍速（docs/re/04 §4 `POST /rate?value=<N>`）。TV 固件只接受整数档位，传小数会挂死连接。 */
    fun rate(
        r: Int,
        canStart: () -> Boolean = { true },
    ) = request("POST", "/rate?value=$r", canStart)

    /** GET /server-info（docs/re/04 §4）：固件投屏服务的能力与版本，连接后取一次供诊断/关于页。 */
    fun serverInfo(): CastServerInfo? {
        val resp = requestRaw("GET", "/server-info", null) ?: return null
        if (!resp.first.startsWith("200")) return null

        fun str(k: String) =
            Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"")
                .find(resp.second)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        return CastServerInfo(
            features = str("features"),
            protocolVers = str("protocol_vers"),
            serverVers = str("server_vers"),
            serverCode = str("server_code"),
            displayName = str("display_name"),
        )
    }

    private fun playbackInfo(): PlaybackInfo? {
        val resp = requestRaw("GET", "/playback-info", null)
        if (resp == null || !resp.first.startsWith("200")) return null
        val j = resp.second

        fun num(k: String) =
            Regex("\"$k\"\\s*:\\s*\"?(-?\\d+)\"?")
                .find(j)
                ?.groupValues
                ?.get(1)
                ?.toLongOrNull() ?: 0L

        fun str(k: String) =
            Regex("\"$k\"\\s*:\\s*\"([^\"]*)\"")
                .find(j)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        return PlaybackInfo(
            name = str("name"),
            duration = num("duration"),
            position = num("position"),
            volume = num("volume").toInt(),
            rate =
                Regex("\"rate\"\\s*:\\s*\"?([0-9]+)\"?")
                    .find(j)
                    ?.groupValues
                    ?.get(1)
                    ?.toIntOrNull() ?: 0,
            state = str("state"),
        )
    }

    private fun request(
        method: String,
        uri: String,
        canStart: () -> Boolean,
    ): Boolean {
        val resp = requestRaw(method, uri, null, canStart = canStart)
        return resp != null && resp.first.startsWith("200")
    }

    /** Serializes request/response cycles so the poller and UI actions can't cross answers. */
    private val reqLock = Any()

    /** Returns (statusCode, body) or null on IO error. */
    private fun requestRaw(
        method: String,
        uri: String,
        body: String?,
        extraHeaders: Map<String, String> = emptyMap(),
        canStart: () -> Boolean = { true },
        onWriteStarted: () -> Unit = {},
    ): Pair<String, String>? =
        synchronized(reqLock) {
            val o = out ?: return null
            if (!permitsWrite()) return null
            val bodyBytes = body?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
            val sb = StringBuilder()
            sb
                .append(method)
                .append(' ')
                .append(uri)
                .append(" HTTP/1.1\r\n")
            sb.append("yunos-device-id: tvlink\r\n")
            sb.append("yunos-session-id: ").append(sessionId).append("\r\n")
            for ((k, v) in extraHeaders) {
                sb
                    .append(k)
                    .append(": ")
                    .append(v)
                    .append("\r\n")
            }
            sb.append("Content-Length: ").append(bodyBytes.size).append("\r\n\r\n")
            // Arm BEFORE writing so the reader thread can never discard our response (H2 fix).
            respQueue.clear()
            isWaitingResp = true
            val resp =
                try {
                    synchronized(sendLock) {
                        if (!canStart() || !permitsWrite() || out !== o) return null
                        onWriteStarted()
                        o.write(sb.toString().toByteArray(Charsets.UTF_8))
                        if (bodyBytes.isNotEmpty()) o.write(bodyBytes)
                        o.flush()
                    }
                    respQueue.poll(10, TimeUnit.SECONDS)
                } catch (e: Exception) {
                    System.err.println("CastController: request failed: ${e.message}")
                    null
                } finally {
                    isWaitingResp = false
                }
            // 无响应(IO 异常或 10s 超时)= 通道已死/对端异常:判死断开,上层
            // (CastFeature.file 自愈/ensureAlive)据此重建——旧实现保持 CONNECTED,
            // 后续每次请求都以同样方式失败,通道永不恢复(用户真机音频投屏回归)。
            if (resp == null) disconnect()
            return@synchronized resp
        }

    private val respQueue = ArrayBlockingQueue<Pair<String, String>>(1)

    @Volatile
    private var isWaitingResp = false

    private val playStateByName =
        mapOf(
            "prepared" to CastPlayState.PREPARED,
            "playing" to CastPlayState.PLAYING,
            "paused" to CastPlayState.PAUSED,
            "loading" to CastPlayState.LOADING,
            "stopped" to CastPlayState.STOPPED,
            "completed" to CastPlayState.COMPLETED,
            "error" to CastPlayState.ERROR,
            "occupied" to CastPlayState.OCCUPIED,
        )

    private fun startReader(s: Socket) {
        reader =
            Thread(
                {
                    try {
                        val reader = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.ISO_8859_1))
                        while (state == State.CONNECTED) {
                            if (!readMessage(reader)) break
                        }
                    } catch (e: Exception) {
                        System.err.println("CastController: reader failed: ${e.message}")
                    }
                    if (state != State.DISCONNECTED) disconnect()
                },
                "cast-reader",
            ).apply {
                isDaemon = true
                start()
            }
    }

    private fun readMessage(reader: BufferedReader): Boolean {
        val startLine = readControlLine(reader) ?: return false
        if (startLine.isBlank()) return true
        // 长度无法确定时不能用状态行确认已写请求，读线程断开后会释放等待者。
        val rawLen = readContentLength(reader) ?: return false
        val len = rawLen.coerceAtMost(MAX_BODY_CHARS)
        // null = 对端声明 len 却提前 EOF（短 body）：帧已损坏，交付截断体会污染解析——关通道
        val body = readBody(reader, len, rawLen) ?: return false
        handleMessage(startLine, body)
        // 超限报文视为对端异常：本次响应已交付（流同步），关闭通道——重连由上层 ensureAlive/onResume 补建
        if (rawLen > MAX_BODY_CHARS) return false
        return true
    }

    private fun readControlLine(reader: BufferedReader): String? {
        val line = StringBuilder()
        while (true) {
            when (val next = reader.read()) {
                -1 -> return null
                '\n'.code -> return line.toString()
                '\r'.code -> return if (reader.read() == '\n'.code) line.toString() else null
                else -> line.append(next.toChar())
            }
        }
    }

    private fun readContentLength(reader: BufferedReader): Int? {
        var contentLength: Int? = null
        while (true) {
            val line = readControlLine(reader) ?: return null
            if (line.isEmpty()) return contentLength ?: 0
            val colon = line.indexOf(':')
            val isLengthHeader =
                colon > 0 && line.substring(0, colon).trim().equals("Content-Length", ignoreCase = true)
            if (!isLengthHeader) continue

            for (value in line.substring(colon + 1).splitToSequence(',')) {
                val digits = value.trim(' ', '\t')
                if (digits.any { it !in '0'..'9' }) return null
                val length = digits.toIntOrNull() ?: return null
                if (contentLength != null && length != contentLength) return null
                contentLength = length
            }
        }
    }

    /**
     * 读 [keep] 个字符进 body（上界由调用方 coerceAtMost(MAX_BODY_CHARS) 保证）；
     * 剩余 total-keep 个字符用复用缓冲丢弃——维持流同步，让本次响应干净交付，
     * 之后由调用方关闭连接（超限即对端异常，不再继续解析）。
     * 返回 null = 短 body（对端声明 total 却提前 EOF）：帧损坏，调用方据此关通道。
     */
    private fun readBody(
        reader: BufferedReader,
        keep: Int,
        total: Int,
    ): String? {
        val bodyChars = CharArray(keep)
        var read = 0
        while (read < keep) {
            val n = reader.read(bodyChars, read, keep - read)
            if (n < 0) return null
            read += n
        }
        // 超出保留上限的部分读取后丢弃；缓冲分配一次复用（超大 total 下逐次新建会产生 GB 级 churn）
        var left = total - keep
        if (left > 0) {
            val discard = CharArray(DISCARD_CHUNK_CHARS)
            while (left > 0) {
                val n = reader.read(discard, 0, minOf(discard.size, left))
                if (n < 0) return null
                left -= n
            }
        }
        return String(bodyChars, 0, read)
    }

    private fun handleMessage(
        startLine: String,
        body: String,
    ) {
        when {
            startLine.startsWith("HTTP/1.1") -> handleResponse(startLine, body)
            startLine.startsWith("POST /event") -> handleEvent(startLine)
        }
    }

    /** Response to a request we sent. */
    private fun handleResponse(
        startLine: String,
        body: String,
    ) {
        val code = startLine.split(' ').getOrNull(1).orEmpty()
        if (isWaitingResp) respQueue.offer(code to body)
    }

    private fun handleEvent(startLine: String) {
        val q = startLine.substringAfter('?', "")
        val params =
            q
                .split('&')
                .mapNotNull {
                    val i = it.indexOf('=')
                    if (i > 0) it.substring(0, i) to it.substring(i + 1) else null
                }.toMap()
        val st = playStateByName[params["state"]] ?: CastPlayState.UNKNOWN
        onEvent?.invoke(
            st,
            params["duration"]?.toLongOrNull() ?: 0,
            params["position"]?.toLongOrNull() ?: 0,
            params["volume"]?.toIntOrNull() ?: -1,
            0, // /event 推送不含倍速
        )
        ackEvent()
    }

    private fun ackEvent() {
        val o = out ?: return
        synchronized(sendLock) {
            if (!permitsWrite() || out !== o) return
            try {
                o.write("HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.UTF_8))
                o.flush()
            } catch (_: Exception) {
                // 对端已断开时忽略事件 ACK 写失败
            }
        }
    }

    /**
     * The tested TV firmware (server_vers 3.2.0) never pushes POST /event — playback
     * state/duration/position come from polling GET /playback-info (~1/s while playing).
     */
    private fun startPolling() =
        synchronized(lifetime) {
            if (isClosed) return
            isPolling = true
            if (poller != null) return
            poller =
                Thread(
                    {
                        while (state == State.CONNECTED && !Thread.currentThread().isInterrupted) {
                            if (isPolling) reportPlayback()
                            try {
                                Thread.sleep(1000)
                            } catch (_: InterruptedException) {
                                return@Thread
                            }
                        }
                    },
                    "cast-poll",
                ).apply {
                    isDaemon = true
                    start()
                }
        }

    private fun reportPlayback() {
        val info = playbackInfo() ?: return
        if (!isPolling) return
        onEvent?.invoke(
            playStateByName[info.state] ?: CastPlayState.UNKNOWN,
            info.duration,
            info.position,
            info.volume,
            info.rate,
        )
    }

    private fun stopPolling() {
        isPolling = false
    }

    fun disconnect() =
        synchronized(lifetime) {
            if (isClosed) return
            isClosed = true
            state = State.DISCONNECTED
            val closing = socket
            socket = null
            out = null
            runCatching { closing?.close() }
            if (isWaitingResp) respQueue.offer("" to "")
            stopPolling()
            poller?.interrupt()
            Unit
        }

    suspend fun awaitStopped() {
        val threads = synchronized(lifetime) { listOfNotNull(reader, poller) }
        while (threads.any { it.isAlive }) delay(10)
    }
}
