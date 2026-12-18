package app.n0ull140.tvlink.host

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import app.tvlink.app.RemoteKey
import kotlin.math.abs

// Each control owns its first finger until release. Another finger must never take over a moving stick.
internal fun Modifier.gamepadPointer(
    onPoint: (Offset) -> Unit,
    onRelease: () -> Unit,
): Modifier =
    pointerInput(Unit) {
        awaitEachGesture {
            val first = awaitFirstDown()
            first.consume()

            fun report(position: Offset) {
                onPoint(Offset(position.x * 2 / size.width - 1, position.y * 2 / size.height - 1))
            }
            try {
                report(first.position)
                while (true) {
                    val finger = awaitPointerEvent().changes.firstOrNull { it.id == first.id }
                    if (finger == null || !finger.pressed || finger.isConsumed) break
                    if (finger.position != finger.previousPosition) report(finger.position)
                    finger.consume()
                }
            } finally {
                onRelease()
            }
        }
    }

internal fun stickPosition(point: Offset): Offset {
    val travel = 0.58f
    return point / maxOf(travel, point.getDistance())
}

internal fun gamepadDirections(point: Offset): Set<RemoteKey> {
    val x = abs(point.x)
    val y = abs(point.y)
    if (point.getDistance() < 0.24f || maxOf(x, y) > 1.12f) return emptySet()
    // The two overlapping sectors let a thumb roll through a diagonal without lifting.
    return buildSet {
        if (x >= y * 0.5f) add(if (point.x < 0) RemoteKey.LEFT else RemoteKey.RIGHT)
        if (y >= x * 0.5f) add(if (point.y < 0) RemoteKey.UP else RemoteKey.DOWN)
    }
}
