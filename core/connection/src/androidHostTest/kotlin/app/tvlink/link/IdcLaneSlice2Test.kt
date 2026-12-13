package app.tvlink.link

import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcFrameReader
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

class IdcLaneSlice2Test {
    private val serialControl = SerialControlAccess()

    @Test
    fun firstConnectFailureSettlesAndIsNotRetriedAutomatically() {
        SwitchableTv(Mode.CLOSE_IMMEDIATELY).use { tv ->
            val clock = VirtualLinkClock()
            val retryScope = CoroutineScope(SupervisorJob())
            val selection =
                createDeviceSelection(ConnectionPorts(idc = tv.port, ib = unusedLocalPort()), clock, retryScope)
            try {
                serialControl.turn {
                    selection.select(DeviceSelection.Target(ip = "127.0.0.1"), serialControl) { }
                }
                awaitCondition { selection.state.phase == LanePhase.UNAVAILABLE }
                assertEquals(LaneFailure.FIRST_CONNECT_FAILED, selection.state.failure)
                assertEquals(1, tv.attempts.get())

                // Advance well past the 5 s first-retry delay; no automatic retry may fire.
                clock.advance(20_000L)
                Thread.sleep(50)

                assertEquals(1, tv.attempts.get())
                assertEquals(LanePhase.UNAVAILABLE, selection.state.phase)
            } finally {
                selection.close()
                retryScope.cancel()
            }
        }
    }

    @Test
    fun retryChecksTheSelectionIdBeforeDialing() {
        SwitchableTv(Mode.CLOSE_IMMEDIATELY).use { tv ->
            val selection = createDeviceSelection(ConnectionPorts(idc = tv.port, ib = unusedLocalPort()))
            try {
                serialControl.turn { selection.select(DeviceSelection.Target(ip = "127.0.0.1"), serialControl) { } }
                awaitCondition { selection.state.phase == LanePhase.UNAVAILABLE }
                val selectionId = selection.state.selectionId

                val (staleOutcome, _) =
                    serialControl.turn { selection.retry(selectionId + 1, serialControl) { } }
                assertEquals(RetryOutcome.STALE, staleOutcome)
                assertEquals(1, tv.attempts.get())

                tv.mode = Mode.LOGIN
                val (outcome, connecting) =
                    serialControl.turn { selection.retry(selectionId, serialControl) { } }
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
    fun retryWhileConnectingIsBusyAndDisconnectMakesItStale() {
        SwitchableTv(Mode.DELAYED_LOGIN).use { tv ->
            val selection = createDeviceSelection(ConnectionPorts(idc = tv.port, ib = unusedLocalPort()))
            try {
                serialControl.turn { selection.select(DeviceSelection.Target(ip = "127.0.0.1"), serialControl) { } }
                val selectionId = selection.state.selectionId

                val (outcome, _) = serialControl.turn { selection.retry(selectionId, serialControl) { } }
                assertEquals(RetryOutcome.BUSY, outcome)

                serialControl.turn { selection.disconnect() }
                val (afterDisconnect, _) = serialControl.turn { selection.retry(selectionId, serialControl) { } }
                assertEquals(RetryOutcome.STALE, afterDisconnect)
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun establishedSessionDropWaitsForRetryAndManualRetryReconnects() {
        SwitchableTv(Mode.LOGIN).use { tv ->
            val selection = createDeviceSelection(ConnectionPorts(idc = tv.port, ib = unusedLocalPort()))
            try {
                serialControl.turn { selection.select(DeviceSelection.Target(ip = "127.0.0.1"), serialControl) { } }
                awaitCondition { selection.state.phase == LanePhase.CONNECTED }
                val selectionId = selection.state.selectionId

                tv.dropConnections()
                awaitCondition { selection.state.phase == LanePhase.RETRYING }
                assertEquals(null, selection.state.failure)
                assertTrue(selection.state.retryAtMillis != null)

                val (outcome, _) = serialControl.turn { selection.retry(selectionId, serialControl) { } }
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
            val selection = createDeviceSelection(ConnectionPorts(idc = tv.port, ib = unusedLocalPort()))
            val published = mutableListOf<DeviceSelection.State>()
            try {
                val onChange: (DeviceSelection.State) -> Unit = { state ->
                    synchronized(published) { published += state }
                }
                val details = {
                    val updates = synchronized(published) { published.toList() }
                    "logins=${tv.logins.get()}, settled=${tv.settledCount.get()}, " +
                        "state=${selection.state}, updates=$updates"
                }

                fun select() =
                    serialControl.turn {
                        selection.select(DeviceSelection.Target(ip = "127.0.0.1"), serialControl, onChange)
                    }

                // Supersede two actual pending handshakes before allowing any TV to reply.
                select()
                awaitCondition(details) { tv.logins.get() == 1 }
                select()
                awaitCondition(details) { tv.logins.get() == 2 }
                val latest = select()
                awaitCondition(details) { tv.logins.get() == 3 }
                tv.releaseLogins.countDown()

                awaitCondition(details) {
                    synchronized(published) {
                        published.any { it.selectionId == latest.selectionId && it.phase == LanePhase.CONNECTED }
                    } && tv.settledCount.get() == 2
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

    private fun awaitCondition(
        details: () -> String = { "" },
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met within 5s: ${details()}" }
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
            val reader = IdcFrameReader(socket.getInputStream())
            reader.readFrame() ?: return
            if (mode == Mode.LOGIN) {
                val output = socket.getOutputStream()
                output.write(loginFrame())
                output.flush()
            }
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

        val logins = AtomicInteger()
        val releaseLogins = CountDownLatch(1)
        val settledCount = AtomicInteger()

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
                val reader = IdcFrameReader(socket.getInputStream())
                reader.readFrame() ?: return
                logins.incrementAndGet()
                releaseLogins.await()
                val output = socket.getOutputStream()
                output.write(loginFrame())
                output.flush()
                while (reader.readFrame() != null) {
                    // Discard session frames until the client goes away.
                }
            } catch (_: Exception) {
                // Client disconnect mid-test is an expected way for this loop to end.
            } finally {
                runCatching { socket.close() }
                settledCount.incrementAndGet()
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
            releaseLogins.countDown()
            runCatching { serverSocket.close() }
            thread.interrupt()
        }
    }
}
