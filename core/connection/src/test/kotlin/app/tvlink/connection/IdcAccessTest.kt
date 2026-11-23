package app.tvlink.connection

import app.tvlink.connection.ConnectionDriver
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.DeviceTarget
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.OpCmdKey
import app.tvlink.proto.idc.ScreenShotReq
import app.tvlink.proto.idc.ScreenShotResp
import app.tvlink.proto.idc.lpBytesSize
import app.tvlink.proto.idc.lpStringSize
import app.tvlink.proto.idc.putLPBytes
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
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

class IdcAccessTest {
    @Test
    @Suppress("InjectDispatcher") // The test pauses a real close caller while a second caller attempts shutdown.
    fun destroyCannotShutDownTheExecutorBetweenCloseRegistrationAndSubmission() =
        runBlocking<Unit> {
            LoopbackTv().use { tv ->
                val driver = ConnectionDriver(idcPort = tv.server.localPort)
                val selection = driver.source
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                driver.select(DeviceTarget("127.0.0.1"))
                withTimeout(3_000) { selection.changes.first { it.context.session != null } }
                selection.beforeCloseSubmission = {
                    entered.countDown()
                    check(release.await(2, TimeUnit.SECONDS))
                }
                try {
                    val disconnect = async(Dispatchers.IO) { driver.disconnect() }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    val destroy = async(Dispatchers.IO) { driver.destroy() }
                    withTimeoutOrNull(200) { destroy.await() }
                    release.countDown()
                    withTimeout(3_000) {
                        disconnect.await()
                        destroy.await()
                    }
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                } finally {
                    release.countDown()
                    selection.beforeCloseSubmission = {}
                    driver.destroy()
                }
            }
        }

    @Test
    fun unconsumedObservationsRemainChargedAfterTheSocketStops() =
        runBlocking<Unit> {
            LoopbackTv().use { tv ->
                val driver = ConnectionDriver(idcPort = tv.server.localPort)
                val selection = driver.source
                val delivered = LinkedBlockingQueue<CommandObservation>()
                val subscription =
                    selection.idcAccess.observeCommands(setOf(IdcConst.ID_CMD_SCREENSHOT_RESP), delivered::add)
                var observation: CommandObservation? = null
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    val session =
                        checkNotNull(
                            withTimeout(
                                3_000,
                            ) { selection.changes.first { it.context.session != null } }.context.session,
                        )
                    val writer = assertIs<WriterAdmission.Created>(selection.idcAccess.writer(session)).writer
                    writer.writeCommand(ScreenShotReq(cmdReqId = 1))
                    observation = assertNotNull(delivered.poll(2, TimeUnit.SECONDS))
                    writer.revoke()
                    assertIs<CloseReport.Failed>(driver.close(SystemMonotonicClock.now() + 100))
                    observation.close()
                    observation.close()
                    assertFailsWith<IllegalStateException> { observation.packet }
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                } finally {
                    observation?.close()
                    delivered.forEach { it.close() }
                    subscription.close()
                    driver.destroy()
                }
            }
        }

    @Test
    fun readerPressureHasFourChargedFramesAndRevokesTheExactConnection() =
        runBlocking<Unit> {
            LoopbackTv().use { tv ->
                val driver = ConnectionDriver(idcPort = tv.server.localPort)
                val selection = driver.source
                val delivered = LinkedBlockingQueue<CommandObservation>()
                val fourDelivered = CountDownLatch(4)
                val subscription =
                    selection.idcAccess.observeCommands(setOf(IdcConst.ID_CMD_SCREENSHOT_RESP)) {
                        delivered.add(it)
                        fourDelivered.countDown()
                    }
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    val session =
                        checkNotNull(
                            withTimeout(
                                3_000,
                            ) { selection.changes.first { it.context.session != null } }.context.session,
                        )
                    val writer = assertIs<WriterAdmission.Created>(selection.idcAccess.writer(session)).writer
                    repeat(4) { writer.writeCommand(ScreenShotReq(cmdReqId = it + 1)) }
                    assertTrue(fourDelivered.await(2, TimeUnit.SECONDS))
                    writer.writeCommand(ScreenShotReq(cmdReqId = 5))
                    withTimeout(3_000) { selection.changes.first { it.context.session == null } }
                    assertEquals(4, delivered.size)
                    assertIs<IdcConnection.WriteResult.NotWritten>(writer.writeCommand(ScreenShotReq(cmdReqId = 6)))
                    writer.revoke()
                } finally {
                    delivered.forEach { it.close() }
                    subscription.close()
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                }
            }
        }

    @Test
    fun realLoopbackPreservesEchoAndReportsActualWritingInFifoOrder() =
        runBlocking<Unit> {
            LoopbackTv().use { tv ->
                val driver = ConnectionDriver(idcPort = tv.server.localPort)
                val selection = driver.source
                val observations = LinkedBlockingQueue<CommandObservation>()
                val subscription =
                    selection.idcAccess.observeCommands(setOf(IdcConst.ID_CMD_SCREENSHOT_RESP), observations::add)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    val context = withTimeout(3_000) { selection.changes.first { it.context.session != null }.context }
                    assertEquals(0, context.rcsVersion)
                    val writer =
                        assertIs<WriterAdmission.Created>(
                            selection.idcAccess.writer(checkNotNull(context.session)),
                        ).writer
                    val first = writer.writeCommand(ScreenShotReq(cmdReqId = 7))
                    assertIs<IdcConnection.WriteResult.Written>(first)
                    assertIs<IdcConnection.WriteResult.Written>(writer.writeCommand(ScreenShotReq(cmdReqId = 8)))
                    val a = assertNotNull(observations.poll(2, TimeUnit.SECONDS))
                    val b = assertNotNull(observations.poll(2, TimeUnit.SECONDS))
                    assertEquals(context.session, a.session)
                    assertEquals(7, assertIs<ScreenShotResp>(a.packet).cmdReqId)
                    assertEquals(8, assertIs<ScreenShotResp>(b.packet).cmdReqId)
                    assertContentEquals(byteArrayOf(7), (a.packet as ScreenShotResp).imgData)
                    a.close()
                    b.close()
                    writer.revoke()
                    assertIs<IdcConnection.WriteResult.NotWritten>(writer.writeCommand(ScreenShotReq(cmdReqId = 9)))
                } finally {
                    subscription.close()
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                }
            }
        }

    @Test
    fun revokedQueuedWriterRetainsBudgetUntilTransportSettlesAndCannotUseNewTarget() =
        runBlocking<Unit> {
            LoopbackTv().use { tv ->
                val driver = ConnectionDriver(idcPort = tv.server.localPort)
                val selection = driver.source
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    driver.select(DeviceTarget("127.0.0.1"))
                    val session =
                        checkNotNull(
                            withTimeout(
                                3_000,
                            ) { selection.changes.first { it.context.session != null } }.context.session,
                        )
                    val blockers =
                        checkNotNull(selection.connection).send(OpCmdKey(1, 0)) {
                            entered.countDown()
                            check(release.await(3, TimeUnit.SECONDS))
                            true
                        }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    val writers =
                        List(32) { assertIs<WriterAdmission.Created>(selection.idcAccess.writer(session)).writer }
                    assertEquals(WriterAdmission.Busy, selection.idcAccess.writer(session))
                    val sending =
                        async(start = CoroutineStart.UNDISPATCHED) {
                            writers.first().writeCommand(ScreenShotReq(cmdReqId = 1))
                        }
                    writers.first().revoke()
                    assertEquals(WriterAdmission.Busy, selection.idcAccess.writer(session))
                    release.countDown()
                    withTimeout(2_000) { blockers.await() }
                    assertIs<IdcConnection.WriteResult.NotWritten>(sending.await())
                    val replacement = assertIs<WriterAdmission.Created>(selection.idcAccess.writer(session)).writer
                    replacement.revoke()
                    writers.drop(1).forEach { it.revoke() }
                    driver.select(DeviceTarget("127.0.0.1", name = "same address, new selection"))
                    assertEquals(WriterAdmission.Unavailable, selection.idcAccess.writer(session))
                } finally {
                    release.countDown()
                    assertEquals(CloseReport.Closed, driver.close(SystemMonotonicClock.now() + 3_000))
                }
            }
        }
}

private class LoopbackTv : AutoCloseable {
    val server = ServerSocket(0)
    private val sockets = LinkedBlockingQueue<Socket>()
    private val acceptor =
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets.add(socket)
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        while (!socket.isClosed) {
            val header = ByteArray(IdcConst.HEADER_LEN)
            input.readFully(header)
            val frame = ByteBuffer.wrap(header)
            frame.int
            frame.int
            val id = frame.int
            val body = ByteArray(frame.int - IdcConst.HEADER_LEN)
            input.readFully(body)
            if (id ==
                IdcConst.ID_LOGIN_REQ
            ) {
                write(
                    socket,
                    IdcConst.ID_LOGIN_RESP,
                    ByteBuffer
                        .allocate(12)
                        .putInt(0)
                        .putInt(4242)
                        .putInt(0)
                        .array(),
                )
            }
            if (id == IdcConst.ID_CMD_SCREENSHOT_REQ) {
                val buffer = ByteBuffer.wrap(body)
                val length = buffer.int
                val command = ByteArray(length).also(buffer::get).toString(Charsets.UTF_8)
                val requestId = command.substringAfter(':').substringBefore('}').toInt()
                val dummy = "{\"dummy\":0}"
                val response =
                    ByteBuffer.allocate(
                        lpStringSize(command) + lpStringSize(dummy) + lpBytesSize(byteArrayOf(requestId.toByte())),
                    )
                response.putLPString(command)
                response.putLPString(dummy)
                response.putLPBytes(byteArrayOf(requestId.toByte()))
                write(socket, IdcConst.ID_CMD_SCREENSHOT_RESP, response.array())
            }
        }
    }

    private fun write(
        socket: Socket,
        id: Int,
        body: ByteArray,
    ) {
        val response = ByteBuffer.allocate(IdcConst.HEADER_LEN + body.size)
        response
            .putInt(IdcConst.MAGIC)
            .putInt(4242)
            .putInt(id)
            .putInt(response.capacity())
            .put(body)
        socket.getOutputStream().write(response.array())
        socket.getOutputStream().flush()
    }

    override fun close() {
        server.close()
        sockets.forEach { it.close() }
        acceptor.join(2_000)
    }
}
