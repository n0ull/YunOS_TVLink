package app.tvlink.device

import app.tvlink.application.AppStore
import app.tvlink.application.MoreSub
import app.tvlink.application.NavigationAction
import app.tvlink.apps.AppsReadiness
import app.tvlink.connection.ConnectionPorts
import app.tvlink.coordination.CloseReport
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.getLPString
import app.tvlink.proto.idc.lpStringSize
import app.tvlink.proto.idc.parseJsonObject
import app.tvlink.proto.idc.putLPString
import app.tvlink.screenshot.ImageRead
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.ScreenshotImages
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class ModuleSubscriptionTest {
    @Test
    fun consumersOwnSubscriptionsBeforeConnectionAndClearThemOnDisconnect() =
        runBlocking<Unit> {
            ModuleTv().use { tv ->
                val store = AppStore(ModuleTestImages, ports = ConnectionPorts(idc = tv.server.localPort))
                val settings = DongleSettingService(store.idcAccess, store.connectionChanges)
                val props = SysPropService(store.idcAccess, store.connectionChanges)
                try {
                    store.start()
                    store.choose(DeviceTarget("127.0.0.1"))
                    store.navigate(NavigationAction.OpenMore(MoreSub.APPS))
                    val dongle = withTimeout(3_000) { settings.view.first { it.info != null } }
                    assertEquals("test-firmware", dongle.info?.firmware)
                    val view = withTimeout(3_000) { store.view.first { it.apps.apps.isNotEmpty() } }
                    assertEquals(listOf("com.test.app"), view.apps.apps.map { it.packageName })
                    assertEquals(AppsReadiness.READY, view.apps.readiness)
                    assertEquals(true, props.getProp("ro.product.model", view.selection.selectionId))
                    val property = withTimeout(2_000) { props.state.first { it is PropertyQuery.Result } }
                    assertEquals(PropertyQuery.Result("ro.product.model", "correct"), property)
                    store.disconnect()
                    withTimeout(2_000) {
                        settings.view.first { it.module == null }
                        store.view.first { it.apps.apps.isEmpty() }
                        props.state.first { it == PropertyQuery.Idle }
                    }
                } finally {
                    props.destroy()
                    settings.destroy()
                    assertEquals(CloseReport.Closed, store.close())
                }
            }
        }
}

private class ModuleTv : AutoCloseable {
    val server = ServerSocket(0)
    private val clients = LinkedBlockingQueue<Socket>()
    private val writeLock = Any()
    private val acceptor =
        thread(isDaemon = true) {
            runCatching {
                val socket = server.accept()
                clients.add(socket)
                val input = DataInputStream(socket.getInputStream())
                read(input)
                write(
                    IdcConst.ID_LOGIN_RESP,
                    ByteBuffer
                        .allocate(12)
                        .putInt(0)
                        .putInt(4242)
                        .putInt(0)
                        .array(),
                )
                module(7, "com.yunos.idc.appstore")
                module(8, DongleSettingService.MODULE_NAME)
                while (!socket.isClosed) {
                    val frame = read(input)
                    if (frame.first == IdcConst.ID_CMD_SYSPROP_REQ) {
                        val id = parseJsonObject(ByteBuffer.wrap(frame.second).getLPString()).int("cmdReqID")
                        propertyResponse(id + 1, "late")
                        propertyResponse(id, "correct")
                    }
                    if (frame.first != IdcConst.ID_VCONN_DATA) continue
                    val body = ByteBuffer.wrap(frame.second)
                    val mid = body.getLPString()
                    if (mid == """{"mid":8}""") {
                        vconn(8, """{"messageType":"SysInfo","firmware":"test-firmware"}""".toByteArray())
                    } else if (mid == """{"mid":7}""") {
                        val type = body.int
                        val request = body.int
                        if (type == 40) rpmResponse(7, 41, "{}", request)
                        if (type ==
                            4
                        ) {
                            rpmResponse(
                                7,
                                5,
                                """{"isFinished":true,"apps":[{"packageName":"com.test.app"}]}""",
                                request,
                            )
                        }
                    }
                }
            }
        }

    private fun module(
        id: Int,
        name: String,
    ) {
        val json = """{"m_name":"$name","m_id":$id,"isOnline":true}"""
        val body = ByteBuffer.allocate(lpStringSize(json)).apply { putLPString(json) }
        write(IdcConst.ID_MODULE_AVAILABILITY, body.array())
    }

    private fun propertyResponse(
        id: Int,
        value: String,
    ) {
        val header = """{"cmdReqID":$id}"""
        val payload = """{"prop_key":"ro.product.model","prop_val":"$value"}"""
        val body = ByteBuffer.allocate(lpStringSize(header) + lpStringSize(payload))
        body.putLPString(header)
        body.putLPString(payload)
        write(IdcConst.ID_CMD_SYSPROP_RESP, body.array())
    }

    fun rpmResponse(
        mid: Int,
        type: Int,
        json: String,
        request: Int = 1,
    ) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        vconn(
            mid,
            ByteBuffer
                .allocate(8 + bytes.size)
                .putInt(type)
                .putInt(request)
                .put(bytes)
                .array(),
        )
    }

    private fun vconn(
        mid: Int,
        bytes: ByteArray,
    ) {
        val header = """{"mid":$mid}"""
        val body =
            ByteBuffer.allocate(lpStringSize(header) + bytes.size).apply {
                putLPString(header)
                put(bytes)
            }
        write(IdcConst.ID_VCONN_DATA, body.array())
    }

    private fun write(
        type: Int,
        body: ByteArray,
    ) {
        val socket = assertNotNull(clients.peek())
        val frame =
            ByteBuffer
                .allocate(IdcConst.HEADER_LEN + body.size)
                .putInt(IdcConst.MAGIC)
                .putInt(4242)
                .putInt(type)
                .putInt(IdcConst.HEADER_LEN + body.size)
                .put(body)
        synchronized(writeLock) {
            socket.getOutputStream().write(frame.array())
            socket.getOutputStream().flush()
        }
    }

    private fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val header = ByteBuffer.wrap(ByteArray(IdcConst.HEADER_LEN).also(input::readFully))
        header.int
        header.int
        val type = header.int
        return type to ByteArray(header.int - IdcConst.HEADER_LEN).also(input::readFully)
    }

    override fun close() {
        server.close()
        clients.forEach { runCatching { it.close() } }
        acceptor.join(TimeUnit.SECONDS.toMillis(2))
    }
}

private object ModuleTestImages : ScreenshotImages {
    override fun isDecodable(bytes: ByteArray): Boolean = bytes.isNotEmpty()

    override suspend fun save(image: ImageRead): ImageSaveResult = ImageSaveResult.Saved("unused")
}
