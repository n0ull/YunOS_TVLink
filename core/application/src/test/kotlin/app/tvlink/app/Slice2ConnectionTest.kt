package app.tvlink.app

import app.tvlink.link.Channel
import app.tvlink.link.ConnectionPorts
import app.tvlink.link.DiscoveryHandle
import app.tvlink.link.DiscoveryInput
import app.tvlink.link.SystemMonotonicClock
import app.tvlink.link.WifiObservation
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking

/**
 * Slice 2 loopback path: manual IP through the IDC lane, stale-retry notice identity,
 * settings fallbacks, and first-connect failure classification.
 */
class Slice2ConnectionTest {
    @Test
    fun staleRetryNoticeIsAcknowledgedByIdOnly() =
        runBlocking {
            SwitchableTv(loginName = "客厅电视").use { tv ->
                val app = createApp(platformServices(tv.port))
                try {
                    app.start()
                    app.connect("127.0.0.1")
                    awaitRealTime { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                    val settings = app.state.value.settings
                    assertEquals("客厅电视", settings.deviceName)
                    assertEquals("9.9-test", settings.appVersion)
                    assertEquals("127.0.0.1", settings.ip)
                    assertEquals(null, settings.mac)
                    val selectionId = app.state.value.idc.selectionId

                    app.disconnect()
                    app.retry(Channel.IDC, selectionId)

                    val notices = app.state.value.notices
                    val notice = notices.first()
                    assertTrue(notice.text.contains("设备已切换"))
                    assertTrue(notice.id > 0)
                    app.acknowledgeNotice(notice.id + 999)
                    assertEquals(1, app.state.value.notices.size)
                    app.acknowledgeNotice(notice.id)
                    val remainingNotices = app.state.value.notices
                    assertTrue(remainingNotices.isEmpty())
                } finally {
                    app.close()
                }
            }
        }

    @Test
    fun firstConnectFailureIsClassifiedAndNotRetried() =
        runBlocking {
            SwitchableTv(loginName = "").use { tv ->
                tv.acceptsLogins = false
                val app = createApp(platformServices(tv.port))
                try {
                    app.start()
                    app.connect("127.0.0.1")

                    awaitRealTime { app.state.value.idc.phase == ChannelPhase.UNAVAILABLE }
                    assertEquals(ChannelFailure.FIRST_CONNECT_FAILED, app.state.value.idc.failure)
                    val failedSettings = app.state.value.settings
                    assertEquals("127.0.0.1", failedSettings.deviceName)
                    val attempts = tv.attempts.get()
                    Thread.sleep(400)
                    assertEquals(attempts, tv.attempts.get())

                    tv.acceptsLogins = true
                    app.retry(Channel.IDC, app.state.value.idc.selectionId)
                    awaitRealTime { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                    // The TV answered with an empty name: the manual target falls back to its IP.
                    val connectedSettings = app.state.value.settings
                    assertEquals("127.0.0.1", connectedSettings.deviceName)
                } finally {
                    app.close()
                }
            }
        }

    private fun platformServices(idcPort: Int): PlatformServices =
        object : PlatformServices {
            override val clock = SystemMonotonicClock
            override val discoveryInput =
                object : DiscoveryInput {
                    override fun start(
                        onCandidate: (app.tvlink.link.RawCandidate) -> Unit,
                        onMdnsFailed: () -> Unit,
                        onFinished: () -> Unit,
                    ): DiscoveryHandle = DiscoveryHandle { }
                }
            override val wifiObservations = emptyFlow<WifiObservation>()
            override val dispatcher = Dispatchers.IO
            override val historyStorage: HistoryStorage = MemoryHistoryStorage()
            override val ports = ConnectionPorts(idc = idcPort)
            override val appVersion = "9.9-test"
        }

    private fun awaitRealTime(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met within 5s" }
            Thread.sleep(10)
        }
    }

    /** Loopback TV that can refuse logins until the test flips [acceptsLogins]. */
    private class SwitchableTv(
        private val loginName: String,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        val attempts = AtomicInteger()

        @Volatile
        var acceptsLogins = true

        private val thread =
            Thread({ serve() }, "slice2-app-tv").apply {
                isDaemon = true
                start()
            }

        private fun serve() {
            while (true) {
                val socket =
                    try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        return
                    }
                attempts.incrementAndGet()
                try {
                    handleSession(socket)
                } catch (_: Exception) {
                    // Client disconnect mid-test is an expected way for this loop to end.
                } finally {
                    runCatching { socket.close() }
                }
            }
        }

        private fun handleSession(socket: Socket) {
            if (!acceptsLogins) return
            val reader = IdcCodec.FrameReader(socket.getInputStream())
            reader.readFrame() ?: return
            socket.getOutputStream().write(loginFrame())
            socket.getOutputStream().flush()
            while (reader.readFrame() != null) {
                // Discard session frames until the client goes away.
            }
        }

        private fun loginFrame(): ByteArray {
            val json =
                """{"dev_name":"$loginName","dev_model":"M638_ALI","dev_uuid":"",""" +
                    """"dev_os":"","dev_os_ver":"","dev_ddhparamkeys":[]}"""
            val jsonBytes = json.toByteArray(Charsets.UTF_8)
            val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size)
            body.putInt(1)
            body.putInt(777)
            body.putInt(0)
            body.putInt(jsonBytes.size)
            body.put(jsonBytes)
            return IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, 777, body.array())
        }

        override fun close() {
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }
}
