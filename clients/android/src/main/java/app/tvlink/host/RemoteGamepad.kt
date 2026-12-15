@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.host

import android.content.pm.ActivityInfo
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.GenericShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.AppSnapshot
import app.tvlink.app.GamepadAxes
import app.tvlink.app.RemoteKey
import app.tvlink.app.TvLinkApp

@Composable
internal fun RemoteGamepad(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    onDevice: () -> Unit,
    onMode: () -> Unit,
) {
    val activity = LocalActivity.current
    DisposableEffect(activity) {
        val previous = activity?.requestedOrientation
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            if (previous != null) activity.requestedOrientation = previous
            app.pauseRemoteInputs()
        }
    }
    BoxWithConstraints(Modifier.fillMaxSize().background(Seam), contentAlignment = Alignment.Center) {
        // Multi-window and some large screens can ignore the orientation request.
        val portrait = maxHeight > maxWidth
        val width = maxOf(maxWidth, maxHeight).coerceAtMost(1120.dp)
        val height = minOf(maxWidth, maxHeight, width * 0.59f, 530.dp)
        val u = minOf(width / 186, height / 100)
        val side = width / 2 - u * 29
        val stick = width / 2 - u * 66
        val top = height * -0.395f
        val middle = height * 0.015f
        val bottom = height * 0.266f
        Box(
            Modifier.requiredSize(width, height).rotate(if (portrait) 90f else 0f).gamepadShell(),
            contentAlignment = Alignment.Center,
        ) {
            GamepadHeader(snapshot, u, Modifier.absoluteOffset(y = top), onDevice, onMode)
            key(app, snapshot.remote.modeEpoch, snapshot.remote.ibReady) {
                Shoulders(app, u, side, top)
                GamepadCenter(app, u, height)
                CrossPad(app, u, Modifier.absoluteOffset(-side, middle))
                ActionButtons(app, u, Modifier.absoluteOffset(side, middle))
                Sticks(app, snapshot.remote.modeEpoch, u, stick, bottom)
            }
        }
    }
}

private fun Modifier.gamepadShell(): Modifier =
    clipToBounds().background(Brush.verticalGradient(listOf(Color(0xFF2B2C32), Seam))).drawBehind {
        val radius = size.height * 0.42f
        for (x in listOf(radius * 0.64f, size.width - radius * 0.64f)) {
            val center = Offset(x, size.height * 0.68f)
            drawCircle(
                Brush.radialGradient(listOf(Color(0xFF2B2C32), Color(0xFF1C1D21)), center, radius),
                radius,
                center,
            )
        }
        for (i in -2..2) {
            drawCircle(Color(0x88000000), 1.5.dp.toPx(), Offset(center.x + i * 7.dp.toPx(), size.height * 0.67f))
        }
    }

@Composable
private fun GamepadHeader(
    snapshot: AppSnapshot,
    u: Dp,
    modifier: Modifier,
    onDevice: () -> Unit,
    onMode: () -> Unit,
) {
    val dot = if (snapshot.remote.ibReady) Color(0xFF96D9B6) else RemoteColors.primary
    val name = snapshot.settings.deviceName.ifBlank { snapshot.settings.ip }
    val font = (u.value * 3.6f).coerceIn(12f, 18f).sp
    Row(modifier.height(u * 18), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.clickable(onClick = onDevice).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(dot, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text(name, Modifier.widthIn(max = u * 32), fontSize = font, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Box(Modifier.width(1.dp).height(14.dp).background(Color(0x33FFFFFF)))
        Row(Modifier.clickable(onClick = onMode).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Canvas(Modifier.size(19.dp)) {
                val outline =
                    Path().apply {
                        moveTo(1f, 15f)
                        quadraticTo(3f, 3f, 7f, 4f)
                        lineTo(13f, 4f)
                        quadraticTo(17f, 3f, 19f, 15f)
                        quadraticTo(19f, 20f, 14f, 14f)
                        lineTo(6f, 14f)
                        quadraticTo(1f, 20f, 1f, 15f)
                        close()
                    }
                val ink = RemoteColors.primary
                val scale = size.width / 20
                scale(scale, pivot = Offset.Zero) { drawPath(outline, ink, style = Stroke(1.6f)) }
                drawLine(ink, Offset(4f, 9f) * scale, Offset(9f, 9f) * scale, scale * 1.5f)
                drawLine(ink, Offset(6.5f, 6.5f) * scale, Offset(6.5f, 11.5f) * scale, scale * 1.5f)
                drawCircle(ink, scale, Offset(13f, 10f) * scale)
                drawCircle(ink, scale, Offset(15f, 8f) * scale)
            }
            Spacer(Modifier.width(5.dp))
            Text("手柄", fontSize = font)
            Icon(RemoteIcons.KeyboardArrowRight, null, Modifier.size(16.dp).rotate(90f))
        }
    }
}

@Composable
private fun PadButton(
    app: TvLinkApp,
    button: RemoteKey,
    modifier: Modifier,
    shape: Shape = CircleShape,
    label: String = button.name,
    content: @Composable () -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier
            .semantics {
                contentDescription = label
                role = Role.Button
                onClick {
                    app.keyDown(button)
                    app.keyUp(button)
                    true
                }
            }.gamepadPointer(
                onPoint = {
                    if (!pressed) {
                        pressed = true
                        app.keyDown(button)
                    }
                },
                onRelease = {
                    pressed = false
                    app.keyUp(button)
                },
            ).absoluteOffset(y = if (pressed) 2.dp else 0.dp)
            .keyCap(shape, raised = !pressed),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun Shoulders(
    app: TvLinkApp,
    u: Dp,
    side: Dp,
    top: Dp,
) {
    for (left in listOf(true, false)) {
        val outer = if (left) RemoteKey.LT else RemoteKey.RT
        val inner = if (left) RemoteKey.LB else RemoteKey.RB
        val keys = if (left) listOf(outer, inner) else listOf(inner, outer)
        Row(
            Modifier.absoluteOffset(if (left) -side else side, top),
            horizontalArrangement = Arrangement.spacedBy(u * 3),
        ) {
            for (button in keys) {
                val corner = u * 4
                val shape =
                    RoundedCornerShape(
                        topStart = if (button == RemoteKey.LT) u * 11 else corner,
                        topEnd = if (button == RemoteKey.RT) u * 11 else corner,
                        bottomStart = corner,
                        bottomEnd = corner,
                    )
                PadButton(app, button, Modifier.size(u * 21, u * 13), shape) {
                    Text(button.name, fontSize = (u.value * 4).sp, fontWeight = FontWeight.Bold)
                    if (button == outer) {
                        Box(Modifier.absoluteOffset(y = u * 4.5f).size(u * 5, 1.5.dp).background(RemoteColors.primary))
                    }
                }
            }
        }
    }
}

@Composable
private fun ActionButtons(
    app: TvLinkApp,
    u: Dp,
    modifier: Modifier,
) {
    Box(modifier.size(u * 45), contentAlignment = Alignment.Center) {
        @Composable
        fun Face(
            button: RemoteKey,
            x: Int,
            y: Int,
            ink: Color,
        ) {
            PadButton(app, button, Modifier.absoluteOffset(u * x, u * y).size(u * 15)) {
                Text(button.name, color = ink, fontSize = (u.value * 6.5f).sp, fontWeight = FontWeight.Bold)
            }
        }
        Face(RemoteKey.Y, 0, -15, Color(0xFFFFCE83))
        Face(RemoteKey.X, -15, 0, Color(0xFF85BEFF))
        Face(RemoteKey.B, 15, 0, Color(0xFFFF8B83))
        Face(RemoteKey.A, 0, 15, Color(0xFF8CE5BB))
    }
}

@Composable
private fun GamepadCenter(
    app: TvLinkApp,
    u: Dp,
    height: Dp,
) {
    Row(Modifier.absoluteOffset(y = height * -0.2f), horizontalArrangement = Arrangement.spacedBy(u * 2)) {
        val size = Modifier.size(u * 11)
        val icon = Modifier.size(u * 5)
        PadButton(app, RemoteKey.HOME, size, label = "主页") { Icon(RemoteIcons.Home, null, icon) }
        PadButton(app, RemoteKey.BACK, size, label = "返回") { Icon(RemoteIcons.Undo, null, icon) }
        PadButton(app, RemoteKey.MENU, size, label = "菜单") { Icon(RemoteIcons.Menu, null, icon) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(u * 3)) {
        for (button in listOf(RemoteKey.SELECT, RemoteKey.START)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                PadButton(app, button, Modifier.size(u * 15, u * 9)) {
                    Canvas(Modifier.size(u * 3)) {
                        val edge = size.width
                        val stroke = Stroke(edge * 0.12f)
                        val ink = RemoteColors.onBackground
                        if (button == RemoteKey.SELECT) {
                            val box = size * 0.75f
                            drawRect(ink, size = box, style = stroke)
                            drawRect(Seam, Offset(edge, edge) * 0.25f, box)
                            drawRect(ink, Offset(edge, edge) * 0.25f, box, style = stroke)
                        } else {
                            val triangle =
                                Path().apply {
                                    moveTo(edge * 0.2f, 0f)
                                    lineTo(edge, edge / 2)
                                    lineTo(edge * 0.2f, edge)
                                    close()
                                }
                            drawPath(triangle, ink, style = stroke)
                        }
                    }
                }
                val font = (u.value * 2.8f).coerceAtLeast(9f).sp
                Text(button.name, color = RemoteColors.onSurfaceVariant, fontSize = font, lineHeight = font)
            }
        }
    }
}

private val Cross =
    GenericShape { size, _ ->
        val d = size.width
        val a = d * 0.32f
        val b = d - a
        val r = d * 0.03f
        moveTo(a + r, 0f)
        lineTo(b - r, 0f)
        quadraticTo(b, 0f, b, r)
        lineTo(b, a)
        lineTo(d - r, a)
        quadraticTo(d, a, d, a + r)
        lineTo(d, b - r)
        quadraticTo(d, b, d - r, b)
        lineTo(b, b)
        lineTo(b, d - r)
        quadraticTo(b, d, b - r, d)
        lineTo(a + r, d)
        quadraticTo(a, d, a, d - r)
        lineTo(a, b)
        lineTo(r, b)
        quadraticTo(0f, b, 0f, b - r)
        lineTo(0f, a + r)
        quadraticTo(0f, a, r, a)
        lineTo(a, a)
        lineTo(a, r)
        quadraticTo(a, 0f, a + r, 0f)
        close()
    }

@Composable
private fun CrossPad(
    app: TvLinkApp,
    u: Dp,
    modifier: Modifier,
) {
    var held by remember { mutableStateOf(emptySet<RemoteKey>()) }

    fun change(next: Set<RemoteKey>) {
        if (held == next) return
        (held - next).forEach(app::keyUp)
        (next - held).forEach(app::keyDown)
        held = next
    }
    Box(
        modifier.size(u * 43).gamepadPointer({ change(gamepadDirections(it)) }, { change(emptySet()) }),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.fillMaxSize().keyCap(Cross, raised = false).background(Color(0xFF141519)))
        Box(Modifier.size(u * 40).keyCap(Cross, raised = held.isEmpty()))
        Box(Modifier.size(u * 10).background(Brush.verticalGradient(listOf(Seam, Color(0xFF3B3C41))), CircleShape))

        @Composable
        fun Arrow(
            button: RemoteKey,
            label: String,
            angle: Float,
            x: Int,
            y: Int,
        ) {
            val position = Modifier.absoluteOffset(u * x, u * y).size(u * 13)
            Icon(
                RemoteIcons.KeyboardArrowRight,
                label,
                position
                    .semantics {
                        role = Role.Button
                        onClick {
                            app.keyDown(button)
                            app.keyUp(button)
                            true
                        }
                    }.padding(u * 2)
                    .rotate(angle),
                tint = if (button in held) RemoteColors.primary else RemoteColors.onBackground,
            )
        }
        Arrow(RemoteKey.UP, "上", -90f, 0, -13)
        Arrow(RemoteKey.DOWN, "下", 90f, 0, 13)
        Arrow(RemoteKey.LEFT, "左", 180f, -13, 0)
        Arrow(RemoteKey.RIGHT, "右", 0f, 13, 0)
    }
}

@Composable
private fun Sticks(
    app: TvLinkApp,
    epoch: Long,
    u: Dp,
    x: Dp,
    y: Dp,
) {
    var left by remember { mutableStateOf(Offset.Zero) }
    var right by remember { mutableStateOf(Offset.Zero) }

    fun emit(release: Boolean) {
        app.joystick(GamepadAxes(left.x, left.y, right.x, right.y), release = release, modeEpoch = epoch)
    }
    Stick("左摇杆", left, Modifier.absoluteOffset(-x, y).size(u * 36)) { point ->
        left = point ?: Offset.Zero
        emit(point == null)
    }
    Stick("右摇杆", right, Modifier.absoluteOffset(x, y).size(u * 36)) { point ->
        right = point ?: Offset.Zero
        emit(point == null)
    }
}

@Composable
private fun Stick(
    label: String,
    axis: Offset,
    modifier: Modifier,
    onMove: (Offset?) -> Unit,
) {
    Canvas(
        modifier
            .semantics { contentDescription = label }
            .gamepadPointer({ onMove(stickPosition(it)) }, { onMove(null) }),
    ) {
        val radius = size.width / 2
        drawCircle(Brush.verticalGradient(listOf(Color(0xFF111216), Color(0xFF404146))))
        drawCircle(Brush.radialGradient(listOf(Color(0xFF2C2D32), Color(0xFF0A0B0E))), radius * 0.94f)
        for (i in 0 until 40) {
            val major = i % 10 == 0
            rotate(i * 9f) {
                drawLine(
                    if (major) RemoteColors.primary else Color(0x55FFFFFF),
                    Offset(center.x, radius * 0.12f),
                    Offset(center.x, radius * 0.18f),
                    if (major) 1.6.dp.toPx() else 0.7.dp.toPx(),
                )
            }
        }
        val thumb = center + axis * (radius * 0.38f)
        val cap = radius * 0.59f

        fun gradient(
            top: Color,
            bottom: Color,
        ): Brush = Brush.verticalGradient(listOf(top, bottom), startY = thumb.y - cap, endY = thumb.y + cap)
        drawCircle(Color(0x88000000), cap * 1.08f, thumb + Offset(0f, cap * 0.1f))
        drawCircle(gradient(Color(0xFF77787F), Seam), cap, thumb)
        drawCircle(gradient(Color(0xFF494A51), Color(0xFF26272B)), cap * 0.96f, thumb)
        drawCircle(gradient(Seam, Color(0xFF45464D)), cap * 0.76f, thumb)
        for (row in -2..2) {
            for (col in -2..2) {
                if (row * row + col * col > 6) continue
                val dot = thumb + Offset(col.toFloat(), row.toFloat()) * (cap * 0.14f)
                drawCircle(Color(0x26FFFFFF), cap * 0.028f, dot + Offset(0f, 1f))
                drawCircle(Seam, cap * 0.028f, dot)
            }
        }
    }
}
