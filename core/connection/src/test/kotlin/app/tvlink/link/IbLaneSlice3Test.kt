package app.tvlink.link

import app.tvlink.protocol.IbCodec
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IbLaneSlice3Test {
    private val immediateControl =
        object : ControlAccess {
            override fun <T> turn(block: () -> T): T = block()
        }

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
                // Closing settles both lanes, IB included.
                assertEquals(CloseReport(closed = true), selection.close())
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
            val selection = tv.newSelection()
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.ibPhase == LanePhase.UNAVAILABLE }
                assertEquals(LaneFailure.FIRST_CONNECT_FAILED, selection.state.ibFailure)
                assertEquals(1, tv.ibAttempts.get())

                Thread.sleep(400)
                assertEquals(1, tv.ibAttempts.get())

                tv.isIbRefusing = false
                val (outcome, connecting) =
                    selection.retryIb(selection.state.selectionId, immediateControl) { }
                assertEquals(RetryOutcome.STARTED, outcome)
                assertEquals(LanePhase.CONNECTING, connecting?.ibPhase)
                awaitCondition { selection.state.ibPhase == LanePhase.CONNECTED }
                assertEquals(2, tv.ibAttempts.get())
            } finally {
                selection.close()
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
            val clock = RetryClock()
            val selection = DeviceSelection(tv.ports, clock, CoroutineScope(SupervisorJob()))
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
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
                awaitCondition {
                    selection.state.ibPhase == LanePhase.RETRYING && selection.state.ibRetryAtMillis == 5_000L
                }
                clock.runRetry()
                awaitCondition {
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
    fun aQueuedIbRetryCannotDialAfterCloseBegins() =
        verifyRevokedRetry(Channel.IB) { selection ->
            selection.beginClose()
        }

    private fun verifyRevokedRetry(
        channel: Channel,
        revoke: (DeviceSelection) -> Unit,
    ) {
        LoopbackTv().use { tv ->
            LoopbackTv().use { replacement ->
                val clock = RetryClock()
                val releaseHandshake = CountDownLatch(1)
                val releaseRetirement = CountDownLatch(1)
                val retirementEntered = CountDownLatch(1)
                val retryWorker = CompletableFuture<Thread>()
                val shouldPauseRetirement = AtomicBoolean()
                val handshakes = AtomicInteger()
                val ports =
                    tv.ports.copy(
                        sessionEndpoint = { address, port ->
                            val replacementPort =
                                if (port == tv.ports.ib) replacement.ports.ib else replacement.ports.idc
                            address to if (address == "127.0.0.2") replacementPort else port
                        },
                    )
                val selection =
                    DeviceSelection(ports, clock, CoroutineScope(SupervisorJob())) { name, task ->
                        val isRetry = name == "link-${channel.name.lowercase()}" && handshakes.incrementAndGet() == 2
                        val isRetirementPaused = name == "link-retire" && shouldPauseRetirement.get()
                        Thread({
                            if (isRetry) {
                                retryWorker.complete(Thread.currentThread())
                                check(releaseHandshake.await(5, TimeUnit.SECONDS))
                            }
                            if (isRetirementPaused) {
                                retirementEntered.countDown()
                                check(releaseRetirement.await(5, TimeUnit.SECONDS))
                            }
                            task.run()
                        }, name).apply { isDaemon = true }
                    }
                try {
                    selection.select(DeviceSelection.Target("127.0.0.1"), immediateControl) { }
                    awaitCondition {
                        selection.state.phase == LanePhase.CONNECTED && selection.state.ibPhase == LanePhase.CONNECTED
                    }
                    tv.dropConnection(channel)
                    awaitCondition {
                        val state = selection.state
                        val retryAt = if (channel == Channel.IDC) state.retryAtMillis else state.ibRetryAtMillis
                        retryAt == 5_000L
                    }
                    clock.runRetry()
                    val worker = retryWorker.get(3, TimeUnit.SECONDS)
                    shouldPauseRetirement.set(true)

                    revoke(selection)
                    assertTrue(retirementEntered.await(3, TimeUnit.SECONDS))
                    releaseHandshake.countDown()
                    worker.join(3_000)

                    assertFalse(worker.isAlive)
                    val attempts = if (channel == Channel.IDC) tv.idcAttempts else tv.ibAttempts
                    assertEquals(1, attempts.get(), "$channel dialed the retired target")
                } finally {
                    releaseHandshake.countDown()
                    releaseRetirement.countDown()
                    selection.close()
                }
            }
        }
    }

    private class RetryClock : MonotonicClock {
        private val now = AtomicLong()
        private val due = CompletableDeferred<Unit>()

        override fun nowMillis(): Long = now.get()

        override suspend fun sleep(millis: Long) {
            due.await()
        }

        fun runRetry() {
            now.set(5_000)
            due.complete(Unit)
        }
    }

    @Test
    fun aSlotSettlingAfterTheCloseDeadlineKeepsTheFailureReport() {
        LoopbackTv().use { tv ->
            val clock = BlockingWriteClock()
            val writersStopped = CountDownLatch(2)
            val selection =
                DeviceSelection(tv.ports, clock, CoroutineScope(SupervisorJob())) { name, task ->
                    Thread({
                        task.run()
                        if (name == "link-retire") writersStopped.countDown()
                    }, name).apply { isDaemon = true }
                }
            val write = WriteGate()
            try {
                connectWithBlockedWrite(selection, "127.0.0.1", clock, write)
                selection.beginClose()
                // Let the last slot settle after the deadline, before any waiter reads the report.
                Thread.sleep(5_100)
                write.release.complete(Unit)
                assertTrue(writersStopped.await(3, TimeUnit.SECONDS))

                val report = selection.close()

                assertEquals(CloseReport(false, "DeviceLink", 1), report)
                assertSame(report, selection.close())
            } finally {
                write.release.complete(Unit)
                selection.close()
            }
        }
    }

    @Test
    fun retiringSlotsWaitForRealWritesAndAdmitOnlyTheLatestSelection() {
        LoopbackTv().use { tv ->
            val clock = BlockingWriteClock()
            val ibDialed = ConcurrentLinkedQueue<String>()
            val ports =
                tv.ports.copy(
                    sessionEndpoint = { address, port ->
                        if (port == tv.ports.ib) ibDialed.add(address)
                        address to port
                    },
                )
            val selection = DeviceSelection(ports, clock)
            val firstWrite = WriteGate()
            val secondWrite = WriteGate()
            try {
                connectWithBlockedWrite(selection, "127.0.0.1", clock, firstWrite)
                connectWithBlockedWrite(selection, "127.0.0.2", clock, secondWrite)
                selection.select(DeviceSelection.Target("127.0.0.3"), immediateControl) { }
                val latest = selection.select(DeviceSelection.Target("127.0.0.4"), immediateControl) { }

                assertEquals(LanePhase.CONNECTING, selection.state.ibPhase)
                assertEquals(listOf("127.0.0.1", "127.0.0.2"), ibDialed.toList())

                firstWrite.release.complete(Unit)
                awaitCondition { selection.state.ibPhase == LanePhase.CONNECTED }
                assertEquals(latest.selectionId, selection.state.selectionId)
                assertEquals(listOf("127.0.0.1", "127.0.0.2", "127.0.0.4"), ibDialed.toList())

                selection.beginClose()
                val report = CompletableFuture<CloseReport>()
                Thread({ report.complete(selection.close()) }, "link-test-close").apply {
                    isDaemon = true
                    start()
                }
                assertFailsWith<TimeoutException> { report.get(200, TimeUnit.MILLISECONDS) }
                secondWrite.release.complete(Unit)
                assertEquals(CloseReport(closed = true), report.get(3, TimeUnit.SECONDS))
            } finally {
                firstWrite.release.complete(Unit)
                secondWrite.release.complete(Unit)
                selection.close()
            }
        }
    }

    private fun connectWithBlockedWrite(
        selection: DeviceSelection,
        address: String,
        clock: BlockingWriteClock,
        gate: WriteGate,
    ) {
        val chosen = selection.select(DeviceSelection.Target(address), immediateControl) { }
        awaitCondition {
            selection.state.phase == LanePhase.CONNECTED && selection.state.ibPhase == LanePhase.CONNECTED
        }
        clock.gate.set(gate)
        val mouse = IbCodec.keyDownCommand(103)
        assertIs<IbWriteAdmission.Accepted>(selection.writeIb(chosen.selectionId, chosen.ibSessionId, listOf(mouse)))
        assertTrue(gate.entered.await(3, TimeUnit.SECONDS))
    }

    private class WriteGate {
        val entered = CountDownLatch(1)
        val release = CompletableFuture<Unit>()
    }

    private class BlockingWriteClock : MonotonicClock by SystemMonotonicClock {
        val gate = AtomicReference<WriteGate?>()

        override fun nowMillis(): Long {
            gate.getAndSet(null)?.let {
                it.entered.countDown()
                it.release.join()
            }
            return SystemMonotonicClock.nowMillis()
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
                    assertTrue(admission is IdcWriteAdmission.Accepted)
                    val handle = admission.handle
                    val outcome = withTimeout(3000) { handle.result.await() }
                    assertTrue(outcome is IdcTransport.WriteResult.Written, "expected Written, got $outcome")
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

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met within 5s" }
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

        fun newSelection(): DeviceSelection = DeviceSelection(ports)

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
                val reader = IdcCodec.FrameReader(client.getInputStream())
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
                val reader = IbCodec.FrameReader(client.getInputStream())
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
