package app.tvlink.protocol

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FrameReaderTest {
    @Test
    fun idcConsumesExactlyOneFragmentedFrameAndRejectsATruncatedBody() {
        val first = IdcCodec.encodeFrame(1, 9, byteArrayOf(1, 2))
        val second = IdcCodec.encodeFrame(2, 9, ByteArray(0))
        val reader = IdcFrameReader(FragmentedInput(first + second + first.copyOf(first.size - 1)))
        assertContentEquals(byteArrayOf(1, 2), reader.readFrame()?.body)
        assertEquals(2, reader.readFrame()?.packetId)
        assertNull(reader.readFrame())
    }

    @Test
    fun ibAcceptsZeroDownstreamChecksumAndRejectsATruncatedHeader() {
        val first = byteArrayOf(17, 34, -120, -103, 0, 0, 0, 2, 16, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0, 1, 2)
        val empty = IbCodec.encodeFrame(IbConst.REQ_KEEPALIVE, ByteArray(0), reserve = 0, helloId = 0)
        val reader = IbFrameReader(FragmentedInput(first + empty + first.copyOf(19)))
        val hello = assertNotNull(reader.readFrame())
        assertEquals(IbConst.RSP_MASK or IbConst.REQ_HELLO, hello.type)
        assertContentEquals(byteArrayOf(1, 2), hello.body)
        assertEquals(IbConst.REQ_KEEPALIVE, reader.readFrame()?.type)
        assertNull(reader.readFrame())
    }

    private class FragmentedInput(
        bytes: ByteArray,
    ) : ByteArrayInputStream(bytes) {
        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int = super.read(buffer, offset, minOf(1, length))
    }

    @Test
    fun encodeLoginUsesUnassignedKeyAndDetectType() {
        val frame = IdcCodec.encodeLogin(IdcLoginType.DETECT)
        val header = ByteBuffer.wrap(frame)
        assertEquals(IdcConst.MAGIC, header.int)
        assertEquals(IdcConst.UNASSIGNED_KEY, header.int)
        assertEquals(IdcConst.ID_LOGIN_REQ, header.int)
        assertEquals(frame.size, header.int)
        val body = String(frame.copyOfRange(IdcConst.HEADER_LEN, frame.size), Charsets.UTF_8)
        assertTrue(body.contains(""""login_type":2"""), body)
        assertTrue(body.contains(""""encryption_algorithm_ver":0"""), body)
    }

    @Test
    fun encodeOpCmdKeyBodyIsKeyCodeThenClick() {
        val body = IdcCodec.encodeOpCmdKeyBody(19)
        val buffer = ByteBuffer.wrap(body)
        assertEquals(19, buffer.int)
        assertEquals(IdcConst.KEY_OP_CLICK, buffer.int)
    }

    @Test
    fun frameReaderReturnsNullOnDesync() {
        val desynced = ByteArray(16) // magic 0 instead of IdcConst.MAGIC
        val reader = IdcFrameReader(ByteArrayInputStream(desynced))
        assertNull(reader.readFrame())
    }

    @Test
    fun frameReaderReturnsNullWhenTotalIsOutOfRange() {
        val header = ByteBuffer.allocate(16)
        header.putInt(IdcConst.MAGIC)
        header.putInt(1)
        header.putInt(IdcConst.ID_LOGIN_RESP)
        header.putInt(IdcConst.MAX_FRAME_BYTES + 1)
        val reader = IdcFrameReader(ByteArrayInputStream(header.array()))
        assertNull(reader.readFrame())
    }

    @Test
    fun decodeLoginResponseReadsDeviceFieldsAndDdhParams() {
        val json =
            """{"dev_name":"客厅电视","dev_model":"M638_ALI","dev_uuid":"uuid-1",""" +
                """"dev_os":"","dev_os_ver":"","dev_ddhparamkeys":["mediaprojection"]}"""
        val jsonBytes = json.toByteArray(Charsets.UTF_8)
        val paramBytes = """{"projectionport":13521}""".toByteArray(Charsets.UTF_8)
        val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size + 4 + paramBytes.size)
        body.putInt(2100200800)
        body.putInt(777)
        body.putInt(0)
        body.putInt(jsonBytes.size)
        body.put(jsonBytes)
        body.putInt(paramBytes.size)
        body.put(paramBytes)

        val response = IdcCodec.decodeLoginResponse(body.array())
        assertEquals(2100200800, response.ver)
        assertEquals(777, response.connKey)
        assertEquals("客厅电视", response.devName)
        assertEquals("M638_ALI", response.devModel)
        assertEquals("uuid-1", response.devUuid)
        assertEquals(
            """{"projectionport":13521}""",
            String(response.ddhParams.getValue("mediaprojection"), Charsets.UTF_8),
        )
        assertEquals(13521, IdcCodec.decodeProjectionPort(response.ddhParams))
    }

    @Test
    fun screenshotResponseSkipsDummySegmentAndCarriesTheJpegBytes() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
        val head = lpStringBody("""{"cmdReqID":9}""")
        val dummy = lpStringBody("""{"dummy":0}""")
        val image = ByteBuffer.allocate(4 + jpeg.size)
        image.putInt(jpeg.size)
        image.put(jpeg)
        val response = IdcCodec.decodeScreenshotResponseBody(head + dummy + image.array())
        assertEquals(9, response.cmdReqId)
        assertContentEquals(jpeg, response.jpeg)
        // The encoder used by loopback TVs is the exact inverse of the decoder.
        val roundTripped = IdcCodec.decodeScreenshotResponseBody(IdcCodec.encodeScreenshotResponseBody(9, jpeg))
        assertEquals(9, roundTripped.cmdReqId)
        assertContentEquals(jpeg, roundTripped.jpeg)
    }

    @Test
    fun frameReaderCarriesALargeScreenshotFrameIntactWithinTheFrameLimit() {
        val jpeg = ByteArray(900_000) { (it % 251).toByte() }
        val frame =
            IdcCodec.encodeFrame(
                IdcConst.ID_CMD_SCREENSHOT_RESP,
                777,
                IdcCodec.encodeScreenshotResponseBody(3, jpeg),
            )
        assertTrue(frame.size <= IdcConst.MAX_FRAME_BYTES)
        val read = IdcFrameReader(ByteArrayInputStream(frame)).readFrame()
        assertNotNull(read)
        val response = IdcCodec.decodeScreenshotResponseBody(read.body)
        assertEquals(3, response.cmdReqId)
        assertContentEquals(jpeg, response.jpeg)
    }

    @Test
    fun screenshotResponseRejectsATruncatedImage() {
        val head = lpStringBody("""{"cmdReqID":9}""")
        val dummy = lpStringBody("""{"dummy":0}""")
        val image = ByteBuffer.allocate(4 + 2)
        image.putInt(50) // claims 50 image bytes, only 2 follow
        image.putShort(7)
        assertFailsWith<IllegalArgumentException> {
            IdcCodec.decodeScreenshotResponseBody(head + dummy + image.array())
        }
    }

    private fun lpStringBody(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val body = ByteBuffer.allocate(4 + bytes.size)
        body.putInt(bytes.size)
        body.put(bytes)
        return body.array()
    }

    @Test
    fun decodeLoginResponseRejectsTruncatedLpString() {
        val body = ByteBuffer.allocate(12 + 4 + 2)
        body.putInt(1)
        body.putInt(2)
        body.putInt(3)
        body.putInt(50) // claims 50 bytes, only 2 follow
        body.putShort(7)
        assertFailsWith<IllegalArgumentException> { IdcCodec.decodeLoginResponse(body.array()) }
    }

    @Test
    fun decodeLoginResponseToleratesGarbledJson() {
        val jsonBytes = "not json".toByteArray(Charsets.UTF_8)
        val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size)
        body.putInt(1)
        body.putInt(2)
        body.putInt(3)
        body.putInt(jsonBytes.size)
        body.put(jsonBytes)
        val response = IdcCodec.decodeLoginResponse(body.array())
        assertEquals("", response.devName)
        assertEquals(2, response.connKey)
    }
}
