package app.n0ull140.tvlink.host

import androidx.compose.ui.geometry.Offset
import app.tvlink.app.RemoteKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class GamepadInputTest {
    @Test
    fun slideFromRightThroughDiagonalToUpAndReleaseInCenter() {
        assertEquals(setOf(RemoteKey.RIGHT), gamepadDirections(Offset(0.85f, 0.1f)))
        assertEquals(setOf(RemoteKey.RIGHT, RemoteKey.UP), gamepadDirections(Offset(0.5f, -0.5f)))
        assertEquals(setOf(RemoteKey.UP), gamepadDirections(Offset(0.2f, -0.7f)))
        assertTrue(gamepadDirections(Offset(0.1f, 0.1f)).isEmpty())
        assertTrue(gamepadDirections(Offset(1.3f, 0f)).isEmpty())
    }

    @Test
    fun diagonalStickTravelIsRadiallyClamped() {
        assertEquals(Offset.Zero, stickPosition(Offset.Zero))
        assertEquals(Offset(0.5f, 0f), stickPosition(Offset(0.29f, 0f)))
        assertEquals(Offset(-1f, 0f), stickPosition(Offset(-2f, 0f)))
        val corner = stickPosition(Offset(1f, -1f))
        assertEquals(1f, corner.getDistance(), 0.0001f)
        assertEquals(-corner.x, corner.y, 0.0001f)
    }
}
