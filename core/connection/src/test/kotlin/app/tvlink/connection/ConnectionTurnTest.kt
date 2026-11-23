package app.tvlink.connection

import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlLoop
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.ConnectionInput
import app.tvlink.device.DeviceSelection
import app.tvlink.device.DeviceTarget
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class ConnectionTurnTest {
    @Test
    fun networkStartsOnlyAfterCommitAndDomainEntriesRequireTheMatchingControlTurn() =
        runBlocking<Unit> {
            ServerSocket(0).use { server ->
                val accepted = CountDownLatch(1)
                val release = CountDownLatch(1)
                val acceptor =
                    thread(isDaemon = true) {
                        runCatching {
                            server.accept().use {
                                accepted.countDown()
                                release.await()
                            }
                        }
                    }
                val ibPeer = ServerSocket(0)
                val control = ControlLoop()
                val source =
                    DeviceSelection(
                        control.access,
                        { false },
                        ports = ConnectionPorts(idc = server.localPort, ib = ibPeer.localPort),
                    )
                try {
                    val choose = ConnectionInput.Choose(DeviceTarget("127.0.0.1"))
                    assertFailsWith<IllegalStateException> { source.handle(choose) }
                    val update =
                        control.turn {
                            val update = source.handle(choose)
                            assertEquals(
                                "127.0.0.1",
                                update.change.snapshot.target
                                    ?.ip,
                            )
                            assertNull(source.state.value.target)
                            assertFalse(accepted.await(100, TimeUnit.MILLISECONDS), "handle must not start the socket")
                            assertFailsWith<IllegalStateException> { source.handle(ConnectionInput.Disconnect) }
                            source.afterCommit(update)
                            source.afterCommit(update)
                            update
                        }
                    assertTrue(accepted.await(2, TimeUnit.SECONDS))
                    control.turn { assertFailsWith<IllegalStateException> { source.afterCommit(update) } }
                    source.beginClose()
                    control.turn { source.handle(ConnectionInput.Closing).also(source::afterCommit) }
                    assertEquals(CloseReport.Closed, source.close(SystemMonotonicClock.now() + 2_000))
                } finally {
                    release.countDown()
                    source.destroy()
                    server.close()
                    ibPeer.close()
                    acceptor.join(2_000)
                }
            }
        }
}
