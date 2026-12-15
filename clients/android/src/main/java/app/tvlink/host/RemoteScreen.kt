@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.host

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelPhase
import app.tvlink.app.MonotonicClock
import app.tvlink.app.RemoteKey
import app.tvlink.app.RemoteMode
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp

internal val RemoteColors =
    darkColorScheme(
        primary = Color(0xFFFFB775),
        onPrimary = Color(0xFF382009),
        background = Color(0xFF191A1E),
        surface = Color(0xFF24252A),
        onBackground = Color(0xFFF3F1EC),
        onSurface = Color(0xFFF3F1EC),
        onSurfaceVariant = Color(0xFFB2B3BA),
        surfaceVariant = Color(0xFF36373C),
    )

@Composable
internal fun MainTabRow(
    current: Tab,
    open: (Tab) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.background(colors.background).navigationBarsPadding()) {
        HorizontalDivider(color = colors.onBackground.copy(alpha = 0.08f))
        Row(Modifier.fillMaxWidth().selectableGroup()) {
            for (tab in Tab.entries) {
                val (label, icon) =
                    when (tab) {
                        Tab.REMOTE -> "遥控" to RemoteIcons.TvRemote
                        Tab.CAST -> "投屏" to RemoteIcons.Cast
                        Tab.MORE -> "更多" to RemoteIcons.MoreHoriz
                    }
                val active = tab == current
                val tint = if (active) colors.primary else colors.onSurfaceVariant
                Column(
                    Modifier
                        .weight(
                            1f,
                        ).selectable(active, role = Role.Tab, onClick = { open(tab) })
                        .padding(vertical = 9.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(icon, null, tint = tint)
                    Text(label, color = tint, fontSize = 12.sp, lineHeight = 18.sp)
                }
            }
        }
    }
}

internal enum class BackPosition(
    val label: String,
) {
    FOLLOW("跟随换手"),
    LEFT("返回固定在左"),
    RIGHT("返回固定在右"),
    ;

    fun keys(leftHand: Boolean): List<RemoteKey> {
        val backFirst = this == LEFT || (this == FOLLOW && leftHand)
        val keys = listOf(RemoteKey.BACK, RemoteKey.HOME, RemoteKey.MENU)
        return if (backFirst) keys else keys.reversed()
    }
}

@Composable
internal fun BackPositionSetting(
    order: BackPosition,
    onChange: (BackPosition) -> Unit,
) {
    Column(Modifier.fillMaxWidth().selectableGroup().padding(top = 12.dp)) {
        Text("遥控底排按键顺序", fontWeight = FontWeight.Bold)
        for (position in BackPosition.entries) {
            Row(
                Modifier.fillMaxWidth().height(48.dp).selectable(
                    selected = position == order,
                    role = Role.RadioButton,
                    onClick = { onChange(position) },
                ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(position == order, onClick = null, modifier = Modifier.padding(end = 12.dp))
                Text(position.label)
            }
        }
    }
}

private enum class Panel { DEVICE, MODE, EXTRAS, TEXT }

private val RemoteMode.label: String
    get() =
        when (this) {
            RemoteMode.KEYPAD -> "按键模式"
            RemoteMode.TOUCHPAD -> "触控板"
            RemoteMode.JOYSTICK -> "手柄"
        }

private val RemoteMode.icon: ImageVector
    get() =
        when (this) {
            RemoteMode.KEYPAD -> RemoteIcons.TvRemote
            RemoteMode.TOUCHPAD -> RemoteIcons.TouchpadMouse
            RemoteMode.JOYSTICK -> RemoteIcons.SportsEsports
        }

@Composable
internal fun RemoteScreen(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    leftHand: Boolean,
    order: BackPosition,
    onSwap: () -> Unit,
) {
    var panel by remember { mutableStateOf<Panel?>(null) }
    val mode = snapshot.remote.mode
    val backdrop = Brush.verticalGradient(listOf(Color(0xFF292A2F), Color(0xFF222328), RemoteColors.background))
    if (mode == RemoteMode.JOYSTICK) {
        RemoteGamepad(snapshot, app, onDevice = { panel = Panel.DEVICE }, onMode = { panel = Panel.MODE })
    } else {
        BoxWithConstraints(Modifier.fillMaxSize().background(backdrop), contentAlignment = Alignment.TopCenter) {
            val height = maxHeight.coerceAtLeast(404.dp)
            val keys = remember(maxWidth, height) { KeypadLayout(maxWidth, height) }
            val toolbar = keys.hasArc
            if (toolbar) Box(Modifier.matchParentSize().keypadArc(keys))
            val layout = Modifier.widthIn(max = keys.panelWidth).fillMaxWidth().padding(horizontal = keys.sidePadding)
            val compact = height < 432.dp
            val content = layout.verticalScroll(rememberScrollState()).height(height)
            Column(content) {
                // 保持主按键在拇指附近，让上方几组控件分摊长屏多出的高度。
                Spacer(Modifier.weight(1f))
                DeviceHeader(snapshot, compact, { panel = Panel.DEVICE }, { app.keyDown(RemoteKey.POWER) })
                Spacer(Modifier.weight(if (toolbar) 0.9f else 3f))
                ModeActions(mode, compact, toolbarLift = keys.toolbarLift.takeIf { toolbar }) { panel = it }
                Spacer(Modifier.weight(if (toolbar) 5f else 4f))
                RemoteDeck(snapshot, app, leftHand, order, onSwap, keys)
            }
        }
    }
    when (panel) {
        null -> Unit
        Panel.TEXT -> TextCommandDialog(app) { panel = null }
        Panel.DEVICE -> DeviceSheet(snapshot, app, clock) { panel = null }
        Panel.MODE -> ModeSheet(mode, app) { panel = null }
        Panel.EXTRAS -> ExtrasSheet(app, onClose = { panel = null }, onText = { panel = Panel.TEXT })
    }
    if (snapshot.remote.pendingPowerConfirmation) {
        PowerConfirmDialog(app)
    }
}

@Composable
private fun RemoteDeck(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    leftHand: Boolean,
    order: BackPosition,
    onSwap: () -> Unit,
    keys: KeypadLayout,
) {
    val remote = snapshot.remote
    val isTouchpad = remote.mode == RemoteMode.TOUCHPAD
    val hintText = if (isTouchpad && remote.pointerEnabled) "拖动移动指针，轻点左键" else "方向与音量加减可长按"
    Keypad(app, leftHand, order, onSwap, keys, hintText = hintText) { padMod ->
        if (isTouchpad) {
            TouchpadPad(app, remote.pointerEnabled, remote.modeEpoch, padMod)
        } else {
            DirectionPad(app, padMod)
        }
    }
}

@Composable
private fun PowerConfirmDialog(app: TvLinkApp) {
    AlertDialog(
        onDismissRequest = { app.dismissPower() },
        title = { Text("电源") },
        text = { Text("确定要关闭电源吗？") },
        confirmButton = {
            Button(onClick = { app.confirmPower() }) {
                Text("确认")
            }
        },
        dismissButton = {
            TextButton(onClick = { app.dismissPower() }) {
                Text("取消")
            }
        },
    )
}

@Composable
private fun DeviceHeader(
    snapshot: AppSnapshot,
    compact: Boolean,
    onDevice: () -> Unit,
    onPower: () -> Unit,
) {
    val idc = snapshot.idc.phase == ChannelPhase.CONNECTED
    val ib = snapshot.ib.phase == ChannelPhase.CONNECTED
    val status =
        when {
            idc && ib -> "已连接"
            idc -> "遥控通道 · ${snapshot.ib.statusText()}"
            ib -> "电视控制通道 · ${snapshot.idc.statusText()}"
            else -> "查看连接状态"
        }
    Row(Modifier.fillMaxWidth().height(if (compact) 52.dp else 72.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.weight(1f).clickable(onClick = onDevice).padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(RemoteIcons.Tv, null, Modifier.size(26.dp), tint = RemoteColors.primary)
            Column(Modifier.padding(horizontal = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        snapshot.settings.deviceName.ifBlank { snapshot.settings.ip },
                        modifier = Modifier.weight(1f, fill = false),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Icon(RemoteIcons.KeyboardArrowRight, null, Modifier.size(16.dp).rotate(90f))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val dot = if (idc && ib) Color(0xFF96D9B6) else RemoteColors.primary
                    Box(Modifier.size(6.dp).background(dot, CircleShape))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        status,
                        color = RemoteColors.onSurfaceVariant,
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        maxLines = 1,
                    )
                }
            }
        }
        Box(
            Modifier.size(48.dp).keyCap(CircleShape).clickable(role = Role.Button, onClick = onPower),
            Alignment.Center,
        ) {
            Icon(RemoteIcons.PowerSettingsNew, "电源", tint = Color(0xFFFF8985))
        }
    }
}

@Composable
private fun ModeActions(
    mode: RemoteMode,
    compact: Boolean,
    toolbarLift: Dp?,
    show: (Panel) -> Unit,
) {
    val toolbar = toolbarLift != null
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = if (compact) 2.dp else 6.dp)
            .offset(y = -(toolbarLift ?: 0.dp)),
        horizontalArrangement = Arrangement.spacedBy(if (toolbar) 0.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val action = Modifier.weight(1f).height(48.dp)
        ModeAction(mode.label, mode.icon, action, toolbar, dropdown = toolbar) { show(Panel.MODE) }
        if (toolbar) Box(Modifier.width(1.dp).height(20.dp).background(Color(0x1CFFFFFF)))
        ModeAction("扩展操作", RemoteIcons.GridView, action, toolbar) { show(Panel.EXTRAS) }
    }
}

@Composable
private fun ModeAction(
    label: String,
    icon: ImageVector,
    modifier: Modifier,
    toolbar: Boolean = false,
    dropdown: Boolean = false,
    onClick: () -> Unit,
) {
    val surface =
        if (toolbar) {
            modifier.clip(
                RoundedCornerShape(12.dp),
            )
        } else {
            modifier.keyCap(CircleShape, raised = false)
        }
    val tint = if (toolbar) Color(0xFFBFC0C6) else RemoteColors.onSurface
    Row(
        surface.clickable(role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(20.dp), tint = tint)
        Text(label, color = tint, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (dropdown) Icon(RemoteIcons.KeyboardArrowRight, null, Modifier.size(15.dp).rotate(90f), tint = tint)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DeviceSheet(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    onClose: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onClose, containerColor = RemoteColors.surface) {
        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                snapshot.settings.deviceName.ifBlank { snapshot.settings.ip },
                style = MaterialTheme.typography.titleLarge,
            )
            ChannelStatus("电视控制通道", snapshot.idc, clock)
            ChannelStatus("遥控通道", snapshot.ib, clock)
            TextButton(onClick = { app.disconnect() }) { Text("断开当前设备") }
            TextButton(onClick = onClose, modifier = Modifier.fillMaxWidth()) { Text("关闭") }
        }
    }
}

@Composable
private fun ModeSheet(
    current: RemoteMode,
    app: TvLinkApp,
    onClose: () -> Unit,
) {
    val gamepad = current == RemoteMode.JOYSTICK
    val modes = if (gamepad) listOf(RemoteMode.KEYPAD, RemoteMode.TOUCHPAD) else RemoteMode.entries
    MenuSheet("遥控模式", onClose, Modifier.selectableGroup()) {
        for (mode in modes) {
            MenuKey(mode.label, mode.icon, selected = mode == current) {
                onClose()
                if (mode != current) app.setRemoteMode(mode)
            }
        }
    }
}

@Composable
private fun ExtrasSheet(
    app: TvLinkApp,
    onClose: () -> Unit,
    onText: () -> Unit,
) {
    MenuSheet("扩展操作", onClose) {
        MenuKey("魔键", RemoteIcons.AutoFixHigh) {
            onClose()
            app.keyDown(RemoteKey.MAGIC)
            app.keyUp(RemoteKey.MAGIC)
        }
        MenuKey("文本指令", RemoteIcons.Keyboard, onClick = onText)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MenuSheet(
    title: String,
    onClose: () -> Unit,
    rowModifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        containerColor = RemoteColors.surface,
        dragHandle = {
            Box(
                Modifier
                    .padding(top = 11.dp, bottom = 6.dp)
                    .size(32.dp, 4.dp)
                    .background(Color(0xFF66676F), CircleShape),
            )
        },
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
                .verticalScroll(rememberScrollState())
                .padding(start = 20.dp, end = 20.dp, bottom = 28.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                IconButton(onClick = onClose, modifier = Modifier.offset(x = 10.dp)) {
                    Icon(RemoteIcons.Close, "关闭", Modifier.size(20.dp), tint = RemoteColors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(rowModifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
        }
    }
}

@Composable
private fun RowScope.MenuKey(
    label: String,
    icon: ImageVector,
    selected: Boolean? = null,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(22.dp)
    val active = selected == true
    val ink = if (active) RemoteColors.primary else RemoteColors.onSurface
    val face =
        if (active) {
            val inset = Brush.verticalGradient(listOf(Color(0xFF1B1918), Color(0xFF302B28)))
            Modifier.clip(shape).background(inset).border(1.dp, ink.copy(alpha = 0.45f), shape)
        } else {
            Modifier.keyCap(shape)
        }
    val action =
        if (selected == null) {
            face.clickable(role = Role.Button, onClick = onClick)
        } else {
            face.selectable(selected, role = Role.RadioButton, onClick = onClick)
        }
    Box(Modifier.weight(1f).heightIn(min = 96.dp).then(action), contentAlignment = Alignment.Center) {
        Column(
            Modifier.padding(vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(9.dp),
        ) {
            Icon(icon, null, Modifier.size(27.dp), tint = ink)
            Text(label, color = ink, fontSize = 15.sp, lineHeight = 20.sp)
        }
        if (active) {
            Icon(RemoteIcons.Check, null, Modifier.align(Alignment.TopEnd).padding(9.dp).size(16.dp), tint = ink)
        }
    }
}
