@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.app

import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * Slice 1 smoke path over real loopback sockets: candidate -> IDC handshake ->
 * disconnect -> a late handshake result must not resurrect the old selection.
 */
class Slice1HandshakeTest {
    @Test
    fun `connect handshakes IDC and disconnect returns to the device picker`() =
        runBlocking {
            LoopbackTv(responseDelayMs = 0).use { tv ->
                val app = createApp(platformServices(tv.port))
                try {
                    app.start()
                    app.connect("127.0.0.1")

                    awaitRealTime { app.state.value.idc.phase == ChannelPhase.CONNECTED }

                    assertEquals(Screen.Main(Tab.REMOTE), app.state.value.screen)
                    assertEquals("客厅电视", app.state.value.settings.deviceName)
                    val login = tv.awaitLogin()
                    assertEquals(IdcConst.ID_LOGIN_REQ, login.packetId)
                    assertEquals(IdcConst.UNASSIGNED_KEY, login.key)

                    app.disconnect()

                    assertEquals(Screen.DevicePicker, app.state.value.screen)
                    assertEquals(ChannelPhase.IDLE, app.state.value.idc.phase)
                } finally {
                    app.close()
                }
            }
        }

    @Test
    fun `a handshake result arriving after disconnect is ignored`() =
        runBlocking {
            LoopbackTv(responseDelayMs = 250).use { tv ->
                val app = createApp(platformServices(tv.port))
                try {
                    app.start()
                    app.connect("127.0.0.1")
                    tv.awaitLogin()
                    app.disconnect()

                    // Give the delayed login response time to reach the closed transport.
                    delay(450)

                    assertEquals(Screen.DevicePicker, app.state.value.screen)
                    assertEquals(ChannelPhase.IDLE, app.state.value.idc.phase)
                } finally {
                    app.close()
                }
            }
        }

    @Test
    fun `tapping a discovered card handshakes the loopback TV and disconnects`() =
        runBlocking {
            LoopbackTv(responseDelayMs = 0).use { tv ->
                val discoveryInput =
                    ScriptedDiscoveryInput(
                        listOf(
                            RawCandidate(
                                ip = "127.0.0.1",
                                name = "候选电视",
                                model = "M638_ALI",
                                mac = "AA:BB:CC:DD:EE:FF",
                                source = DiscoveredSource.SCAN,
                                ibVersion = "3.29",
                            ),
                        ),
                    )
                val app = createApp(platformServices(tv.port, discoveryInput))
                try {
                    app.start()
                    app.searchDevices()
                    awaitRealTime {
                        app.state.value.devices
                            .isNotEmpty()
                    }
                    val card =
                        app.state.value.devices
                            .single()
                    assertEquals("候选电视", card.title)
                    assertEquals("M638_ALI", card.model)
                    assertEquals("AA:BB:CC:DD:EE:FF", card.mac)

                    app.connect(card)

                    awaitRealTime { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                    assertEquals(Screen.Main(Tab.REMOTE), app.state.value.screen)
                    // The login response name wins over the candidate name.
                    assertEquals("客厅电视", app.state.value.settings.deviceName)

                    app.disconnect()
                    assertEquals(Screen.DevicePicker, app.state.value.screen)
                    assertEquals(ChannelPhase.IDLE, app.state.value.idc.phase)
                } finally {
                    app.close()
                }
            }
        }

    @Test
    fun `an IB only card is marked remote scan with the channel caveat`() =
        runBlocking {
            val discoveryInput =
                ScriptedDiscoveryInput(
                    listOf(
                        RawCandidate(
                            ip = "192.168.1.20",
                            source = DiscoveredSource.IB_SCAN,
                            ibVersion = "3.29",
                        ),
                    ),
                )
            val app = createApp(platformServices(idcPort = 1, discoveryInput))
            try {
                app.start()
                app.searchDevices()
                awaitRealTime {
                    app.state.value.devices
                        .isNotEmpty()
                }

                val card =
                    app.state.value.devices
                        .single()
                assertEquals(DeviceSource.IB_SCAN, card.source)
                assertEquals("遥控扫描", card.badge)
                assertEquals("未命名设备", card.title)
                assertEquals("连接后以实际可用通道为准", card.detail)
            } finally {
                app.close()
            }
        }

    @Test
    fun `a restarted scan never revives the previous scan's cards`() =
        runTest {
            val scanCallbacks = mutableListOf<(RawCandidate) -> Unit>()
            val discoveryInput =
                object : DiscoveryInput {
                    override fun start(
                        onCandidate: (RawCandidate) -> Unit,
                        onMdnsFailed: () -> Unit,
                        onFinished: () -> Unit,
                    ): DiscoveryHandle {
                        scanCallbacks += onCandidate
                        return DiscoveryHandle { }
                    }
                }
            val app =
                createApp(
                    platformServices(
                        idcPort = 1,
                        discoveryInput = discoveryInput,
                        dispatcher = StandardTestDispatcher(testScheduler),
                        clock = testClock(),
                    ),
                )
            try {
                app.start()
                runCurrent()
                app.searchDevices()
                runCurrent()
                scanCallbacks[0](RawCandidate(ip = "192.168.1.10", name = "OldTV", source = DiscoveredSource.SCAN))
                runCurrent()
                assertEquals(
                    listOf("192.168.1.10"),
                    app.state.value.devices
                        .map { it.ip },
                )
                val firstScanId =
                    app.state.value.devices
                        .single()
                        .scanId

                app.stopSearch()
                app.searchDevices()
                assertTrue(
                    app.state.value.devices
                        .isEmpty(),
                )
                // A late candidate from scan 1 must be ignored once scan 2 is active.
                scanCallbacks[0](RawCandidate(ip = "192.168.1.11", name = "StaleTV", source = DiscoveredSource.SCAN))
                scanCallbacks[1](RawCandidate(ip = "192.168.1.20", name = "NewTV", source = DiscoveredSource.SCAN))
                runCurrent()

                assertEquals(
                    listOf("192.168.1.20"),
                    app.state.value.devices
                        .map { it.ip },
                )
                assertTrue(
                    app.state.value.devices
                        .single()
                        .scanId > firstScanId,
                )
            } finally {
                app.close()
            }
        }

    @Test
    fun `close stops active discovery and completes cleanly`() =
        runTest {
            var stopped = false
            val input =
                object : DiscoveryInput {
                    override fun start(
                        onCandidate: (RawCandidate) -> Unit,
                        onMdnsFailed: () -> Unit,
                        onFinished: () -> Unit,
                    ): DiscoveryHandle = DiscoveryHandle { stopped = true }
                }
            val app = createApp(platformServices(1, input, StandardTestDispatcher(testScheduler), testClock()))
            app.start()
            runCurrent()
            app.searchDevices()
            val report = app.close()
            assertEquals(CloseReport(closed = true, historySaved = true), report)
            assertEquals(report, app.close())
            assertTrue(stopped)
        }

    private fun TestScope.testClock(): MonotonicClock =
        object : MonotonicClock {
            override fun nowMillis(): Long = testScheduler.currentTime

            override suspend fun sleep(millis: Long) {
                if (millis > 0) delay(millis)
            }
        }

    private fun platformServices(
        idcPort: Int,
        discoveryInput: DiscoveryInput = EmptyDiscoveryInput,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        clock: MonotonicClock = SystemMonotonicClock,
    ): PlatformServices =
        object : PlatformServices {
            private val closedPort = ServerSocket(0).use { it.localPort }
            override val clock = clock
            override val discoveryInput: DiscoveryInput = discoveryInput
            override val wifiObservations = emptyFlow<WifiObservation>()
            override val dispatcher: CoroutineDispatcher = dispatcher
            override val historyStorage: HistoryStorage = MemoryHistoryStorage()
            override val ports = ConnectionPorts(idc = idcPort, ib = closedPort, castPort = closedPort)
        }

    private object EmptyDiscoveryInput : DiscoveryInput {
        override fun start(
            onCandidate: (RawCandidate) -> Unit,
            onMdnsFailed: () -> Unit,
            onFinished: () -> Unit,
        ): DiscoveryHandle = DiscoveryHandle { }
    }

    /** Controllable discovery input that produces the given cards, then finishes. */
    private class ScriptedDiscoveryInput(
        private val candidates: List<RawCandidate>,
    ) : DiscoveryInput {
        override fun start(
            onCandidate: (RawCandidate) -> Unit,
            onMdnsFailed: () -> Unit,
            onFinished: () -> Unit,
        ): DiscoveryHandle {
            candidates.forEach(onCandidate)
            onFinished()
            return DiscoveryHandle { }
        }
    }

    private fun awaitRealTime(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met within 5s" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val CONN_KEY = 777
    }

    /** Minimal loopback TV: reads the login frame and answers it like a real TV would. */
    private class LoopbackTv(
        private val responseDelayMs: Long,
    ) : AutoCloseable {
        val loginFrame = AtomicReference<IdcCodec.Frame>()
        private val serverSocket = ServerSocket(0)
        private val accepted = CountDownLatch(1)

        val port: Int = serverSocket.localPort

        private val thread =
            Thread({ serve() }, "loopback-tv").apply {
                isDaemon = true
                start()
            }

        private fun serve() {
            try {
                val socket = serverSocket.accept()
                accepted.countDown()
                socket.use { client ->
                    val reader = IdcCodec.FrameReader(client.getInputStream())
                    val login = reader.readFrame() ?: return
                    loginFrame.set(login)
                    if (responseDelayMs > 0) Thread.sleep(responseDelayMs)
                    val frame =
                        IdcCodec.encodeFrame(
                            IdcConst.ID_LOGIN_RESP,
                            CONN_KEY,
                            loginResponseBody(),
                        )
                    client.getOutputStream().write(frame)
                    client.getOutputStream().flush()
                    // Hold the session open until the client goes away.
                    reader.readFrame()
                }
            } catch (_: Exception) {
                // Client disconnect mid-test is an expected way for this loop to end.
            }
        }

        /** LoginResp body built by hand here, so the test does not just mirror production encoding. */
        private fun loginResponseBody(): ByteArray {
            val json =
                """{"dev_name":"客厅电视","dev_model":"M638_ALI","dev_uuid":"uuid-1",""" +
                    """"dev_os":"","dev_os_ver":"","dev_ddhparamkeys":[]}"""
            val jsonBytes = json.toByteArray(Charsets.UTF_8)
            val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size)
            body.putInt(1)
            body.putInt(CONN_KEY)
            body.putInt(0)
            body.putInt(jsonBytes.size)
            body.put(jsonBytes)
            return body.array()
        }

        fun awaitLogin(): IdcCodec.Frame {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (loginFrame.get() == null) {
                check(System.nanoTime() < deadline) { "TV never received the login frame" }
                Thread.sleep(10)
            }
            return loginFrame.get()
        }

        override fun close() {
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }
}
