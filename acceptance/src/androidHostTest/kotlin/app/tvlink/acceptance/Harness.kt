@file:OptIn(ExperimentalCoroutinesApi::class)

package app.tvlink.acceptance

import app.tvlink.app.Channel
import app.tvlink.app.ChannelPhase
import app.tvlink.app.ConnectionPorts
import app.tvlink.app.HistoryStorage
import app.tvlink.app.MediaInput as ProductMediaInput
import app.tvlink.app.MediaKind
import app.tvlink.app.MediaPicker as ProductMediaPicker
import app.tvlink.app.MediaSource as ProductMediaSource
import app.tvlink.app.MonotonicClock
import app.tvlink.app.PlatformServices
import app.tvlink.app.ScreenshotImages
import app.tvlink.app.ScreenshotSaveResult
import app.tvlink.app.TvLinkApp
import app.tvlink.app.WifiObservation
import app.tvlink.app.createApp
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

class VirtualClock(
    private val scope: TestScope,
) : Clock,
    MonotonicClock {
    override fun nowMillis(): Long = scope.testScheduler.currentTime

    override suspend fun sleep(millis: Long) = delay(millis)
}

/** Buffers observations sent before the app starts collecting, like a real callback queue. */
class FakeNetworkMonitor : NetworkMonitor {
    private val channel =
        kotlinx.coroutines.channels.Channel<WifiObservation>(
            kotlinx.coroutines.channels.Channel.UNLIMITED,
        )
    override val events: Flow<WifiObservation> = channel.receiveAsFlow()

    fun emit(observation: WifiObservation) {
        check(channel.trySend(observation).isSuccess) { "network observation channel is closed" }
    }
}

@Suppress("LargeClass") // 脚本电视的 IDC、IB 与投屏控制三条回环服务同属一个替身所有者，按通道分段读写。
class FakeHost(
    override val ip: String,
    override var name: String,
) : Host {
    override var model: String = ""

    override var mac: String = ""

    @Volatile
    override var idcAvailable: Boolean = true

    @Volatile
    override var ibAvailable: Boolean = true
    override var ibVersion: Int? = 329
    override var rcsVersion: Long? = 2_100_200_800L
    override var playbackPositionMs: Long = 0
    override var playbackDurationMs: Long = 0
    override var playbackState: String = "idle"
    override var playbackVolume: Int = 0
    override var playbackRate: Int = 1

    /** Cast path recorded, then the connection closes with no response written. */
    @Volatile
    override var closeCastWithoutResponseTarget: String? = null

    override val modules: MutableSet<String> = mutableSetOf()

    @Volatile
    var uuid: String = ""

    @Volatile
    var projectionPort: Int? = null

    @Volatile
    var idcLoginGate: CountDownLatch? = null

    /** When set, the appstore list reply waits for this latch (snapshot-sequence tests). */
    @Volatile
    var appsListGate: CountDownLatch? = null

    /** When set, the appstore system-info reply waits for this latch (not-ready tests). */
    @Volatile
    var appsSystemGate: CountDownLatch? = null

    private val messages = mutableListOf<TvMessage>()
    private val screenshots = java.util.concurrent.ConcurrentLinkedQueue<ByteArray>()
    private val appsPages = ArrayDeque<AppsPage>()
    private val properties = mutableMapOf<String, String?>()

    var dropped: Boolean = false
        private set

    override val received: List<TvMessage>
        get() = synchronized(messages) { messages.toList() }

    fun record(message: TvMessage) {
        synchronized(messages) { messages += message }
        recordedMessageCount.incrementAndGet()
    }

    override fun dropConnections() {
        dropped = true
        dropConnection(Channel.IDC)
        dropConnection(Channel.IB)
        val cast =
            synchronized(castSessions) { castSessions.keys.toList() }
        cast.forEach { runCatching { it.close() } }
    }

    override fun dropCastConnections() {
        val sessions = synchronized(castSessions) { castSessions.entries.toList() }
        sessions.forEach { (socket, _) -> runCatching { socket.shutdownOutput() } }
        sessions.forEach { (socket, closed) ->
            if (!closed.await(2, java.util.concurrent.TimeUnit.SECONDS)) {
                runCatching { socket.close() }
            }
        }
    }

    fun dropConnection(channel: Channel) {
        val socket = if (channel == Channel.IDC) currentSocket else currentIbSocket
        runCatching { socket?.close() }
    }

    // --- Scripted IDC server on loopback -------------------------------------
    // Each host listens on its own real loopback address; the product dials that exact
    // address and reaches this listener through ConnectionPorts port overrides.

    private val idcServerSocket = scriptedServerSocket(ip)

    val idcPort: Int = idcServerSocket.localPort
    private val idcServerRunning = AtomicBoolean(true)

    @Volatile
    private var currentSocket: Socket? = null

    @Volatile
    private var currentIdcOutput: java.io.OutputStream? = null

    @Volatile
    private var currentModuleIds: Map<String, Int> = emptyMap()

    data class PackageQuery(
        val name: String,
        val header: String,
    )

    val packageQueries = java.util.concurrent.CopyOnWriteArrayList<PackageQuery>()

    private val idcServerThread =
        Thread({ serveIdc() }, "acceptance-tv-$ip").apply {
            isDaemon = true
            start()
        }

    fun closeIdcServer() {
        if (idcServerRunning.compareAndSet(true, false)) {
            runCatching { idcServerSocket.close() }
            runCatching { currentSocket?.close() }
            idcServerThread.interrupt()
        }
    }

    private fun serveIdc() {
        while (idcServerRunning.get()) {
            val socket =
                try {
                    idcServerSocket.accept()
                } catch (_: Exception) {
                    return
                }
            record(TvMessage.ConnectionAttempt(Channel.IDC))
            currentSocket = socket
            try {
                handleIdcSession(socket)
            } catch (_: Exception) {
                // Client disconnect is an expected way for a session to end.
            } finally {
                if (currentSocket === socket) {
                    currentSocket = null
                    currentIdcOutput = null
                    currentModuleIds = emptyMap()
                }
                runCatching { socket.close() }
            }
        }
    }

    private fun writeIdcFrame(
        output: java.io.OutputStream,
        frame: ByteArray,
    ) {
        synchronized(output) {
            output.write(frame)
            output.flush()
        }
    }

    private fun handleIdcSession(socket: Socket) {
        if (!idcAvailable) return
        val reader = WireFrameReader(socket.getInputStream())
        val login = reader.readFrame() ?: return
        if (login.packetId != ID_LOGIN_REQ) return
        idcLoginGate?.await()
        val output = socket.getOutputStream()
        currentIdcOutput = output
        writeIdcFrame(output, loginResponseFrame())
        // Broadcast the scripted modules like a TV does right after login; ids are assigned
        // in insertion order so VConn payloads can be attributed back to module names.
        val moduleIds =
            modules.toList().mapIndexed { index, moduleName -> moduleName to index + 1 }.toMap()
        currentModuleIds = moduleIds
        for (moduleName in moduleIds.keys) announceModule(moduleName, online = true)
        while (true) {
            val frame = reader.readFrame()?.takeIf { it.key == ACCEPTANCE_CONN_KEY } ?: break
            if (frame.packetId == ID_HEARTBEAT) {
                writeIdcFrame(output, wireFrame(ID_HEARTBEAT, frame.key, frame.body))
            } else {
                recordIdcFrame(frame, moduleIds, output)
            }
        }
    }

    private fun recordIdcFrame(
        frame: WireFrame,
        moduleIds: Map<String, Int>,
        output: java.io.OutputStream,
    ) {
        when (frame.packetId) {
            ID_OPCMD_KEY -> recordIdcKeyFrame(frame)
            ID_CMD_PACKAGE_INFO_REQ -> recordPackageQuery(frame)
            ID_VCONN_DATA -> recordVConnDataFrame(frame, moduleIds, output)
            ID_CMD_SYSPROP_REQ -> recordSysPropRequestFrame(frame, output)
            ID_CMD_SCREENSHOT_REQ -> recordScreenshotRequestFrame(frame, output)
            ID_CMD_LAUNCH_STH -> recordLaunchSthFrame(frame)
            else -> Unit
        }
    }

    private fun recordPackageQuery(frame: WireFrame) {
        val (header, params) = readLpStrings(frame.body)
        val name = Regex(""""pkg":"([^"]+)"""").find(params)?.groupValues?.get(1) ?: return
        packageQueries.add(PackageQuery(name, header))
    }

    fun sendPackageReply(
        query: PackageQuery,
        existed: Boolean,
        name: String = query.name,
    ) {
        val body = lpStringBody(query.header) + lpStringBody("""{"pkg":${jsonString(name)},"existed":$existed}""")
        writeIdcFrame(checkNotNull(currentIdcOutput), wireFrame(ID_CMD_PACKAGE_INFO_RESP, ACCEPTANCE_CONN_KEY, body))
    }

    fun announceModule(
        name: String,
        online: Boolean,
    ) {
        val id = currentModuleIds.getValue(name)
        val json = """{"m_name":${jsonString(name)},"m_ver":1,"m_extprop":"","m_id":$id,"isOnline":$online}"""
        writeIdcFrame(
            checkNotNull(currentIdcOutput),
            wireFrame(ID_MODULE_AVAILABILITY, ACCEPTANCE_CONN_KEY, lpStringBody(json)),
        )
    }

    private fun recordIdcKeyFrame(frame: WireFrame) {
        if (frame.body.size < 8) return
        val body = ByteBuffer.wrap(frame.body)
        val keyCode = body.int
        val keyOp = body.int
        // OpCmd_Key operations: 0 click, 1 down, 2 up.
        val pressed =
            when (keyOp) {
                0 -> null
                1 -> true
                2 -> false
                else -> return
            }
        record(TvMessage.Key(Channel.IDC, keyCode, pressed))
    }

    private fun recordLaunchSthFrame(frame: WireFrame) {
        val head = readLpStrings(frame.body).firstOrNull() ?: return
        val launchType =
            Regex(""""launch_type":(-?\d+)""")
                .find(head)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: return
        val action =
            Regex(""""action":"((?:\\.|[^"\\])*)"""")
                .find(head)
                ?.groupValues
                ?.get(1)
                ?.let { unescapeJson(it) } ?: return
        val extraStr =
            Regex(""""extra_str":"((?:\\.|[^"\\])*)"""")
                .find(head)
                ?.groupValues
                ?.get(1)
                ?.let { unescapeJson(it) }
                .orEmpty()
        record(TvMessage.LaunchSth(launchType, action, extraStr))
    }

    private fun recordVConnDataFrame(
        frame: WireFrame,
        moduleIds: Map<String, Int>,
        output: java.io.OutputStream,
    ) {
        val buffer = ByteBuffer.wrap(frame.body)
        if (buffer.remaining() < 4) return
        val headLength = buffer.int
        if (headLength <= 0 || buffer.remaining() < headLength) return
        val head = ByteArray(headLength)
        buffer.get(head)
        val headText = String(head, Charsets.UTF_8)
        val moduleId =
            Regex(""""mid":(\d+)""")
                .find(headText)
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull()
        val moduleName =
            moduleIds.entries
                .firstOrNull { it.value == moduleId }
                ?.key ?: return
        val payload = ByteArray(buffer.remaining())
        buffer.get(payload)
        record(TvMessage.ModulePayload(moduleName, String(payload, Charsets.UTF_8)))
        if (moduleName == APPS_MODULE && moduleId != null) {
            recordAppsPayload(payload, moduleId, output)
        }
    }

    /**
     * The scripted appstore module over a real VConn socket: system info gates
     * readiness, one list request drains every queued page, and each side
     * effect answers with the request id it was sent with. Install answers 2,
     * which only means the download started.
     */
    private fun recordAppsPayload(
        payload: ByteArray,
        moduleId: Int,
        output: java.io.OutputStream,
    ) {
        if (payload.size < 8) return
        val header = ByteBuffer.wrap(payload)
        val type = header.int
        val requestId = header.int
        val body = String(payload, 8, payload.size - 8, Charsets.UTF_8)
        record(TvMessage.AppsFrame(type, requestId, body))
        val packageName =
            Regex(""""packageName"\s*:\s*"((?:\\.|[^"\\])*)"""")
                .find(body)
                ?.groupValues
                ?.get(1)
                ?.let { unescapeJson(it) }
                .orEmpty()
        when (type) {
            40 -> {
                appsSystemGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                sendAppsPayload(output, moduleId, 41, requestId, "{}")
            }

            4 -> {
                appsListGate?.await(10, java.util.concurrent.TimeUnit.SECONDS)
                val pages = drainAppsPages()
                if (pages.isEmpty()) {
                    sendAppsPayload(output, moduleId, 5, requestId, """{"apps":[],"isFinished":true}""")
                } else {
                    pages.forEach { page ->
                        sendAppsPayload(output, moduleId, 5, requestId, appsPageBody(page))
                    }
                }
            }

            14 -> {
                sendAppsPayload(
                    output,
                    moduleId,
                    15,
                    requestId,
                    """{"packageName":${jsonString(packageName)},"result":0}""",
                )
            }

            11 -> {
                sendAppsPayload(
                    output,
                    moduleId,
                    12,
                    requestId,
                    """{"packageName":${jsonString(packageName)},"result":0}""",
                )
            }

            7 -> {
                sendAppsPayload(
                    output,
                    moduleId,
                    8,
                    requestId,
                    """{"packageName":${jsonString(packageName)},"result":2}""",
                )
            }

            else -> {
                Unit
            }
        }
    }

    private fun appsPageBody(page: AppsPage): String {
        val appsJson =
            page.apps.joinToString(",") { app ->
                val appJson =
                    """{"packageName":${jsonString(app.packageName)},"appName":${jsonString(app.name)},""" +
                        """"versionName":${jsonString(app.versionName)}}"""
                appJson
            }
        return """{"apps":[$appsJson],"isFinished":${page.isFinished},"isInterrupt":${page.isInterrupt}}"""
    }

    private fun drainAppsPages(): List<AppsPage> =
        synchronized(appsPages) {
            val drained = appsPages.toList()
            appsPages.clear()
            drained
        }

    private fun sendAppsPayload(
        output: java.io.OutputStream,
        moduleId: Int,
        type: Int,
        requestId: Int,
        bodyJson: String,
    ) {
        val bodyBytes = bodyJson.toByteArray(Charsets.UTF_8)
        val payload =
            ByteBuffer
                .allocate(8 + bodyBytes.size)
                .putInt(type)
                .putInt(requestId)
                .put(bodyBytes)
                .array()
        writeIdcFrame(
            output,
            wireFrame(ID_VCONN_DATA, ACCEPTANCE_CONN_KEY, lpStringBody("""{"mid":$moduleId}""") + payload),
        )
    }

    override fun pushAppsStatus(
        packageName: String,
        appStatus: Int,
        errorCode: Int,
    ) {
        val body =
            """{"appInfo":{"packageName":${jsonString(packageName)}},"appStatus":$appStatus,"errorCode":$errorCode}"""
        pushAppsPayload(type = 9, requestId = 0, bodyJson = body)
    }

    override fun pushAppsPayload(
        type: Int,
        requestId: Int,
        bodyJson: String,
    ) {
        val output = currentIdcOutput ?: return
        val moduleId = currentModuleIds[APPS_MODULE] ?: return
        sendAppsPayload(output, moduleId, type, requestId, bodyJson)
    }

    private fun recordSysPropRequestFrame(
        frame: WireFrame,
        output: java.io.OutputStream,
    ) {
        val requestIds = readLpStrings(frame.body)
        if (requestIds.size < 2) return
        val cmdReqId =
            Regex(""""cmdReqID":(-?\d+)""")
                .find(requestIds[0])
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: return
        val keyMatch =
            Regex(""""prop_key":"((?:\\.|[^"\\])*)"""")
                .find(requestIds[1])
        val key =
            keyMatch
                ?.groupValues
                ?.get(1)
                ?.let { unescapeJson(it) } ?: return
        record(TvMessage.PropertyRequest(key))
        if (!properties.containsKey(key)) return
        val value = properties.remove(key) ?: return
        val params = """{"prop_key":${jsonString(key)},"prop_val":${jsonString(value)}}"""
        val body =
            ByteBuffer.allocate(lpStringBody("""{"cmdReqID":$cmdReqId}""").size + lpStringBody(params).size)
        body.put(lpStringBody("""{"cmdReqID":$cmdReqId}"""))
        body.put(lpStringBody(params))
        writeIdcFrame(output, wireFrame(ID_CMD_SYSPROP_RESP, ACCEPTANCE_CONN_KEY, body.array()))
    }

    private fun recordScreenshotRequestFrame(
        frame: WireFrame,
        output: java.io.OutputStream,
    ) {
        val requests = readLpStrings(frame.body)
        val cmdReqId =
            requests
                .firstOrNull()
                ?.let { Regex(""""cmdReqID":(-?\d+)""").find(it) }
                ?.groupValues
                ?.get(1)
                ?.toIntOrNull() ?: return
        record(TvMessage.ScreenshotRequest(cmdReqId))
        val jpeg = screenshots.poll() ?: return
        // Cmd_ScreenShot response body: LPString cmdReqID, LPString dummy, LPBytes JPEG.
        val head = lpStringBody("""{"cmdReqID":$cmdReqId}""")
        val dummy = lpStringBody("""{"dummy":0}""")
        val responseBody = ByteBuffer.allocate(head.size + dummy.size + 4 + jpeg.size)
        responseBody.put(head)
        responseBody.put(dummy)
        responseBody.putInt(jpeg.size)
        responseBody.put(jpeg)
        writeIdcFrame(output, wireFrame(ID_CMD_SCREENSHOT_RESP, ACCEPTANCE_CONN_KEY, responseBody.array()))
    }

    private fun lpStringBody(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val body = ByteBuffer.allocate(4 + bytes.size)
        body.putInt(bytes.size)
        body.put(bytes)
        return body.array()
    }

    private fun readLpStrings(body: ByteArray): List<String> {
        val buffer = ByteBuffer.wrap(body)
        val values = mutableListOf<String>()
        while (buffer.remaining() >= 4) {
            val length = buffer.int
            if (length <= 0 || buffer.remaining() < length) break
            val bytes = ByteArray(length)
            buffer.get(bytes)
            values += String(bytes, Charsets.UTF_8)
        }
        return values
    }

    private fun unescapeJson(value: String): String {
        val result = StringBuilder()
        var index = 0
        while (index < value.length) {
            val char = value[index]
            if (char == '\\' && index + 1 < value.length) {
                when (val escaped = value[index + 1]) {
                    'n' -> result.append('\n')
                    'r' -> result.append('\r')
                    't' -> result.append('\t')
                    else -> result.append(escaped)
                }
                index += 2
            } else {
                result.append(char)
                index++
            }
        }
        return result.toString()
    }

    // --- Scripted IB server on loopback --------------------------------------
    // Answers HELLO like a real TV (negative sid, zero downstream reserve/checksum),
    // then records the key and change-type frames the product sends.

    private val ibServerSocket = scriptedServerSocket(ip)

    val ibPort: Int = ibServerSocket.localPort
    private val ibServerRunning = AtomicBoolean(true)

    @Volatile
    private var currentIbSocket: Socket? = null

    private val ibServerThread =
        Thread({ serveIb() }, "acceptance-tv-ib-$ip").apply {
            isDaemon = true
            start()
        }

    fun closeIbServer() {
        if (ibServerRunning.compareAndSet(true, false)) {
            runCatching { ibServerSocket.close() }
            runCatching { currentIbSocket?.close() }
            ibServerThread.interrupt()
        }
    }

    // --- Scripted cast control server on loopback ------------------------------
    // Speaks the YunOS private HTTP/1.1 control protocol: records setmedia and the
    // play/pause/stop/seek/volume/rate requests, answers playback-info from the scripted
    // fields and server-info like the tested firmware.

    private val castServerSocket = scriptedServerSocket(ip)

    override val castPort: Int = castServerSocket.localPort
    private val castServerRunning = AtomicBoolean(true)
    private val castSessions = mutableMapOf<Socket, CountDownLatch>()

    private val castServerThread =
        Thread({ serveCast() }, "acceptance-tv-cast-$ip").apply {
            isDaemon = true
            start()
        }

    fun closeCastServer() {
        if (castServerRunning.compareAndSet(true, false)) {
            runCatching { castServerSocket.close() }
            synchronized(castSessions) { castSessions.keys.toList() }.forEach { runCatching { it.close() } }
            castServerThread.interrupt()
        }
    }

    private fun scriptedServerSocket(ip: String): ServerSocket = ServerSocket(0, 50, InetAddress.getByName(ip))

    private fun serveCast() {
        while (castServerRunning.get()) {
            val socket =
                try {
                    castServerSocket.accept()
                } catch (_: Exception) {
                    return
                }
            record(TvMessage.CastConnectionAttempt)
            val closed = CountDownLatch(1)
            synchronized(castSessions) { castSessions[socket] = closed }
            Thread({
                try {
                    handleCastSession(socket)
                } catch (_: Exception) {
                    // Client disconnect is an expected way for a cast session to end.
                } finally {
                    synchronized(castSessions) { castSessions.remove(socket) }
                    runCatching { socket.close() }
                    closed.countDown()
                }
            }, "acceptance-tv-cast-io-$ip").apply {
                isDaemon = true
                start()
            }
        }
    }

    private data class CastRequestData(
        val target: String,
        val headers: Map<String, String>,
        val bodyText: String,
    )

    private fun handleCastSession(socket: Socket) {
        val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.ISO_8859_1))
        val output = socket.outputStream
        while (true) {
            val request = readCastRequest(reader) ?: break
            val swallowTarget = closeCastWithoutResponseTarget
            if (swallowTarget != null && request.target.substringBefore('?') == swallowTarget) {
                record(TvMessage.CastRequest(request.target))
                return
            }
            if (request.target.substringBefore('?') == "/rate") {
                val rateValue = request.target.substringAfter("value=", "")
                if (rateValue.toIntOrNull() == null) {
                    output.write(
                        "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.ISO_8859_1),
                    )
                    output.flush()
                    return
                }
            }
            val body = castResponseBody(request).toByteArray(Charsets.UTF_8)
            output.write(
                "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray(Charsets.ISO_8859_1) + body,
            )
            output.flush()
        }
    }

    private fun readCastRequest(reader: BufferedReader): CastRequestData? {
        var requestLine = reader.readLine() ?: return null
        while (requestLine.isBlank()) {
            requestLine = reader.readLine() ?: return null
        }
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null
        val (headers, contentLength) = readCastHeaders(reader) ?: return null
        return CastRequestData(parts[1], headers, readCastBody(reader, contentLength))
    }

    private fun readCastHeaders(reader: BufferedReader): Pair<Map<String, String>, Int>? {
        val headers = mutableMapOf<String, String>()
        var contentLength = 0
        while (true) {
            val line = reader.readLine() ?: return null
            if (line.isEmpty()) return headers to contentLength
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val key = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            headers[key] = value
            if (key == "content-length") contentLength = value.toIntOrNull() ?: 0
        }
    }

    private fun castResponseBody(request: CastRequestData): String {
        val path = request.target.substringBefore('?')
        return when (path) {
            "/setmedia" -> {
                record(
                    TvMessage.SetMedia(
                        url = castJsonString(request.bodyText, "content_url"),
                        name = castJsonString(request.bodyText, "content_name"),
                        mediaType = request.headers["yunos-mediatype"],
                    ),
                )
                "{}"
            }

            "/playback-info" -> {
                record(TvMessage.CastRequest(request.target))
                """{"name":"clip","duration":"$playbackDurationMs","position":"$playbackPositionMs",""" +
                    """"volume":$playbackVolume,"rate":$playbackRate,"state":${jsonString(playbackState)}}"""
            }

            "/server-info" -> {
                record(TvMessage.CastRequest(request.target))
                """{"features":"127","protocol_vers":"1.0","server_vers":"3.2.0",""" +
                    """"server_code":"2100302020","display_name":${jsonString(name)}}"""
            }

            else -> {
                record(TvMessage.CastRequest(request.target))
                "{}"
            }
        }
    }

    private fun readCastBody(
        reader: BufferedReader,
        contentLength: Int,
    ): String {
        if (contentLength <= 0) return ""
        val chars = CharArray(contentLength)
        var read = 0
        while (read < contentLength) {
            val count = reader.read(chars, read, contentLength - read)
            if (count < 0) break
            read += count
        }
        // The reader decodes ISO-8859-1, so one char is one wire byte; re-decode as UTF-8.
        return String(String(chars, 0, read).toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
    }

    private fun castJsonString(
        body: String,
        key: String,
    ): String {
        val raw =
            Regex(""""$key"\s*:\s*"((?:\\.|[^"\\])*)"""")
                .find(body)
                ?.groupValues
                ?.get(1)
                ?: return ""
        return raw.replace("\\/", "/").replace("\\\"", "\"").replace("\\\\", "\\")
    }

    private fun serveIb() {
        while (ibServerRunning.get()) {
            val socket =
                try {
                    ibServerSocket.accept()
                } catch (_: Exception) {
                    return
                }
            record(TvMessage.ConnectionAttempt(Channel.IB))
            currentIbSocket = socket
            try {
                handleIbSession(socket)
            } catch (_: Exception) {
                // Client disconnect is an expected way for a session to end.
            } finally {
                if (currentIbSocket === socket) currentIbSocket = null
                runCatching { socket.close() }
            }
        }
    }

    private fun handleIbSession(socket: Socket) {
        if (!ibAvailable) return
        val reader = IbWireReader(socket.getInputStream())
        val firstFrame = reader.readFrame(expectedSid = 0) ?: return
        val isHelloRequest = firstFrame.type == IB_REQ_HELLO
        val sessionSid =
            if (isHelloRequest) {
                socket.getOutputStream().write(helloResponseFrame())
                socket.getOutputStream().flush()
                ACCEPTANCE_IB_SID
            } else {
                recordIbFrame(firstFrame)
                0
            }
        while (true) {
            val frame = reader.readFrame(expectedSid = sessionSid) ?: break
            recordIbFrame(frame)
        }
    }

    private fun recordIbFrame(frame: IbWireFrame) {
        when (frame.type) {
            IB_PROTO_MOUSE -> recordIbMouseFrame(frame.body)
            IB_PROTO_JOYSTICK -> parseIbJoystickFrame(frame.body)?.let { record(it) }
            IB_REQ_CHANGETYPE -> bracketInts(frame.body).firstOrNull()?.let { record(TvMessage.ChangeType(it)) }
        }
        // Keepalive, module-info and other link frames are consumed silently.
    }

    private fun recordIbMouseFrame(body: ByteArray) {
        val values = bracketInts(body)
        if (values.size < 5) return
        when (values[0]) {
            1 -> record(TvMessage.Key(Channel.IB, code = values[1], pressed = values[4] == 1))
            2 -> record(TvMessage.MouseMove(dx = values[2], dy = values[3]))
        }
    }

    /** Decodes one joystick frame into wire axis values in axis order 0, 1, 2, 5. */
    private fun parseIbJoystickFrame(body: ByteArray): TvMessage.Joystick? {
        val valuesByAxis =
            Regex(""""axis":(\d+),"value":(-?\d+)""")
                .findAll(String(body, Charsets.UTF_8))
                .mapNotNull { match ->
                    val axis = match.groupValues[1].toIntOrNull()
                    val value = match.groupValues[2].toIntOrNull()
                    if (axis == null || value == null) null else axis to value
                }.toMap()
        if (valuesByAxis.isEmpty() || !valuesByAxis.keys.containsAll(JOYSTICK_AXES)) return null
        return TvMessage.Joystick(JOYSTICK_AXES.map { axis -> checkNotNull(valuesByAxis[axis]) })
    }

    private fun bracketInts(body: ByteArray): List<Int> =
        Regex("-?\\d+")
            .findAll(String(body, Charsets.UTF_8))
            .mapNotNull { it.value.toIntOrNull() }
            .toList()

    private fun helloResponseFrame(): ByteArray {
        val version =
            ibVersion
                ?.let { versionCode ->
                    "${versionCode / 100}.${(versionCode % 100).toString().padStart(2, '0')}"
                }.orEmpty()
        val body = """{"ver":"$version", "sid":-310}""".toByteArray(Charsets.UTF_8)
        // Downstream reserve/checksum are 0 on real TVs; the product does not validate them.
        return ibWireFrame(IB_RSP_MASK or IB_REQ_HELLO, body)
    }

    private fun loginResponseFrame(): ByteArray {
        val projection = projectionPort?.let { """{"projectionport":$it}""".toByteArray(Charsets.UTF_8) }
        val keys = if (projection == null) "[]" else """["mediaprojection"]"""
        val json =
            """{"dev_name":${jsonString(name)},"dev_model":${jsonString(model)},"dev_uuid":${jsonString(uuid)},""" +
                """"dev_os":"","dev_os_ver":"","dev_ddhparamkeys":$keys}"""
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val projectionSize = if (projection == null) 0 else 4 + projection.size
        val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size + projectionSize)
        // A null rcsVersion is reported as login ver 0, which the product reads as
        // "no version reported" (unknown), distinct from a positive below-gate version.
        body.putInt((rcsVersion ?: 0L).toInt())
        body.putInt(ACCEPTANCE_CONN_KEY)
        body.putInt(0)
        body.putInt(jsonBytes.size)
        body.put(jsonBytes)
        if (projection != null) body.putInt(projection.size).put(projection)
        return wireFrame(ID_LOGIN_RESP, ACCEPTANCE_CONN_KEY, body.array())
    }

    private fun jsonString(value: String): String {
        // Send raw UTF-8 like a real YunOS TV; only escape JSON syntax and ASCII control chars.
        val escaped = StringBuilder()
        for (char in value) {
            when (char) {
                '\\' -> {
                    escaped.append("\\\\")
                }

                '"' -> {
                    escaped.append("\\\"")
                }

                '\n' -> {
                    escaped.append("\\n")
                }

                '\r' -> {
                    escaped.append("\\r")
                }

                '\t' -> {
                    escaped.append("\\t")
                }

                else -> {
                    if (char.code < 0x20) {
                        escaped.append("\\u%04x".format(java.util.Locale.ROOT, char.code))
                    } else {
                        escaped.append(char)
                    }
                }
            }
        }
        return "\"$escaped\""
    }

    override fun queueScreenshot(jpeg: ByteArray) {
        screenshots.add(jpeg)
    }

    fun takeScreenshot(): ByteArray? = screenshots.poll()

    override fun queueAppsPage(page: AppsPage) {
        synchronized(appsPages) { appsPages.addLast(page) }
    }

    fun takeAppsPage(): AppsPage? = synchronized(appsPages) { appsPages.removeFirstOrNull() }

    override fun queueProperty(
        key: String,
        value: String?,
    ) {
        properties[key] = value
    }

    fun takeProperty(key: String): String? = properties.remove(key)

    private companion object {
        const val ACCEPTANCE_CONN_KEY = 777
        const val APPS_MODULE = "com.yunos.idc.appstore"
        val JOYSTICK_AXES = listOf(0, 1, 2, 5)
    }
}

class FakeLan : Lan {
    override val phoneAddress: String = "127.0.0.1"
    override var mdnsResponds: Boolean = true

    private val hostsByIp = linkedMapOf<String, FakeHost>()

    override val hosts: List<Host>
        get() = hostsByIp.values.toList()

    override fun addHost(
        ip: String,
        name: String,
    ): FakeHost = hostsByIp.getOrPut(ip) { FakeHost(ip, name) }

    override fun idcPortFor(ip: String): Int? = hostsByIp[ip]?.idcPort

    override fun ibPortFor(ip: String): Int? = hostsByIp[ip]?.ibPort

    override fun castPortFor(ip: String): Int? = hostsByIp[ip]?.castPort

    override fun removeHost(ip: String) {
        hostsByIp.remove(ip)?.let { host ->
            host.closeIdcServer()
            host.closeIbServer()
            host.closeCastServer()
        }
    }

    override fun clearHosts() {
        hostsByIp.values.forEach { host ->
            host.closeIdcServer()
            host.closeIbServer()
            host.closeCastServer()
        }
        hostsByIp.clear()
    }

    fun closeServers() {
        hostsByIp.values.forEach { host ->
            host.closeIdcServer()
            host.closeIbServer()
            host.closeCastServer()
        }
    }

    fun host(ip: String): FakeHost = hostsByIp.getValue(ip)
}

class FakeMediaPicker : MediaPicker {
    override var next: MediaSource? = null
}

class TestEnvironment(
    scope: TestScope,
) : AcceptanceEnvironment {
    private val root = Files.createTempDirectory("tvlink-acceptance")

    override val filesDir: Path = Files.createDirectories(root.resolve("files"))

    override val picturesDir: Path = Files.createDirectories(root.resolve("pictures"))
    override val clock = VirtualClock(scope)
    override val dispatcher = StandardTestDispatcher(scope.testScheduler)
    override val network = FakeNetworkMonitor()
    override val lan = FakeLan()
    override val picker = FakeMediaPicker()
    override val appVersion = "2.0.0-test"

    override var castWriteTimeoutMillis: Long = 3_000L

    /** When true, history saves fail: drives the S15 error-priority path through the app. */
    var failHistorySaves: Boolean = false

    /** Optional gate holding [LanDiscoveryInput] open before `onFinished` so mid-scan cancellation is testable. */
    var discoveryFinishGate: CompletableDeferred<Unit>? = null

    override fun close() {
        discoveryFinishGate?.complete(Unit)
        lan.closeServers()
        root.toFile().deleteRecursively()
    }
}

/**
 * The product assembly for acceptance: a harness-implemented [PlatformServices] fed
 * straight into the product `createApp`. TVs are selected by their real loopback
 * address; only their ports are overridden through [ConnectionPorts].
 */
fun TestEnvironment.platformServices(historyStorageOverride: HistoryStorage? = null): PlatformServices {
    val environment = this
    val historyDelegate = FileHistoryStorage(historyFile())
    return object : PlatformServices {
        override val clock: MonotonicClock = environment.clock
        override val discoveryInput =
            LanDiscoveryInput(environment.lan, environment.dispatcher) { environment.discoveryFinishGate }
        override val wifiObservations = environment.network.events
        override val dispatcher = environment.dispatcher
        override val historyStorage: HistoryStorage =
            historyStorageOverride
                ?: object : HistoryStorage {
                    override suspend fun load() = historyDelegate.load()

                    override suspend fun replace(target: app.tvlink.app.DeviceTarget?): Boolean =
                        if (environment.failHistorySaves) false else historyDelegate.replace(target)
                }
        override val ports: ConnectionPorts =
            ConnectionPorts(
                idcPortFor = { ip -> environment.lan.idcPortFor(ip) },
                ibPortFor = { ip -> environment.lan.ibPortFor(ip) },
                castPortFor = { ip -> environment.lan.castPortFor(ip) },
            )
        override val appVersion: String = environment.appVersion
        override val screenshotImages: ScreenshotImages =
            object : ScreenshotImages {
                // Static JPEG marker check (SOI..EOI); corrupt samples are rejected
                // without any image decoder, and saved bytes are compared verbatim.
                override fun isDecodable(jpeg: ByteArray): Boolean =
                    jpeg.size >= 4 &&
                        jpeg[0] == 0xFF.toByte() &&
                        jpeg[1] == 0xD8.toByte() &&
                        jpeg[jpeg.size - 2] == 0xFF.toByte() &&
                        jpeg[jpeg.size - 1] == 0xD9.toByte()

                override suspend fun save(jpeg: ByteArray): ScreenshotSaveResult =
                    runCatching {
                        var millis = environment.clock.nowMillis()
                        var target = environment.picturesDir.resolve("tv-shot-$millis.jpg")
                        while (Files.exists(target)) {
                            millis++
                            target = environment.picturesDir.resolve("tv-shot-$millis.jpg")
                        }
                        Files.createDirectories(environment.picturesDir)
                        Files.write(target, jpeg)
                        ScreenshotSaveResult.Saved
                    }.getOrElse { error -> ScreenshotSaveResult.Failed(error.javaClass.simpleName) }
            }
        override val mediaPicker: ProductMediaPicker =
            object : ProductMediaPicker {
                override suspend fun pick(kind: MediaKind): ProductMediaSource? {
                    val next = environment.picker.next ?: return null
                    environment.picker.next = null
                    return next.toProductMediaSource()
                }
            }

        override val castWriteTimeoutMillis: Long
            get() = environment.castWriteTimeoutMillis
    }
}

/** Wraps one scripted pick as a segmented product [ProductMediaSource]. */
private fun MediaSource.toProductMediaSource(): ProductMediaSource {
    val picked = this
    return object : ProductMediaSource {
        override val displayName: String = picked.displayName
        override val mimeType: String? = picked.mimeType

        override fun open(): ProductMediaInput =
            object : ProductMediaInput {
                override val size = picked.bytes.size.toLong()

                override fun readAt(
                    position: Long,
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    if (position !in 0 until size) return -1
                    val start = position.toInt()
                    val count = minOf(length, picked.bytes.size - start)
                    picked.bytes.copyInto(buffer, offset, start, start + count)
                    return count
                }

                override fun close() = picked.closed.set(true)
            }
    }
}

/** Runs [block] against a fresh app, then closes it. */
suspend fun TestScope.withAcceptanceApp(block: suspend TestScope.(TestEnvironment, TvLinkApp) -> Unit) {
    TestEnvironment(this).use { environment ->
        val app = createApp(environment.platformServices())
        try {
            block(environment, app)
        } finally {
            app.close()
        }
    }
}

/** Total frames recorded by every scripted TV in this JVM; lets [advance] wait for IO quiescence. */
private val recordedMessageCount = AtomicLong(0)

/** Advances virtual time by [millis] and runs everything scheduled up to that point. */
fun TestScope.advance(millis: Long) {
    advanceTimeBy(millis)
    runCurrent()
    // Socket writes land on real IO threads, not the test scheduler: park in 1 ms rounds
    // until no scripted TV has recorded a frame for two consecutive rounds (bounded), so a
    // fast virtual advance cannot outrun the loopback TV recording a frame — the same
    // reason awaitCondition parks below. A single fixed park is not enough under load.
    var lastRecordedCount = recordedMessageCount.get()
    var quietRounds = 0
    var rounds = 0
    while (quietRounds < 2 && rounds < 50) {
        LockSupport.parkNanos(1_000_000)
        rounds++
        // IO threads complete write settlements asynchronously; running the scheduler each
        // round lets those settlements admit follow-up frames (deferred key releases,
        // neutral frames, CHANGETYPE) whose recording then resets the quiet count.
        runCurrent()
        val currentRecordedCount = recordedMessageCount.get()
        if (currentRecordedCount == lastRecordedCount) {
            quietRounds++
        } else {
            quietRounds = 0
            lastRecordedCount = currentRecordedCount
        }
    }
}

/**
 * Advances virtual time in small steps until [condition] holds. Fails deterministically
 * when the condition is never reached, instead of hanging on an infinite retry loop.
 */
fun TestScope.awaitCondition(
    timeoutMillis: Long = 60_000,
    condition: () -> Boolean,
) {
    val start = testScheduler.currentTime
    while (!condition()) {
        check(testScheduler.currentTime - start <= timeoutMillis) {
            "condition was not met within $timeoutMillis ms of virtual time"
        }
        advance(10)
        // Connection outcomes arrive on real socket threads, not the test scheduler:
        // yield real time each step so a fast virtual spin cannot outrun the handshake.
        LockSupport.parkNanos(200_000)
    }
}

/**
 * Waits for a real-IO condition without advancing virtual time: the test thread parks in
 * short real-time rounds, running the scheduler at the current virtual instant each
 * round, until the condition holds and scheduled work has drained at that instant. Used
 * where the virtual clock itself is the thing being measured afterwards (S9 gaps), so
 * the wait must not consume any of it (ADR 0006).
 */
fun TestScope.awaitConditionWithoutAdvancingTime(condition: () -> Boolean) {
    var rounds = 0
    while (!condition()) {
        check(rounds < 5_000) { "condition was not met in time" }
        runCurrent()
        LockSupport.parkNanos(1_000_000)
        rounds++
    }
    // Drain whatever the condition's arrival unblocked at this same virtual instant
    // (write settlements resuming on the test dispatcher) before returning.
    repeat(10) {
        runCurrent()
        LockSupport.parkNanos(1_000_000)
    }
    runCurrent()
}

fun TestEnvironment.sendWifi(observation: WifiObservation) {
    (network as FakeNetworkMonitor).emit(observation)
}

fun Host.attempts(channel: Channel): Int = received.count { it == TvMessage.ConnectionAttempt(channel) }

/** Connects to a scripted TV and waits until the requested channels are ready. */
suspend fun TestScope.connect(
    app: TvLinkApp,
    env: AcceptanceEnvironment,
    ip: String = "127.0.0.1",
    idc: Boolean = true,
    ib: Boolean = true,
    configure: Host.() -> Unit = {},
): Host {
    val host = env.lan.addHost(ip, "TV")
    host.idcAvailable = idc
    host.ibAvailable = ib
    host.configure()
    app.start()
    app.connect(ip)
    if (idc) awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
    if (ib) awaitCondition { app.state.value.ib.phase == ChannelPhase.CONNECTED }
    return host
}

fun Host.modulePayloads(module: String? = null): List<TvMessage.ModulePayload> =
    received.filterIsInstance<TvMessage.ModulePayload>().filter { module == null || it.module == module }

fun TestEnvironment.historyFile(): Path = filesDir.resolve("history.properties")

fun TestEnvironment.readHistory(): Properties =
    Properties().apply {
        historyFile()
            .toFile()
            .takeIf { it.isFile }
            ?.inputStream()
            ?.use { load(it) }
    }

fun TestEnvironment.writeHistory(
    ip: String,
    name: String = "",
    model: String = "",
    uuid: String = "",
    mac: String = "",
    projectionPort: Int = 0,
) {
    val record =
        Properties().apply {
            setProperty("schema", "2")
            setProperty("ip", ip)
            setProperty("name", name)
            setProperty("model", model)
            setProperty("uuid", uuid)
            setProperty("mac", mac)
            setProperty("projectionPort", projectionPort.toString())
        }
    historyFile().toFile().outputStream().use { record.store(it, null) }
}

// ---------------------------------------------------------------------------
// Minimal private wire helpers for the scripted TVs. Deliberately independent of the
// product Protocol module: acceptance observes the app at the socket boundary only.
// ---------------------------------------------------------------------------

private const val IDC_MAGIC = 130311
private const val IDC_HEADER_BYTES = 16
private const val IDC_MAX_FRAME_BYTES = 1024 * 1024
private const val ID_LOGIN_RESP = 10100
private const val ID_HEARTBEAT = 10200
private const val ID_OPCMD_KEY = 10500
private const val ID_MODULE_AVAILABILITY = 20000
private const val ID_VCONN_DATA = 20100
private const val ID_CMD_PACKAGE_INFO_REQ = 20500
private const val ID_CMD_PACKAGE_INFO_RESP = 20600
private const val ID_CMD_SYSPROP_REQ = 21100
private const val ID_CMD_SYSPROP_RESP = 21200
private const val ID_CMD_SCREENSHOT_REQ = 20900
private const val ID_CMD_SCREENSHOT_RESP = 21000
private const val ID_CMD_LAUNCH_STH = 20400

private data class WireFrame(
    val packetId: Int,
    val key: Int,
    val body: ByteArray,
)

private fun wireFrame(
    packetId: Int,
    key: Int,
    body: ByteArray,
): ByteArray {
    val frame = ByteBuffer.allocate(IDC_HEADER_BYTES + body.size)
    frame.putInt(IDC_MAGIC)
    frame.putInt(key)
    frame.putInt(packetId)
    frame.putInt(IDC_HEADER_BYTES + body.size)
    frame.put(body)
    return frame.array()
}

private class WireFrameReader(
    input: java.io.InputStream,
) {
    private val source = java.io.DataInputStream(input)

    fun readFrame(): WireFrame? =
        try {
            val header = ByteArray(IDC_HEADER_BYTES)
            source.readFully(header)
            val head = ByteBuffer.wrap(header)
            if (head.int != IDC_MAGIC) return null
            val key = head.int
            val packetId = head.int
            val total = head.int
            if (total !in IDC_HEADER_BYTES..IDC_MAX_FRAME_BYTES) return null
            val body = ByteArray(total - IDC_HEADER_BYTES)
            if (body.isNotEmpty()) source.readFully(body)
            WireFrame(packetId = packetId, key = key, body = body)
        } catch (_: Exception) {
            null
        }
}

private const val IB_MAGIC = 0x11228899
private const val IB_HEADER_BYTES = 20
private const val IB_RSP_MASK = 0x10000000
private const val IB_REQ_HELLO = 1
private const val IB_REQ_CHANGETYPE = 280
private const val IB_PROTO_MOUSE = 263
private const val IB_PROTO_JOYSTICK = 296

private data class IbWireFrame(
    val type: Int,
    val body: ByteArray,
)

private fun ibWireFrame(
    type: Int,
    body: ByteArray,
): ByteArray {
    val frame = ByteBuffer.allocate(IB_HEADER_BYTES + body.size)
    frame.putInt(IB_MAGIC)
    frame.putInt(body.size)
    frame.putInt(type)
    frame.putInt(0)
    frame.putInt(0)
    frame.put(body)
    return frame.array()
}

private const val ID_LOGIN_REQ = 10_000
private const val ACCEPTANCE_IB_SID = -310

private class IbWireReader(
    input: java.io.InputStream,
) {
    private val source = java.io.DataInputStream(input)

    fun readFrame(expectedSid: Int): IbWireFrame? =
        try {
            val header = ByteArray(IB_HEADER_BYTES)
            source.readFully(header)
            val head = ByteBuffer.wrap(header)
            if (head.int != IB_MAGIC) return null
            val size = head.int
            val type = head.int
            val reserve = head.int
            val checkSum = head.int
            if (size !in 0..1024 * 1024) return null
            if (checkSum != ((size + reserve) xor expectedSid)) return null
            val body = ByteArray(size)
            if (body.isNotEmpty()) source.readFully(body)
            IbWireFrame(type = type, body = body)
        } catch (_: Exception) {
            null
        }
}
