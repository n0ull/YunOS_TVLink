@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.host

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.RemoteMode
import app.tvlink.app.TvLinkApp

private val WellFill = Brush.verticalGradient(listOf(Color(0xFF1C1D22), Color(0xFF212228), Color(0xFF25262D)))
private val DisabledWellFill = Brush.verticalGradient(listOf(Color(0xFF1A1B1F), Color(0xFF1E1F24)))
private val WellIdleBorder = Color(0x1EFFFFFF)
private val WellDot = Color(0x28FFFFFF)

internal fun touchpadRim(
    padWidth: Dp,
    padHeight: Dp,
): Dp = (minOf(padWidth, padHeight) * 0.145f).coerceIn(28.dp, 36.dp)

internal class TouchpadGesture(
    private val start: Offset,
    private val touchSlop: Float,
    private val onMove: (Int, Int) -> Unit,
    private val onClick: () -> Unit,
) {
    private var dragging = false
    private var cursor = Offset.Zero

    /** Returns true while the original pointer is still controlling the touchpad. */
    fun track(change: PointerInputChange?): Boolean {
        if (change == null || change.isConsumed) return false
        change.consume()
        val total = change.position - start
        if (!dragging) {
            val distance = total.getDistance()
            if (distance <= touchSlop) {
                if (!change.pressed) onClick()
                return change.pressed
            }
            // Start at the slop boundary, independent of how many frames preceded the crossing.
            cursor = total / distance * touchSlop
            dragging = true
        }

        // Advance only by emitted pixels so fractional motion survives until the next sample.
        val delta = total - cursor
        val dx = delta.x.toInt()
        val dy = delta.y.toInt()
        if (dx != 0 || dy != 0) {
            cursor += Offset(dx.toFloat(), dy.toFloat())
            onMove(dx, dy)
        }
        return change.pressed
    }
}

/**
 * Touchpad surface occupying the exact [DirectionPad] slot: a raised 4-direction bezel
 * surrounds a recessed matte trackpad well. Dragging inside the well sends relative mouse
 * moves and tapping sends left click; without IB the well displays the S8 hint while the
 * outer direction rim stays active via IDC fallback.
 */
@Composable
internal fun TouchpadPad(
    app: TvLinkApp,
    pointerEnabled: Boolean,
    modeEpoch: Long,
    modifier: Modifier,
) {
    DirectionFrame(app, modifier) { held ->
        val rim = touchpadRim(maxWidth, maxHeight)
        DirectionArrows(app, held, rim)
        TouchpadWell(
            app = app,
            pointerEnabled = pointerEnabled,
            modeEpoch = modeEpoch,
            compact = rim < 32.dp,
            modifier = Modifier.fillMaxSize().padding(rim),
        )
    }
}

@Composable
private fun TouchpadWell(
    app: TvLinkApp,
    pointerEnabled: Boolean,
    modeEpoch: Long,
    compact: Boolean,
    modifier: Modifier,
) {
    var touchPoint by remember(pointerEnabled, modeEpoch) { mutableStateOf<Offset?>(null) }
    val shape = RoundedCornerShape(20)
    val borderColor =
        when {
            touchPoint != null -> RemoteColors.primary.copy(alpha = 0.45f)
            !pointerEnabled -> RemoteColors.primary.copy(alpha = 0.24f)
            else -> WellIdleBorder
        }
    Box(
        modifier
            .clip(shape)
            .background(Seam)
            .padding(3.dp)
            .clip(shape)
            .background(if (pointerEnabled) WellFill else DisabledWellFill)
            .border(1.dp, borderColor, shape)
            .wellSurface(pointerEnabled = pointerEnabled, touchPoint = touchPoint)
            .touchpadPointerInput(
                app = app,
                pointerEnabled = pointerEnabled,
                modeEpoch = modeEpoch,
                onTouch = { touchPoint = it },
            ),
        contentAlignment = Alignment.Center,
    ) {
        WellHint(
            pointerEnabled = pointerEnabled,
            touching = touchPoint != null,
            compact = compact,
            onBackToKeypad = { app.setRemoteMode(RemoteMode.KEYPAD) },
        )
    }
}

private fun Modifier.wellSurface(
    pointerEnabled: Boolean,
    touchPoint: Offset?,
): Modifier =
    drawBehind {
        if (pointerEnabled) {
            val step = 18.dp.toPx()
            val dotRadius = 0.9.dp.toPx()
            val cx = size.width / 2f
            val cy = size.height / 2f
            val maxDist = maxOf(cx, cy).coerceAtLeast(1f)
            var y = step / 2f
            while (y < size.height) {
                var x = step / 2f
                while (x < size.width) {
                    val norm = Offset(x - cx, y - cy).getDistance() / maxDist
                    val fade = (1f - norm * norm).coerceIn(0f, 1f)
                    if (fade > 0.08f) {
                        drawCircle(WellDot.copy(alpha = WellDot.alpha * fade), dotRadius, Offset(x, y))
                    }
                    x += step
                }
                y += step
            }
        }
        val spot = touchPoint ?: return@drawBehind
        val radius = 34.dp.toPx()
        drawCircle(
            brush =
                Brush.radialGradient(
                    0f to RemoteColors.primary.copy(alpha = 0.34f),
                    0.5f to RemoteColors.primary.copy(alpha = 0.10f),
                    1f to Color.Transparent,
                    center = spot,
                    radius = radius,
                ),
            radius = radius,
            center = spot,
        )
    }

private fun Modifier.touchpadPointerInput(
    app: TvLinkApp,
    pointerEnabled: Boolean,
    modeEpoch: Long,
    onTouch: (Offset?) -> Unit,
): Modifier =
    pointerInput(app, pointerEnabled, modeEpoch) {
        if (!pointerEnabled) {
            // Swallow taps on the disabled well so they do not fall through to the outer direction rim.
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = true).consume()
            }
            return@pointerInput
        }
        awaitEachGesture {
            trackTouchpadGesture(app, modeEpoch, onTouch)
        }
    }

private suspend fun AwaitPointerEventScope.trackTouchpadGesture(
    app: TvLinkApp,
    modeEpoch: Long,
    onTouch: (Offset?) -> Unit,
) {
    val down = awaitFirstDown(requireUnconsumed = true)
    down.consume()
    val gesture =
        TouchpadGesture(
            start = down.position,
            touchSlop = viewConfiguration.touchSlop,
            onMove = { dx, dy -> app.touchpadMove(dx, dy, modeEpoch) },
            onClick = { app.touchpadClick(modeEpoch) },
        )
    onTouch(down.position)
    try {
        while (true) {
            val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id }
            if (!gesture.track(change)) return
            onTouch(change?.position)
        }
    } finally {
        onTouch(null)
    }
}

@Composable
private fun WellHint(
    pointerEnabled: Boolean,
    touching: Boolean,
    compact: Boolean,
    onBackToKeypad: () -> Unit,
) {
    Column(
        Modifier
            .padding(horizontal = 12.dp)
            .alpha(if (touching) 0.22f else 1f),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp),
    ) {
        val badgeBg = if (pointerEnabled) Color(0x0DFFFFFF) else RemoteColors.primary.copy(alpha = 0.10f)
        val badgeBorder = if (pointerEnabled) Color(0x20FFFFFF) else RemoteColors.primary.copy(alpha = 0.26f)
        val dotTint = if (pointerEnabled) RemoteColors.onSurfaceVariant else RemoteColors.primary
        Box(
            Modifier
                .size(if (compact) 28.dp else 34.dp)
                .background(badgeBg, CircleShape)
                .border(1.dp, badgeBorder, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(if (compact) 12.dp else 14.dp)
                    .border(1.5.dp, dotTint, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(4.dp).background(dotTint, CircleShape))
            }
        }
        Text(
            text = if (pointerEnabled) "触控板" else "鼠标区域需要 IB 通道",
            color = if (pointerEnabled) Color(0xFFD6D5D2) else RemoteColors.primary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            lineHeight = 16.sp,
        )
        if (pointerEnabled && !compact) {
            Text(
                text = "拖动移动 · 轻点左键",
                color = RemoteColors.onSurfaceVariant,
                fontSize = 11.sp,
                textAlign = TextAlign.Center,
                lineHeight = 15.sp,
            )
        }
        if (!pointerEnabled) {
            Text(
                text = "切回按键模式",
                color = RemoteColors.primary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier =
                    Modifier
                        .padding(top = 2.dp)
                        .clip(CircleShape)
                        .background(RemoteColors.primary.copy(alpha = 0.14f))
                        .border(1.dp, RemoteColors.primary.copy(alpha = 0.34f), CircleShape)
                        .clickable(role = Role.Button, onClick = onBackToKeypad)
                        .padding(horizontal = 12.dp, vertical = 6.dp),
            )
        }
    }
}
