package app.tvlink.host

import androidx.compose.ui.unit.dp
import app.tvlink.app.RemoteKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RemoteKeypadTest {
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
}
