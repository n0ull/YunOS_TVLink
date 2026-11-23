package app.tvlink.connection

import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlLoop
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.ConnectionInput
import app.tvlink.device.DeviceSelection
import app.tvlink.device.DeviceTarget
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.OpCmdKey
import app.tvlink.proto.idc.VConnData
import app.tvlink.proto.idc.jsonEscape
import app.tvlink.proto.idc.lpStringSize
import app.tvlink.proto.idc.putLPString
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
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IdcModuleAccessTest {
    @Test
    fun earlyModuleHasQualifiedIdentityAndBoundWritesShareOneSyn() =
        runBlocking<Unit> {
            ModuleAccessPeer().use { peer ->
                val driver = ConnectionDriver(idcPort = peer.server.localPort)
                val events = LinkedBlockingQueue<ModuleObservation>()
                val wrong = LinkedBlockingQueue<ModuleObservation>()
                val subscription = driver.source.idcAccess.observeModule(peer.key, events::add)
                val wrongSubscription =
                    driver.source.idcAccess.observeModule(IdcModuleKey("test.module:category"), wrong::add)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    val online = assertIs<ModuleObservation.Online>(events.poll(2, TimeUnit.SECONDS))
                    assertEquals(peer.key, online.key)
                    assertEquals(online.ref.session, driver.source.changes.value.context.session)
                    val writer =
                        assertIs<WriterAdmission.Created>(driver.source.idcAccess.writer(online.ref.session)).writer
                    assertIs<IdcConnection.WriteResult.NotWritten>(writer.writeCommand(VConnData(7, byteArrayOf(9))))
                    assertIs<IdcConnection.WriteResult.Written>(writer.writeModule(online.ref, byteArrayOf(1)))
                    peer.announce(true)
                    assertEquals(online.ref, assertIs<ModuleObservation.Online>(events.poll(2, TimeUnit.SECONDS)).ref)
                    assertIs<IdcConnection.WriteResult.Written>(writer.writeModule(online.ref, byteArrayOf(2)))
                    assertEquals(
                        listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA, IdcConst.ID_VCONN_DATA),
                        List(3) { peer.next() },
                    )
                    assertContentEquals(byteArrayOf(1), peer.payloads.poll(2, TimeUnit.SECONDS))
                    assertContentEquals(byteArrayOf(2), peer.payloads.poll(2, TimeUnit.SECONDS))
                    assertEquals(null, wrong.poll())
                    writer.revoke()
                } finally {
                    subscription.close()
                    wrongSubscription.close()
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                }
            }
        }

    @Test
    fun offlineRevokesQueuedOldModuleAndSameMidCreatesANewRef() =
        runBlocking<Unit> {
            ModuleAccessPeer().use { peer ->
                val driver = ConnectionDriver(idcPort = peer.server.localPort)
                val events = LinkedBlockingQueue<ModuleObservation>()
                val subscription = driver.source.idcAccess.observeModule(peer.key, events::add)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    val old = assertIs<ModuleObservation.Online>(events.poll(2, TimeUnit.SECONDS)).ref
                    val writer = assertIs<WriterAdmission.Created>(driver.source.idcAccess.writer(old.session)).writer
                    val barrier =
                        checkNotNull(driver.source.connection).send(OpCmdKey(23, 0)) {
                            entered.countDown()
                            check(release.await(3, TimeUnit.SECONDS))
                            true
                        }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    val pending = async(start = CoroutineStart.UNDISPATCHED) { writer.writeModule(old, byteArrayOf(1)) }
                    peer.announce(false)
                    assertEquals(old, assertIs<ModuleObservation.Offline>(events.poll(2, TimeUnit.SECONDS)).ref)
                    peer.announce(true)
                    val fresh = assertIs<ModuleObservation.Online>(events.poll(2, TimeUnit.SECONDS)).ref
                    assertNotEquals(old, fresh)
                    assertEquals(old.session, fresh.session)
                    release.countDown()
                    barrier.await()
                    assertIs<IdcConnection.WriteResult.NotWritten>(pending.await())
                    assertIs<IdcConnection.WriteResult.NotWritten>(writer.writeModule(old, byteArrayOf(2)))
                    assertIs<IdcConnection.WriteResult.Written>(writer.writeModule(fresh, byteArrayOf(3)))
                    assertEquals(
                        listOf(IdcConst.ID_OPCMD_KEY, IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA),
                        List(3) { peer.next() },
                    )
                    assertContentEquals(byteArrayOf(3), peer.payloads.poll(2, TimeUnit.SECONDS))
                    driver.select(DeviceTarget("127.0.0.1"))
                    assertIs<IdcConnection.WriteResult.NotWritten>(writer.writeModule(fresh, byteArrayOf(4)))
                    writer.revoke()
                } finally {
                    release.countDown()
                    subscription.close()
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                }
            }
        }

    @Test
    fun physicalDeathDiscardsItsInboxBeforeDelayedBusinessInputsRun() =
        runBlocking<Unit> {
            ModuleAccessPeer().use { peer ->
                ServerSocket(0).use { unusedIb ->
                    val control = ControlLoop()
                    val inputs = LinkedBlockingQueue<ConnectionInput>()
                    val source =
                        DeviceSelection(
                            control.access,
                            { inputs.add(it) },
                            ConnectionPorts(peer.server.localPort, unusedIb.localPort),
                        )

                    fun process(input: ConnectionInput) =
                        control.turn {
                            source.afterCommit(source.handle(input))
                        }

                    val announced = LinkedBlockingQueue<ModuleRef>()
                    val subscription =
                        source.idcAccess.observeModule(peer.key) { observation ->
                            when (observation) {
                                is ModuleObservation.Online -> announced.add(observation.ref)
                                is ModuleObservation.Payload -> observation.close()
                                is ModuleObservation.Offline -> Unit
                            }
                        }

                    fun awaitModule(): ModuleRef {
                        while (announced.isEmpty()) process(assertNotNull(inputs.poll(2, TimeUnit.SECONDS)))
                        return announced.remove()
                    }
                    try {
                        process(ConnectionInput.Choose(DeviceTarget("127.0.0.1")))
                        val original = awaitModule()
                        assertEquals(original.session, source.changes.value.context.session)
                        assertEquals(1, source.retainedIdcInboxes)
                        checkNotNull(source.connection).close()
                        assertEquals(original.session, source.changes.value.context.session)
                        assertEquals(WriterAdmission.Unavailable, source.idcAccess.writer(original.session))
                        assertEquals(
                            0,
                            source.retainedIdcInboxes,
                            "Physical death must release its inbox without waiting for Died handling",
                        )
                        process(ConnectionInput.Choose(DeviceTarget("127.0.0.1")))
                        val current = awaitModule()
                        assertNotEquals(original.session, current.session)
                        assertEquals(current.session, source.changes.value.context.session)
                        assertEquals(1, source.retainedIdcInboxes, "Late death inputs cannot retain the old binding")
                    } finally {
                        subscription.close()
                        source.beginClose()
                        process(ConnectionInput.Closing)
                        assertEquals(CloseReport.Closed, source.close(SystemMonotonicClock.now() + 3_000))
                    }
                }
            }
        }

    @Test
    fun retainedPayloadsHaveOneBudgetAcrossRepeatedSelections() =
        runBlocking<Unit> {
            ModuleAccessPeer().use { peer ->
                val driver = ConnectionDriver(idcPort = peer.server.localPort)
                val events = LinkedBlockingQueue<ModuleObservation>()
                val subscription = driver.source.idcAccess.observeModule(peer.key, events::add)
                val held = mutableListOf<ModuleObservation.Payload>()
                try {
                    repeat(4) {
                        driver.select(DeviceTarget("127.0.0.1"))
                        assertIs<ModuleObservation.Online>(events.poll(2, TimeUnit.SECONDS))
                        peer.payload(byteArrayOf(it.toByte()))
                        held.add(assertIs<ModuleObservation.Payload>(events.poll(2, TimeUnit.SECONDS)))
                    }
                    driver.select(DeviceTarget("127.0.0.1"))
                    assertIs<ModuleObservation.Online>(events.poll(2, TimeUnit.SECONDS))
                    peer.payload(byteArrayOf(5))
                    val overflow = events.poll(500, TimeUnit.MILLISECONDS)
                    if (overflow is ModuleObservation.Payload) held.add(overflow)
                    assertEquals(
                        null,
                        overflow,
                        "Closed sessions' held payloads must still consume the global frame budget",
                    )
                    withTimeout(2_000) { driver.source.changes.first { it.context.session == null } }
                    assertEquals(4, held.size)
                } finally {
                    held.forEach { it.close() }
                    subscription.close()
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                }
            }
        }

    @Test
    fun modulePayloadRetainsOneFrameUntilEverySubscriberReleasesIt() =
        runBlocking<Unit> {
            ModuleAccessPeer().use { peer ->
                val driver = ConnectionDriver(idcPort = peer.server.localPort)
                val events = LinkedBlockingQueue<ModuleObservation>()
                val copy = LinkedBlockingQueue<ModuleObservation>()
                val one = driver.source.idcAccess.observeModule(peer.key, events::add)
                val two = driver.source.idcAccess.observeModule(peer.key, copy::add)
                var payload: ModuleObservation.Payload? = null
                var second: ModuleObservation.Payload? = null
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    assertIs<ModuleObservation.Online>(events.poll(2, TimeUnit.SECONDS))
                    copy.poll(2, TimeUnit.SECONDS)
                    peer.payload(byteArrayOf(4, 5))
                    payload = assertIs<ModuleObservation.Payload>(events.poll(2, TimeUnit.SECONDS))
                    second = assertIs<ModuleObservation.Payload>(copy.poll(2, TimeUnit.SECONDS))
                    val bytes = payload.copyBytes()
                    bytes[0] = 99
                    assertContentEquals(byteArrayOf(4, 5), second.copyBytes())
                    payload.close()
                    assertFailsWith<IllegalStateException> { payload.copyBytes() }
                    assertIs<CloseReport.Failed>(driver.close(SystemMonotonicClock.now() + 100))
                    second.close()
                    second.close()
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                } finally {
                    payload?.close()
                    second?.close()
                    one.close()
                    two.close()
                    driver.destroy()
                }
            }
        }
}

private class ModuleAccessPeer : AutoCloseable {
    val key = IdcModuleKey("test.module", "category")
    val server = ServerSocket(0)
    val payloads = LinkedBlockingQueue<ByteArray>()
    private val frames = LinkedBlockingQueue<Int>()
    private val clients = LinkedBlockingQueue<Socket>()
    private val readers = java.util.concurrent.CopyOnWriteArrayList<Thread>()

    @Volatile private var socket: Socket? = null
    private val worker =
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val peer = runCatching { server.accept() }.getOrNull() ?: break
                clients.add(peer)
                readers.add(thread(isDaemon = true) { runCatching { serve(peer) } })
            }
        }

    private fun serve(peer: Socket) {
        peer.use {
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
                val (id, body) = read(input)
                if (id == IdcConst.ID_VCONN_DATA) {
                    val data = ByteBuffer.wrap(body)
                    data.position(4 + data.int)
                    payloads.add(ByteArray(data.remaining()).also(data::get))
                }
                frames.add(id)
            }
        }
    }

    fun announce(isOnline: Boolean) {
        val name = jsonEscape("""{"name":"${key.name}","category":"${key.category}"}""")
        writeJson(IdcConst.ID_MODULE_AVAILABILITY, """{"m_name":"$name","m_ver":1,"m_id":7,"isOnline":$isOnline}""")
    }

    fun payload(bytes: ByteArray) {
        val body = ByteBuffer.allocate(lpStringSize("{\"mid\":7}") + bytes.size)
        body.putLPString("{\"mid\":7}")
        body.put(bytes)
        write(IdcConst.ID_VCONN_DATA, body.array())
    }

    fun next(): Int = assertNotNull(frames.poll(2, TimeUnit.SECONDS))

    private fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val header = ByteBuffer.wrap(ByteArray(16).also(input::readFully))
        check(header.int == IdcConst.MAGIC)
        header.int
        val id = header.int
        return id to ByteArray(header.int - 16).also(input::readFully)
    }

    private fun writeJson(
        id: Int,
        json: String,
    ) = write(
        id,
        ByteBuffer
            .allocate(lpStringSize(json))
            .also {
                it.putLPString(json)
            }.array(),
    )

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
        clients.forEach { it.close() }
        worker.join(2_000)
        readers.forEach { it.join(2_000) }
    }
}
