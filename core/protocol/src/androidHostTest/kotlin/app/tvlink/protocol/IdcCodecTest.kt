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
    fun vConnSynBodyCarriesTheModuleId() {
        assertEquals(7, IdcCodec.decodeVConnModuleIdBody(IdcCodec.encodeVConnSynBody(7)))
        assertEquals("""{"mid":7}""", lpStringOf(IdcCodec.encodeVConnSynBody(7)))
        assertNull(IdcCodec.decodeVConnModuleIdBody(ByteArray(0)))
    }

    @Test
    fun vConnDataBodyRoundTripsModuleIdAndPayload() {
        val payload = """{"pk_type":"record_start"}""".toByteArray(Charsets.UTF_8)
        val decoded = IdcCodec.decodeVConnDataBody(IdcCodec.encodeVConnDataBody(3, payload))
        assertEquals(3, decoded.moduleId)
        assertContentEquals(payload, decoded.payload)
    }

    @Test
    fun moduleAvailabilityKeepsABareNameWithColonWhole() {
        val body =
            lpStringBody(
                """{"m_name":"com.yunos.tv.asr:etao","m_ver":2100300000,""" +
                    """"m_extprop":"","m_id":7,"isOnline":true}""",
            )
        val availability = IdcCodec.decodeModuleAvailability(body)
        assertEquals(7, availability.moduleId)
        assertEquals("com.yunos.tv.asr:etao", availability.name)
        assertEquals("", availability.category)
        assertEquals(2100300000, availability.version)
        assertTrue(availability.online)
    }

    @Test
    fun moduleAvailabilitySplitsOnlyACompleteJsonNameAndCategory() {
        val splitBody =
            lpStringBody("""{"m_name":"{\"name\":\"mod\",\"category\":\"cat\"}","m_id":1,"isOnline":true}""")
        val split = IdcCodec.decodeModuleAvailability(splitBody)
        assertEquals("mod", split.name)
        assertEquals("cat", split.category)

        val incompleteBody = lpStringBody("""{"m_name":"{\"name\":\"mod\"}","m_id":2,"isOnline":false}""")
        val incomplete = IdcCodec.decodeModuleAvailability(incompleteBody)
        assertEquals("""{"name":"mod"}""", incomplete.name)
        assertEquals("", incomplete.category)
        assertTrue(!incomplete.online)
    }

    @Test
    fun sysPropRequestBodyIsCmdReqBaseWithoutAValue() {
        val values = lpStringsOf(IdcCodec.encodeSysPropRequestBody("ro.product.model", 42))
        assertEquals(
            listOf(
                """{"cmdReqID":42}""",
                """{"is_get_prop":true,"prop_key":"ro.product.model","prop_val":""}""",
            ),
            values,
        )
    }

    @Test
    fun sysPropRequestEscapesQuotesAndControls() {
        val values = lpStringsOf(IdcCodec.encodeSysPropRequestBody("a\"b\nc", 1))
        // The quote and the newline must appear only in escaped form on the wire.
        assertTrue(values[1].contains("\\\""), values[1])
        assertTrue(values[1].contains("\\n"), values[1])
        assertTrue('\n' !in values[1], values[1])
    }

    @Test
    fun sysPropResponseDecodesIdKeyAndValueWithoutDummySegment() {
        val head = lpStringBody("""{"cmdReqID":9}""")
        val params = lpStringBody("""{"prop_key":"ro.product.model","prop_val":"M638_ALI"}""")
        val body = ByteBuffer.allocate(head.size + params.size)
        body.put(head)
        body.put(params)
        val response = IdcCodec.decodeSysPropResponseBody(body.array())
        assertEquals(9, response.cmdReqId)
        assertEquals("ro.product.model", response.propKey)
        assertEquals("M638_ALI", response.propValue)
    }

    @Test
    fun sysPropResponseWithoutPositiveIdIsUnmatched() {
        val head = lpStringBody("""{"cmdReqID":0}""")
        val params = lpStringBody("""{"prop_key":"k","prop_val":""}""")
        val response = IdcCodec.decodeSysPropResponseBody(head + params)
        assertNull(response.cmdReqId)
        assertEquals("", response.propValue)
    }

    @Test
    fun screenshotRequestBodyIsCmdReqBaseWithFixedResizeParams() {
        val values = lpStringsOf(IdcCodec.encodeScreenshotRequestBody(42))
        assertEquals(
            listOf(
                """{"cmdReqID":42}""",
                """{"resize_ratio":0,"resize_w":1280,"resize_h":720,"compress_quality":90}""",
            ),
            values,
        )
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
        val read = IdcCodec.FrameReader(ByteArrayInputStream(frame)).readFrame()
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

    @Test
    fun launchSthBodyIsASingleLpStringWithTheServiceLaunchJson() {
        val body =
            IdcCodec.encodeLaunchSthBody(
                launchType = 1,
                action = "yunos.appstore.startprocessservice",
            )
        assertEquals(
            """{"launch_type":1,"action":"yunos.appstore.startprocessservice","extra_str":""}""",
            lpStringOf(body),
        )
        assertEquals(
            LaunchSthRequest(launchType = 1, action = "yunos.appstore.startprocessservice", extraStr = ""),
            IdcCodec.decodeLaunchSthBody(body),
        )
    }

    @Test
    fun launchSthRoundTripsEscapedStringsAndRejectsTruncation() {
        val body = IdcCodec.encodeLaunchSthBody(0, "a\"b", "x\ny")
        val decoded = IdcCodec.decodeLaunchSthBody(body)
        assertEquals(0, decoded.launchType)
        assertEquals("a\"b", decoded.action)
        assertEquals("x\ny", decoded.extraStr)
        assertFailsWith<IllegalArgumentException> {
            IdcCodec.decodeLaunchSthBody(ByteBuffer.allocate(4).putInt(50).array())
        }
    }

    private fun lpStringBody(value: String): ByteArray {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val body = ByteBuffer.allocate(4 + bytes.size)
        body.putInt(bytes.size)
        body.put(bytes)
        return body.array()
    }

    private fun lpStringOf(body: ByteArray): String = lpStringsOf(body).single()

    private fun lpStringsOf(body: ByteArray): List<String> {
        val buffer = ByteBuffer.wrap(body)
        val values = mutableListOf<String>()
        while (buffer.hasRemaining()) {
            val length = buffer.int
            val bytes = ByteArray(length)
            buffer.get(bytes)
            values += String(bytes, Charsets.UTF_8)
        }
        return values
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
