package app.tvlink.proto.idc

import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

@Suppress("InjectDispatcher") // Loopback readers block; probes must not depend on the runBlocking thread.
class IdcProbeTest {
    @Test
    fun closingAtTheEstablishedCallbackCannotInstallNewTransportResources() {
        ProbePeer().use { peer ->
            val connection = IdcConnection("127.0.0.1", peer.server.localPort)
            connection.onStateChanged = { if (it == IdcConnection.State.ESTABLISHED) connection.close() }
            try {
                assertFalse(connection.connect(LoginReq()))
                assertTrue(connection.resourcesStopped())
            } finally {
                connection.shutdown()
            }
        }
    }

    @Test
    fun oldAckCannotCompleteTheNextProbe() =
        runBlocking<Unit> {
            ProbePeer().use { peer ->
                val connection = IdcConnection("127.0.0.1", peer.server.localPort)
                try {
                    assertTrue(connection.connect(LoginReq()))
                    val first = async(Dispatchers.IO) { connection.ping(100) }
                    val old = assertNotNull(peer.heartbeats.poll(2, TimeUnit.SECONDS))
                    assertFalse(first.await())
                    val next = async(Dispatchers.IO) { connection.ping(200) }
                    val current = assertNotNull(peer.heartbeats.poll(2, TimeUnit.SECONDS))
                    assertTrue(current > old)
                    peer.acknowledge(old)
                    assertFalse(next.await())
                } finally {
                    connection.shutdown()
                }
            }
        }

    @Test
    fun ackBudgetStartsAfterActualWritingAndManagementHasReservedCapacity() =
        runBlocking<Unit> {
            ProbePeer().use { peer ->
                val time = AtomicLong(0)
                val clockReadAfterAdvance = CountDownLatch(1)
                val connection =
                    IdcConnection(
                        "127.0.0.1",
                        peer.server.localPort,
                        writeQueueCapacity = 1,
                        monotonicMillis = {
                            time.get().also { if (it == 1_200L) clockReadAfterAdvance.countDown() }
                        },
                    )
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    assertTrue(connection.connect(LoginReq()))
                    val blocker =
                        connection.send(OpCmdKey(23, 0)) {
                            entered.countDown()
                            check(release.await(2, TimeUnit.SECONDS))
                            true
                        }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    assertIs<IdcConnection.WriteResult.NotWritten>(connection.send(OpCmdKey(24, 0)).await())
                    val probe = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { connection.ping(1_000) }
                    time.set(600)
                    release.countDown()
                    assertIs<IdcConnection.WriteResult.Written>(blocker.await())
                    val sequence = assertNotNull(peer.heartbeats.poll(2, TimeUnit.SECONDS))
                    assertIs<IdcConnection.WriteResult.Written>(connection.send(OpCmdKey(25, 0)).await())
                    time.set(1_200)
                    peer.acknowledge(sequence)
                    assertTrue(clockReadAfterAdvance.await(2, TimeUnit.SECONDS))
                    assertTrue(withTimeout(2_000) { probe.await() })
                } finally {
                    release.countDown()
                    connection.shutdown()
                }
            }
        }

    @Test
    fun acknowledgementAfterWriteBudgetIsNotSuccess() =
        runBlocking<Unit> {
            ProbePeer().use { peer ->
                val time = AtomicLong(0)
                val connection = IdcConnection("127.0.0.1", peer.server.localPort, monotonicMillis = time::get)
                try {
                    assertTrue(connection.connect(LoginReq()))
                    val probe = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) { connection.ping(1_000) }
                    val sequence = assertNotNull(peer.heartbeats.poll(2, TimeUnit.SECONDS))
                    // A peer read can precede the sender's receipt; the next FIFO result orders both.
                    assertIs<IdcConnection.WriteResult.Written>(connection.send(OpCmdKey(25, 0)).await())
                    time.set(1_001)
                    peer.acknowledge(sequence)
                    assertFalse(withTimeout(2_000) { probe.await() })
                } finally {
                    connection.shutdown()
                }
            }
        }

    @Test
    fun aClosedTransportCannotBeReopenedOrResurrectedByLateConnect() {
        ProbePeer().use { peer ->
            val connection = IdcConnection("127.0.0.1", peer.server.localPort)
            connection.close()
            assertFalse(connection.connect(LoginReq()))
        }
    }
}

private class ProbePeer : AutoCloseable {
    val server = ServerSocket(0)
    val heartbeats = LinkedBlockingQueue<Int>()

    @Volatile private var client: Socket? = null
    private val worker =
        thread(isDaemon = true) {
            runCatching {
                val socket = server.accept()
                client = socket
                val input = DataInputStream(socket.getInputStream())
                while (!socket.isClosed) {
                    val header = ByteArray(IdcConst.HEADER_LEN)
                    input.readFully(header)
                    val buffer = ByteBuffer.wrap(header)
                    buffer.int
                    buffer.int
                    val id = buffer.int
                    val body = ByteArray(buffer.int - IdcConst.HEADER_LEN)
                    input.readFully(body)
                    if (id == IdcConst.ID_LOGIN_REQ) {
                        send(
                            IdcConst.ID_LOGIN_RESP,
                            ByteBuffer
                                .allocate(12)
                                .putInt(0)
                                .putInt(4242)
                                .putInt(0)
                                .array(),
                        )
                    }
                    if (id == IdcConst.ID_HEARTBEAT) heartbeats.add(ByteBuffer.wrap(body).int)
                }
            }
        }

    fun acknowledge(sequence: Int) {
        send(IdcConst.ID_HEARTBEAT, ByteBuffer.allocate(4).putInt(sequence).array())
    }

    private fun send(
        id: Int,
        body: ByteArray,
    ) {
        val frame = ByteBuffer.allocate(IdcConst.HEADER_LEN + body.size)
        frame
            .putInt(IdcConst.MAGIC)
            .putInt(4242)
            .putInt(id)
            .putInt(frame.capacity())
            .put(body)
        checkNotNull(client).getOutputStream().write(frame.array())
        checkNotNull(client).getOutputStream().flush()
    }

    override fun close() {
        server.close()
        client?.close()
        worker.join(2_000)
    }
}
