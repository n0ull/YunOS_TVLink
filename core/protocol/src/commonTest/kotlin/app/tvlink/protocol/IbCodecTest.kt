package app.tvlink.protocol

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IbCodecTest {
    @Test
    fun headerCarriesBodySizeAndSignedChecksumInNetworkOrder() {
        val expected = byteArrayOf(17, 34, -120, -103, 0, 0, 0, 2, 0, 0, 1, 7, 0, 0, 0, 100, -1, -1, -2, -84, 1, 2)
        assertContentEquals(expected, IbCodec.encodeFrame(263, byteArrayOf(1, 2), reserve = 100, helloId = -310))
    }

    @Test
    fun rejectsNegativeAndOversizeBodiesBeforeReadingPayload() {
        for (length in listOf(-1, 1025, Int.MAX_VALUE)) {
            val header = ByteArray(IbCodec.HEADER_SIZE)
            header.writeIntBE(0, IbConst.MAGIC)
            header.writeIntBE(4, length)
            var reads = 0
            val frame =
                IbCodec.readFrame(IbCodec.MAX_PROBE_BODY_SIZE) {
                    reads++
                    header.copyInto(it)
                }
            assertNull(frame)
            assertEquals(1, reads)
        }
    }

    @Test
    fun batchLimitsUseUtf8BytesAndAcceptTheExactBoundary() {
        val fullFrame = IbCommand(IbConst.PROTO_MOUSE, "é".repeat(2048))
        assertNotNull(IbCodec.encodeBatch(List(16) { fullFrame }))
        assertNull(IbCodec.encodeBatch(List(17) { fullFrame }))
        assertNull(IbCodec.encodeBatch(listOf(IbCommand(IbConst.PROTO_MOUSE, fullFrame.body + "a"))))
    }

    @Test
    fun parseVerUsesTheIntegerVersionDomain() {
        assertEquals(329, IbCodec.parseVer("3.29"))
        assertEquals(302, IbCodec.parseVer("3.2"))
        assertEquals(300, IbCodec.parseVer("3"))
        assertEquals(null, IbCodec.parseVer(""))
        assertEquals(null, IbCodec.parseVer("3.x"))
        assertEquals(null, IbCodec.parseVer("3.29.1"))
    }

    @Test
    fun parseHelloRequiresAnIntegerSid() {
        assertNull(IbCodec.parseHello("""{"ver":"3.29"}""".encodeToByteArray()))
        assertNull(IbCodec.parseHello("""{"sid":310.5,"ver":"3.29"}""".encodeToByteArray()))
        assertNull(IbCodec.parseHello("not json".encodeToByteArray()))
    }

    @Test
    fun mouseMoveUsesRelativeEventType() {
        val command = IbCodec.mouseMoveCommand(10, -5)
        assertEquals(IbConst.PROTO_MOUSE, command.type)
        assertEquals("[2,0,10,-5,0]", command.body)
    }

    @Test
    fun mouseLeftClickIsKeyDownAndUpWithButtonLeftCode() {
        assertEquals("[1,272,0,0,1]", IbCodec.keyDownCommand(IbConst.BTN_LEFT).body)
        assertEquals("[1,272,0,0,0]", IbCodec.keyUpCommand(IbConst.BTN_LEFT).body)
    }

    @Test
    fun joystickMapsAxesOntoWireDomainsWithCentre128() {
        val command = IbCodec.joystickCommand(leftX = 1f, leftY = -1f, rightX = 0f, rightY = 0.5f)
        assertEquals(IbConst.PROTO_JOYSTICK, command.type)
        assertEquals(
            """[{"axis":0,"value":255},{"axis":1,"value":0},{"axis":2,"value":128},{"axis":5,"value":191}]""",
            command.body,
        )
    }

    @Test
    fun joystickQuantizationIsPurelyLinearWithNoCodecDeadband() {
        // The codec holds no deadband: 0.09 maps through the same linear scale as every
        // other magnitude (the 0.10 deadband is Remote's input semantic, applied before
        // a frame reaches this codec).
        val small = IbCodec.joystickCommand(leftX = 0.09f, leftY = -0.09f, rightX = 0f, rightY = 0f)
        assertEquals(
            """[{"axis":0,"value":139},{"axis":1,"value":116},{"axis":2,"value":128},{"axis":5,"value":128}]""",
            small.body,
        )
        val atEdge = IbCodec.joystickCommand(leftX = 0.1f, leftY = 0f, rightX = 0f, rightY = 0f)
        assertEquals(
            """[{"axis":0,"value":140},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
            atEdge.body,
        )
    }

    @Test
    fun joystickClampsOutOfRangeAxesToTheWireEnds() {
        val command = IbCodec.joystickCommand(leftX = 2f, leftY = -3f, rightX = 1.5f, rightY = -1.5f)
        assertEquals(
            """[{"axis":0,"value":255},{"axis":1,"value":0},{"axis":2,"value":255},{"axis":5,"value":0}]""",
            command.body,
        )
    }

    @Test
    fun joystickRejectsNaNAxes() {
        assertFailsWith<IllegalArgumentException> {
            IbCodec.joystickCommand(leftX = Float.NaN, leftY = 0f, rightX = 0f, rightY = 0f)
        }
        assertFailsWith<IllegalArgumentException> {
            IbCodec.areAxesNeutral(0f, 0f, Float.NaN, 0f)
        }
    }

    @Test
    fun neutralDetectionFollowsTheWireCentre() {
        // With no codec deadband, neutrality is exactly the centre value: only an axis
        // that quantizes to 128 counts as neutral.
        assertTrue(IbCodec.areAxesNeutral(0f, 0f, 0f, 0f))
        assertFalse(IbCodec.areAxesNeutral(0f, 0.05f, 0f, 0f))
        assertFalse(IbCodec.areAxesNeutral(0f, 0f, -0.09f, 0f))
        assertFalse(IbCodec.areAxesNeutral(0f, 0f, 0f, 0.5f))
    }

    @Test
    fun changeTypeModesUseTheTwoWireValues() {
        assertEquals("[32]", IbCodec.changeTypeCommand(IbConst.CHANGETYPE_DEFAULT).body)
        assertEquals("[1]", IbCodec.changeTypeCommand(IbConst.CHANGETYPE_JOYSTICK).body)
    }
}
