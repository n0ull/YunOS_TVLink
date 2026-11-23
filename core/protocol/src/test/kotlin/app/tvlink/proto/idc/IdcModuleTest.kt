package app.tvlink.proto.idc

import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IdcModuleTest {
    @Test
    fun earlyModuleAndDuplicateOnlineKeepOneLifetimeAndOneSyn() =
        runBlocking<Unit> {
            ModulePeer().use { peer ->
                val connection = IdcConnection("127.0.0.1", peer.server.localPort)
                val changed = LinkedBlockingQueue<Pair<Int, Boolean>>()
                connection.onModuleChanged = { id, _, online -> changed.add(id to online) }
                try {
                    assertTrue(connection.connect(LoginReq()))
                    assertEquals(7 to true, changed.poll(2, TimeUnit.SECONDS))
                    val module = assertNotNull(connection.moduleChannel(7))
                    peer.announce(true)
                    assertEquals(7 to true, changed.poll(2, TimeUnit.SECONDS))
                    assertSame(module, connection.moduleChannel(7))
                    val payload = byteArrayOf(1)
                    val first = module.send(payload)
                    payload[0] = 9
                    val second = module.send(byteArrayOf(2))
                    assertIs<IdcConnection.WriteResult.Written>(first.await())
                    assertIs<IdcConnection.WriteResult.Written>(second.await())
                    assertEquals(
                        listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA, IdcConst.ID_VCONN_DATA),
                        List(3) { peer.next().id },
                    )
                    assertContentEquals(byteArrayOf(1), peer.payloads.poll(2, TimeUnit.SECONDS))
                    assertContentEquals(byteArrayOf(2), peer.payloads.poll(2, TimeUnit.SECONDS))
                } finally {
                    connection.close()
                    awaitStopped(connection)
                }
            }
        }

    @Test
    fun moduleReplacementRevokesQueuedOldDataBeforeItsFinalPermit() =
        runBlocking<Unit> {
            ModulePeer().use { peer ->
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                lateinit var connection: IdcConnection
                connection =
                    IdcConnection("127.0.0.1", peer.server.localPort, writerGuard = {
                        if (connection.state ==
                            IdcConnection.State.ESTABLISHED
                        ) {
                            entered.countDown()
                            release.await(3, TimeUnit.SECONDS)
                        }
                        true
                    })
                val changed = LinkedBlockingQueue<Pair<Int, Boolean>>()
                connection.onModuleChanged = { id, _, online -> changed.add(id to online) }
                try {
                    assertTrue(connection.connect(LoginReq()))
                    assertEquals(7 to true, changed.poll(2, TimeUnit.SECONDS))
                    val old = assertNotNull(connection.moduleChannel(7))
                    val sending = old.send(byteArrayOf(1))
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    peer.announce(false)
                    assertEquals(7 to false, changed.poll(2, TimeUnit.SECONDS))
                    assertFalse(old.isActive)
                    peer.announce(true)
                    assertEquals(7 to true, changed.poll(2, TimeUnit.SECONDS))
                    val fresh = assertNotNull(connection.moduleChannel(7))
                    assertTrue(fresh !== old)
                    val next = fresh.send(byteArrayOf(2))
                    release.countDown()
                    assertIs<IdcConnection.WriteResult.NotWritten>(sending.await())
                    assertIs<IdcConnection.WriteResult.Written>(next.await())
                    assertEquals(listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA), List(2) { peer.next().id })
                    assertContentEquals(byteArrayOf(2), peer.payloads.poll(2, TimeUnit.SECONDS))
                    peer.finish()
                    assertEquals(7 to false, changed.poll(2, TimeUnit.SECONDS))
                    assertFalse(fresh.isActive)
                    assertIs<IdcConnection.WriteResult.NotWritten>(fresh.send(byteArrayOf(3)).await())
                    assertEquals(IdcConnection.State.ESTABLISHED, connection.state)
                } finally {
                    release.countDown()
                    connection.close()
                    awaitStopped(connection)
                }
            }
        }

    @Test
    fun synAndDataShareTheBoundedFifoAndCancellationBeforeDataDoesNotClaimPayloadWasWritten() =
        runBlocking<Unit> {
            ModulePeer().use { peer ->
                val connection = IdcConnection("127.0.0.1", peer.server.localPort, writeQueueCapacity = 1)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    assertTrue(connection.connect(LoginReq()))
                    val module = assertNotNull(connection.moduleChannel(7))
                    var permits = 0
                    val first =
                        module.send(byteArrayOf(1)) {
                            permits++
                            if (permits == 1) {
                                entered.countDown()
                                release.await(3, TimeUnit.SECONDS)
                            }
                            permits == 1
                        }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    assertIs<IdcConnection.WriteResult.NotWritten>(connection.send(OpCmdKey(23, 0)).await())
                    assertIs<IdcConnection.WriteResult.NotWritten>(module.send(byteArrayOf(2)).await())
                    val heartbeat = connection.send(HeartBeat(1))
                    release.countDown()
                    assertIs<IdcConnection.WriteResult.NotWritten>(first.await())
                    assertIs<IdcConnection.WriteResult.Written>(heartbeat.await())
                    assertEquals(listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_HEARTBEAT), List(2) { peer.next().id })
                    assertEquals(null, peer.payloads.poll())
                    assertIs<IdcConnection.WriteResult.Written>(module.send(byteArrayOf(3)).await())
                    assertEquals(IdcConst.ID_VCONN_DATA, peer.next().id)
                    assertContentEquals(byteArrayOf(3), peer.payloads.poll(2, TimeUnit.SECONDS))
                    assertEquals(IdcConnection.State.ESTABLISHED, connection.state)
                } finally {
                    release.countDown()
                    connection.close()
                    awaitStopped(connection)
                }
            }
        }

    @Test
    fun categoryIsAnIndependentWireIdentityAndAColonRemainsPartOfAPlainName() {
        fun decode(raw: String): ModuleAvailability {
            val text = """{"m_name":"${jsonEscape(raw)}","m_id":7,"isOnline":true}"""
            val body = ByteBuffer.allocate(lpStringSize(text)).also { it.putLPString(text) }
            body.flip()
            return ModuleAvailability().also { it.decodeBody(body) }
        }
        val qualified = decode("""{"name":"test.module","category":"sensor"}""")
        assertEquals("test.module", qualified.moduleName)
        assertEquals("sensor", qualified.moduleCategory)
        val plain = decode("test.module:sensor")
        assertEquals("test.module:sensor", plain.moduleName)
        assertEquals("", plain.moduleCategory)
        val incomplete = """{"name":"test.module"}"""
        assertEquals(incomplete, decode(incomplete).moduleName)
    }

    private suspend fun awaitStopped(connection: IdcConnection) =
        withTimeout(2_000) {
            while (!connection.resourcesStopped()) delay(5)
        }
}

private data class ModuleFrame(
    val id: Int,
    val body: ByteArray,
)

private class ModulePeer : AutoCloseable {
    val server = ServerSocket(0)
    val payloads = LinkedBlockingQueue<ByteArray>()
    private val frames = LinkedBlockingQueue<ModuleFrame>()

    @Volatile private var socket: Socket? = null
    private val worker =
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { peer ->
                    socket = peer
                    val input = DataInputStream(peer.getInputStream())
                    read(input)
                    announce(true)
                    write(
                        IdcConst.ID_LOGIN_RESP,
                        ByteBuffer
                            .allocate(12)
                            .putInt(0)
                            .putInt(4242)
                            .putInt(0)
                            .array(),
                    )
                    while (!peer.isClosed) {
                        val frame = read(input)
                        if (frame.id == IdcConst.ID_VCONN_DATA) {
                            val body = ByteBuffer.wrap(frame.body)
                            body.position(4 + body.int)
                            payloads.add(ByteArray(body.remaining()).also(body::get))
                        }
                        frames.add(frame)
                    }
                }
            }
        }

    fun announce(isOnline: Boolean) {
        val text = """{"m_name":"test.module","m_ver":1,"m_extprop":"","m_id":7,"isOnline":$isOnline}"""
        val body = ByteBuffer.allocate(lpStringSize(text)).also { it.putLPString(text) }.array()
        write(IdcConst.ID_MODULE_AVAILABILITY, body)
    }

    fun finish() {
        val body = ByteBuffer.allocate(lpStringSize("{\"mid\":7}")).also { it.putLPString("{\"mid\":7}") }.array()
        write(IdcConst.ID_VCONN_FIN, body)
    }

    fun next(): ModuleFrame = assertNotNull(frames.poll(2, TimeUnit.SECONDS))

    private fun read(input: DataInputStream): ModuleFrame {
        val header = ByteBuffer.wrap(ByteArray(16).also(input::readFully))
        check(header.int == IdcConst.MAGIC)
        header.int
        val id = header.int
        return ModuleFrame(id, ByteArray(header.int - 16).also(input::readFully))
    }

    private fun write(
        id: Int,
        body: ByteArray,
    ) {
        val data =
            ByteBuffer
                .allocate(16 + body.size)
                .putInt(IdcConst.MAGIC)
                .putInt(4242)
                .putInt(id)
                .putInt(
                    16 + body.size,
                ).put(body)
        synchronized(this) { checkNotNull(socket).getOutputStream().write(data.array()) }
    }

    override fun close() {
        server.close()
        socket?.close()
        worker.join(2_000)
    }
}
