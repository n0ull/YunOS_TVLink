package app.tvlink.cast

import app.tvlink.device.DeviceTarget
import app.tvlink.device.SelectionSnapshot
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * 显式断开后，在途建连不得复活控制通道、媒体服务或 UI。
 * 测试 scope 直接用 Dispatchers.IO（无 DI 框架），故抑制 InjectDispatcher。
 */
@Suppress("InjectDispatcher")
class CastFeatureDisconnectTest {
    private val server = ServerSocket(0, 0, InetAddress.getByName("127.0.0.1"))
    private val selected = SelectionSnapshot(1, DeviceTarget("127.0.0.1", projectionPort = server.localPort))
    private val accepted = LinkedBlockingQueue<Socket>()
    private val scopeOwner = SupervisorJob()
    private val scope = CoroutineScope(scopeOwner + Dispatchers.IO)

    @Volatile
    private var resolveMediaHost: () -> String = { "127.0.0.1" }
    private val cast = CastFeature(scope, mediaHost = { resolveMediaHost() }) {}

    private val acceptThread =
        thread(isDaemon = true) {
            val peers = mutableListOf<Socket>()
            try {
                while (!server.isClosed) {
                    val peer = server.accept()
                    peers.add(peer)
                    accepted.add(peer)
                }
            } catch (e: SocketException) {
                if (!server.isClosed) throw e
            } finally {
                peers.forEach { runCatching(it::close) }
            }
        }

    @AfterTest
    fun tearDown() {
        cast.destroy()
        scope.cancel()
        server.close()
        acceptThread.join(2000)
    }

    private fun awaitMediaServerStarted(): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            cast.state.value.mediaServerUrl
                .takeIf { it.isNotEmpty() }
                ?.let { return it }
            Thread.sleep(25)
        }
        fail("media server did not start after successful connect")
    }

    private fun awaitFailureCleanup() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            val state = cast.state.value
            if (state.mediaServerUrl.isEmpty() && state.ui is CastUiState.Unavailable) return
            Thread.sleep(25)
        }
        fail("failed reconnect did not clear cast state")
    }

    private fun killPublishedChannel() {
        val peer = assertNotNull(accepted.poll(5, TimeUnit.SECONDS), "Cast did not connect to the peer")
        peer.use {
            it.soTimeout = 5_000
            val firstRequest = it.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
            assertEquals("GET /server-info HTTP/1.1", firstRequest)
        }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (cast.isChannelAlive && System.nanoTime() < deadline) Thread.sleep(5)
        assertFalse(cast.isChannelAlive, "Cast did not observe the dead control channel")
    }

    /** Loopback refusal is expected; a timeout means the fixture is not exercising the intended failure branch. */
    private fun connectionRefused(port: Int): Boolean {
        try {
            Socket().use { it.connect(InetSocketAddress(server.inetAddress, port), 200) }
            return false
        } catch (_: ConnectException) {
            return true
        } catch (e: SocketTimeoutException) {
            fail("connection to port $port timed out instead of being refused", e)
        }
    }

    private fun assertListenerClosedEventually(port: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (connectionRefused(port)) return
            Thread.sleep(25)
        }
        fail("media listener on port $port still accepts connections")
    }

    @Test
    fun onDisconnectedWithInflightConnectLeavesNoGhostChannel() {
        cast.onSelectionChanged(selected)
        val oldMediaPort = URI(awaitMediaServerStarted()).port
        assertTrue(oldMediaPort > 0)
        killPublishedChannel()

        val readyToPublish = CountDownLatch(1)
        val releasePublication = CountDownLatch(1)
        cast.beforeControllerPublication = {
            readyToPublish.countDown()
            assertTrue(releasePublication.await(5, TimeUnit.SECONDS), "publication was not released")
        }
        try {
            cast.ensureAlive(selected)
            assertTrue(readyToPublish.await(5, TimeUnit.SECONDS), "successful connect did not reach publication")
            cast.onSelectionChanged(SelectionSnapshot(selectionId = 2))
        } finally {
            releasePublication.countDown()
        }

        awaitFailureCleanup()
        assertListenerClosedEventually(oldMediaPort)
        assertFalse(cast.isChannelAlive, "ghost cast channel survived onDisconnected")
        assertEquals("", cast.state.value.mediaServerUrl, "media server restarted after onDisconnected")
        assertTrue(cast.state.value.ui is CastUiState.Unavailable, "cast UI resurrected after onDisconnected")
    }

    @Test
    fun closingDuringLanLookupDoesNotReopenTheMediaListener() =
        runBlocking<Unit> {
            cast.onSelectionChanged(selected)
            val mediaPort = URI(awaitMediaServerStarted()).port
            val lookupStarted = CountDownLatch(1)
            val releaseLookup = CountDownLatch(1)
            resolveMediaHost = {
                lookupStarted.countDown()
                check(releaseLookup.await(5, TimeUnit.SECONDS))
                "127.0.0.1"
            }
            try {
                cast.onSelectionChanged(selected.copy(selectionId = 2))
                assertTrue(lookupStarted.await(5, TimeUnit.SECONDS), "replacement did not resolve its LAN address")
                assertListenerClosedEventually(mediaPort)
                cast.destroy()
                releaseLookup.countDown()
                scopeOwner.complete()
                withTimeout(5_000) { scopeOwner.join() }

                assertTrue(connectionRefused(mediaPort), "late address lookup restarted the listener")
                assertFalse(cast.isChannelAlive)
                assertEquals("", cast.state.value.mediaServerUrl)
            } finally {
                releaseLookup.countDown()
                cast.destroy()
                withTimeout(5_000) { cast.awaitStopped() }
            }
        }

    @Test
    fun connectFailureLeavesMediaServerStopped() {
        // M3 回归：先成功建连（媒体服务器运行、url 非空），再失败重连——
        // 失败分支必须停媒体服务器并清空 url/info，否则旧 registry 持续运行且
        // 陈旧 mediaServerUrl 绕过 file() 的 isEmpty() 守卫
        cast.onSelectionChanged(selected)
        val mediaPort = URI(awaitMediaServerStarted()).port
        assertTrue(mediaPort > 0)
        killPublishedChannel()

        server.close()
        assertTrue(connectionRefused(server.localPort), "fake cast service must refuse, not time out")
        cast.ensureAlive(selected)
        awaitFailureCleanup()

        assertEquals("", cast.state.value.mediaServerUrl, "stale mediaServerUrl survived failed reconnect")
        assertTrue(cast.state.value.ui is CastUiState.Unavailable)
        assertListenerClosedEventually(mediaPort)
    }
}
