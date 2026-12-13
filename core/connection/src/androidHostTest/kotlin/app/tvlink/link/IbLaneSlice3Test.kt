package app.tvlink.link

import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IbFrameReader
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcFrameReader
import app.tvlink.protocol.IdcWriteResult
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IbLaneSlice3Test {
    private val immediateControl = SerialControlAccess()

    @Test
    fun bothLanesConnectIndependently() {
        LoopbackTv().use { tv ->
            val selection = tv.newSelection()
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition {
                    selection.state.phase == LanePhase.CONNECTED &&
                        selection.state.ibPhase == LanePhase.CONNECTED
                }
                assertEquals(329, selection.state.ibVersionCode)
                assertEquals("3.29", selection.state.ibVersionText)
                val context = selection.laneContext(selection.state.selectionId)
                assertTrue(context.idcReady)
                assertTrue(context.ibReady)
                assertEquals(329, context.ibVersionCode)
                selection.close()
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun ibOnlyConnectsWhenIdcRefuses() {
        LoopbackTv().use { tv ->
            tv.isIdcRefusing = true
            val selection = tv.newSelection()
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition {
                    selection.state.ibPhase == LanePhase.CONNECTED &&
                        selection.state.phase == LanePhase.UNAVAILABLE
                }
                assertEquals(LaneFailure.FIRST_CONNECT_FAILED, selection.state.failure)
                val context = selection.laneContext(selection.state.selectionId)
                assertFalse(context.idcReady)
                assertTrue(context.ibReady)
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun ibFirstFailureIsNotRetriedAutomaticallyButManualRetryReconnects() {
        LoopbackTv().use { tv ->
            tv.isIbRefusing = true
            val clock = VirtualLinkClock()
            val retryScope = CoroutineScope(SupervisorJob())
            val selection = createDeviceSelection(tv.ports, clock, retryScope)
            try {
                immediateControl.turn {
                    selection.select(
                        DeviceSelection.Target(ip = "127.0.0.1"),
                        immediateControl,
                    ) { }
                }
                awaitCondition { selection.state.ibPhase == LanePhase.UNAVAILABLE }
                assertEquals(LaneFailure.FIRST_CONNECT_FAILED, selection.state.ibFailure)
                assertEquals(1, tv.ibAttempts.get())

                // Advance well past the 5 s retry delay; first-connect failure must stay UNAVAILABLE.
                clock.advance(20_000L)
                Thread.sleep(50)
                assertEquals(1, tv.ibAttempts.get())

                tv.isIbRefusing = false
                val (outcome, connecting) =
                    immediateControl.turn { selection.retryIb(selection.state.selectionId, immediateControl) { } }
                assertEquals(RetryOutcome.STARTED, outcome)
                assertEquals(LanePhase.CONNECTING, connecting?.ibPhase)
                awaitCondition { selection.state.ibPhase == LanePhase.CONNECTED }
                assertEquals(2, tv.ibAttempts.get())
            } finally {
                selection.close()
                retryScope.cancel()
            }
        }
    }

    @Test
    fun staleIbRetryDoesNotDial() {
        LoopbackTv().use { tv ->
            tv.isIbRefusing = true
            val selection = tv.newSelection()
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.ibPhase == LanePhase.UNAVAILABLE }

                val (outcome, _) = selection.retryIb(selection.state.selectionId + 1, immediateControl) { }
                assertEquals(RetryOutcome.STALE, outcome)
                Thread.sleep(200)
                assertEquals(1, tv.ibAttempts.get())
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun ibWriterBudgetAdmitsEightAndRejectsTheNinth() {
        LoopbackTv().use { tv ->
            val selection = tv.newSelection()
            val handles = mutableListOf<IbWriterHandle>()
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.ibPhase == LanePhase.CONNECTED }
                val selectionId = selection.state.selectionId
                val mouseDown = IbCodec.keyDownCommand(103)

                repeat(8) {
                    val admission = selection.writeIb(selectionId, selection.state.ibSessionId, listOf(mouseDown))
                    assertTrue(admission is IbWriteAdmission.Accepted, "writer ${it + 1} should be admitted")
                    handles += admission.handle
                }
                assertTrue(
                    selection.writeIb(
                        selectionId,
                        selection.state.ibSessionId,
                        listOf(mouseDown),
                    ) is IbWriteAdmission.Busy,
                )

                handles.first().release()
                val readmission = selection.writeIb(selectionId, selection.state.ibSessionId, listOf(mouseDown))
                assertTrue(readmission is IbWriteAdmission.Accepted)
                handles += readmission.handle
            } finally {
                handles.forEach { it.release() }
                selection.close()
            }
        }
    }

    @Test
    fun ibSessionIdentityChangesAcrossReconnectUnderTheSameSelection() {
        LoopbackTv().use { tv ->
            val clock = VirtualLinkClock()
            val retryScope = CoroutineScope(SupervisorJob())
            val selection = createDeviceSelection(tv.ports, clock, retryScope)
            try {
                immediateControl.turn {
                    selection.select(
                        DeviceSelection.Target(ip = "127.0.0.1"),
                        immediateControl,
                    ) { }
                }
                awaitCondition {
                    selection.state.phase == LanePhase.CONNECTED &&
                        selection.state.ibPhase == LanePhase.CONNECTED
                }
                val selectionId = selection.state.selectionId
                val firstContext = selection.laneContext(selectionId)
                assertTrue(firstContext.ibSessionId > 0)
                assertEquals(firstContext.ibSessionId, selection.state.ibSessionId)

                val admission =
                    selection.writeIb(
                        selectionId,
                        firstContext.ibSessionId,
                        listOf(IbCodec.keyDownCommand(103)),
                    )
                val accepted = admission as IbWriteAdmission.Accepted
                assertEquals(firstContext.ibSessionId, accepted.handle.sessionId)
                accepted.handle.release()

                tv.dropIbConnections()
                // RETRYING is published before the retry coroutine registers its relative sleep.
                val details = {
                    "state=${selection.state}, now=${clock.nowMillis()}, IB attempts=${tv.ibAttempts.get()}"
                }
                awaitCondition(details) {
                    selection.state.ibPhase == LanePhase.RETRYING && clock.hasWaiterAt(5_000L)
                }
                assertEquals(5_000L, selection.state.ibRetryAtMillis)
                clock.advance(5_000L)
                awaitCondition(details) {
                    selection.state.ibPhase == LanePhase.CONNECTED &&
                        selection.laneContext(selectionId).ibSessionId > firstContext.ibSessionId
                }
                // A batch addressed to the replaced IB session is refused outright, even
                // though the selection id is still current.
                assertEquals(
                    IbWriteAdmission.Unavailable,
                    selection.writeIb(selectionId, firstContext.ibSessionId, listOf(IbCodec.keyDownCommand(103))),
                )
            } finally {
                selection.close()
                retryScope.cancel()
            }
        }
    }

    @Test
    fun establishedIbDropSchedulesRetryWithoutFailureKind() {
        LoopbackTv().use { tv ->
            val selection = tv.newSelection()
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.ibPhase == LanePhase.CONNECTED }

                tv.dropIbConnections()
                awaitCondition { selection.state.ibPhase == LanePhase.RETRYING }
                assertEquals(null, selection.state.ibFailure)
                assertNotNull(selection.state.ibRetryAtMillis)
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun aQueuedIdcRetryCannotDialAfterDisconnect() =
        verifyRevokedRetry(Channel.IDC) { selection ->
            selection.disconnect()
        }

    @Test
    fun aQueuedIbRetryCannotDialAfterSwitchingTargets() =
        verifyRevokedRetry(Channel.IB) { selection ->
            selection.select(DeviceSelection.Target("127.0.0.2"), immediateControl) { }
        }

    @Test
    fun aQueuedIbRetryCannotDialAfterClose() =
        verifyRevokedRetry(Channel.IB) { selection ->
            selection.close()
        }

    private fun verifyRevokedRetry(
        channel: Channel,
        revoke: (DeviceSelection) -> Unit,
    ) {
        LoopbackTv().use { tv ->
            LoopbackTv().use { replacement ->
                val clock = VirtualLinkClock()
                val retryScope = CoroutineScope(SupervisorJob())
                val ports =
                    tv.ports.copy(
                        idcPortFor = { ip -> if (ip == "127.0.0.2") replacement.ports.idc else null },
                        ibPortFor = { ip -> if (ip == "127.0.0.2") replacement.ports.ib else null },
                    )
                val selection = createDeviceSelection(ports, clock, retryScope)
                try {
                    immediateControl.turn {
                        selection.select(
                            DeviceSelection.Target("127.0.0.1"),
                            immediateControl,
                        ) { }
                    }
                    awaitCondition {
                        selection.state.phase == LanePhase.CONNECTED && selection.state.ibPhase == LanePhase.CONNECTED
                    }
                    tv.dropConnection(channel)
                    awaitCondition {
                        val state = selection.state
                        val retryAt = if (channel == Channel.IDC) state.retryAtMillis else state.ibRetryAtMillis
                        retryAt != null
                    }
                    immediateControl.turn { revoke(selection) }
                    clock.advance(20_000L)
                    Thread.sleep(50)

                    val attempts = if (channel == Channel.IDC) tv.idcAttempts else tv.ibAttempts
                    assertEquals(1, attempts.get(), "$channel dialed the retired target")
                } finally {
                    selection.close()
                    retryScope.cancel()
                }
            }
        }
    }

    @Test
    fun idcClickReachesTheTvStampedWithTheSessionKey() =
        runBlocking {
            LoopbackTv().use { tv ->
                val selection = tv.newSelection()
                try {
                    selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                    awaitCondition { selection.state.phase == LanePhase.CONNECTED }
                    val admission = selection.writeIdcKey(selection.state.selectionId, 19)
                    assertTrue(admission is IdcFrameAdmission.Accepted)
                    val handle = admission.handle
                    val outcome = withTimeout(3000) { handle.result.await() }
                    assertTrue(outcome is IdcWriteResult.Written, "expected Written, got $outcome")
                    handle.release()

                    val frame = tv.awaitIdcFrames(1).single()
                    assertEquals(IdcConst.ID_OPCMD_KEY, frame.packetId)
                    assertEquals(CONN_KEY, frame.key)
                    val body = ByteBuffer.wrap(frame.body)
                    assertEquals(19, body.int)
                    assertEquals(IdcConst.KEY_OP_CLICK, body.int)
                } finally {
                    selection.close()
                }
            }
        }

    private fun awaitCondition(
        details: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met within 5s: ${details()}" }
            Thread.sleep(10)
        }
    }

    private companion object {
        const val CONN_KEY = 777
    }

    /** Loopback TV with independent IDC and IB listeners whose refusal can be flipped. */
    private class LoopbackTv : AutoCloseable {
        private val idcServerSocket = ServerSocket(0)
        private val ibServerSocket = ServerSocket(0)
        val idcAttempts = AtomicInteger()
        val ibAttempts = AtomicInteger()

        @Volatile
        var isIdcRefusing = false

        @Volatile
        var isIbRefusing = false

        @Volatile
        private var currentIdcSocket: Socket? = null

        @Volatile
        private var currentIbSocket: Socket? = null

        private val idcFrames = ConcurrentLinkedQueue<IdcCodec.Frame>()
        private val ibFrames = ConcurrentLinkedQueue<IbCodec.Frame>()

        private val threads =
            listOf(
                serveLoop(idcServerSocket, "slice3-idc-tv") { socket ->
                    idcAttempts.incrementAndGet()
                    currentIdcSocket = socket
                    handleIdc(socket)
                },
                serveLoop(ibServerSocket, "slice3-ib-tv") { socket ->
                    ibAttempts.incrementAndGet()
                    currentIbSocket = socket
                    handleIb(socket)
                },
            )

        val ports = ConnectionPorts(idc = idcServerSocket.localPort, ib = ibServerSocket.localPort)

        fun newSelection(): DeviceSelection = createDeviceSelection(ports)

        fun dropIbConnections() = dropConnection(Channel.IB)

        fun dropConnection(channel: Channel) {
            val socket = if (channel == Channel.IDC) currentIdcSocket else currentIbSocket
            runCatching { socket?.close() }
        }

        fun awaitIdcFrames(count: Int): List<IdcCodec.Frame> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val snapshot = idcFrames.toList()
                if (snapshot.size >= count) return snapshot
                Thread.sleep(10)
            }
            error("TV received ${idcFrames.size} IDC frames, expected at least $count")
        }

        private fun serveLoop(
            serverSocket: ServerSocket,
            name: String,
            handler: (Socket) -> Unit,
        ): Thread =
            Thread({
                while (true) {
                    val socket =
                        try {
                            serverSocket.accept()
                        } catch (_: Exception) {
                            return@Thread
                        }
                    Thread({
                        try {
                            handler(socket)
                        } catch (_: Exception) {
                            // Client disconnect mid-test is an expected way for a session to end.
                        } finally {
                            runCatching { socket.close() }
                        }
                    }, "$name-session").apply {
                        isDaemon = true
                        start()
                    }
                }
            }, name).apply {
                isDaemon = true
                start()
            }

        private fun handleIdc(socket: Socket) {
            socket.use { client ->
                if (isIdcRefusing) return
                val reader = IdcFrameReader(client.getInputStream())
                reader.readFrame() ?: return
                client.getOutputStream().write(loginFrame())
                client.getOutputStream().flush()
                while (true) {
                    val frame = reader.readFrame() ?: break
                    idcFrames.add(frame)
                }
            }
        }

        private fun handleIb(socket: Socket) {
            socket.use { client ->
                if (isIbRefusing) return
                val reader = IbFrameReader(client.getInputStream())
                var isHelloAnswered = false
                while (true) {
                    val frame = reader.readFrame() ?: break
                    ibFrames.add(frame)
                    if (!isHelloAnswered && frame.type == IbConst.REQ_HELLO) {
                        isHelloAnswered = true
                        val body = """{"sid":-310,"ver":"3.29"}""".toByteArray(Charsets.UTF_8)
                        client.getOutputStream().write(helloResponseFrame(body))
                        client.getOutputStream().flush()
                    }
                }
            }
        }

        private fun loginFrame(): ByteArray {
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
            return IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, CONN_KEY, body.array())
        }

        private fun helloResponseFrame(body: ByteArray): ByteArray {
            val frame = ByteBuffer.allocate(IbCodec.HEADER_SIZE + body.size)
            frame.putInt(IbConst.MAGIC)
            frame.putInt(body.size)
            frame.putInt(IbConst.RSP_MASK or IbConst.REQ_HELLO)
            frame.putInt(0)
            frame.putInt(0)
            frame.put(body)
            return frame.array()
        }

        override fun close() {
            runCatching { idcServerSocket.close() }
            runCatching { ibServerSocket.close() }
            runCatching { currentIdcSocket?.close() }
            runCatching { currentIbSocket?.close() }
            threads.forEach { it.interrupt() }
        }
    }
}
