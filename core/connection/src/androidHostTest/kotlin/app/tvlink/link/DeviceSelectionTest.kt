package app.tvlink.link

import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcFrameReader
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeviceSelectionTest {
    /** Blocks the IDC handshake publish turn until released, so a disconnect can win the race deterministically. */
    private class GatingControlAccess : SerialControlAccess() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = CountDownLatch(1)
        private val gateArmed = AtomicBoolean(true)

        override fun <T> turn(block: () -> T): T {
            val shouldGate = Thread.currentThread().name == "link-idc" && gateArmed.compareAndSet(true, false)
            if (shouldGate) {
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS)) { "test never released the turn gate" }
                return try {
                    super.turn(block)
                } finally {
                    exited.countDown()
                }
            }
            return super.turn(block)
        }
    }

    @Test
    fun staleConnectedIsNotPublishedWhenDisconnectWinsTheTurn() {
        LoopbackTv(responseDelayMs = 0).use { tv ->
            val selection = createDeviceSelection(ConnectionPorts(idc = tv.port, ib = unusedLocalPort()))
            val gate = GatingControlAccess()
            val published = mutableListOf<DeviceSelection.State>()
            try {
                gate.turn {
                    selection.select(DeviceSelection.Target(ip = "127.0.0.1"), gate) { state ->
                        synchronized(published) { published += state }
                    }
                }
                // Handshake result is ready on link-idc, blocked before entering the serial turn.
                assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
                gate.turn { selection.disconnect() }
                gate.release.countDown()
                assertTrue(gate.exited.await(5, TimeUnit.SECONDS))

                val publishedStates = synchronized(published) { published.toList() }
                assertTrue(publishedStates.none { it.phase == LanePhase.CONNECTED })
                assertEquals(LanePhase.IDLE, selection.state.phase)
            } finally {
                gate.release.countDown()
                selection.close()
            }
        }
    }

    @Test
    fun effectiveRouteTracksTheAcceptedIdcSessionAndDiesWithIt() {
        LoopbackTv(responseDelayMs = 0).use { tv ->
            val selection = createDeviceSelection(ConnectionPorts(idc = tv.port, ib = unusedLocalPort()))
            val control = SerialControlAccess()
            try {
                assertEquals(null, selection.effectiveRoute())
                control.turn { selection.select(DeviceSelection.Target(ip = "127.0.0.1"), control) { } }
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (selection.state.phase != LanePhase.CONNECTED && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                assertEquals(LanePhase.CONNECTED, selection.state.phase)
                val route = selection.effectiveRoute()
                assertTrue(route != null)
                assertEquals(selection.state.selectionId, route.selectionId)
                assertEquals(selection.state.idcSessionId, route.idcSessionId)
                assertEquals("127.0.0.1", route.targetIp)
                assertEquals("127.0.0.1", route.localHost)
                assertEquals("127.0.0.1", route.remoteHost)
                assertFalse(route.isIpv6)
                assertEquals(route.localHost, route.localBindHost)
                assertEquals(route.remoteHost, route.remoteDialHost)

                control.turn { selection.disconnect() }
                assertEquals(null, selection.effectiveRoute())
            } finally {
                selection.close()
            }
        }
    }

    private class LoopbackTv(
        private val responseDelayMs: Long,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val stopped = AtomicBoolean(false)
        private val thread =
            Thread({ serve() }, "link-loopback-tv").apply {
                isDaemon = true
                start()
            }

        private fun serve() {
            try {
                val socket = serverSocket.accept()
                socket.use { client ->
                    val reader = IdcFrameReader(client.getInputStream())
                    reader.readFrame() ?: return
                    if (responseDelayMs > 0) Thread.sleep(responseDelayMs)
                    val json =
                        """{"dev_name":"客厅电视","dev_model":"M638_ALI","dev_uuid":"uuid-1",""" +
                            """"dev_os":"","dev_os_ver":"","dev_ddhparamkeys":[]}"""
                    val jsonBytes = json.toByteArray(Charsets.UTF_8)
                    val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size)
                    body.putInt(1)
                    body.putInt(777)
                    body.putInt(0)
                    body.putInt(jsonBytes.size)
                    body.put(jsonBytes)
                    val frame = IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, 777, body.array())
                    client.getOutputStream().write(frame)
                    client.getOutputStream().flush()
                    reader.readFrame()
                }
            } catch (_: Exception) {
                // Client disconnect mid-test is an expected way for this loop to end.
            }
        }

        override fun close() {
            stopped.set(true)
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }
}
