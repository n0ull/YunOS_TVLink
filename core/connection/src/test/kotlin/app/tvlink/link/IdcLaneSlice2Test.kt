package app.tvlink.link

import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IdcLaneSlice2Test {
    private val immediateControl =
        object : ControlAccess {
            override fun <T> turn(block: () -> T): T = block()
        }

    @Test
    fun firstConnectFailureSettlesAndIsNotRetriedAutomatically() {
        SwitchableTv(Mode.CLOSE_IMMEDIATELY).use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.phase == LanePhase.UNAVAILABLE }
                assertEquals(LaneFailure.FIRST_CONNECT_FAILED, selection.state.failure)
                assertEquals(1, tv.attempts.get())

                Thread.sleep(400)

                assertEquals(1, tv.attempts.get())
                assertEquals(LanePhase.UNAVAILABLE, selection.state.phase)
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun retryChecksTheSelectionIdBeforeDialing() {
        SwitchableTv(Mode.CLOSE_IMMEDIATELY).use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.phase == LanePhase.UNAVAILABLE }
                val selectionId = selection.state.selectionId

                val (staleOutcome, _) = selection.retry(selectionId + 1, immediateControl) { }
                assertEquals(RetryOutcome.STALE, staleOutcome)
                Thread.sleep(200)
                assertEquals(1, tv.attempts.get())

                tv.mode = Mode.LOGIN
                val (outcome, connecting) = selection.retry(selectionId, immediateControl) { }
                assertEquals(RetryOutcome.STARTED, outcome)
                assertEquals(LanePhase.CONNECTING, connecting?.phase)
                awaitCondition { selection.state.phase == LanePhase.CONNECTED }
                assertEquals(2, tv.attempts.get())
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun retryWhileConnectingIsBusyAndLeaseEndsOnDisconnect() {
        SwitchableTv(Mode.DELAYED_LOGIN).use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                val selectionId = selection.state.selectionId
                assertTrue(selection.permits(selectionId))

                val (outcome, _) = selection.retry(selectionId, immediateControl) { }
                assertEquals(RetryOutcome.BUSY, outcome)

                selection.disconnect()
                assertFalse(selection.permits(selectionId))
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun establishedSessionDropWaitsForRetryAndManualRetryReconnects() {
        SwitchableTv(Mode.LOGIN).use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.phase == LanePhase.CONNECTED }
                val selectionId = selection.state.selectionId

                tv.dropConnections()
                awaitCondition { selection.state.phase == LanePhase.RETRYING }
                assertEquals(null, selection.state.failure)
                assertTrue(selection.state.retryAtMillis != null)

                val (outcome, _) = selection.retry(selectionId, immediateControl) { }
                assertEquals(RetryOutcome.STARTED, outcome)
                awaitCondition { selection.state.phase == LanePhase.CONNECTED }
                assertEquals(null, selection.state.retryAtMillis)
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun rapidReselectionSupersedesEarlierAttempts() {
        DelayedLoginTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val published = mutableListOf<DeviceSelection.State>()
            try {
                val onChange: (DeviceSelection.State) -> Unit = { state ->
                    synchronized(published) { published += state }
                }
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl, onChange)
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl, onChange)
                val latest = selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl, onChange)

                awaitCondition {
                    synchronized(published) {
                        published.any { it.selectionId == latest.selectionId && it.phase == LanePhase.CONNECTED }
                    }
                }
                assertEquals(LanePhase.CONNECTED, selection.state.phase)
                assertEquals(latest.selectionId, selection.state.selectionId)
                val connectedSelections =
                    synchronized(published) {
                        published.filter { it.phase == LanePhase.CONNECTED }.map { it.selectionId }
                    }
                assertEquals(listOf(latest.selectionId), connectedSelections.distinct())
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun inboundQuotaAdmitsFourFramesGlobally() {
        val quota = InboundQuota()
        assertTrue(quota.tryAcquire())
        assertTrue(quota.tryAcquire())
        assertTrue(quota.tryAcquire())
        assertTrue(quota.tryAcquire())
        assertFalse(quota.tryAcquire())
        quota.release()
        assertTrue(quota.tryAcquire())
        assertEquals(4, quota.inFlightCount())
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met within 5s" }
            Thread.sleep(10)
        }
    }

    private enum class Mode { CLOSE_IMMEDIATELY, LOGIN, DELAYED_LOGIN }

    /** Loopback TV whose per-connection behaviour the test can flip between attempts. */
    private class SwitchableTv(
        @Volatile var mode: Mode,
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        val attempts = AtomicInteger()

        @Volatile
        private var currentSocket: Socket? = null

        private val thread =
            Thread({ serve() }, "slice2-lane-tv").apply {
                isDaemon = true
                start()
            }

        fun dropConnections() {
            runCatching { currentSocket?.close() }
        }

        private fun serve() {
            while (true) {
                val socket =
                    try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        return
                    }
                attempts.incrementAndGet()
                currentSocket = socket
                try {
                    handleSession(socket)
                } catch (_: Exception) {
                    // Client disconnect mid-test is an expected way for this loop to end.
                } finally {
                    if (currentSocket === socket) currentSocket = null
                    runCatching { socket.close() }
                }
            }
        }

        private fun handleSession(socket: Socket) {
            if (mode == Mode.CLOSE_IMMEDIATELY) return
            val reader = IdcCodec.FrameReader(socket.getInputStream())
            reader.readFrame() ?: return
            if (mode == Mode.DELAYED_LOGIN) Thread.sleep(1500)
            socket.getOutputStream().write(loginFrame())
            socket.getOutputStream().flush()
            while (reader.readFrame() != null) {
                // Discard session frames until the client goes away.
            }
        }

        private fun loginFrame(): ByteArray {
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
            return IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, 777, body.array())
        }

        override fun close() {
            runCatching { serverSocket.close() }
            runCatching { currentSocket?.close() }
            thread.interrupt()
        }
    }

    /** Concurrent loopback TV: every connection gets its own delayed login answer. */
    private class DelayedLoginTv : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort

        private val thread =
            Thread({ serve() }, "slice2-delayed-tv").apply {
                isDaemon = true
                start()
            }

        private fun serve() {
            while (true) {
                val socket =
                    try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        return
                    }
                Thread({ handle(socket) }, "slice2-delayed-session").apply {
                    isDaemon = true
                    start()
                }
            }
        }

        private fun handle(socket: Socket) {
            try {
                val reader = IdcCodec.FrameReader(socket.getInputStream())
                reader.readFrame() ?: return
                Thread.sleep(600)
                socket.getOutputStream().write(loginFrame())
                socket.getOutputStream().flush()
                while (reader.readFrame() != null) {
                    // Discard session frames until the client goes away.
                }
            } catch (_: Exception) {
                // Client disconnect mid-test is an expected way for this loop to end.
            } finally {
                runCatching { socket.close() }
            }
        }

        private fun loginFrame(): ByteArray {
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
            return IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, 777, body.array())
        }

        override fun close() {
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }
}
