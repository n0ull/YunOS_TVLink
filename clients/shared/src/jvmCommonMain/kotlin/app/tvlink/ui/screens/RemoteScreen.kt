// Compose 约定可组合函数为 PascalCase，本文件含多个可组合函数，统一文件级抑制
@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.tvlink.device.GamepadAxes
import app.tvlink.device.RemoteInputContext
import app.tvlink.device.RemoteMode
import app.tvlink.device.SensorKind
import app.tvlink.proto.ib.RcKey
import app.tvlink.ui.AppViewModel
import app.tvlink.ui.icons.AppIcons
import app.tvlink.ui.theme.Brand
import kotlin.math.roundToInt

private val RemoteMode.label: String
    get() =
        when (this) {
            RemoteMode.KEYPAD -> "按键"
            RemoteMode.TOUCHPAD -> "触控板"
            RemoteMode.JOYSTICK -> "手柄"
            RemoteMode.WHEEL -> "方向盘"
            RemoteMode.MOTION -> "体感"
        }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteScreen(vm: AppViewModel) {
    val remote =
        vm.rc.state
            .collectAsState()
            .value
    val mode = remote.mode
    val input = remote.input
    DisposableEffect(input) {
        onDispose { vm.rc.finishInput(input) }
    }
    var powerConfirm by remember(remote.selectionId) { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(16.dp)) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            RemoteMode.entries.forEachIndexed { i, m ->
                SegmentedButton(
                    selected = m == mode,
                    onClick = { vm.rc.setMode(m, remote.selectionId) },
                    enabled = !remote.isModeChanging && (m != RemoteMode.MOTION || vm.rc.hasMotionSensor),
                    shape = SegmentedButtonDefaults.itemShape(index = i, count = RemoteMode.entries.size),
                ) {
                    Text(m.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (mode) {
                RemoteMode.KEYPAD -> {
                    KeypadPanel(
                        onKey = {
                            if (it ==
                                RcKey.POWER
                            ) {
                                powerConfirm = true
                            } else {
                                vm.remote.keyClick(it, remote.selectionId)
                            }
                        },
                    )
                }

                RemoteMode.TOUCHPAD -> {
                    TouchpadPanel(vm, input, isPointerReady = remote.isIbReady) {
                        if (it ==
                            RcKey.POWER
                        ) {
                            powerConfirm = true
                        } else {
                            vm.remote.keyClick(it, remote.selectionId)
                        }
                    }
                }

                RemoteMode.JOYSTICK -> {
                    JoystickPanel(vm, input)
                }

                RemoteMode.WHEEL -> {
                    WheelPanel(vm, input)
                }

                RemoteMode.MOTION -> {
                    MotionPanel(vm, input)
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        // 原 BottomAppBar 整栏仅放一个语音按钮,白占一截垂直空间;改为底部居中单行
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
            key(remote.selectionId) {
                app.tvlink.ui.widgets
                    .VoiceButton(onText = { vm.remote.voiceText(it, remote.selectionId) })
            }
        }
    }

    if (powerConfirm) {
        AlertDialog(
            onDismissRequest = { powerConfirm = false },
            title = { Text("待机") },
            text = { Text("确定要让电视待机吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        vm.remote.keyClick(RcKey.POWER, remote.selectionId)
                        powerConfirm = false
                    },
                ) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { powerConfirm = false }) { Text("取消") } },
        )
    }

    val ime by vm.ime.view.collectAsState()
    ime?.let { prompt ->
        AlertDialog(
            onDismissRequest = { vm.ime.finish(prompt.id) },
            title = { Text("电视请求输入") },
            text = {
                OutlinedTextField(
                    value = prompt.text,
                    onValueChange = { vm.ime.change(prompt.id, it) },
                    label = { Text(prompt.hint.ifEmpty { "在手机上输入，实时同步到电视" }) },
                )
            },
            confirmButton = { TextButton(onClick = { vm.ime.finish(prompt.id) }) { Text("完成") } },
        )
    }
}

// ---------- keypad ----------

@Composable
private fun RcButton(
    label: String,
    modifier: Modifier = Modifier,
    size: Int = 64,
    onClick: () -> Unit,
) {
    Surface(
        onClick = {
            app.tvlink.ui.widgets
                .keyVibrate()
            onClick()
        },
        modifier = modifier.size(size.dp),
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        tonalElevation = 2.dp,
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.titleMedium)
        }
    }
}

/** 胶囊形功能键(SELECT/START):Xbox 菜单键的非圆形变体。 */
@Composable
private fun PillButton(
    label: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = {
            app.tvlink.ui.widgets
                .keyVibrate()
            onClick()
        },
        modifier = Modifier.width(76.dp).height(34.dp),
        shape = RoundedCornerShape(percent = 50),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        tonalElevation = 2.dp,
    ) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(label, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun KeypadPanel(onKey: (RcKey) -> Unit) {
    Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            RcButton("电源", size = 56) { onKey(RcKey.POWER) }
            RcButton("魔键", size = 56) { onKey(RcKey.MAGIC) }
        }
        // 控制区作为整体在剩余空间居中:长窄屏不再出现「电源贴顶/dpad 孤岛/底排贴底」
        // 三处大空档;各组间距固定,任何屏高下视觉节奏一致
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                RcButton("▲", size = 68) { onKey(RcKey.UP) }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RcButton("◀", size = 68) { onKey(RcKey.LEFT) }
                    Spacer(Modifier.width(16.dp))
                    RcButton("OK", size = 88) { onKey(RcKey.OK) }
                    Spacer(Modifier.width(16.dp))
                    RcButton("▶", size = 68) { onKey(RcKey.RIGHT) }
                }
                RcButton("▼", size = 68) { onKey(RcKey.DOWN) }
                Spacer(Modifier.height(20.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                    RcButton("返回") { onKey(RcKey.BACK) }
                    RcButton("主页") { onKey(RcKey.HOME) }
                    RcButton("菜单") { onKey(RcKey.MENU) }
                }
                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    RcButton("音量−") { onKey(RcKey.VOL_DOWN) }
                    RcButton("音量+") { onKey(RcKey.VOL_UP) }
                }
            }
        }
    }
}

// ---------- touchpad ----------

@Composable
private fun TouchpadPanel(
    vm: AppViewModel,
    input: RemoteInputContext,
    isPointerReady: Boolean,
    onKey: (RcKey) -> Unit,
) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val pointerModifier =
            if (isPointerReady) {
                Modifier
                    .pointerInput(input) {
                        detectDragGestures { change, drag ->
                            change.consume()
                            vm.rc.mouseMove(input, drag.x.roundToInt(), drag.y.roundToInt())
                        }
                    }.pointerInput(input) {
                        detectTapGestures(onTap = { vm.rc.mouseClick(input) })
                    }
            } else {
                Modifier
            }
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, MaterialTheme.shapes.medium)
                .then(pointerModifier),
            contentAlignment = Alignment.Center,
        ) {
            if (!isPointerReady) {
                Text(
                    "鼠标区域需要 IB 通道，下方方向键可用",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        // ponytail: 相对鼠标板无法滚动（IB 接口无 scroll 事件），长列表依赖电视侧光标/按键
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            RcButton("▲", size = 48) { onKey(RcKey.UP) }
            RcButton("▼", size = 48) { onKey(RcKey.DOWN) }
            RcButton("◀", size = 48) { onKey(RcKey.LEFT) }
            RcButton("▶", size = 48) { onKey(RcKey.RIGHT) }
            RcButton("OK", size = 48) { onKey(RcKey.OK) }
            RcButton("返回", size = 48) { onKey(RcKey.BACK) }
        }
    }
}

// ---------- joystick ----------

@Composable
private fun Stick(
    input: RemoteInputContext,
    size: Int = 140,
    onRelease: () -> Unit,
    onAxis: (x: Float, y: Float) -> Unit,
) {
    var knob by remember(input) { mutableStateOf(Offset.Zero) }
    val knobDp = (size * 0.37f).roundToInt()
    // 行程 = (盘面 − 摇杆帽)/2:帽沿始终不出界(旧值 50dp 硬编码,帽沿越界 6dp)
    val travelDp = (size - knobDp) / 2
    Box(
        Modifier
            .size(size.dp)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape)
            .pointerInput(size, input) {
                detectDragGestures(
                    onDragEnd = {
                        knob = Offset.Zero
                        onRelease()
                    },
                    onDragCancel = {
                        knob = Offset.Zero
                        onRelease()
                    },
                ) { change, drag ->
                    change.consume()
                    val max = travelDp.dp.toPx()
                    val nx = (knob.x + drag.x).coerceIn(-max, max)
                    val ny = (knob.y + drag.y).coerceIn(-max, max)
                    knob = Offset(nx, ny)

                    onAxis(nx / max, ny / max)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier
                .size(knobDp.dp)
                .offset { IntOffset(knob.x.roundToInt(), knob.y.roundToInt()) }
                .background(Brand.accentBrush, CircleShape),
        )
    }
}

@Composable
private fun JoystickPanel(
    vm: AppViewModel,
    input: RemoteInputContext,
) {
    var axes by remember(input) { mutableStateOf(GamepadAxes()) }

    // 窄屏适配:双列布局每列 ~150dp 宽,摇杆可放到 120dp(旧单排双摇杆 140dp 必溢出)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxWidth < 400.dp
        val stickSize = if (compact) 120 else 140
        val padBtnSize = if (compact) 40 else 48
        val dpadSize = if (compact) 36 else 44
        Column(Modifier.fillMaxSize()) {
            // Xbox 布局(实体手柄映射):肩键交错——LB/RB 居上靠外,LT/RT 下沉内移;
            // SELECT/START 收小居中;左列=L 摇杆+十字键,右列=ABXY 菱形+R 摇杆;
            // LS/RS 协议无键码,不布局
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Column {
                    RcButton("LB", size = 52) { vm.remote.keyClick(RcKey.PAD_LB, input.selectionId) }
                    Row {
                        Spacer(Modifier.width(40.dp))
                        RcButton("LT", size = 44) { vm.remote.keyClick(RcKey.PAD_LT, input.selectionId) }
                    }
                }
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    PillButton("SELECT") { vm.remote.keyClick(RcKey.PAD_SELECT, input.selectionId) }
                    PillButton("START") { vm.remote.keyClick(RcKey.PAD_START, input.selectionId) }
                }
                Column(horizontalAlignment = Alignment.End) {
                    RcButton("RB", size = 52) { vm.remote.keyClick(RcKey.PAD_RB, input.selectionId) }
                    Row {
                        RcButton("RT", size = 44) { vm.remote.keyClick(RcKey.PAD_RT, input.selectionId) }
                        Spacer(Modifier.width(40.dp))
                    }
                }
            }
            // 主区双列整体居中:左列 L 摇杆在上、十字键在下;右列 ABXY 在上、R 摇杆在下。
            // 列内间距固定,不随屏高漂移
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Stick(
                            input = input,
                            size = stickSize,
                            onRelease = {
                                axes = axes.copy(leftX = 0f, leftY = 0f)
                                vm.rc.joystick(input, axes, isRelease = true)
                            },
                        ) { x, y ->
                            axes = axes.copy(leftX = x, leftY = y)
                            vm.rc.joystick(input, axes)
                        }
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            RcButton("▲", size = dpadSize) { vm.remote.keyClick(RcKey.UP, input.selectionId) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RcButton("◀", size = dpadSize) { vm.remote.keyClick(RcKey.LEFT, input.selectionId) }
                                Spacer(Modifier.width(dpadSize.dp))
                                RcButton("▶", size = dpadSize) { vm.remote.keyClick(RcKey.RIGHT, input.selectionId) }
                            }
                            RcButton("▼", size = dpadSize) { vm.remote.keyClick(RcKey.DOWN, input.selectionId) }
                        }
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(20.dp),
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            RcButton("Y", size = padBtnSize) { vm.remote.keyClick(RcKey.PAD_Y, input.selectionId) }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                RcButton("X", size = padBtnSize) { vm.remote.keyClick(RcKey.PAD_X, input.selectionId) }
                                Spacer(Modifier.width(padBtnSize.dp))
                                RcButton("B", size = padBtnSize) { vm.remote.keyClick(RcKey.PAD_B, input.selectionId) }
                            }
                            RcButton("A", size = padBtnSize) { vm.remote.keyClick(RcKey.PAD_A, input.selectionId) }
                        }
                        Stick(
                            input = input,
                            size = stickSize,
                            onRelease = {
                                axes = axes.copy(rightX = 0f, rightY = 0f)
                                vm.rc.joystick(input, axes, isRelease = true)
                            },
                        ) { x, y ->
                            axes = axes.copy(rightX = x, rightY = y)
                            vm.rc.joystick(input, axes)
                        }
                    }
                }
            }
        }
    }
}

// ---------- steering wheel (real mouse mode) ----------

@Composable
private fun WheelPanel(
    vm: AppViewModel,
    input: RemoteInputContext,
) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceEvenly,
    ) {
        Text("拖动方向盘区域控制光标，单击为确认", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Box(
            Modifier
                .size(220.dp)
                .background(MaterialTheme.colorScheme.surfaceContainerHigh, CircleShape)
                .pointerInput(input) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        vm.rc.mouseMove(input, -drag.x.roundToInt(), -drag.y.roundToInt())
                    }
                }.pointerInput(input) {
                    detectTapGestures(onTap = { vm.rc.mouseClick(input) })
                },
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(80.dp).background(Brand.accentBrush, CircleShape))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
            RcButton("返回") { vm.remote.keyClick(RcKey.BACK, input.selectionId) }
            RcButton("主页") { vm.remote.keyClick(RcKey.HOME, input.selectionId) }
        }
    }
}

// ---------- motion (placeholder unless platform feeds sensors) ----------

@Composable
private fun MotionPanel(
    vm: AppViewModel,
    input: RemoteInputContext,
) {
    val sensor =
        remember {
            app.tvlink.ui.widgets
                .MotionSensor()
        }
    var isRunning by remember(input) { mutableStateOf(false) }
    DisposableEffect(input) {
        onDispose { sensor.stop() }
    }
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            AppIcons.SportsEsports,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(64.dp),
        )
        Spacer(Modifier.height(12.dp))
        val hasSensor = vm.rc.hasMotionSensor
        Text("体感遥控", style = MaterialTheme.typography.titleLarge)
        Text(
            if (hasSensor) {
                if (isRunning) "传感器数据正实时发送到电视" else "点击开始体感后发送传感器数据"
            } else {
                "当前设备无运动传感器，体感模式不可用"
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TextButton(enabled = hasSensor, onClick = {
            if (isRunning) {
                sensor.stop()
            } else {
                sensor.start(
                    onAccel = { x, y, z -> vm.rc.motion(input, SensorKind.ACCELEROMETER, x, y, z) },
                    onGyro = { x, y, z -> vm.rc.motion(input, SensorKind.GYROSCOPE, x, y, z) },
                )
            }
            isRunning = !isRunning
        }) { Text(if (isRunning) "停止体感" else "开始体感") }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            RcButton("OK") { vm.remote.keyClick(RcKey.OK, input.selectionId) }
            RcButton("返回") { vm.remote.keyClick(RcKey.BACK, input.selectionId) }
        }
    }
}
