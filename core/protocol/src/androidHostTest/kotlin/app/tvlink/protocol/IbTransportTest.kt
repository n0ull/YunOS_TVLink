package app.tvlink.protocol

import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IbTransportTest {
    @Test
    fun handshakeSendsHelloModuleInfoThenChangeTypeInOrder() {
        ScriptedTv().use { tv ->
            val transport = IbTransport("127.0.0.1", tv.port)
            try {
                val info = transport.connect(3000)
                assertNotNull(info)
                assertEquals(-310, info.sessionId)
                assertEquals("3.29", info.versionText)
                assertEquals(329, info.versionCode)

                val frames = tv.awaitFrames(3)
                assertEquals(
                    listOf(IbConst.REQ_HELLO, IbConst.REQ_MODULEINFO, IbConst.REQ_CHANGETYPE),
                    frames.take(3).map { it.type },
                )
                assertEquals("[32]", String(frames[2].body, Charsets.UTF_8))
            } finally {
                transport.close()
            }
        }
    }

    @Test
    fun batchWritesMouseDownAndUpInOrder() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IbTransport("127.0.0.1", tv.port)
                try {
                    assertNotNull(transport.connect(3000))
                    val down = IbCodec.keyDownCommand(103)
                    val up = IbCodec.keyUpCommand(103)
                    val outcome = withTimeout(3000) { transport.writeBatch(listOf(down, up)).await() }
                    val written = outcome as IbWriteResult.Written
                    assertEquals(2, written.completedFrames)

                    val frames = tv.awaitFrames(5)
                    val mouseBodies =
                        frames.filter { it.type == IbConst.PROTO_MOUSE }.map {
                            String(
                                it.body,
                                Charsets.UTF_8,
                            )
                        }
                    assertEquals(listOf("[1,103,0,0,1]", "[1,103,0,0,0]"), mouseBodies)
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun batchesOutsideTheWhitelistOrBoundsAreInvalid() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IbTransport("127.0.0.1", tv.port)
                try {
                    assertNotNull(transport.connect(3000))
                    val mouse = IbCodec.keyDownCommand(103)
                    val invalidBatches =
                        listOf(
                            listOf(IbCommand(272, "{}")), // multitouch type is outside the batch whitelist
                            emptyList(),
                            List(33) { mouse },
                            listOf(IbCommand(IbConst.PROTO_MOUSE, "x".repeat(4097))),
                            List(32) { IbCommand(IbConst.PROTO_MOUSE, "x".repeat(3000)) },
                        )
                    invalidBatches.forEach { commands ->
                        val outcome = transport.writeBatch(commands).await()
                        assertTrue(
                            outcome is IbWriteResult.NotWritten,
                            "expected invalid batch, got $outcome",
                        )
                        assertEquals(
                            IbWriteResult.NoWrite.INVALID_BATCH,
                            outcome.noWrite,
                        )
                    }
                    // An invalid batch must not harm the healthy session.
                    val outcome = transport.writeBatch(listOf(mouse)).await()
                    assertTrue(outcome is IbWriteResult.Written)
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun revokedBeforeFirstFrameLeavesSessionUsable() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IbTransport("127.0.0.1", tv.port)
                try {
                    assertNotNull(transport.connect(3000))
                    val down = IbCodec.keyDownCommand(103)
                    val revoked = transport.writeBatch(listOf(down)) { false }.await()
                    assertEquals(
                        IbWriteResult.NotWritten("Revoked", IbWriteResult.NoWrite.UNUSABLE),
                        revoked,
                    )
                    assertTrue(transport.isOpen)

                    val written = transport.writeBatch(listOf(down)).await()
                    assertTrue(written is IbWriteResult.Written)
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun revokedAfterFirstFrameClosesSession() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IbTransport("127.0.0.1", tv.port)
                try {
                    assertNotNull(transport.connect(3000))
                    val permissionCalls = AtomicInteger()
                    val down = IbCodec.keyDownCommand(103)
                    val up = IbCodec.keyUpCommand(103)
                    val outcome =
                        transport.writeBatch(listOf(down, up)) { permissionCalls.incrementAndGet() == 1 }.await()
                    assertEquals(IbWriteResult.Failed(1, "Revoked"), outcome)
                    assertFalse(transport.isOpen)
                } finally {
                    transport.close()
                }
            }
        }

    @Test
    fun ninthPendingBatchIsQueueFull() =
        runBlocking {
            ScriptedTv().use { tv ->
                val transport = IbTransport("127.0.0.1", tv.port)
                val writerEntered = CountDownLatch(1)
                val releaseWriter = CountDownLatch(1)
                try {
                    assertNotNull(transport.connect(3000))
                    val mouse = IbCodec.keyDownCommand(103)
                    val first =
                        transport.writeBatch(listOf(mouse)) {
                            writerEntered.countDown()
                            releaseWriter.await(5, TimeUnit.SECONDS)
                        }
                    assertTrue(writerEntered.await(3, TimeUnit.SECONDS))
                    val queued = List(7) { transport.writeBatch(listOf(mouse)) }
                    val overflow = transport.writeBatch(listOf(mouse))
                    val overflowOutcome = withTimeout(3000) { overflow.await() }
                    assertEquals(
                        IbWriteResult.NotWritten("QueueFull", IbWriteResult.NoWrite.QUEUE_FULL),
                        overflowOutcome,
                    )

                    releaseWriter.countDown()
                    assertTrue(withTimeout(5000) { first.await() } is IbWriteResult.Written)
                    queued.forEach { result ->
                        assertTrue(withTimeout(5000) { result.await() } is IbWriteResult.Written)
                    }
                } finally {
                    releaseWriter.countDown()
                    transport.close()
                }
            }
        }

    @Test
    fun closeDoesNotReportStoppedWhileTheWriterStillDeliversItsReceipt() =
        runBlocking {
            ScriptedTv().use { tv ->
                IbTransport("127.0.0.1", tv.port).use { transport ->
                    val allowWrite = CountDownLatch(1)
                    val receiptEntered = CountDownLatch(1)
                    val releaseReceipt = CompletableFuture<Unit>()
                    try {
                        assertNotNull(transport.connect(3_000))
                        val mouse = IbCodec.keyDownCommand(103)
                        val result = transport.writeBatch(listOf(mouse)) { allowWrite.await(3, TimeUnit.SECONDS) }
                        result.invokeOnCompletion {
                            receiptEntered.countDown()
                            releaseReceipt.join()
                        }
                        allowWrite.countDown()
                        assertTrue(receiptEntered.await(3, TimeUnit.SECONDS))

                        transport.close()
                        assertFalse(transport.awaitStopped(300))

                        releaseReceipt.complete(Unit)
                        assertTrue(transport.awaitStopped(3_000))
                    } finally {
                        allowWrite.countDown()
                        releaseReceipt.complete(Unit)
                    }
                }
            }
        }

    @Test
    fun twoUnansweredKeepalivesStopSilentSessionOnceAndRejectFurtherKeys() =
        runBlocking {
            val stopped = CountDownLatch(1)
            val callbacks = AtomicInteger()
            ScriptedTv { null }.use { tv ->
                val session =
                    tv.fastSession {
                        callbacks.incrementAndGet()
                        stopped.countDown()
                    }
                session.use { transport ->
                    assertNotNull(transport.connect(3_000))
                    assertTrue(stopped.await(3, TimeUnit.SECONDS), "open=${transport.isOpen}, received=${tv.types}")
                    assertFalse(transport.isOpen)
                    assertTrue(transport.awaitStopped(3_000))
                    assertEquals(1, callbacks.get())
                    tv.awaitEnd()
                    assertEquals(2, tv.types.count { it == IbConst.REQ_KEEPALIVE })

                    val key = IbCodec.keyDownCommand(103)
                    val result = withTimeout(3_000) { transport.writeBatch(listOf(key)).await() }
                    assertTrue(result is IbWriteResult.NotWritten)
                    assertEquals(IbWriteResult.NoWrite.UNUSABLE, result.noWrite)
                }
            }
        }

    @Test
    fun ordinaryRepliesCannotMaskMissingKeepaliveResponses() {
        ScriptedTv { IbConst.RSP_MASK or IbConst.REQ_MODULEINFO }.use { tv ->
            tv.fastSession().use { transport ->
                assertNotNull(transport.connect(3_000))
                tv.awaitEnd()
                assertFalse(transport.isOpen)
                assertEquals(2, tv.types.count { it == IbConst.REQ_KEEPALIVE })
            }
        }
    }

    @Test
    fun idleSessionSurvivesRegularKeepaliveResponses() {
        ScriptedTv().use { tv ->
            tv.fastSession().use { transport ->
                assertNotNull(transport.connect(3_000))
                tv.awaitFrames(3 + 5)
                assertTrue(transport.isOpen)
            }
        }
    }

    @Test
    fun oneLateResponseAfterTheSecondRequestResetsTheMissCount() {
        val reply = IbConst.RSP_MASK or IbConst.REQ_KEEPALIVE
        ScriptedTv { beat -> if (beat == 2) reply else null }.use { tv ->
            tv.fastSession().use { transport ->
                assertNotNull(transport.connect(3_000))
                tv.awaitEnd()
                assertFalse(transport.isOpen)
                assertEquals(4, tv.types.count { it == IbConst.REQ_KEEPALIVE })
            }
        }
    }

    private fun ScriptedTv.fastSession(onStopped: () -> Unit = {}) =
        IbTransport(
            "127.0.0.1",
            port,
            onStopped,
            monotonicMillis = { System.nanoTime() / 1_000_000 },
            firstKeepaliveDelayMillis = 50,
            keepaliveIntervalMillis = 200,
        )

    /** Loopback TV answering HELLO with a negative sid and the real-TV zero downstream header. */
    private class ScriptedTv(
        private val replyToKeepalive: (Int) -> Int? = { IbConst.RSP_MASK or IbConst.REQ_KEEPALIVE },
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val frames = ConcurrentLinkedQueue<IbCodec.Frame>()
        private val ended = CountDownLatch(1)
        val types: List<Int> get() = frames.map { it.type }

        fun awaitEnd() {
            assertTrue(ended.await(3, TimeUnit.SECONDS), "Peer still connected, received=$types")
        }

        private val thread =
            Thread({ serve() }, "ib-transport-test-tv").apply {
                isDaemon = true
                start()
            }

        fun awaitFrames(count: Int): List<IbCodec.Frame> {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val snapshot = frames.toList()
                if (snapshot.size >= count) return snapshot
                Thread.sleep(10)
            }
            error("Expected at least $count frames, received=$types")
        }

        private fun serve() {
            try {
                val socket = serverSocket.accept()
                socket.use { client -> handleSession(client) }
            } catch (_: Exception) {
                // Client disconnect mid-test is an expected way for this loop to end.
            } finally {
                ended.countDown()
            }
        }

        private fun handleSession(client: Socket) {
            val reader = IbFrameReader(client.getInputStream())
            var isHelloAnswered = false
            var beats = 0
            while (true) {
                val frame = reader.readFrame() ?: return
                frames.add(frame)
                if (!isHelloAnswered && frame.type == IbConst.REQ_HELLO) {
                    isHelloAnswered = true
                    val body = """{"sid":-310,"ver":"3.29"}""".toByteArray(Charsets.UTF_8)
                    client.getOutputStream().write(responseFrame(IbConst.RSP_MASK or IbConst.REQ_HELLO, body))
                    client.getOutputStream().flush()
                } else if (frame.type == IbConst.REQ_KEEPALIVE) {
                    val type = replyToKeepalive(++beats) ?: continue
                    client.getOutputStream().write(responseFrame(type, ByteArray(0)))
                    client.getOutputStream().flush()
                }
            }
        }

        /** Real TVs send zero reserve and checksum downstream; the client must accept that. */
        private fun responseFrame(
            type: Int,
            body: ByteArray,
        ): ByteArray {
            val frame = ByteBuffer.allocate(IbCodec.HEADER_SIZE + body.size)
            frame.putInt(IbConst.MAGIC)
            frame.putInt(body.size)
            frame.putInt(type)
            frame.putInt(0)
            frame.putInt(0)
            frame.put(body)
            return frame.array()
        }

        override fun close() {
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }
}
