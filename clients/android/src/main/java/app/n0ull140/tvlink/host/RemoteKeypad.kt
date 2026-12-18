@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.n0ull140.tvlink.host

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxWithConstraintsScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.RemoteKey
import app.tvlink.app.TvLinkApp
import kotlin.math.abs

private val Cap = Brush.linearGradient(listOf(Color(0xFF42434A), Color(0xFF35363C), Color(0xFF292A2F)))
private val LowCap = Brush.verticalGradient(listOf(Color(0xFF35363B), Color(0xFF2E2F34)))
private val Rim = Brush.verticalGradient(listOf(Color(0x38FFFFFF), Color.Transparent, Color(0x77000000)))
internal val Amber = Brush.linearGradient(listOf(Color(0xFFFFD5A3), Color(0xFFFFB872), Color(0xFFEE9C53)))
internal val Seam = Color(0xFF191A1E)

internal fun Modifier.keyCap(
    shape: Shape,
    raised: Boolean = true,
    brush: Brush = if (raised) Cap else LowCap,
): Modifier =
    shadow(if (raised) 8.dp else 2.dp, shape)
        .clip(shape)
        .background(brush)
        .border(1.dp, Rim, shape)

// 键盘从底排向上排布，弧顶和换手提示都以方向区的上边缘为基准。
internal class KeypadLayout(
    width: Dp,
    height: Dp,
) {
    val sidePadding = 18.dp
    val panelWidth = minOf(width, 480.dp)
    private val innerWidth = panelWidth - sidePadding * 2
    val volumeWidth = (innerWidth * 0.19f).coerceAtLeast(52.dp)
    val gap = 16.dp
    private val padWidth = innerWidth - volumeWidth - gap
    val padHeight = minOf(padWidth, (height + 60.dp) * 0.36f, 316.dp).coerceAtLeast(180.dp)
    val bottomSpacing = ((height - 420.dp) * 0.13f).coerceIn(8.dp, 44.dp)
    val bottomKeyHeight = (height * 0.1f).coerceIn(52.dp, 74.dp)
    val padTop = height - bottomSpacing * 2 - bottomKeyHeight - padHeight

    // 原型的 645 dp 含底部 61 dp 导航栏，Compose 传入的是去掉导航栏后的高度。
    val hasArc = height >= 584.dp
    private val lift = if (hasArc) ((height - 565.dp) * 0.09f).coerceAtMost(28.dp) else 0.dp
    val toolbarLift = lift * 0.48f
    val hintLift = lift * 0.75f
    val arcTop = padTop - padHeight * 0.38f - lift * 1.85f
}

internal fun Modifier.keypadArc(layout: KeypadLayout): Modifier =
    drawBehind {
        val top = layout.arcTop.toPx()
        val rise = (layout.panelWidth * 0.09f).toPx()
        val path =
            Path().apply {
                moveTo(0f, top + rise)
                quadraticTo(size.width / 2f, top - rise, size.width, top + rise)
                lineTo(size.width, size.height)
                lineTo(0f, size.height)
                close()
            }
        val shading =
            Brush.verticalGradient(
                0f to Color(0xFF16171B),
                0.28f to Color(0xFF28292F),
                0.7f to Color(0x801C1D21),
                1f to Color.Transparent,
                startY = top,
                endY = (layout.padTop + layout.padHeight * 1.2f).toPx(),
            )
        drawPath(path, shading)
    }

@Composable
internal fun Keypad(
    app: TvLinkApp,
    leftHand: Boolean,
    order: BackPosition,
    onSwap: () -> Unit,
    layout: KeypadLayout,
    hintText: String,
    pad: @Composable (Modifier) -> Unit,
) {
    val swapLabel = if (leftHand) "切换到右手" else "切换到左手"
    val available = layout.panelWidth - layout.sidePadding * 2
    val showHint =
        with(LocalDensity.current) {
            val swapWidth = 24.dp + 13.sp.toDp() * swapLabel.length
            12.sp.toDp() * hintText.length + 8.dp + swapWidth <= available
        }
    Row(
        Modifier.fillMaxWidth().offset(y = -layout.hintLift).height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showHint) {
            Text(
                hintText,
                Modifier.weight(1f),
                color = RemoteColors.onSurfaceVariant,
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        } else {
            Spacer(Modifier.weight(1f))
        }
        Row(
            Modifier.fillMaxHeight().clickable(role = Role.Button, onClick = onSwap),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(RemoteIcons.SwapHoriz, null, Modifier.size(18.dp))
            Spacer(Modifier.width(6.dp))
            Text(swapLabel, fontSize = 13.sp)
        }
    }
    if (layout.hasArc) Spacer(Modifier.height(14.dp))
    Row(Modifier.fillMaxWidth().height(layout.padHeight), horizontalArrangement = Arrangement.spacedBy(layout.gap)) {
        if (!leftHand) VolumeKeys(app, layout.volumeWidth)
        pad(Modifier.weight(1f).fillMaxHeight())
        if (leftHand) VolumeKeys(app, layout.volumeWidth)
    }
    Row(
        Modifier.fillMaxWidth().padding(vertical = layout.bottomSpacing).height(layout.bottomKeyHeight),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        for (key in order.keys(leftHand)) {
            val (label, icon) =
                when (key) {
                    RemoteKey.BACK -> "返回" to RemoteIcons.Undo
                    RemoteKey.HOME -> "主页" to RemoteIcons.Home
                    else -> "菜单" to RemoteIcons.Menu
                }
            val source = remember(key) { MutableInteractionSource() }
            val pressed by source.collectIsPressedAsState()
            Column(
                Modifier
                    .weight(if (key == RemoteKey.BACK) 1.18f else 1f)
                    .fillMaxHeight()
                    .offset { IntOffset(0, if (pressed) 2.dp.roundToPx() else 0) }
                    .keyCap(RoundedCornerShape(24.dp), raised = !pressed)
                    .clickable(source, indication = null, role = Role.Button) { app.clickKey(key) },
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Icon(icon, null)
                Text(label, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
    }
}

private fun TvLinkApp.clickKey(key: RemoteKey) {
    keyDown(key)
    keyUp(key)
}

private fun Modifier.keyAction(
    app: TvLinkApp,
    key: RemoteKey,
    label: String,
): Modifier =
    semantics {
        contentDescription = label
        role = Role.Button
        onClick {
            app.clickKey(key)
            true
        }
    }

@Composable
private fun VolumeKeys(
    app: TvLinkApp,
    width: Dp,
) {
    Column(Modifier.width(width).fillMaxHeight().keyCap(CircleShape)) {
        for (key in listOf(RemoteKey.VOLUME_UP, RemoteKey.MUTE, RemoteKey.VOLUME_DOWN)) {
            val (label, icon) =
                when (key) {
                    RemoteKey.VOLUME_UP -> "增大音量" to RemoteIcons.Add
                    RemoteKey.MUTE -> "切换静音" to RemoteIcons.VolumeOff
                    else -> "减小音量" to RemoteIcons.Remove
                }
            val mute = key == RemoteKey.MUTE
            var pressed by remember { mutableStateOf(false) }
            Box(
                Modifier
                    .fillMaxWidth()
                    .weight(if (mute) 0.28f else 0.36f)
                    .background(if (pressed) Seam else Color.Transparent)
                    .keyAction(app, key, label)
                    .pointerInput(app, key) {
                        detectTapGestures(
                            onPress = {
                                pressed = true
                                app.keyDown(key)
                                try {
                                    tryAwaitRelease()
                                } finally {
                                    pressed = false
                                    app.keyUp(key)
                                }
                            },
                        )
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    icon,
                    null,
                    Modifier.size(if (mute) 20.dp else 28.dp),
                    tint = if (pressed) RemoteColors.primary else RemoteColors.onBackground,
                )
            }
            if (key != RemoteKey.VOLUME_DOWN) HorizontalDivider(color = Seam)
        }
    }
}

// The two diagonal seams meet in the centre even when a short screen flattens the pad.
internal fun directionAt(
    x: Float,
    y: Float,
): RemoteKey {
    val dx = x - 0.5f
    val dy = y - 0.5f
    if (abs(dx) > abs(dy)) return if (dx < 0) RemoteKey.LEFT else RemoteKey.RIGHT
    return if (dy < 0) RemoteKey.UP else RemoteKey.DOWN
}

@Composable
internal fun DirectionFrame(
    app: TvLinkApp,
    modifier: Modifier,
    content: @Composable BoxWithConstraintsScope.(held: RemoteKey?) -> Unit,
) {
    var held by remember { mutableStateOf<RemoteKey?>(null) }
    BoxWithConstraints(
        modifier
            .keyCap(RoundedCornerShape(28))
            .drawBehind {
                val bottomRight = Offset(size.width, size.height)
                val bottomLeft = Offset(0f, size.height)
                val topRight = Offset(size.width, 0f)
                val edge = Offset(0f, 1.dp.toPx())
                drawLine(Color(0x20FFFFFF), edge, bottomRight + edge)
                drawLine(Color(0x20FFFFFF), bottomLeft + edge, topRight + edge)
                drawLine(Seam, Offset.Zero, bottomRight)
                drawLine(Seam, bottomLeft, topRight)
            }.pointerInput(app) {
                detectTapGestures(
                    onPress = { point ->
                        val key = directionAt(point.x / size.width, point.y / size.height)
                        held = key
                        app.keyDown(key)
                        try {
                            tryAwaitRelease()
                        } finally {
                            held = null
                            app.keyUp(key)
                        }
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        content(held)
    }
}

@Composable
internal fun BoxWithConstraintsScope.DirectionArrows(
    app: TvLinkApp,
    held: RemoteKey?,
    rim: Dp? = null,
) {
    val iconSize =
        when {
            rim == null -> 34.dp
            rim < 32.dp -> 22.dp
            else -> 24.dp
        }
    val highlight = if (rim == null) 48.dp else iconSize + 4.dp

    @Composable
    fun Arrow(
        key: RemoteKey,
        label: String,
        rotation: Float,
        modifier: Modifier,
    ) {
        val active = key == held
        Box(modifier.keyAction(app, key, label), contentAlignment = Alignment.Center) {
            Box(
                Modifier.size(highlight).background(if (active) Seam else Color.Transparent, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    RemoteIcons.KeyboardArrowRight,
                    null,
                    Modifier.size(iconSize).rotate(rotation),
                    tint = if (active) RemoteColors.primary else RemoteColors.onBackground,
                )
            }
        }
    }

    // directionAt 使用屏幕物理坐标，RTL 下左右箭头也要保持原位。
    val dx = if (rim == null) maxWidth * 0.34f else (maxWidth - rim) / 2
    val dy = if (rim == null) maxHeight * 0.34f else (maxHeight - rim) / 2
    val thickness = rim ?: 48.dp
    Arrow(RemoteKey.UP, "上", -90f, Modifier.absoluteOffset(y = -dy).size(48.dp, thickness))
    Arrow(RemoteKey.LEFT, "左", 180f, Modifier.absoluteOffset(x = -dx).size(thickness, 48.dp))
    Arrow(RemoteKey.RIGHT, "右", 0f, Modifier.absoluteOffset(x = dx).size(thickness, 48.dp))
    Arrow(RemoteKey.DOWN, "下", 90f, Modifier.absoluteOffset(y = dy).size(48.dp, thickness))
}

@Composable
internal fun DirectionPad(
    app: TvLinkApp,
    modifier: Modifier,
) {
    DirectionFrame(app, modifier) { held ->
        DirectionArrows(app, held)
        val diameter = minOf(maxWidth * 0.36f, maxHeight * 0.43f)
        val source = remember { MutableInteractionSource() }
        val pressed by source.collectIsPressedAsState()
        Box(
            Modifier
                .size(diameter + 14.dp)
                .background(Seam, CircleShape)
                .padding(7.dp)
                .offset { IntOffset(0, if (pressed) 2.dp.roundToPx() else 0) }
                .fillMaxSize()
                .keyCap(CircleShape, raised = !pressed, brush = Amber)
                .clickable(source, indication = null, role = Role.Button) { app.clickKey(RemoteKey.OK) },
            contentAlignment = Alignment.Center,
        ) {
            Text("OK", color = RemoteColors.onPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
    }
}
