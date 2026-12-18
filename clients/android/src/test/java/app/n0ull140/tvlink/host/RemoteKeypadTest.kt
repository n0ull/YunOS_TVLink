package app.n0ull140.tvlink.host

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.unit.dp
import app.tvlink.app.RemoteKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteKeypadTest {
    @Test
    fun backPositionRestoresThePreferenceAndDefaultsToFollowingTheThumb() {
        assertEquals(BackPosition.FOLLOW, savedBackPosition(null))
        assertEquals(BackPosition.FOLLOW, savedBackPosition("unknown"))
        assertEquals(BackPosition.LEFT, savedBackPosition("LEFT"))
        assertEquals(BackPosition.RIGHT, savedBackPosition("RIGHT"))
        assertEquals(BackPosition.FOLLOW, savedBackPosition("FOLLOW"))
    }

    @Test
    fun compactScreenKeepsTheOriginalKeyPositions() {
        val layout = KeypadLayout(width = 320.dp, height = 417.dp)
        assertFalse(layout.hasArc)
        assertEquals(169.dp, layout.padTop)
        assertEquals(180.dp, layout.padHeight)
        assertEquals(0.dp, layout.hintLift)
    }

    @Test
    fun tallScreenLiftsTheArcButKeepsTheThumbControlsInPlace() {
        // H 原型的 430 × 932 画面扣除底部导航栏，允许像素取整。
        val layout = KeypadLayout(width = 430.dp, height = 871.dp)
        assertTrue(layout.hasArc)
        assertEquals(240f, layout.arcTop.value, 1f)
        assertEquals(406f, layout.padTop.value, 1f)
        assertEquals(709f, (layout.padTop + layout.padHeight).value, 1f)
    }

    @Test
    fun backFollowsTheThumbUnlessPinned() {
        val backFirst = listOf(RemoteKey.BACK, RemoteKey.HOME, RemoteKey.MENU)
        val backLast = backFirst.reversed()
        assertEquals(backFirst, BackPosition.FOLLOW.keys(leftHand = true))
        assertEquals(backLast, BackPosition.FOLLOW.keys(leftHand = false))
        for (leftHand in listOf(true, false)) {
            assertEquals(backFirst, BackPosition.LEFT.keys(leftHand))
            assertEquals(backLast, BackPosition.RIGHT.keys(leftHand))
        }
    }

    @Test
    fun directionChangesAcrossTheDiagonalSeams() {
        assertEquals(RemoteKey.UP, directionAt(0.2f, 0.1f))
        assertEquals(RemoteKey.LEFT, directionAt(0.1f, 0.2f))
        assertEquals(RemoteKey.RIGHT, directionAt(0.9f, 0.8f))
        assertEquals(RemoteKey.DOWN, directionAt(0.8f, 0.9f))
    }

    @Test
    fun touchpadRimScalesBetweenCompactAndRegularPads() {
        assertEquals(28.dp, touchpadRim(padWidth = 214.dp, padHeight = 180.dp))
        assertEquals(36.dp, touchpadRim(padWidth = 271.dp, padHeight = 271.dp))
        assertEquals(36.dp, touchpadRim(padWidth = 303.dp, padHeight = 303.dp))
    }

    @Test
    fun tapWithinTouchSlopClicksOnlyOnRelease() {
        val pad = TouchpadTrace()
        assertTrue(pad.send(2f, 1f))
        assertEquals(0, pad.clicks)
        assertFalse(pad.send(3f, 4f, pressed = false))
        assertEquals(1, pad.clicks)
        assertTrue(pad.moves.isEmpty())
    }

    @Test
    fun dragSubtractsSlopOnceRegardlessOfFrameCountAndIncludesTheReleasePosition() {
        val single = TouchpadTrace()
        assertFalse(single.send(12f, -16f, pressed = false))
        assertEquals(listOf(9 to -12), single.moves)
        assertEquals(0, single.clicks)

        val split = TouchpadTrace()
        assertTrue(split.send(1.5f, -2f))
        assertTrue(split.send(6f, -8f))
        assertFalse(split.send(12f, -16f, pressed = false))
        assertEquals(listOf(3 to -4, 6 to -8), split.moves)
        assertEquals(0, split.clicks)
    }

    @Test
    fun touchpadRetainsFractionalMotionAcrossFrames() {
        val pad = TouchpadTrace(touchSlop = 0f)
        pad.send(0.4f, -0.4f)
        pad.send(0.8f, -0.8f)
        assertTrue(pad.moves.isEmpty())
        pad.send(1.2f, -1.2f)
        pad.send(1.5f, -1.5f, pressed = false)
        assertEquals(listOf(1 to -1), pad.moves)
        assertEquals(0, pad.clicks)
    }

    @Test
    fun subpixelDragDoesNotBecomeAClick() {
        val pad = TouchpadTrace()
        pad.send(5.5f, 0f)
        pad.send(5f, 0f, pressed = false)
        assertTrue(pad.moves.isEmpty())
        assertEquals(0, pad.clicks)
    }

    @Test
    fun missingOrConsumedPointerEndsTheGestureWithoutSendingInput() {
        val missing = TouchpadTrace()
        assertFalse(missing.gesture.track(null))
        assertEquals(0, missing.clicks)
        assertTrue(missing.moves.isEmpty())

        val consumed = TouchpadTrace()
        assertFalse(consumed.send(1f, 1f, pressed = false, consumed = true))
        assertEquals(0, consumed.clicks)
        assertTrue(consumed.moves.isEmpty())

        val drag = TouchpadTrace()
        assertTrue(drag.send(8f, 0f))
        assertFalse(drag.send(20f, 0f, consumed = true))
        assertEquals(listOf(3 to 0), drag.moves)
        assertEquals(0, drag.clicks)
    }

    private class TouchpadTrace(
        touchSlop: Float = 5f,
    ) {
        val moves = mutableListOf<Pair<Int, Int>>()
        var clicks = 0
        private val start = Offset(50f, 50f)
        private var previous = start
        val gesture =
            TouchpadGesture(
                start = start,
                touchSlop = touchSlop,
                onMove = { dx, dy -> moves.add(dx to dy) },
                onClick = { clicks++ },
            )

        fun send(
            x: Float,
            y: Float,
            pressed: Boolean = true,
            consumed: Boolean = false,
        ): Boolean {
            val change =
                PointerInputChange(
                    id = PointerId(1),
                    uptimeMillis = 1,
                    position = start + Offset(x, y),
                    pressed = pressed,
                    previousUptimeMillis = 0,
                    previousPosition = previous,
                    previousPressed = true,
                    isInitiallyConsumed = consumed,
                )
            previous = change.position
            return gesture.track(change)
        }
    }
}
