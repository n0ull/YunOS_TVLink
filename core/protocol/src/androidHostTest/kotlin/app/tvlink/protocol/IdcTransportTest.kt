package app.tvlink.protocol

import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IdcTransportTest {
    @Test
    fun writesAfterLoginCarryTheSessionConnKeyInFifoOrder() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                try {
                    val info = transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    assertNotNull(info)
                    assertEquals(CONN_KEY, info.connKey)

                    val results =
                        listOf(11, 12, 13).map { packetId ->
                            transport.enqueue(packetId, "body-$packetId".toByteArray(Charsets.UTF_8))
                        }
                    results.forEach { result ->
                        assertTrue(withTimeout(3000) { result.await() } is IdcTransport.WriteResult.Written)
                    }

                    val received = tv.awaitFrames(3)
                    assertEquals(listOf(11, 12, 13), received.map { it.packetId })
                    assertTrue(received.all { it.key == CONN_KEY })
                    assertEquals("body-12", String(received[1].body, Charsets.UTF_8))
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun acceptedSessionExposesActualSocketEndpointsUntilClosed() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                try {
                    assertNull(transport.sessionEndpoints())
                    assertNotNull(transport.connectAndLogin(3000, IdcLoginType.NORMAL))
                    val endpoints = assertNotNull(transport.sessionEndpoints())
                    assertEquals("127.0.0.1", endpoints.localHost)
                    assertEquals("127.0.0.1", endpoints.remoteHost)
                    assertFalse(endpoints.isIpv6)
                    // No zone on an IPv4 loopback socket: dial/bind forms fall back to
                    // the canonical hosts.
                    assertEquals(endpoints.localHost, endpoints.localBindHost)
                    assertEquals(endpoints.remoteHost, endpoints.remoteDialHost)
                } finally {
                    transport.close()
                }
                assertNull(transport.sessionEndpoints())
            }
        }

    @Test
    fun loginVersionZeroReportsNoRcsVersionAndAPositiveVersionIsPreserved() =
        runBlocking {
            ScriptedTv(loginVersion = 0).use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                try {
                    val info = transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    assertNotNull(info)
                    assertNull(info.rcsVersion)
                } finally {
                    transport.close()
                }
            }
            // A positive login version is preserved verbatim; the screenshot version gate
            // itself is application policy and lives in :application, not in Protocol.
            ScriptedTv(loginVersion = 2_100_200_800).use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                try {
                    val info = transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    assertNotNull(info)
                    assertEquals(2_100_200_800, info.rcsVersion)
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun aWriteRevokedWhileQueuedNeverReachesTheWire() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                try {
                    transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    val result =
                        transport.enqueue(42, byteArrayOf(1), permission = { false })
                    val outcome = withTimeout(3000) { result.await() }
                    assertEquals(IdcTransport.WriteResult.NotWritten("Revoked"), outcome)
                    delay(150)
                    assertTrue(tv.receivedFrames().none { it.packetId == 42 })
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun moduleWriteRevokedBeforeExecutionLeavesSynForTheNextQueuedTask() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                val writerEntered = CountDownLatch(1)
                val releaseWriter = CountDownLatch(1)
                try {
                    transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    // The blocker occupies the single writer thread inside its permission
                    // check, so both module tasks queue behind it deterministically.
                    val blocker =
                        transport.enqueue(1, byteArrayOf(1)) {
                            writerEntered.countDown()
                            releaseWriter.await(5, TimeUnit.SECONDS)
                        }
                    assertTrue(writerEntered.await(3, TimeUnit.SECONDS))
                    val synState = IdcTransport.ModuleSynState()
                    val revokedA = AtomicBoolean(false)
                    val taskA =
                        transport.enqueueModuleData(7, "a".toByteArray(), { !revokedA.get() }, synState)
                    val taskB =
                        transport.enqueueModuleData(7, "b".toByteArray(), { true }, synState)

                    // A is revoked before the writer ever reaches it: zero frames for A, and
                    // the SYN it would have owned is settled by B when B's turn comes.
                    revokedA.set(true)
                    releaseWriter.countDown()

                    assertEquals(IdcTransport.WriteResult.NotWritten("Revoked"), withTimeout(3000) { taskA.await() })
                    assertTrue(withTimeout(3000) { blocker.await() } is IdcTransport.WriteResult.Written)
                    assertTrue(withTimeout(5000) { taskB.await() } is IdcTransport.WriteResult.Written)
                    assertTrue(synState.isWritten)

                    val received = tv.awaitFrames(3)
                    assertEquals(
                        listOf(1, IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA),
                        received.map { it.packetId },
                    )
                    assertEquals("b", String(IdcCodec.decodeVConnDataBody(received[2].body).payload, Charsets.UTF_8))
                } finally {
                    releaseWriter.countDown()
                    transport.close()
                }
            }
        }

    @Test
    fun moduleSynAlreadySendingIsNeverRepeatedByTheNextTask() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                try {
                    transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    val synState = IdcTransport.ModuleSynState()
                    val revokedA = AtomicBoolean(false)
                    val synCommitted = CountDownLatch(1)
                    val releaseSyn = CountDownLatch(1)
                    val isFirstPermissionCall = AtomicBoolean(true)
                    // The first permission call stands in for the committed native SYN write:
                    // it blocks there, the caller revokes and releases A, and only then does
                    // the write proceed — too late to take the SYN back, in time for DATA.
                    val permissionA: () -> Boolean = {
                        if (isFirstPermissionCall.compareAndSet(true, false)) {
                            synCommitted.countDown()
                            releaseSyn.await(5, TimeUnit.SECONDS)
                        } else {
                            !revokedA.get()
                        }
                    }
                    val taskA = transport.enqueueModuleData(7, "a".toByteArray(), permissionA, synState)
                    assertTrue(synCommitted.await(3, TimeUnit.SECONDS))
                    revokedA.set(true)
                    releaseSyn.countDown()

                    // The SYN landed and stays consumed; A's payload certainly never did.
                    assertEquals(IdcTransport.WriteResult.NotWritten("Revoked"), withTimeout(3000) { taskA.await() })
                    assertTrue(synState.isWritten)

                    val taskB = transport.enqueueModuleData(7, "b".toByteArray(), { true }, synState)
                    assertTrue(withTimeout(3000) { taskB.await() } is IdcTransport.WriteResult.Written)

                    val received = tv.awaitFrames(2)
                    assertEquals(
                        listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA),
                        received.map { it.packetId },
                    )
                    assertEquals(1, received.count { it.packetId == IdcConst.ID_VCONN_SYN })
                    assertEquals("b", String(IdcCodec.decodeVConnDataBody(received[1].body).payload, Charsets.UTF_8))
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun genericEnqueueRefusesVConnPacketIds() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                try {
                    transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    for (packetId in listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA, IdcConst.ID_VCONN_FIN)) {
                        assertEquals(
                            IdcTransport.WriteResult.NotWritten("VConnModuleOnly"),
                            withTimeout(3000) { transport.enqueue(packetId, byteArrayOf(1)).await() },
                        )
                    }
                    delay(150)
                    assertTrue(
                        tv.receivedFrames().none {
                            it.packetId in
                                listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA, IdcConst.ID_VCONN_FIN)
                        },
                    )
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun ordinaryQueueFullRejectsWhileManagementQuotaStillAdmits() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                val writerEntered = CountDownLatch(1)
                val releaseWriter = CountDownLatch(1)
                try {
                    transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                    // The first write occupies the single writer thread inside its permission
                    // check, so the following ordinary writes pile up in the queue.
                    val first =
                        transport.enqueue(1, byteArrayOf(1)) {
                            writerEntered.countDown()
                            releaseWriter.await(5, TimeUnit.SECONDS)
                        }
                    assertTrue(writerEntered.await(3, TimeUnit.SECONDS))
                    val queued = (2..64).map { packetId -> transport.enqueue(packetId, byteArrayOf(packetId.toByte())) }
                    val overflow = transport.enqueue(65, byteArrayOf(65))
                    assertEquals(
                        IdcTransport.WriteResult.NotWritten("QueueFull"),
                        withTimeout(3000) { overflow.await() },
                    )
                    val management = transport.enqueue(66, byteArrayOf(66), management = true)
                    assertFalse(management.isCompleted)

                    releaseWriter.countDown()
                    assertTrue(withTimeout(5000) { first.await() } is IdcTransport.WriteResult.Written)
                    queued.forEach { result ->
                        assertTrue(withTimeout(5000) { result.await() } is IdcTransport.WriteResult.Written)
                    }
                    assertTrue(withTimeout(5000) { management.await() } is IdcTransport.WriteResult.Written)
                } finally {
                    releaseWriter.countDown()
                    transport.close()
                }
            }
        }

    @Test
    fun queuedWritesAreDiscardedAsNotWrittenOnClose() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IdcTransport("127.0.0.1", tv.port)
                val writerEntered = CountDownLatch(1)
                val releaseWriter = CountDownLatch(1)
                transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                val blocked =
                    transport.enqueue(1, byteArrayOf(1)) {
                        writerEntered.countDown()
                        releaseWriter.await(5, TimeUnit.SECONDS)
                    }
                assertTrue(writerEntered.await(3, TimeUnit.SECONDS))
                val queued = transport.enqueue(2, byteArrayOf(2))

                transport.close()
                releaseWriter.countDown()

                assertEquals(
                    IdcTransport.WriteResult.NotWritten("Closed"),
                    withTimeout(3000) { queued.await() },
                )
                assertTrue(transport.awaitStopped(3000))
                val blockedOutcome = withTimeout(3000) { blocked.await() }
                assertFalse(blockedOutcome is IdcTransport.WriteResult.Written)
                assertTrue(tv.receivedFrames().none { frame -> frame.packetId == 1 })
            }
        }

    @Test
    fun streamDesyncDropsTheSession() {
        val stopped = CountDownLatch(1)
        ScriptedTv(desyncAfterLogin = true).use { tv ->
            val transport =
                IdcTransport(
                    "127.0.0.1",
                    tv.port,
                    onStopped = { stopped.countDown() },
                )
            try {
                val info = transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                assertNotNull(info)
                assertTrue(stopped.await(3, TimeUnit.SECONDS))
                assertFalse(transport.isOpen)
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun aGarbledLoginFrameIsSkippedAndTheHandshakeContinues() {
        ScriptedTv(garbledLoginFrameFirst = true).use { tv ->
            val transport = IdcTransport("127.0.0.1", tv.port)
            try {
                val info = transport.connectAndLogin(3000, IdcLoginType.NORMAL)
                assertNotNull(info)
                assertEquals(CONN_KEY, info.connKey)
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun detectLogsInAndClosesImmediately() {
        ScriptedTv().use { tv ->
            val transport = IdcTransport("127.0.0.1", tv.port)
            val info = transport.detect(3000)
            assertNotNull(info)
            assertEquals("客厅电视", info.name)
            assertTrue(tv.awaitClientClosed())
            assertFalse(transport.isOpen)
        }
    }

    @Test
    fun enqueueBeforeLoginReportsNotEstablished() =
        runBlocking {
            val transport = IdcTransport("127.0.0.1", 1)
            val outcome = transport.enqueue(1, byteArrayOf(1)).await()
            assertEquals(IdcTransport.WriteResult.NotWritten("ClosedOrNotEstablished"), outcome)
        }

    @Test
    fun periodicHeartbeatsUseTheSessionKeyAndKeepAHealthyPeerConnected() {
        val businessFrames = ConcurrentLinkedQueue<IdcCodec.Frame>()
        ScriptedTv(echoHeartbeats = true).use { tv ->
            shortHeartbeatTransport(tv, onFrame = { businessFrames.add(it) }).use { transport ->
                assertNotNull(transport.connectAndLogin(3000, IdcLoginType.NORMAL))

                val frames = tv.awaitFrames(5).take(5)
                assertEquals(List(5) { IdcConst.ID_HEARTBEAT }, frames.map { it.packetId })
                assertEquals((1..5).toList(), frames.map { ByteBuffer.wrap(it.body).int })
                assertTrue(frames.all { it.key == CONN_KEY })
                assertTrue(transport.isOpen)
                assertTrue(businessFrames.isEmpty())
            }
        }
    }

    @Test
    fun twoMissedPeriodicHeartbeatsStopASilentPeer() {
        val stopped = CountDownLatch(1)
        ScriptedTv().use { tv ->
            shortHeartbeatTransport(tv, onStopped = stopped::countDown).use { transport ->
                assertNotNull(transport.connectAndLogin(3000, IdcLoginType.NORMAL))

                assertEquals(1, tv.awaitHeartbeat())
                assertEquals(2, tv.awaitHeartbeat())
                assertTrue(stopped.await(3, TimeUnit.SECONDS))
                assertFalse(transport.isOpen)
                assertTrue(transport.awaitStopped(3_000))
                assertEquals(2, tv.receivedFrames().size)
            }
        }
    }

    @Test
    fun outOfOrderEchoDoesNotRegressTheHeartbeat() {
        val heartbeat = IdcHeartbeat({ 0 }) { _, _ -> CompletableDeferred(IdcTransport.WriteResult.Written(0)) }
        assertTrue(heartbeat.beat())
        assertTrue(heartbeat.beat())
        heartbeat.acknowledge(2)
        heartbeat.acknowledge(1)

        assertTrue(heartbeat.beat())
        assertTrue(heartbeat.beat())
        assertFalse(heartbeat.beat())
    }

    @Test
    fun pingDistinguishesAHealthyPeerFromASilentOne() =
        runBlocking {
            ScriptedTv(echoHeartbeats = true).use { tv ->
                IdcTransport("127.0.0.1", tv.port).use { transport ->
                    assertNotNull(transport.connectAndLogin(3000, IdcLoginType.NORMAL))
                    assertTrue(transport.ping(1_500))

                    tv.echoHeartbeats = false
                    assertFalse(withTimeout(2_000) { transport.ping(150) })
                    assertTrue(transport.isOpen)
                }
            }
        }

    @Test
    fun anOldEchoCannotFinishANewPingAndOnlyOneProbeIsAdmitted() =
        runBlocking {
            ScriptedTv().use { tv ->
                IdcTransport("127.0.0.1", tv.port).use { transport ->
                    assertNotNull(transport.connectAndLogin(3000, IdcLoginType.NORMAL))
                    val first = async(start = CoroutineStart.UNDISPATCHED) { transport.ping(250) }
                    val old = tv.awaitHeartbeat()
                    assertFalse(first.await())

                    val next = async(start = CoroutineStart.UNDISPATCHED) { transport.ping(500) }
                    assertTrue(tv.awaitHeartbeat() > old)
                    assertFalse(transport.ping())
                    tv.acknowledge(old)
                    assertFalse(next.await())
                }
            }
        }

    @Test
    fun pingUsesReservedCapacityAndStartsItsAckBudgetAtWriteCompletion() =
        runBlocking {
            ScriptedTv().use { tv ->
                val time = AtomicLong()
                val writerEntered = CountDownLatch(1)
                val releaseWriter = CountDownLatch(1)
                IdcTransport("127.0.0.1", tv.port, monotonicMillis = time::get).use { transport ->
                    assertNotNull(transport.connectAndLogin(3000, IdcLoginType.NORMAL))
                    try {
                        transport.enqueue(1, byteArrayOf(1)) {
                            writerEntered.countDown()
                            releaseWriter.await(3, TimeUnit.SECONDS)
                        }
                        assertTrue(writerEntered.await(3, TimeUnit.SECONDS))
                        for (packetId in 2..64) transport.enqueue(packetId, byteArrayOf())
                        val overflow = transport.enqueue(65, byteArrayOf()).await()
                        assertEquals(IdcTransport.WriteResult.NotWritten("QueueFull"), overflow)

                        val probe = async(start = CoroutineStart.UNDISPATCHED) { transport.ping(1_000) }
                        time.set(600)
                        releaseWriter.countDown()
                        val sequence = tv.awaitHeartbeat()
                        // The following FIFO write orders the probe's write receipt before the simulated echo.
                        val marker = transport.enqueue(66, byteArrayOf())
                        assertIs<IdcTransport.WriteResult.Written>(withTimeout(3_000) { marker.await() })
                        time.set(1_200)
                        tv.acknowledge(sequence)

                        assertTrue(withTimeout(3_000) { probe.await() })
                        assertEquals(IdcConst.ID_HEARTBEAT, tv.awaitFrames(66)[64].packetId)
                    } finally {
                        releaseWriter.countDown()
                    }
                }
            }
        }

    @Test
    fun acknowledgmentAfterTheWriteDeadlineDoesNotSucceed() =
        runBlocking {
            ScriptedTv().use { tv ->
                val time = AtomicLong()
                IdcTransport("127.0.0.1", tv.port, monotonicMillis = time::get).use { transport ->
                    assertNotNull(transport.connectAndLogin(3000, IdcLoginType.NORMAL))
                    val probe = async(start = CoroutineStart.UNDISPATCHED) { transport.ping(1_000) }
                    val sequence = tv.awaitHeartbeat()
                    val marker = transport.enqueue(1, byteArrayOf())
                    assertIs<IdcTransport.WriteResult.Written>(withTimeout(3_000) { marker.await() })

                    time.set(1_001)
                    tv.acknowledge(sequence)

                    assertFalse(withTimeout(3_000) { probe.await() })
                }
            }
        }

    @Test
    fun closeAbortsTheHandshakeAndPreventsReopening() =
        runBlocking {
            ServerSocket(0).use { server ->
                server.soTimeout = 3_000
                IdcTransport("127.0.0.1", server.localPort).use { transport ->
                    val login = CompletableDeferred<IdcDeviceInfo?>()
                    val connecting =
                        Thread({ login.complete(transport.connectAndLogin(3_000, IdcLoginType.NORMAL)) }).apply {
                            isDaemon = true
                            start()
                        }
                    server.accept().use { client ->
                        client.soTimeout = 3_000
                        val request = IdcCodec.FrameReader(client.getInputStream()).readFrame()
                        assertEquals(IdcConst.ID_LOGIN_REQ, request?.packetId)
                        transport.close()
                    }
                    assertNull(withTimeout(3_000) { login.await() })
                    connecting.join(3_000)
                    assertFalse(connecting.isAlive)
                    assertTrue(transport.awaitStopped(0))
                    assertNull(transport.connectAndLogin(3_000, IdcLoginType.NORMAL))
                }
            }
        }

    private fun shortHeartbeatTransport(
        tv: ScriptedTv,
        onFrame: (IdcCodec.Frame) -> Unit = {},
        onStopped: () -> Unit = {},
    ): IdcTransport =
        IdcTransport(
            "127.0.0.1",
            tv.port,
            onFrame = onFrame,
            onStopped = onStopped,
            monotonicMillis = { System.nanoTime() / 1_000_000 },
            heartbeatIntervalMillis = 200,
        )

    private companion object {
        const val CONN_KEY = 777
    }

    /** Loopback TV serving scripted login behaviour, then recording every frame it receives. */
    private class ScriptedTv(
        private val desyncAfterLogin: Boolean = false,
        private val garbledLoginFrameFirst: Boolean = false,
        @Volatile var echoHeartbeats: Boolean = false,
        private val loginVersion: Int = 1,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val frames = ConcurrentLinkedQueue<IdcCodec.Frame>()
        private val heartbeats = LinkedBlockingQueue<Int>()
        private val clientClosed = AtomicBoolean(false)
        private val stopped = AtomicBoolean(false)

        @Volatile
        private var connection: Socket? = null

        private val thread =
            Thread({ serve() }, "transport-test-tv").apply {
                isDaemon = true
                start()
            }

        fun receivedFrames(): List<IdcCodec.Frame> = frames.toList()

        fun awaitHeartbeat(): Int = assertNotNull(heartbeats.poll(3, TimeUnit.SECONDS))

        fun acknowledge(sequence: Int) {
            val output = checkNotNull(connection).getOutputStream()
            val body = ByteBuffer.allocate(Int.SIZE_BYTES).putInt(sequence).array()
            output.write(IdcCodec.encodeFrame(IdcConst.ID_HEARTBEAT, CONN_KEY, body))
            output.flush()
        }

        fun awaitFrames(count: Int): List<IdcCodec.Frame> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val snapshot = receivedFrames()
                if (snapshot.size >= count) return snapshot
                Thread.sleep(10)
            }
            error("TV received ${receivedFrames().size} frames, expected at least $count")
        }

        fun awaitClientClosed(): Boolean {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                if (clientClosed.get()) return true
                Thread.sleep(10)
            }
            return clientClosed.get()
        }

        private fun serve() {
            try {
                val socket = serverSocket.accept()
                connection = socket
                socket.use { client ->
                    val reader = IdcCodec.FrameReader(client.getInputStream())
                    reader.readFrame() ?: return
                    if (garbledLoginFrameFirst) {
                        val garbled = ByteBuffer.allocate(12 + 4 + 2)
                        garbled.putInt(1)
                        garbled.putInt(CONN_KEY)
                        garbled.putInt(0)
                        garbled.putInt(50) // claims 50 bytes, only 2 follow
                        garbled.putShort(7)
                        val frame = IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, CONN_KEY, garbled.array())
                        client.getOutputStream().write(frame)
                        client.getOutputStream().flush()
                    }
                    val loginResponse = encodeLoginFrame()
                    client.getOutputStream().write(loginResponse)
                    client.getOutputStream().flush()
                    if (desyncAfterLogin) {
                        client.getOutputStream().write(ByteArray(16))
                        client.getOutputStream().flush()
                    }
                    while (true) {
                        val frame = reader.readFrame() ?: break
                        recordFrame(frame)
                    }
                    clientClosed.set(true)
                }
            } catch (_: Exception) {
                // Client disconnect mid-test is an expected way for this loop to end.
            }
        }

        private fun recordFrame(frame: IdcCodec.Frame) {
            frames.add(frame)
            if (frame.packetId != IdcConst.ID_HEARTBEAT) return
            val sequence = ByteBuffer.wrap(frame.body).int
            if (echoHeartbeats) acknowledge(sequence)
            heartbeats.add(sequence)
        }

        private fun encodeLoginFrame(): ByteArray {
            val json =
                """{"dev_name":"客厅电视","dev_model":"M638_ALI","dev_uuid":"uuid-1",""" +
                    """"dev_os":"","dev_os_ver":"","dev_ddhparamkeys":[]}"""
            val jsonBytes = json.toByteArray(Charsets.UTF_8)
            val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size)
            body.putInt(loginVersion)
            body.putInt(CONN_KEY)
            body.putInt(0)
            body.putInt(jsonBytes.size)
            body.put(jsonBytes)
            return IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, CONN_KEY, body.array())
        }

        override fun close() {
            if (stopped.compareAndSet(false, true)) {
                runCatching { serverSocket.close() }
                runCatching { connection?.close() }
                thread.interrupt()
            }
        }
    }
}
