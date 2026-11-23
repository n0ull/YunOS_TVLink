package app.tvlink.proto

import app.tvlink.proto.ib.IbChannel
import app.tvlink.proto.ib.IbCommand
import app.tvlink.proto.ib.IbConst
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IbBatchTest {
    @Test
    fun queuedAndRunningBatchesShareOneBudgetAndReportActualFifoWriting() =
        runBlocking<Unit> {
            BatchTv().use { tv ->
                val channel = IbChannel("127.0.0.1", tv.server.localPort, monotonicMillis = { 42_000 })
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val isQueuedActive = AtomicBoolean(true)
                try {
                    assertTrue(channel.connect())
                    val first =
                        channel.writeBatch(listOf(mode(1))) {
                            entered.countDown()
                            check(release.await(2, TimeUnit.SECONDS))
                            true
                        }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    val revoked = channel.writeBatch(listOf(mode(2))) { isQueuedActive.get() }
                    val remaining = (3..8).map { channel.writeBatch(listOf(mode(it))) }
                    assertEquals(
                        IbChannel.WriteResult.NotWritten("QueueFull", IbChannel.WriteResult.NoWrite.QUEUE_FULL),
                        channel.writeBatch(listOf(mode(9))).await(),
                    )
                    isQueuedActive.set(false)
                    release.countDown()
                    assertEquals(IbChannel.WriteResult.Written(1, 42_000), first.await())
                    // 撤销发生在首帧写出之前：零帧写出，明确归类为不可用而不是背压。
                    assertEquals(
                        IbChannel.WriteResult.NotWritten("Revoked", IbChannel.WriteResult.NoWrite.UNUSABLE),
                        revoked.await(),
                    )
                    remaining.forEach { assertIs<IbChannel.WriteResult.Written>(it.await()) }
                    assertEquals(
                        listOf("[1]", "[3]", "[4]", "[5]", "[6]", "[7]", "[8]"),
                        List(7) { assertNotNull(tv.frames.poll(2, TimeUnit.SECONDS)) },
                    )
                } finally {
                    release.countDown()
                    channel.close()
                    awaitStopped(channel)
                }
            }
        }

    @Test
    fun revocationBetweenFramesReportsTheCompletedPrefixAndClosesTheChannel() =
        runBlocking<Unit> {
            BatchTv().use { tv ->
                val channel = IbChannel("127.0.0.1", tv.server.localPort)
                try {
                    assertTrue(channel.connect())
                    val permits = AtomicInteger()
                    val result = channel.writeBatch(listOf(mode(1), mode(2))) { permits.incrementAndGet() == 1 }.await()
                    assertEquals(IbChannel.WriteResult.Failed(1, "Revoked"), result)
                    assertEquals("[1]", tv.frames.poll(2, TimeUnit.SECONDS))
                    assertTrue(tv.closed.await(2, TimeUnit.SECONDS))
                    assertNull(tv.frames.poll())
                    awaitStopped(channel)
                } finally {
                    channel.close()
                }
            }
        }

    @Test
    fun closingDoesNotReleaseAWriterThatIgnoresCancellationBeforeItsPermitReturns() =
        runBlocking<Unit> {
            BatchTv().use { tv ->
                val channel = IbChannel("127.0.0.1", tv.server.localPort)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                try {
                    assertTrue(channel.connect())
                    val first =
                        channel.writeBatch(listOf(mode(1))) {
                            entered.countDown()
                            while (release.count != 0L) {
                                try {
                                    release.await()
                                } catch (_: InterruptedException) {
                                }
                            }
                            true
                        }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    val queued = channel.writeBatch(listOf(mode(2)))
                    val stateOnSettlement = CompletableDeferred<IbChannel.State>()
                    queued.invokeOnCompletion { stateOnSettlement.complete(channel.state) }
                    channel.close()
                    assertIs<IbChannel.WriteResult.NotWritten>(queued.await())
                    assertEquals(IbChannel.State.DISCONNECTED, stateOnSettlement.await())
                    assertFalse(first.isCompleted)
                    assertFalse(channel.resourcesStopped())
                    release.countDown()
                    assertIs<IbChannel.WriteResult.Failed>(first.await())
                    awaitStopped(channel)
                    assertFalse(channel.connect())
                } finally {
                    release.countDown()
                    channel.close()
                }
            }
        }

    @Test
    fun theSocketIsOwnedBeforeConnectAndCannotBeReopenedAfterClose() {
        ServerSocket(0).use { server ->
            server.soTimeout = 200
            val channel = IbChannel("127.0.0.1", server.localPort)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            channel.beforeSocketConnect = {
                entered.countDown()
                release.await()
            }
            val result = FutureTask { channel.connect() }
            val creator = thread(isDaemon = true) { result.run() }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                channel.close()
                assertFalse(channel.resourcesStopped())
                release.countDown()
                assertEquals(false, result.get(2, TimeUnit.SECONDS))
                assertTrue(channel.resourcesStopped())
                assertFalse(channel.connect())
                assertFailsWith<SocketTimeoutException> { server.accept().close() }
            } finally {
                release.countDown()
                channel.close()
                creator.join(2_000)
            }
        }
    }

    @Test
    fun closingInTheReadyCallbackInstallsNoLaterReaderOrKeepalive() {
        BatchTv().use { tv ->
            val channel = IbChannel("127.0.0.1", tv.server.localPort)
            channel.onStateChanged = { if (it == IbChannel.State.READY) channel.close() }
            assertFalse(channel.connect())
            assertEquals(IbChannel.State.DISCONNECTED, channel.state)
            assertTrue(channel.resourcesStopped())
        }
    }

    @Test
    fun anAbsentHelloVersionIsUnknownAndManagementFramesCannotEnterTheBatchFifo() =
        runBlocking<Unit> {
            BatchTv(hello = """{"sid":123}""").use { tv ->
                val channel = IbChannel("127.0.0.1", tv.server.localPort)
                try {
                    assertTrue(channel.connect())
                    assertNull(channel.serverVersion)
                    assertIs<IbChannel.WriteResult.NotWritten>(
                        channel.writeBatch(listOf(IbCommand(IbConst.REQ_HELLO, ""))).await(),
                    )
                    assertIs<IbChannel.WriteResult.NotWritten>(channel.writeBatch(List(33) { mode(1) }).await())
                    assertNull(tv.frames.poll())
                } finally {
                    channel.close()
                    awaitStopped(channel)
                }
            }
        }

    @Test
    fun aBatchTheChannelRejectsIsReportedAsInvalidAndNotAsBackpressure() =
        runBlocking<Unit> {
            BatchTv().use { tv ->
                val channel = IbChannel("127.0.0.1", tv.server.localPort)
                try {
                    assertTrue(channel.connect())
                    // 命令类型不在允许集合内：这一批不会被接受，通道本身仍然健康。
                    assertEquals(
                        IbChannel.WriteResult.NotWritten("InvalidBatch", IbChannel.WriteResult.NoWrite.INVALID_BATCH),
                        channel.writeBatch(listOf(IbCommand(IbConst.REQ_HELLO, "[1]"))).await(),
                    )
                    // 同样的原因分类在批次过大时也成立，不与队列压力混为一谈。
                    assertEquals(
                        IbChannel.WriteResult.NotWritten("InvalidBatch", IbChannel.WriteResult.NoWrite.INVALID_BATCH),
                        channel.writeBatch(List(33) { mode(1) }).await(),
                    )
                    assertNull(tv.frames.poll())
                    // 通道仍然健康，后续批次照常写出。
                    assertIs<IbChannel.WriteResult.Written>(channel.writeBatch(listOf(mode(1))).await())
                    assertEquals("[1]", tv.frames.poll(2, TimeUnit.SECONDS))
                } finally {
                    channel.close()
                    awaitStopped(channel)
                }
            }
        }

    @Test
    fun aClosedChannelReportsAnUnusableWriterRatherThanBackpressure() =
        runBlocking<Unit> {
            BatchTv().use { tv ->
                val channel = IbChannel("127.0.0.1", tv.server.localPort)
                try {
                    assertTrue(channel.connect())
                    channel.close()
                    awaitStopped(channel)
                    assertEquals(
                        IbChannel.WriteResult.NotWritten("Unavailable", IbChannel.WriteResult.NoWrite.UNUSABLE),
                        channel.writeBatch(listOf(mode(1))).await(),
                    )
                } finally {
                    channel.close()
                }
            }
        }

    @Test
    fun negativeSignedHelloIdIsUsedInEveryOutboundChecksum() =
        runBlocking<Unit> {
            BatchTv(hello = """{"sid":-2147483648,"ver":"3.29"}""", expectedSessionId = Int.MIN_VALUE).use { tv ->
                val channel = IbChannel("127.0.0.1", tv.server.localPort)
                try {
                    assertTrue(channel.connect())
                    assertEquals(329, channel.serverVersion)
                    assertIs<IbChannel.WriteResult.Written>(channel.writeBatch(listOf(mode(1))).await())
                    assertEquals("[1]", tv.frames.poll(2, TimeUnit.SECONDS))
                } finally {
                    channel.close()
                    awaitStopped(channel)
                }
            }
        }

    @Test
    fun absentMalformedAndOutOfRangeHelloIdsCannotEstablishWithZeroInstead() =
        runBlocking<Unit> {
            for (hello in listOf(
                """{"ver":"3.29"}""",
                """{"sid":2147483648,"ver":"3.29"}""",
                """{"sid":1.5,"ver":"3.29"}""",
                """{"sid":null,"ver":"3.29"}""",
            )) {
                BatchTv(hello).use { tv ->
                    val channel = IbChannel("127.0.0.1", tv.server.localPort)
                    try {
                        assertFalse(channel.connect())
                        awaitStopped(channel)
                    } finally {
                        channel.close()
                    }
                }
            }
        }

    private fun mode(value: Int) = IbCommand(IbConst.REQ_CHANGETYPE, "[$value]")

    private suspend fun awaitStopped(channel: IbChannel) =
        withTimeout(2_000) {
            while (!channel.resourcesStopped()) delay(1)
        }
}

private class BatchTv(
    private val hello: String = """{"sid":123,"ver":"3.29"}""",
    private val expectedSessionId: Int = 123,
) : AutoCloseable {
    val server = ServerSocket(0)
    val frames = LinkedBlockingQueue<String>()
    val closed = CountDownLatch(1)

    @Volatile private var client: Socket? = null
    private val worker =
        thread(isDaemon = true) {
            try {
                server.accept().use { socket ->
                    client = socket
                    val input = DataInputStream(socket.getInputStream())
                    read(input)
                    val bytes = hello.toByteArray(Charsets.UTF_8)
                    val header =
                        ByteBuffer
                            .allocate(20 + bytes.size)
                            .putInt(IbConst.MAGIC)
                            .putInt(bytes.size)
                            .putInt(IbConst.RSP_MASK or IbConst.REQ_HELLO)
                            .putInt(0)
                            .putInt(0)
                            .put(bytes)
                    socket.getOutputStream().write(header.array())
                    socket.getOutputStream().flush()
                    read(input)
                    read(input)
                    while (!socket.isClosed) frames.add(read(input))
                }
            } catch (_: Exception) {
            } finally {
                closed.countDown()
            }
        }

    private fun read(input: DataInputStream): String {
        val header = ByteBuffer.wrap(ByteArray(20).also(input::readFully))
        check(header.int == IbConst.MAGIC)
        val body = ByteArray(header.int)
        val type = header.int
        val reserve = header.int
        val sid = if (type == IbConst.REQ_HELLO) 0 else expectedSessionId
        check(header.int == ((body.size + reserve) xor sid)) { "Incorrect outbound checksum" }
        input.readFully(body)
        return body.toString(Charsets.UTF_8)
    }

    override fun close() {
        server.close()
        client?.close()
        worker.join(2_000)
    }
}
