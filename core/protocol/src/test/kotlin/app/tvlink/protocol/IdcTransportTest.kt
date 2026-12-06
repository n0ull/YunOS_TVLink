package app.tvlink.protocol

import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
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
                    Thread.sleep(150)
                    assertTrue(tv.receivedFrames().none { it.packetId == 42 })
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

    private companion object {
        const val CONN_KEY = 777
    }

    /** Loopback TV serving scripted login behaviour, then recording every frame it receives. */
    private class ScriptedTv(
        private val desyncAfterLogin: Boolean = false,
        private val garbledLoginFrameFirst: Boolean = false,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val frames = ConcurrentLinkedQueue<IdcCodec.Frame>()
        private val clientClosed = AtomicBoolean(false)
        private val acceptCount = AtomicInteger()
        private val stopped = AtomicBoolean(false)

        private val thread =
            Thread({ serve() }, "transport-test-tv").apply {
                isDaemon = true
                start()
            }

        fun receivedFrames(): List<IdcCodec.Frame> = frames.toList()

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
                acceptCount.incrementAndGet()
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
                        frames.add(frame)
                    }
                    clientClosed.set(true)
                }
            } catch (_: Exception) {
                // Client disconnect mid-test is an expected way for this loop to end.
            }
        }

        private fun encodeLoginFrame(): ByteArray {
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

        override fun close() {
            if (stopped.compareAndSet(false, true)) {
                runCatching { serverSocket.close() }
                thread.interrupt()
            }
        }
    }
}
