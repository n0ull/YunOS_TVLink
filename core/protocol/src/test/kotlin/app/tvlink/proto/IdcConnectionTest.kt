package app.tvlink.proto

import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.ImeAction
import app.tvlink.proto.idc.ImeStartInput
import app.tvlink.proto.idc.LoginReq
import app.tvlink.proto.idc.OpCmdKey
import app.tvlink.proto.idc.ScreenShotReq
import app.tvlink.proto.idc.ScreenShotResp
import app.tvlink.proto.idc.SysPropReq
import app.tvlink.proto.idc.SysPropResp
import app.tvlink.proto.idc.getLPString
import app.tvlink.proto.idc.lpBytesSize
import app.tvlink.proto.idc.lpStringSize
import app.tvlink.proto.idc.putLPBytes
import app.tvlink.proto.idc.putLPString
import java.io.DataInputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Loopback fake TV: verifies send() writes frames asynchronously (off the caller thread)
 * with the session connKey applied, FIFO order preserved, and no crash after close().
 */
class IdcConnectionTest {
    private data class Frame(
        val id: Int,
        val key: Int,
        val body: ByteArray,
    )

    private val connKey = 4242
    private val server = ServerSocket(0)
    private val received = ArrayBlockingQueue<Frame>(4)

    private val serverThread =
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { sock ->
                    sock.soTimeout = 5000
                    val inp = DataInputStream(sock.getInputStream())
                    val out = sock.getOutputStream()
                    readFrame(inp) // LoginReq
                    out.write(loginRespFrame())
                    out.flush()
                    while (true) received.put(readFrame(inp))
                }
            }
        }

    @AfterTest
    fun tearDown() {
        server.close()
        serverThread.join(2000)
    }

    private fun loginRespFrame(): ByteArray {
        val total = IdcConst.HEADER_LEN + 12 // ver, connKey, udpPort
        val frame = ByteBuffer.allocate(total)
        frame.putInt(IdcConst.MAGIC)
        frame.putInt(IdcConst.UNASSIGNED_KEY)
        frame.putInt(IdcConst.ID_LOGIN_RESP)
        frame.putInt(total)
        frame.putInt(0) // ver
        frame.putInt(connKey)
        frame.putInt(0) // udpPort
        return frame.array()
    }

    private fun readFrame(inp: DataInputStream): Frame {
        val header = ByteArray(IdcConst.HEADER_LEN)
        inp.readFully(header)
        val hb = ByteBuffer.wrap(header)
        require(hb.int == IdcConst.MAGIC) { "bad magic" }
        val key = hb.int
        val id = hb.int
        val total = hb.int
        val body = ByteArray(total - IdcConst.HEADER_LEN)
        if (body.isNotEmpty()) inp.readFully(body)
        return Frame(id, key, body)
    }

    @Test
    fun sendWritesOnBackgroundThreadWithConnKeyInOrder() {
        val writerThread = AtomicReference<Thread>()
        val conn =
            IdcConnection("127.0.0.1", server.localPort, writerGuard = {
                if (Thread.currentThread().name == "idc-send") writerThread.set(Thread.currentThread())
                true
            })
        assertTrue(conn.connect(LoginReq(devName = "unit-test"), timeoutMs = 3000), "login handshake failed")
        conn.send(OpCmdKey(23, 0))
        conn.send(ImeAction(7))

        val first = assertNotNull(received.poll(5, TimeUnit.SECONDS), "first frame not received")
        val executingWriter = assertNotNull(writerThread.get(), "writer guard was not invoked")
        assertTrue(executingWriter !== Thread.currentThread(), "send() encoded/wrote on the caller thread")
        assertEquals(IdcConst.ID_OPCMD_KEY, first.id)
        assertEquals(connKey, first.key)
        val fb = ByteBuffer.wrap(first.body)
        assertEquals(23, fb.int)
        assertEquals(0, fb.int)

        val second = assertNotNull(received.poll(5, TimeUnit.SECONDS), "second frame not received")
        assertEquals(IdcConst.ID_IME_ACTION, second.id)
        assertEquals(connKey, second.key)
        assertEquals(7, ByteBuffer.wrap(second.body).int)

        conn.close()
        conn.send(OpCmdKey(1, 1)) // must be a silent no-op, not a crash
    }

    /** Cmd packets: body = LPString({"cmdReqID":N}) + LPString({params}); resp adds LPBytes(img). */
    @Test
    fun screenShotCmdFramingMatchesDecompiledFormat() {
        val req = ScreenShotReq(resizeW = 640, resizeH = 360, compressQuality = 80, cmdReqId = 7)
        val frame = req.encode() // full frame; body starts after the 16-byte header
        frame.position(IdcConst.HEADER_LEN)
        assertEquals("""{"cmdReqID":7}""", frame.getLPString())
        val params = frame.getLPString()
        assertTrue(params.contains("\"resize_w\":640"))
        assertTrue(params.contains("\"compress_quality\":80"))
        assertEquals(0, frame.remaining())

        val jpeg = byteArrayOf(1, 2, 3, 42)
        val cmdJson = """{"cmdReqID":7}"""
        val dummyJson = """{"dummy":0}"""
        val body = ByteBuffer.allocate(lpStringSize(cmdJson) + lpStringSize(dummyJson) + lpBytesSize(jpeg))
        body.putLPString(cmdJson)
        body.putLPString(dummyJson)
        body.putLPBytes(jpeg)
        body.flip()
        val resp = ScreenShotResp()
        resp.decodeBody(body)
        assertEquals(7, resp.cmdReqId)
        assertTrue(jpeg.contentEquals(resp.imgData))
    }

    /** SysProp: req = LPString({"cmdReqID":N}) + LPString({is_get_prop,prop_key,prop_val}); resp 无 dummy 段。 */
    @Test
    fun sysPropCmdFramingMatchesDecompiledFormat() {
        val req = SysPropReq(isGetProp = true, propKey = "ro.product.model", cmdReqId = 9)
        val frame = req.encode()
        frame.position(IdcConst.HEADER_LEN)
        assertEquals("""{"cmdReqID":9}""", frame.getLPString())
        val params = frame.getLPString()
        assertTrue(params.contains(""""is_get_prop":true"""))
        assertTrue(params.contains(""""prop_key":"ro.product.model""""))
        assertEquals(0, frame.remaining())

        val setReq = SysPropReq(isGetProp = false, propKey = "k", propVal = "v")
        val setFrame = setReq.encode()
        setFrame.position(IdcConst.HEADER_LEN)
        setFrame.getLPString() // cmdReqID
        val setParams = setFrame.getLPString()
        assertTrue(setParams.contains(""""is_get_prop":false"""))
        assertTrue(setParams.contains(""""prop_val":"v""""))

        // IdcPacket_CmdRespBase(cmdReqID) + SysProp_Resp: LPString({"prop_key":K,"prop_val":V}) — 无 dummy
        val cmdJson = """{"cmdReqID":9}"""
        val props = """{"prop_key":"ro.product.model","prop_val":"M638_ALI"}"""
        val body = ByteBuffer.allocate(lpStringSize(cmdJson) + lpStringSize(props))
        body.putLPString(cmdJson)
        body.putLPString(props)
        body.flip()
        val resp = SysPropResp()
        resp.decodeBody(body)
        assertEquals("ro.product.model", resp.propKey)
        assertEquals("M638_ALI", resp.propVal)
    }

    /**
     * ImeStartInput(IdcRawPacket_Ime_StartInput): int inputType|options|actionId
     * + LPString actionLabel|hintText|existedText。旧实现按 LPString 开头解析,
     * inputType(如 0x20001)被当长度必抛异常、杀整条连接——本测试钉死真实布局。
     */
    @Test
    fun imeStartInputDecodeMatchesDecompiledFormat() {
        val label = "搜索"
        val hint = "输入片名"
        val existed = "优酷"
        val body = ByteBuffer.allocate(12 + lpStringSize(label) + lpStringSize(hint) + lpStringSize(existed))
        body.putInt(0x20001) // inputType
        body.putInt(0) // options
        body.putInt(6) // actionId
        body.putLPString(label)
        body.putLPString(hint)
        body.putLPString(existed)
        body.flip()

        val p = ImeStartInput()
        p.decodeBody(body)
        assertEquals(0x20001, p.inputType)
        assertEquals(hint, p.hint)
        assertEquals(existed, p.initText)
        assertEquals(0, body.remaining())
    }
}
