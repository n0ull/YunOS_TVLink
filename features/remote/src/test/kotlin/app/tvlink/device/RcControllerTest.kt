package app.tvlink.device

import app.tvlink.connection.ConnectionDriver
import app.tvlink.connection.IbWriterAdmission
import app.tvlink.coordination.MonotonicClock
import app.tvlink.proto.ib.IbConst
import app.tvlink.proto.ib.RcKey
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first

class RcControllerTest {
    // Complete receipts on the writer thread before the next admission checks its budget.
    @Suppress("InjectDispatcher")
    private val completionDispatcher = Dispatchers.Unconfined

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())

    @Volatile
    private var client: Socket? = null

    private val idcHandshakeStall = ServerSocket(0)

    private val receivedFrames = LinkedBlockingQueue<IbFrame>()

    private val serverThread =
        thread(isDaemon = true) {
            runCatching {
                val socket = server.accept()
                client = socket
                val input = DataInputStream(socket.getInputStream())
                receivedFrames.put(readFrame(input))
                writeHelloResponse(socket)
                receivedFrames.put(readFrame(input)) // MODULEINFO
                receivedFrames.put(readFrame(input)) // initial CHANGETYPE
                writeCurrentApp(socket)
                while (true) receivedFrames.put(readFrame(input))
            }
        }

    @AfterTest
    fun tearDown() {
        runCatching { client?.close() }
        server.close()
        idcHandshakeStall.close()
        serverThread.join(2_000)
    }

    @Test
    fun ibAcceptanceDoesNotWaitForIdcHandshake() {
        val driver = ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort)
        val selection = driver.source
        val remote =
            RcController(
                selection.idcAccess,
                selection.ibAccess,
                selection.changes,
                permitsTarget = selection::permitsTarget,
            )
        val installationReady = CountDownLatch(1)
        val releaseInstallation = CountDownLatch(1)
        remote.beforeChannelInstallation = {
            installationReady.countDown()
            releaseInstallation.await(5, TimeUnit.SECONDS)
        }
        try {
            driver.select(DeviceTarget(ip = "127.0.0.1"))

            assertTrue(installationReady.await(5, TimeUnit.SECONDS), "channel installation was not reached")
            val currentAppDeadline = System.currentTimeMillis() + 5_000
            while (remote.state.value.currentApp == null && System.currentTimeMillis() < currentAppDeadline) {
                Thread.sleep(25)
            }
            assertEquals("com.test.app", remote.state.value.currentApp, "early currentApp event was dropped")
            releaseInstallation.countDown()

            val deadline = System.currentTimeMillis() + 5_000
            while (!remote.state.value.isIbReady && System.currentTimeMillis() < deadline) Thread.sleep(25)

            assertTrue(remote.state.value.isIbReady, "IB-only target did not establish IB")
            assertEquals(
                "127.0.0.1",
                selection.state.value.target
                    ?.ip,
            )
            assertEquals(ChannelPhase.CONNECTING, selection.state.value.idc.phase)
            assertNull(selection.changes.value.context.session)
            assertEquals(selection.state.value.selectionId, remote.state.value.selectionId)
            assertEquals(RemoteMode.KEYPAD, remote.state.value.mode)

            assertEquals(IbConst.REQ_HELLO, nextFrame().type)
            assertEquals(IbConst.REQ_MODULEINFO, nextFrame().type)
            val initialChangeType = nextFrame()
            assertEquals(IbConst.REQ_CHANGETYPE, initialChangeType.type)
            assertEquals("[${IbConst.CHANGETYPE_DEFAULT}]", initialChangeType.body.toString(Charsets.UTF_8))

            remote.setMode(RemoteMode.JOYSTICK, selection.state.value.selectionId)
            val modeDeadline = System.currentTimeMillis() + 2_000
            while (remote.state.value.mode != RemoteMode.JOYSTICK &&
                System.currentTimeMillis() < modeDeadline
            ) {
                Thread.sleep(10)
            }
            assertEquals(RemoteMode.JOYSTICK, remote.state.value.mode)
            val joystickChangeType = nextFrame()
            assertEquals(IbConst.REQ_CHANGETYPE, joystickChangeType.type)
            assertEquals("[${IbConst.CHANGETYPE_JOYSTICK}]", joystickChangeType.body.toString(Charsets.UTF_8))
        } finally {
            releaseInstallation.countDown()
            remote.destroy()
            driver.destroy()
        }
    }

    @Test
    fun blockedWriterCoalescesSamplesAndStillSendsRecenter() {
        val driver = ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort)
        val remote =
            RcController(
                driver.source.idcAccess,
                driver.source.ibAccess,
                driver.source.changes,
                completionDispatcher,
                permitsTarget = driver.source::permitsTarget,
            )
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        try {
            startJoystick(driver, remote)
            val input = remote.state.value.input
            driver.beforeIbWrite {
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
            }
            assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(input, axes(230)))
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS))
            for (value in 180..187) {
                assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(input, axes(value)))
            }
            assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(input, GamepadAxes(), isRelease = true))
            releaseWriter.countDown()

            assertTrue(nextFrame().body.toString(Charsets.UTF_8).contains("\"value\":230"))
            assertTrue(nextFrame().body.toString(Charsets.UTF_8).contains("\"value\":187"))
            assertEquals(4, Regex("\"value\":128").findAll(nextFrame().body.toString(Charsets.UTF_8)).count())
            assertEquals(input.session, driver.source.changes.value.ib.session)
        } finally {
            releaseWriter.countDown()
            remote.destroy()
            driver.destroy()
        }
    }

    @Test
    fun modeIsPublishedOnlyAfterOldSamplesNeutralAndModeWereWritten() {
        val driver = ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort)
        val remote =
            RcController(
                driver.source.idcAccess,
                driver.source.ibAccess,
                driver.source.changes,
                completionDispatcher,
                permitsTarget = driver.source::permitsTarget,
            )
        val writerEntered = CountDownLatch(1)
        val releaseWriter = CountDownLatch(1)
        try {
            startJoystick(driver, remote)
            val input = remote.state.value.input
            driver.beforeIbWrite {
                writerEntered.countDown()
                releaseWriter.await(5, TimeUnit.SECONDS)
            }
            assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(input, axes(220)))
            assertTrue(writerEntered.await(5, TimeUnit.SECONDS))
            assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(input, axes(210)))
            assertEquals(RemoteAdmission.ACCEPTED, remote.setMode(RemoteMode.KEYPAD, input.selectionId))
            assertEquals(RemoteMode.JOYSTICK, remote.state.value.mode)
            assertTrue(remote.state.value.isModeChanging)
            assertEquals(RemoteAdmission.STALE, remote.joystick(input, axes(255)))

            releaseWriter.countDown()
            val frames = List(4) { nextFrame() }
            assertEquals(
                listOf(
                    IbConst.PROTO_JOYSTICK,
                    IbConst.PROTO_JOYSTICK,
                    IbConst.PROTO_JOYSTICK,
                    IbConst.REQ_CHANGETYPE,
                ),
                frames.map {
                    it.type
                },
            )
            assertTrue(frames[0].body.toString(Charsets.UTF_8).contains("\"value\":220"))
            assertTrue(frames[1].body.toString(Charsets.UTF_8).contains("\"value\":210"))
            assertEquals(4, Regex("\"value\":128").findAll(frames[2].body.toString(Charsets.UTF_8)).count())
            assertEquals("[${IbConst.CHANGETYPE_DEFAULT}]", frames[3].body.toString(Charsets.UTF_8))
            awaitCondition { remote.state.value.mode == RemoteMode.KEYPAD }
            assertTrue(!remote.state.value.isModeChanging)
        } finally {
            releaseWriter.countDown()
            remote.destroy()
            driver.destroy()
        }
    }

    @Test
    fun backgroundSealsOldGestureAndSendsNeutralWithoutResumingIt() {
        val driver = ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort)
        val remote =
            RcController(
                driver.source.idcAccess,
                driver.source.ibAccess,
                driver.source.changes,
                completionDispatcher,
                permitsTarget = driver.source::permitsTarget,
            )
        try {
            startJoystick(driver, remote)
            val input = remote.state.value.input
            assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(input, axes(200)))
            nextFrame()
            remote.setForeground(false)
            val neutral = nextFrame()
            assertEquals(4, Regex("\"value\":128").findAll(neutral.body.toString(Charsets.UTF_8)).count())
            assertEquals(RemoteAdmission.STALE, remote.joystick(input, axes(255)))
            remote.setForeground(true)
            awaitCondition { !remote.state.value.isModeChanging }
            assertEquals(RemoteAdmission.STALE, remote.joystick(input, axes(255)))
            assertTrue(receivedFrames.isEmpty())
            assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(remote.state.value.input, axes(180)))
            assertTrue(nextFrame().body.toString(Charsets.UTF_8).contains("\"value\":180"))
        } finally {
            remote.destroy()
            driver.destroy()
        }
    }

    @Test
    fun backgroundDuringModeConfigurationInvalidatesTheCapturedInput() {
        val driver = ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort)
        val remote =
            RcController(
                driver.source.idcAccess,
                driver.source.ibAccess,
                driver.source.changes,
                completionDispatcher,
                permitsTarget = driver.source::permitsTarget,
            )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            driver.select(DeviceTarget("127.0.0.1"))
            awaitCondition { remote.state.value.isIbReady }
            repeat(3) { nextFrame() }
            driver.beforeIbWrite {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertEquals(RemoteAdmission.ACCEPTED, remote.setMode(RemoteMode.JOYSTICK, remote.state.value.selectionId))
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            val beforeBackground = remote.state.value.input
            remote.setForeground(false)
            release.countDown()
            assertEquals(IbConst.REQ_CHANGETYPE, nextFrame().type)
            awaitCondition { !remote.state.value.isModeChanging && remote.state.value.mode == RemoteMode.JOYSTICK }
            remote.setForeground(true)
            assertEquals(RemoteAdmission.STALE, remote.joystick(beforeBackground, axes(255)))
            assertTrue(receivedFrames.isEmpty(), "resuming must not revive callbacks from before backgrounding")
        } finally {
            release.countDown()
            remote.destroy()
            driver.destroy()
        }
    }

    @Test
    fun partiallyWrittenClickIsReportedAsUnconfirmedInsteadOfNotSent() {
        val executor = Executors.newSingleThreadExecutor()
        val dispatcher = executor.asCoroutineDispatcher()
        val driver =
            ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort, dispatcher = dispatcher)
        val remote =
            RcController(
                driver.source.idcAccess,
                driver.source.ibAccess,
                driver.source.changes,
                completionDispatcher,
                permitsTarget = driver.source::permitsTarget,
            )
        val actorEntered = CountDownLatch(1)
        val releaseActor = CountDownLatch(1)
        try {
            driver.select(DeviceTarget("127.0.0.1"))
            awaitCondition { remote.state.value.isIbReady }
            repeat(3) { nextFrame() }
            executor.execute {
                actorEntered.countDown()
                releaseActor.await(5, TimeUnit.SECONDS)
            }
            assertTrue(actorEntered.await(2, TimeUnit.SECONDS))
            val frames =
                java.util.concurrent.atomic
                    .AtomicInteger()
            driver.beforeIbWrite {
                if (frames.incrementAndGet() ==
                    2
                ) {
                    throw java.io.IOException("injected partial click")
                }
            }
            assertEquals(RemoteAdmission.ACCEPTED, remote.keyClick(RcKey.OK, remote.state.value.selectionId))
            assertEquals("[1,28,0,0,1]", nextFrame().body.toString(Charsets.UTF_8))
            awaitCondition {
                remote.state.value.failure
                    ?.reason == RemoteFailureReason.UNCONFIRMED
            }
        } finally {
            releaseActor.countDown()
            remote.destroy()
            driver.destroy()
            dispatcher.close()
        }
    }

    @Test
    fun busyWriterBudgetRejectsInputWithoutEndingTheIbSession() {
        val driver = ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort)
        val remote =
            RcController(
                driver.source.idcAccess,
                driver.source.ibAccess,
                driver.source.changes,
                completionDispatcher,
                permitsTarget = driver.source::permitsTarget,
            )
        try {
            driver.select(DeviceTarget("127.0.0.1"))
            awaitCondition { remote.state.value.isIbReady }
            repeat(3) { nextFrame() }
            val session = checkNotNull(driver.source.changes.value.ib.session)
            val reservations =
                List(8) { assertIs<IbWriterAdmission.Created>(driver.source.ibAccess.writer(session)).writer }

            val input = remote.state.value.input
            assertEquals(RemoteAdmission.BUSY, remote.mouseMove(input, 1, 1))
            reservations.forEach { it.revoke() }
            assertEquals(RemoteAdmission.ACCEPTED, remote.mouseMove(input, 2, 3))
            assertEquals("[2,0,2,3,0]", nextFrame().body.toString(Charsets.UTF_8))
            assertEquals(session, driver.source.changes.value.ib.session)
        } finally {
            remote.destroy()
            driver.destroy()
        }
    }

    @Test
    fun requiredNeutralThatMissesItsDeadlineEndsTheOldIb() {
        val clock = RemoteTestClock()
        val driver = ConnectionDriver(idcPort = idcHandshakeStall.localPort, ibPort = server.localPort, clock = clock)
        val remote =
            RcController(
                driver.source.idcAccess,
                driver.source.ibAccess,
                driver.source.changes,
                completionDispatcher,
                clock,
                permitsTarget = driver.source::permitsTarget,
            )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            startJoystick(driver, remote)
            val input = remote.state.value.input
            assertEquals(RemoteAdmission.ACCEPTED, remote.joystick(input, axes(210)))
            assertEquals(IbConst.PROTO_JOYSTICK, nextFrame().type)
            driver.beforeIbWrite {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
            assertEquals(RemoteAdmission.ACCEPTED, remote.setMode(RemoteMode.KEYPAD, input.selectionId))
            assertTrue(entered.await(5, TimeUnit.SECONDS))

            clock.time.value = 3_000
            awaitCondition { driver.source.changes.value.ib.session == null }
            awaitCondition { remote.state.value.failure != null }
            assertEquals(
                RemoteFailureReason.UNCONFIRMED,
                remote.state.value.failure
                    ?.reason,
            )
            assertEquals(RemoteMode.JOYSTICK, remote.state.value.mode)
            assertTrue(receivedFrames.isEmpty())
        } finally {
            release.countDown()
            remote.destroy()
            driver.destroy()
        }
    }

    private fun axes(value: Int) = GamepadAxes(leftX = 2f * value / 255 - 1)

    private fun startJoystick(
        driver: ConnectionDriver,
        remote: RcController,
    ) {
        driver.select(DeviceTarget("127.0.0.1"))
        awaitCondition { remote.state.value.isIbReady }
        repeat(3) { nextFrame() }
        assertEquals(
            RemoteAdmission.ACCEPTED,
            remote.setMode(RemoteMode.JOYSTICK, driver.source.state.value.selectionId),
        )
        assertEquals(IbConst.REQ_CHANGETYPE, nextFrame().type)
        awaitCondition { remote.state.value.mode == RemoteMode.JOYSTICK }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue(condition(), "expected observable state did not arrive")
    }

    private fun nextFrame(): IbFrame =
        receivedFrames.poll(5, TimeUnit.SECONDS) ?: error("fake TV did not receive the expected IB frame")

    private fun readFrame(input: DataInputStream): IbFrame {
        val header = ByteArray(20)
        input.readFully(header)
        val buffer = ByteBuffer.wrap(header)
        check(buffer.int == IbConst.MAGIC)
        val size = buffer.int
        val type = buffer.int
        buffer.int
        buffer.int
        val body = ByteArray(size)
        input.readFully(body)
        return IbFrame(type, body)
    }

    private data class IbFrame(
        val type: Int,
        val body: ByteArray,
    )

    private fun writeHelloResponse(socket: Socket) {
        val body = """{"sid":123,"ver":"3.29"}""".toByteArray(Charsets.UTF_8)
        val reserve = 7
        val frame = ByteBuffer.allocate(20 + body.size)
        frame.putInt(IbConst.MAGIC)
        frame.putInt(body.size)
        frame.putInt(IbConst.RSP_MASK or IbConst.REQ_HELLO)
        frame.putInt(reserve)
        frame.putInt(body.size + reserve)
        frame.put(body)
        socket.getOutputStream().write(frame.array())
        socket.getOutputStream().flush()
    }

    private fun writeCurrentApp(socket: Socket) {
        val body = """{"cur_app":"com.test.app"}""".toByteArray(Charsets.UTF_8)
        val frame = ByteBuffer.allocate(20 + body.size)
        frame.putInt(IbConst.MAGIC)
        frame.putInt(body.size)
        frame.putInt(IbConst.PROTO_CURRENTAPP)
        frame.putInt(0)
        frame.putInt(0)
        frame.put(body)
        socket.getOutputStream().write(frame.array())
        socket.getOutputStream().flush()
    }
}

internal class RemoteTestClock : MonotonicClock {
    val time = MutableStateFlow(0L)

    override fun now(): Long = time.value

    override suspend fun waitUntil(deadline: Long) {
        time.first { it >= deadline }
    }
}
