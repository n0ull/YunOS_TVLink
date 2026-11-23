package app.tvlink.ui

import app.tvlink.application.AppStore
import app.tvlink.connection.ConnectionPorts
import app.tvlink.device.ChannelPhase
import app.tvlink.device.DeviceTarget
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.lpBytesSize
import app.tvlink.proto.idc.lpStringSize
import app.tvlink.proto.idc.putLPBytes
import app.tvlink.proto.idc.putLPString
import app.tvlink.screenshot.CaptureProgress
import app.tvlink.screenshot.ImageRead
import app.tvlink.screenshot.ImageReadAdmission
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.ScreenshotAction
import app.tvlink.screenshot.ScreenshotImages
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * 截屏僵尸连接自愈回归(用户真机:截屏偶发失败,重启应用后正常)。
 * 链路:WiFi 抖动 → TCP 半开(心跳最坏 ~60s 判死) → 截图请求静默消失 →
 * 用户在判死窗口内反复失败只能重启。修复:应答超时主动 ping 探活,
 * 无 ACK 立即断开走自动重连,全程 ~15-20s 自愈。
 * 测试 scope 直接用 Dispatchers（无 DI 框架），故抑制 InjectDispatcher。
 */
@Suppress("InjectDispatcher")
class ShotFeatureZombieTest {
    private val server = ServerSocket(0)
    private val ibPeer = ServerSocket(0)
    private val alive = AtomicBoolean(true)
    private val socks = CopyOnWriteArrayList<Socket>()
    private val screenshotRequests = AtomicInteger(0)
    private val firstScreenshotReq = CountDownLatch(1)
    private val secondScreenshotReq = CountDownLatch(1)
    private val pingSeen = CountDownLatch(1)
    private val expectedJpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xD9.toByte())

    @AfterTest
    fun tearDown() {
        server.close()
        ibPeer.close()
        socks.forEach { runCatching { it.close() } }
    }

    /** 假 TV:每个连接回 LoginResp + 心跳回声;[alive]=false 时完全静默(半开僵尸)。 */
    private fun serve() {
        thread(isDaemon = true) {
            while (true) {
                val s =
                    try {
                        server.accept()
                    } catch (_: Exception) {
                        return@thread
                    }
                socks.add(s)
                thread(isDaemon = true) { serveConn(s) }
            }
        }
    }

    private fun serveConn(s: Socket) {
        runCatching {
            val inp = DataInputStream(s.getInputStream())
            while (true) {
                val header = ByteArray(IdcConst.HEADER_LEN)
                inp.readFully(header)
                val hb = ByteBuffer.wrap(header)
                hb.int // magic
                hb.int // key
                val packetId = hb.int
                val total = hb.int
                val body = ByteArray(total - IdcConst.HEADER_LEN)
                if (body.isNotEmpty()) inp.readFully(body)
                if (packetId == IdcConst.ID_CMD_SCREENSHOT_REQ) recordScreenshotRequest()
                if (!alive.get()) {
                    if (packetId == IdcConst.ID_HEARTBEAT) pingSeen.countDown()
                    continue // 静默丢弃,模拟半开僵尸；请求计数仍在静默前完成
                }
                when (packetId) {
                    IdcConst.ID_LOGIN_REQ -> writeLoginResp(s)
                    IdcConst.ID_HEARTBEAT -> writeHeartbeatResp(s, header, body, total)
                    IdcConst.ID_CMD_SCREENSHOT_RESP -> Unit
                    IdcConst.ID_CMD_SCREENSHOT_REQ -> writeScreenshotResp(s)
                }
                s.getOutputStream().flush()
            }
        }
    }

    private fun recordScreenshotRequest() {
        when (screenshotRequests.incrementAndGet()) {
            1 -> firstScreenshotReq.countDown()
            2 -> secondScreenshotReq.countDown()
        }
    }

    private fun writeLoginResp(s: Socket) {
        val resp = ByteBuffer.allocate(IdcConst.HEADER_LEN + 12)
        resp.putInt(IdcConst.MAGIC)
        resp.putInt(IdcConst.UNASSIGNED_KEY)
        resp.putInt(IdcConst.ID_LOGIN_RESP)
        resp.putInt(IdcConst.HEADER_LEN + 12)
        resp.putInt(IdcConst.SCREENSHOT_MIN_RCS_VERSION)
        resp.putInt(4242)
        resp.putInt(0)
        s.getOutputStream().write(resp.array())
    }

    private fun writeHeartbeatResp(
        s: Socket,
        header: ByteArray,
        body: ByteArray,
        total: Int,
    ) {
        val resp = ByteBuffer.allocate(total)
        resp.put(header)
        resp.put(body)
        s.getOutputStream().write(resp.array())
    }

    private fun writeScreenshotResp(s: Socket) {
        val cmd = """{"cmdReqID":1}"""
        val dummy = """{"dummy":0}"""
        val bodySize = lpStringSize(cmd) + lpStringSize(dummy) + lpBytesSize(expectedJpeg)
        val body = ByteBuffer.allocate(bodySize)
        body.putLPString(cmd)
        body.putLPString(dummy)
        body.putLPBytes(expectedJpeg)
        val resp = ByteBuffer.allocate(IdcConst.HEADER_LEN + bodySize)
        resp.putInt(IdcConst.MAGIC)
        resp.putInt(IdcConst.UNASSIGNED_KEY)
        resp.putInt(IdcConst.ID_CMD_SCREENSHOT_RESP)
        resp.putInt(IdcConst.HEADER_LEN + bodySize)
        resp.put(body.array())
        s.getOutputStream().write(resp.array())
    }

    @Test
    fun screenshotTimeoutKillsZombieAndReconnects() {
        serve()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store =
            AppStore(
                ShotFeatureZombieTestImages,
                ports = ConnectionPorts(idc = server.localPort, ib = ibPeer.localPort),
            ).also { it.start() }
        try {
            store.choose(DeviceTarget(ip = "127.0.0.1"))
            var waited = 0L
            while (store.view.value.selection.idc.phase != ChannelPhase.READY && waited < 10_000) {
                Thread.sleep(100)
                waited += 100
            }
            assertTrue(store.view.value.selection.idc.phase == ChannelPhase.READY, "connect failed")

            alive.set(false) // 僵尸化:对端完整读取并识别请求，但保持静默
            store.dispatch(ScreenshotAction.Capture(store.view.value.selection.selectionId))
            assertTrue(
                firstScreenshotReq.await(2, TimeUnit.SECONDS),
                "first ScreenShotReq never reached the fake TV (send path missing)",
            )
            assertTrue(store.view.value.screenshot.capture is CaptureProgress.Running)

            // 10s 截图超时后必须真的发出 ping；静默假 TV 不应答，随后判死断开。
            assertTrue(pingSeen.await(15, TimeUnit.SECONDS), "screenshot timeout did not send a ping")
            var hasDisconnect = false
            waited = 0L
            while (waited < 20_000) {
                if (store.connectionChanges.value.context.session == null) {
                    hasDisconnect = true
                    break
                }
                Thread.sleep(200)
                waited += 200
            }
            assertTrue(hasDisconnect, "zombie connection was never dropped (ping path missing)")

            // 网络恢复 → 自动重连(5s 首重试 + 建连)应恢复 CONNECTED
            alive.set(true)
            waited = 0L
            var isRecovered = false
            while (waited < 15_000) {
                if (store.view.value.selection.idc.phase == ChannelPhase.READY) {
                    isRecovered = true
                    break
                }
                Thread.sleep(200)
                waited += 200
            }
            assertTrue(isRecovered, "no auto-reconnect after zombie kill")

            store.dispatch(ScreenshotAction.Capture(store.view.value.selection.selectionId))
            assertTrue(secondScreenshotReq.await(2, TimeUnit.SECONDS), "second ScreenShotReq was not sent")
            waited = 0L
            while (store.view.value.screenshot.latest == null && waited < 5_000) {
                Thread.sleep(25)
                waited += 25
            }
            val image = assertNotNull(store.view.value.screenshot.latest)
            val read = assertIs<ImageReadAdmission.Acquired>(store.acquireImage(image.ref)).read
            val jpeg = read.use { it.openStream().use { stream -> stream.readBytes() } }
            assertContentEquals(expectedJpeg, jpeg)
        } finally {
            runBlocking { store.close() }
            scope.cancel()
        }
    }
}

private object ShotFeatureZombieTestImages : ScreenshotImages {
    override fun isDecodable(bytes: ByteArray): Boolean = bytes.isNotEmpty()

    override suspend fun save(image: ImageRead): ImageSaveResult = ImageSaveResult.Saved("saved")
}
