package app.tvlink.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class IbCodecTest {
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
    fun joystickDeadbandCollapsesSmallMagnitudesToCentre() {
        // 0.09 is inside the 0.10 deadband; 0.10 itself maps through the linear scale.
        val inside = IbCodec.joystickCommand(leftX = 0.09f, leftY = -0.09f, rightX = 0f, rightY = 0f)
        assertEquals(
            """[{"axis":0,"value":128},{"axis":1,"value":128},{"axis":2,"value":128},{"axis":5,"value":128}]""",
            inside.body,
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
        assertTrue(IbCodec.areAxesNeutral(0f, 0.05f, -0.09f, 0f))
        assertFalse(IbCodec.areAxesNeutral(0f, 0f, 0f, 0.5f))
        assertTrue(IbCodec.areAxesNeutral(0f, 0f, 0f, 0f))
    }

    @Test
    fun changeTypeModesUseTheTwoWireValues() {
        assertEquals("[32]", IbCodec.changeTypeCommand(IbConst.CHANGETYPE_DEFAULT).body)
        assertEquals("[1]", IbCodec.changeTypeCommand(IbConst.CHANGETYPE_JOYSTICK).body)
    }
}
