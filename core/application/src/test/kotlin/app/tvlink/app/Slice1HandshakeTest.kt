@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.tvlink.app

import app.tvlink.link.CloseReport
import app.tvlink.link.ConnectionPorts
import app.tvlink.link.DiscoveredSource
import app.tvlink.link.DiscoveryHandle
import app.tvlink.link.DiscoveryInput
import app.tvlink.link.MonotonicClock
import app.tvlink.link.RawCandidate
import app.tvlink.link.SystemMonotonicClock
import app.tvlink.link.WifiObservation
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
            LoopbackTv(responseDelayMs = 800).use { tv ->
                val app = createApp(platformServices(tv.port))
                try {
                    app.start()
                    app.connect("127.0.0.1")
                    Thread.sleep(150)
                    app.disconnect()

                    // Give the delayed login response time to reach the closed transport.
                    Thread.sleep(1_500)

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
            val discoveryInput =
                ScriptedDiscoveryInput(
                    listOf(
                        RawCandidate(
                            ip = "127.0.0.1",
                            name = "TV",
                            source = DiscoveredSource.SCAN,
                        ),
                    ),
                )
            val app =
                createApp(
                    platformServices(
                        idcPort = 1,
                        discoveryInput = discoveryInput,
                        dispatcher = StandardTestDispatcher(testScheduler),
                    ),
                )
            try {
                app.start()
                runCurrent()
                app.searchDevices()
                runCurrent()
                assertEquals(1, app.state.value.devices.size)

                // The synchronous clear must be visible before the queued collector runs;
                // after it runs, only the current scan's state may be published.
                app.searchDevices()
                assertTrue(
                    app.state.value.devices
                        .isEmpty(),
                )
                app.stopSearch()
                runCurrent()

                assertEquals(false, app.state.value.searching)
                assertEquals(1, app.state.value.devices.size)
            } finally {
                app.close()
            }
        }

    @Test
    fun `close reports a worker settling after the shared deadline as unfinished`() =
        runTest {
            verifyCloseSettlement(settledAtMillis = 5_001, expected = CloseReport(false, "DeviceLink", 1))
        }

    @Test
    fun `close accepts timely settlement observed after the shared deadline`() =
        runTest {
            verifyCloseSettlement(settledAtMillis = 4_999, expected = CloseReport(closed = true))
        }

    private suspend fun TestScope.verifyCloseSettlement(
        settledAtMillis: Long,
        expected: CloseReport,
    ) {
        val time = AtomicLong()
        val clock =
            object : MonotonicClock {
                override fun nowMillis(): Long = time.get()

                override suspend fun sleep(millis: Long) = delay(millis)
            }
        val closeWorker = CompletableFuture<Thread>()
        val releaseScan = CountDownLatch(1)
        val input =
            object : DiscoveryInput {
                override fun start(
                    onCandidate: (RawCandidate) -> Unit,
                    onMdnsFailed: () -> Unit,
                    onFinished: () -> Unit,
                ): DiscoveryHandle =
                    object : DiscoveryHandle {
                        override fun stop() = Unit

                        override fun awaitStopped(timeoutMs: Long): Boolean {
                            closeWorker.complete(Thread.currentThread())
                            return releaseScan.await(timeoutMs, TimeUnit.MILLISECONDS)
                        }
                    }
            }
        val app = createApp(platformServices(1, input, StandardTestDispatcher(testScheduler), clock))
        try {
            app.start()
            runCurrent()
            app.searchDevices()
            val closing = async { app.close() }
            runCurrent()
            val worker = closeWorker.get(3, TimeUnit.SECONDS)

            time.set(settledAtMillis)
            releaseScan.countDown()
            worker.join(3_000)
            assertTrue(!worker.isAlive)
            // Delay the report poll until the owner has actually settled.
            time.set(5_100)

            assertEquals(expected, closing.await())
            assertEquals(expected, app.close())
        } finally {
            releaseScan.countDown()
            app.close()
        }
    }

    private fun platformServices(
        idcPort: Int,
        discoveryInput: DiscoveryInput = EmptyDiscoveryInput,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
        clock: MonotonicClock = SystemMonotonicClock,
    ): PlatformServices =
        object : PlatformServices {
            override val clock = clock
            override val discoveryInput: DiscoveryInput = discoveryInput
            override val wifiObservations = emptyFlow<WifiObservation>()
            override val dispatcher: CoroutineDispatcher = dispatcher
            override val historyStorage: HistoryStorage = MemoryHistoryStorage()
            override val ports = ConnectionPorts(idc = idcPort)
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
