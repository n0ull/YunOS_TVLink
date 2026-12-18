package app.tvlink.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdcCodecTest {
    @Test
    fun wireHeaderIncludesHeaderLengthAndSignedKeyInNetworkOrder() {
        val expected = byteArrayOf(0, 1, -3, 7, -1, -1, -1, -2, 0, 0, 0x27, 0x10, 0, 0, 0, 18, 1, 2)
        assertContentEquals(expected, IdcCodec.encodeFrame(10_000, -2, byteArrayOf(1, 2)))
        var offset = 0
        val frame =
            IdcCodec.readFrame { target ->
                expected.copyInto(target, startIndex = offset, endIndex = offset + target.size)
                offset += target.size
            }
        assertEquals(-2, frame?.key)
        assertEquals(10_000, frame?.packetId)
        assertContentEquals(byteArrayOf(1, 2), frame?.body)
    }

    @Test
    fun truncatedIntegerIsRejectedBeforeReadingOrWritingAnyBytes() {
        val bytes = ByteArray(4)
        for (offset in listOf(-1, 1, Int.MAX_VALUE)) {
            assertFailsWith<IllegalArgumentException> { bytes.readIntBE(offset) }
            assertFailsWith<IllegalArgumentException> { bytes.writeIntBE(offset, -1) }
            assertContentEquals(ByteArray(4), bytes)
        }
    }

    @Test
    fun packageInfoUsesTheDirectCommandFieldsFromTheTv() {
        val name = "com.yunos.tv.mpanel"
        val header = lpStringBody("""{"cmdReqID":7}""")
        assertContentEquals(
            header + lpStringBody("""{"pkg":"$name"}"""),
            IdcCodec.encodePackageInfoRequestBody(name, 7),
        )
        val absent = header + lpStringBody("""{"existed":false,"pkg":"$name","vercode":0}""")
        assertEquals(PackageInfoResponse(7, name, false), IdcCodec.decodePackageInfoResponseBody(absent))
        val present = header + lpStringBody("""{"existed":true,"pkg":"$name","vercode":1}""")
        assertEquals(PackageInfoResponse(7, name, true), IdcCodec.decodePackageInfoResponseBody(present))
        val rpm = header + lpStringBody("""{"appIsExist":true,"pkg":"$name"}""")
        assertEquals(false, IdcCodec.decodePackageInfoResponseBody(rpm).existed)
    }

    @Test
    fun sysPropUsesByteLengthsForMultibyteKeys() {
        val encoded = IdcCodec.encodeSysPropRequestBody("电视", 7)
        val header = """{"cmdReqID":7}""".encodeToByteArray()
        val params = """{"is_get_prop":true,"prop_key":"电视","prop_val":""}""".encodeToByteArray()
        val expected = byteArrayOf(0, 0, 0, 14) + header + byteArrayOf(0, 0, 0, 54) + params
        assertContentEquals(expected, encoded)
    }

    @Test
    fun aBadProjectionHintDoesNotInvalidateTheLogin() {
        assertNull(IdcCodec.decodeProjectionPort(emptyMap()))
        val invalidHints = listOf("broken", """{"projectionport":0}""", """{"projectionport":65536}""")
        for (hint in invalidHints) {
            assertNull(IdcCodec.decodeProjectionPort(mapOf("mediaprojection" to hint.encodeToByteArray())))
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
        val payload = """{"pk_type":"record_start"}""".encodeToByteArray()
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
        val response = IdcCodec.decodeSysPropResponseBody(head + params)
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
            IdcCodec.decodeLaunchSthBody(byteArrayOf(0, 0, 0, 50))
        }
    }

    private fun lpStringBody(value: String): ByteArray {
        val bytes = value.encodeToByteArray()
        val length = ByteArray(4)
        length.writeIntBE(0, bytes.size)
        return length + bytes
    }

    private fun lpStringOf(body: ByteArray): String = lpStringsOf(body).single()

    private fun lpStringsOf(body: ByteArray): List<String> {
        var offset = 0
        val values = mutableListOf<String>()
        while (offset < body.size) {
            val length = body.readIntBE(offset)
            offset += Int.SIZE_BYTES
            values += body.decodeToString(offset, offset + length)
            offset += length
        }
        return values
    }
}
