package app.tvlink.protocol

import java.io.InputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HandshakeDeadlineTest {
    @Test
    fun idcLoginCannotOutliveTheBudgetByDrippingBytes() {
        val body =
            ByteBuffer
                .allocate(12)
                .putInt(0)
                .putInt(777)
                .putInt(0)
                .array()
        val reply = IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, 777, body)
        withSlowReply(reply, readRequest = { IdcCodec.FrameReader(it).readFrame() }) { port ->
            IdcTransport("127.0.0.1", port).use { transport ->
                assertNull(transport.connectAndLogin(TIMEOUT_MS, IdcLoginType.NORMAL))
            }
        }
    }

    @Test
    fun ibHelloCannotOutliveTheBudgetByDrippingBytes() {
        val body = """{"ver":"3.29","sid":-310}""".toByteArray()
        val reply = IbCodec.encodeFrame(IbConst.RSP_MASK or IbConst.REQ_HELLO, body, reserve = 0, helloId = 0)
        withSlowReply(reply, readRequest = { IbCodec.FrameReader(it).readFrame() }) { port ->
            IbTransport("127.0.0.1", port).use { transport ->
                assertNull(transport.connect(TIMEOUT_MS))
            }
        }
    }

    private fun withSlowReply(
        reply: ByteArray,
        readRequest: (InputStream) -> Any?,
        connect: (Int) -> Unit,
    ) {
        ServerSocket(0).use { server ->
            val firstFragment = CountDownLatch(1)
            val peer =
                Thread({
                    runCatching {
                        server.accept().use connected@{ client ->
                            client.tcpNoDelay = true
                            client.soTimeout = 3_000
                            if (readRequest(client.getInputStream()) == null) return@connected
                            val output = client.getOutputStream()
                            // Each gap fits a read timeout, but the complete frame arrives 2.25 s after the first fragment.
                            for (index in 0 until 6) {
                                val start = index * reply.size / 6
                                val end = (index + 1) * reply.size / 6
                                if (index > 0) Thread.sleep(450)
                                output.write(reply, start, end - start)
                                output.flush()
                                firstFragment.countDown()
                            }
                            val input = client.getInputStream()
                            while (input.read() != -1) {
                                // Keep the established socket open until the transport finishes.
                            }
                        }
                    }
                }, "slow-handshake-tv").apply {
                    isDaemon = true
                    start()
                }
            try {
                val startedAt = System.nanoTime()
                connect(server.localPort)
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
                assertTrue(firstFragment.await(1, TimeUnit.SECONDS), "The peer never received the handshake request")
                assertTrue(elapsedMs < 2_000, "Handshake waited for the entire partial reply: ${elapsedMs}ms")
            } finally {
                peer.interrupt()
            }
        }
    }

    private companion object {
        const val TIMEOUT_MS = 1_200
    }
}
