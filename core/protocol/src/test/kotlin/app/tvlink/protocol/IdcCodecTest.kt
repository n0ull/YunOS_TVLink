package app.tvlink.protocol

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdcCodecTest {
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
        val reader = IdcCodec.FrameReader(ByteArrayInputStream(desynced))
        assertNull(reader.readFrame())
    }

    @Test
    fun frameReaderReturnsNullWhenTotalIsOutOfRange() {
        val header = ByteBuffer.allocate(16)
        header.putInt(IdcConst.MAGIC)
        header.putInt(1)
        header.putInt(IdcConst.ID_LOGIN_RESP)
        header.putInt(IdcConst.MAX_FRAME_BYTES + 1)
        val reader = IdcCodec.FrameReader(ByteArrayInputStream(header.array()))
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
    fun aBadProjectionHintDoesNotInvalidateTheLogin() {
        assertNull(IdcCodec.decodeProjectionPort(emptyMap()))
        val invalidHints = listOf("broken", """{"projectionport":0}""", """{"projectionport":65536}""")
        for (hint in invalidHints) {
            assertNull(IdcCodec.decodeProjectionPort(mapOf("mediaprojection" to hint.toByteArray())))
        }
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
