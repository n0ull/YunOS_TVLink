package app.tvlink.host

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.AppSnapshot
import app.tvlink.app.Channel
import app.tvlink.app.ChannelFailure
import app.tvlink.app.ChannelPhase
import app.tvlink.app.ChannelView
import app.tvlink.app.GamepadAxes
import app.tvlink.app.MediaKind
import app.tvlink.app.MonotonicClock
import app.tvlink.app.MorePage
import app.tvlink.app.PropertyResult
import app.tvlink.app.PropertyView
import app.tvlink.app.RemoteKey
import app.tvlink.app.RemoteMode
import app.tvlink.app.Screen
import app.tvlink.app.Severity
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp

/**
 * Host entry mounted by MainActivity. The ViewModel is the stable owner of the app,
 * platform services, media picker and multicast lock; this composition only renders
 * the current snapshot, launches SAF picks and presents notices. One root
 * [SnackbarHost] serves both the device page and the main screen (S15).
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
fun TvLinkHost(viewModel: TvLinkHostViewModel) {
    val app = viewModel.app
    val services = viewModel.services
    // The SAF launcher lives at the host root (not inside the cast tab): switching
    // pages while the system picker is open must not lose the result callback.
    MediaPickerLauncher(picker = services.androidMediaPicker)
    val snapshot by app.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val presenter =
        remember(app, snackbarHostState) {
            NoticePresenter(
                showNotice = { notice ->
                    snackbarHostState.showSnackbar(
                        message = notice.text,
                        duration =
                            if (notice.severity == Severity.ERROR) {
                                SnackbarDuration.Long
                            } else {
                                SnackbarDuration.Short
                            },
                    )
                },
                acknowledgeNotice = app::acknowledgeNotice,
            )
        }
    val headNotice = snapshot.notices.firstOrNull()
    val currentHeadNotice by rememberUpdatedState(headNotice)
    // Keyed by the head notice's id: showing a notice confirms exactly that id when its
    // presentation ends; a preempting error cancels this effect without confirming the
    // preempted notice, and a late acknowledgement is ignored by the queue owner.
    LaunchedEffect(headNotice?.id) {
        val notice = currentHeadNotice ?: return@LaunchedEffect
        presenter.present(notice)
    }
    val mainScreen = snapshot.screen as? Screen.Main
    // 返回键：子页回上一级、非遥控根页回遥控页；遥控根页与设备页交给系统退出。
    val canGoBack =
        mainScreen != null && (mainScreen.more != null || mainScreen.tab != Tab.REMOTE)
    BackHandler(enabled = canGoBack) { app.back() }
    Scaffold(snackbarHost = { SnackbarHost(snackbarHostState) }) { innerPadding ->
        Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
            if (mainScreen != null) {
                ConnectedScreen(
                    snapshot = snapshot,
                    app = app,
                    clock = services.clock,
                    castPicker = services.androidMediaPicker,
                )
            } else {
                DevicePickerScreen(app)
            }
        }
    }
}

/**
 * Launches the system picker for the app's in-flight request at the host root and
 * delivers the result tagged with that request's id, so a stale result (picker opened
 * for a cancelled/superseded pick) is dropped instead of completing a later pick.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun MediaPickerLauncher(picker: AndroidMediaPicker) {
    val pendingPick by picker.pendingPick.collectAsState()
    var launchedRequestId by remember { mutableStateOf(0L) }
    var launchedKind by remember { mutableStateOf(MediaKind.VIDEO) }
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            picker.deliver(launchedRequestId, uri?.let { picker.sourceFor(it, launchedKind) })
        }
    LaunchedEffect(pendingPick) {
        val pick = pendingPick ?: return@LaunchedEffect
        launchedRequestId = pick.requestId
        launchedKind = pick.kind
        try {
            launcher.launch(pickerMime(pick.kind))
        } catch (_: Exception) {
            picker.deliver(pick.requestId, null)
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ConnectedScreen(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    castPicker: AndroidMediaPicker,
) {
    val settings = snapshot.settings
    val mainScreen = snapshot.screen as Screen.Main
    val isSettings = mainScreen.more == MorePage.SETTINGS
    // Settings and the screenshot page scroll as a whole so their controls stay
    // reachable in compact windows; drag surfaces (remote panels) never scroll.
    val isScrollablePage = isSettings || mainScreen.more == MorePage.SCREENSHOT
    val modifier = Modifier.fillMaxSize().padding(16.dp)
    Column(modifier = if (isScrollablePage) modifier.verticalScroll(rememberScrollState()) else modifier) {
        Text(text = settings.deviceName.ifBlank { "已连接" })
        ChannelStatus("电视控制通道", snapshot.idc, clock, Modifier.padding(top = 12.dp))
        ChannelStatus("遥控通道", snapshot.ib, clock)
        MainTabRow(app = app, currentTab = mainScreen.tab)
        if (mainScreen.tab == Tab.MORE) {
            MorePageRow(app = app, currentPage = mainScreen.more)
        }
        if (isSettings) {
            SettingsSection(
                ip = settings.ip,
                deviceName = settings.deviceName,
                deviceModel = settings.deviceModel,
                mac = settings.mac,
                ibVersion = settings.ibVersion,
                mediaServerUrl = settings.mediaServerUrl,
                appVersion = settings.appVersion,
                serverInfo = settings.serverInfo,
            )
            Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text("设备历史")
                    val savedDevice = snapshot.history
                    if (savedDevice == null) {
                        Text("暂无历史设备")
                    } else {
                        val name = savedDevice.name.ifBlank { savedDevice.ip }
                        Text(name)
                        if (name != savedDevice.ip) Text(savedDevice.ip)
                        TextButton(onClick = app::forgetHistory) { Text("忘记此设备") }
                    }
                }
            }
            SystemPropertyCard(
                app = app,
                propertyView = snapshot.propertyView,
                idcAvailable = snapshot.idc.phase == ChannelPhase.CONNECTED,
            )
        }
        when {
            mainScreen.more == MorePage.SCREENSHOT -> {
                ScreenshotPanel(app = app, screenshot = snapshot.screenshot)
            }

            mainScreen.more == MorePage.APPS -> {
                AppsPanel(
                    app = app,
                    apps = snapshot.apps,
                    deviceName = settings.deviceName,
                    selectionId = snapshot.idc.selectionId,
                )
            }

            mainScreen.tab == Tab.CAST && mainScreen.more == null -> {
                CastHostPanel(
                    app = app,
                    cast = snapshot.cast,
                    picker = castPicker,
                    idcAvailable = snapshot.idc.phase == ChannelPhase.CONNECTED,
                )
            }

            mainScreen.tab == Tab.REMOTE && mainScreen.more == null -> {
                RemotePanels(snapshot = snapshot, app = app)
            }

            else -> {}
        }
        Button(
            onClick = { app.retry(Channel.IDC, snapshot.idc.selectionId) },
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("重试电视控制通道")
        }
        Button(
            onClick = { app.retry(Channel.IB, snapshot.ib.selectionId) },
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("重试遥控通道")
        }
        Button(
            onClick = { app.disconnect() },
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("断开当前设备")
        }
    }
}

/** Main-tab entry row (spec §3.1): remote / cast / more, owned by the app navigation. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun MainTabRow(
    app: TvLinkApp,
    currentTab: Tab,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        NavTabButton(label = "遥控", target = Tab.REMOTE, current = currentTab, app = app, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(8.dp))
        NavTabButton(label = "投屏", target = Tab.CAST, current = currentTab, app = app, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(8.dp))
        NavTabButton(label = "更多", target = Tab.MORE, current = currentTab, app = app, modifier = Modifier.weight(1f))
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun NavTabButton(
    label: String,
    target: Tab,
    current: Tab,
    app: TvLinkApp,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = { app.openTab(target) },
        enabled = target != current,
        modifier = modifier,
    ) {
        Text(label)
    }
}

/** More-tab subpage entry row (spec §3.1): screenshot / app management / settings. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun MorePageRow(
    app: TvLinkApp,
    currentPage: MorePage?,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        NavMoreButton(
            label = "截屏",
            target = MorePage.SCREENSHOT,
            current = currentPage,
            app = app,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        NavMoreButton(
            label = "应用管理",
            target = MorePage.APPS,
            current = currentPage,
            app = app,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        NavMoreButton(
            label = "设置",
            target = MorePage.SETTINGS,
            current = currentPage,
            app = app,
            modifier = Modifier.weight(1f),
        )
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun NavMoreButton(
    label: String,
    target: MorePage,
    current: MorePage?,
    app: TvLinkApp,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = { app.openMore(target) },
        enabled = target != current,
        modifier = modifier,
    ) {
        Text(label)
    }
}

/** Remote tab panels plus the power confirmation; mode state is owned by the app. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming", "LongMethod") // Compose 约定可组合函数为 PascalCase
@Composable
private fun RemotePanels(
    snapshot: AppSnapshot,
    app: TvLinkApp,
) {
    var isTextCommandShown by remember { mutableStateOf(false) }
    RemoteModeSwitcher(mode = snapshot.remote.mode, app = app)
    when (snapshot.remote.mode) {
        RemoteMode.KEYPAD -> {
            KeypadPanel(app)
        }

        RemoteMode.TOUCHPAD -> {
            TouchpadPanel(
                app = app,
                pointerEnabled = snapshot.remote.pointerEnabled,
                modeEpoch = snapshot.remote.modeEpoch,
            )
        }

        RemoteMode.JOYSTICK -> {
            JoystickPanel(app = app, modeEpoch = snapshot.remote.modeEpoch)
        }

        RemoteMode.WHEEL -> {
            WheelPanel(
                app = app,
                pointerEnabled = snapshot.remote.pointerEnabled,
                modeEpoch = snapshot.remote.modeEpoch,
            )
        }
    }
    Button(
        onClick = { isTextCommandShown = true },
        modifier = Modifier.padding(top = 16.dp),
    ) {
        Text("文本指令")
    }
    if (isTextCommandShown) {
        TextCommandDialog(
            app = app,
            onDismiss = { isTextCommandShown = false },
        )
    }
    if (snapshot.remote.pendingPowerConfirmation) {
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
}

/** Mode entry row: switching is owned by the app; joystick and wheel need the IB channel. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun RemoteModeSwitcher(
    mode: RemoteMode,
    app: TvLinkApp,
) {
    Row(modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
        ModeButton(label = "按键", target = RemoteMode.KEYPAD, current = mode, app = app, modifier = Modifier.weight(1f))
        Spacer(modifier = Modifier.width(8.dp))
        ModeButton(
            label = "触控板",
            target = RemoteMode.TOUCHPAD,
            current = mode,
            app = app,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        ModeButton(
            label = "手柄",
            target = RemoteMode.JOYSTICK,
            current = mode,
            app = app,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(8.dp))
        ModeButton(label = "方向盘", target = RemoteMode.WHEEL, current = mode, app = app, modifier = Modifier.weight(1f))
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ModeButton(
    label: String,
    target: RemoteMode,
    current: RemoteMode,
    app: TvLinkApp,
    modifier: Modifier = Modifier,
) {
    Button(
        onClick = { app.setRemoteMode(target) },
        enabled = target != current,
        modifier = modifier,
    ) {
        Text(label)
    }
}

/**
 * Touchpad surface: drags become relative pointer moves and taps become left clicks.
 * Without IB the mouse area is disabled with an explanation, while the direction cluster
 * below keeps working through the normal key routing.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun TouchpadPanel(
    app: TvLinkApp,
    pointerEnabled: Boolean,
    modeEpoch: Long,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp))
                    // modeEpoch is the gesture key: a generation change cancels the gesture
                    // in flight, and every sample is sent with the epoch it was captured under.
                    .pointerInput(pointerEnabled, modeEpoch) {
                        if (pointerEnabled) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                app.touchpadMove(dragAmount.x.toInt(), dragAmount.y.toInt(), modeEpoch)
                            }
                        }
                    }.pointerInput(pointerEnabled, modeEpoch) {
                        if (pointerEnabled) {
                            detectTapGestures(onTap = { app.touchpadClick(modeEpoch) })
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            Text(if (pointerEnabled) "触控板" else "鼠标区域需要 IB 通道")
        }
        DPadCluster(app)
    }
}

/** Steering-wheel surface: the app reverses the drag into opposite mouse movement. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun WheelPanel(
    app: TvLinkApp,
    pointerEnabled: Boolean,
    modeEpoch: Long,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(170.dp)
                    .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(16.dp))
                    .pointerInput(pointerEnabled, modeEpoch) {
                        if (pointerEnabled) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                app.wheelMove(dragAmount.x.toInt(), dragAmount.y.toInt(), modeEpoch)
                            }
                        }
                    }.pointerInput(pointerEnabled, modeEpoch) {
                        if (pointerEnabled) {
                            detectTapGestures(onTap = { app.wheelClick(modeEpoch) })
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            Text(if (pointerEnabled) "方向盘" else "方向盘需要 IB 通道")
        }
        DPadCluster(app)
    }
}

/** Direction cluster shared by the pointer panels so keys remain usable without IB. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun DPadCluster(app: TvLinkApp) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        KeyButton(label = "▲", key = RemoteKey.UP, app = app, modifier = Modifier.fillMaxWidth())
        Row(modifier = Modifier.fillMaxWidth()) {
            KeyButton(label = "◀", key = RemoteKey.LEFT, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "OK", key = RemoteKey.OK, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "▶", key = RemoteKey.RIGHT, app = app, modifier = Modifier.weight(1f))
        }
        KeyButton(label = "▼", key = RemoteKey.DOWN, app = app, modifier = Modifier.fillMaxWidth())
    }
}

/**
 * Xbox-layout gamepad surface. Stick drags report normalized offsets clamped to the stick
 * radius; releasing one stick zeroes only that stick and sends a release frame, leaving
 * the other stick's value untouched.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming", "LongMethod") // Compose 约定可组合函数为 PascalCase
@Composable
private fun JoystickPanel(
    app: TvLinkApp,
    modeEpoch: Long,
) {
    var leftX by remember(modeEpoch) { mutableStateOf(0f) }
    var leftY by remember(modeEpoch) { mutableStateOf(0f) }
    var rightX by remember(modeEpoch) { mutableStateOf(0f) }
    var rightY by remember(modeEpoch) { mutableStateOf(0f) }

    fun emitAxes(release: Boolean) {
        app.joystick(
            GamepadAxes(leftX = leftX, leftY = leftY, rightX = rightX, rightY = rightY),
            release = release,
            modeEpoch = modeEpoch,
        )
    }

    Column(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            KeyButton(label = "SELECT", key = RemoteKey.SELECT, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "START", key = RemoteKey.START, app = app, modifier = Modifier.weight(1f))
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            KeyButton(label = "LB", key = RemoteKey.LB, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "LT", key = RemoteKey.LT, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "RB", key = RemoteKey.RB, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "RT", key = RemoteKey.RT, app = app, modifier = Modifier.weight(1f))
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            StickArea(
                label = "左摇杆",
                modeEpoch = modeEpoch,
                onValue = { x, y ->
                    leftX = x
                    leftY = y
                    emitAxes(release = false)
                },
                onRelease = {
                    leftX = 0f
                    leftY = 0f
                    emitAxes(release = true)
                },
            )
            Spacer(modifier = Modifier.width(16.dp))
            StickArea(
                label = "右摇杆",
                modeEpoch = modeEpoch,
                onValue = { x, y ->
                    rightX = x
                    rightY = y
                    emitAxes(release = false)
                },
                onRelease = {
                    rightX = 0f
                    rightY = 0f
                    emitAxes(release = true)
                },
            )
        }
        // The gamepad cross rows below are gamepad keys, not the generic remote direction
        // cluster: in joystick mode Remote routes them IB-only and never to an IDC click.
        Row(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
            KeyButton(label = "▲", key = RemoteKey.UP, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "▼", key = RemoteKey.DOWN, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "◀", key = RemoteKey.LEFT, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "▶", key = RemoteKey.RIGHT, app = app, modifier = Modifier.weight(1f))
        }
        Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Spacer(modifier = Modifier.weight(1f))
            KeyButton(label = "Y", key = RemoteKey.Y, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.weight(2f))
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            KeyButton(label = "X", key = RemoteKey.X, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.weight(1f))
            KeyButton(label = "B", key = RemoteKey.B, app = app, modifier = Modifier.weight(1f))
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            Spacer(modifier = Modifier.weight(1f))
            KeyButton(label = "A", key = RemoteKey.A, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.weight(2f))
        }
    }
}

/** One draggable stick: accumulated drag clamped to its radius, reported normalized -1..1. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun StickArea(
    label: String,
    modeEpoch: Long,
    onValue: (x: Float, y: Float) -> Unit,
    onRelease: () -> Unit,
) {
    // A new generation resets the stick: the drag in flight is cancelled and its release
    // is never sent under the old epoch.
    var offset by remember(label, modeEpoch) { mutableStateOf(Offset.Zero) }
    val currentOffset by rememberUpdatedState(offset)
    BoxWithConstraints(modifier = Modifier.size(150.dp)) {
        val radiusPx = with(LocalDensity.current) { maxWidth.toPx() } / 2f
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surfaceVariant, CircleShape)
                    .pointerInput(label, radiusPx, modeEpoch) {
                        // Lock this gesture's release action and epoch at drag
                        // start: cancelling after a recomposition under a new
                        // epoch must release the gesture that actually started,
                        // never the newest composition's callback via updated state.
                        var gestureOnValue = onValue
                        var gestureOnRelease = onRelease
                        detectDragGestures(
                            onDragStart = {
                                gestureOnValue = onValue
                                gestureOnRelease = onRelease
                            },
                            onDragEnd = {
                                offset = Offset.Zero
                                gestureOnRelease()
                            },
                            onDragCancel = {
                                offset = Offset.Zero
                                gestureOnRelease()
                            },
                        ) { change, dragAmount ->
                            change.consume()
                            val candidate = currentOffset + dragAmount
                            val clamped = clampToRadius(candidate, radiusPx)
                            offset = clamped
                            gestureOnValue(
                                (clamped.x / radiusPx).coerceIn(-1f, 1f),
                                (clamped.y / radiusPx).coerceIn(-1f, 1f),
                            )
                        }
                    },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier =
                    Modifier
                        .offset { IntOffset(offset.x.toInt(), offset.y.toInt()) }
                        .size(56.dp)
                        .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Text(label)
            }
        }
    }
}

private fun clampToRadius(
    offset: Offset,
    radiusPx: Float,
): Offset {
    if (radiusPx <= 0f) return Offset.Zero
    val length = kotlin.math.sqrt(offset.x * offset.x + offset.y * offset.y)
    if (length <= radiusPx) return offset
    val scale = radiusPx / length
    return Offset(offset.x * scale, offset.y * scale)
}

/** Keypad surface: press and release reach the app so it can own long-press repetition. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun KeypadPanel(app: TvLinkApp) {
    Column(modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            KeyButton(label = "电源", key = RemoteKey.POWER, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "魔键", key = RemoteKey.MAGIC, app = app, modifier = Modifier.weight(1f))
        }
        KeyButton(label = "▲", key = RemoteKey.UP, app = app, modifier = Modifier.fillMaxWidth())
        Row(modifier = Modifier.fillMaxWidth()) {
            KeyButton(label = "◀", key = RemoteKey.LEFT, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "OK", key = RemoteKey.OK, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "▶", key = RemoteKey.RIGHT, app = app, modifier = Modifier.weight(1f))
        }
        KeyButton(label = "▼", key = RemoteKey.DOWN, app = app, modifier = Modifier.fillMaxWidth())
        Row(modifier = Modifier.fillMaxWidth()) {
            KeyButton(label = "返回", key = RemoteKey.BACK, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "主页", key = RemoteKey.HOME, app = app, modifier = Modifier.weight(1f))
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(label = "菜单", key = RemoteKey.MENU, app = app, modifier = Modifier.weight(1f))
        }
        Row(modifier = Modifier.fillMaxWidth()) {
            KeyButton(
                label = "音量−",
                key = RemoteKey.VOLUME_DOWN,
                app = app,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(12.dp))
            KeyButton(
                label = "音量+",
                key = RemoteKey.VOLUME_UP,
                app = app,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun KeyButton(
    label: String,
    key: RemoteKey,
    app: TvLinkApp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier =
            modifier
                .padding(vertical = 4.dp)
                .height(52.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(12.dp))
                .pointerInput(key, app) {
                    detectTapGestures(
                        onPress = {
                            app.keyDown(key)
                            try {
                                awaitRelease()
                            } finally {
                                app.keyUp(key)
                            }
                        },
                    )
                },
        contentAlignment = Alignment.Center,
    ) {
        Text(text = label)
    }
}

/**
 * Text-command dialog: the entered text is forwarded to the TV's ASR module as-is;
 * no recording or local speech recognition happens on the phone.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun TextCommandDialog(
    app: TvLinkApp,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文本指令") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("输入指令文本，如“打开优酷”") },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(
                onClick = {
                    app.textCommand(text)
                    text = ""
                    onDismiss()
                },
            ) { Text("发送") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** Settings-page system-property card: one read-only query at a time, result shown inline. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun SystemPropertyCard(
    app: TvLinkApp,
    propertyView: PropertyView,
    idcAvailable: Boolean,
) {
    var key by remember { mutableStateOf("") }
    val property = propertyView.result
    Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("系统属性")
            if (!idcAvailable) {
                Text("电视控制通道不可用", modifier = Modifier.padding(top = 4.dp))
            }
            Row(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                OutlinedTextField(
                    value = key,
                    onValueChange = { key = it },
                    label = { Text("属性键，如 ro.product.model") },
                    singleLine = true,
                    isError = propertyView.errorText != null,
                    enabled = idcAvailable,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Button(onClick = { app.queryProperty(key) }, enabled = idcAvailable) {
                    Text("查询")
                }
            }
            // A locally rejected key is reported here in the card, not only via Snackbar.
            propertyView.errorText?.let { errorText ->
                Text(
                    text = errorText,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            when (property) {
                is PropertyResult.Value -> {
                    Text(
                        text = "${property.key} = ${property.value.ifEmpty { "(空)" }}",
                        modifier = Modifier.padding(top = 8.dp),
                    )
                }

                PropertyResult.Unconfirmed -> {
                    Text(text = "查询结果未确认", modifier = Modifier.padding(top = 8.dp))
                }

                null -> {}
            }
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun SettingsSection(
    ip: String,
    deviceName: String,
    deviceModel: String?,
    mac: String?,
    ibVersion: String?,
    mediaServerUrl: String?,
    appVersion: String,
    serverInfo: app.tvlink.app.CastServerInfo?,
) {
    Column(modifier = Modifier.padding(top = 12.dp)) {
        Text("已连接设备")
        Text("IP：${ip.ifBlank { "未知" }}")
        Text("名称：${deviceName.ifBlank { "未知" }}")
        Text("型号：${deviceModel.orEmpty().ifBlank { "未知" }}")
        Text("MAC：${mac ?: "仅 mDNS 发现携带"}")
        Text("IB 版本：${ibVersion ?: "未知"}")
        Text("媒体服务：${mediaServerUrl ?: "不可用"}")
        Text("版本：$appVersion")
        CastServerInfoLines(serverInfo = serverInfo)
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ChannelStatus(
    label: String,
    view: ChannelView,
    clock: MonotonicClock,
    modifier: Modifier = Modifier,
) {
    val retryAt = view.retryAtMillis
    var now by remember(retryAt, clock) { mutableStateOf(clock.nowMillis()) }
    LaunchedEffect(retryAt, clock) {
        if (retryAt == null) return@LaunchedEffect
        while (now < retryAt) {
            clock.sleep(minOf(1_000L, retryAt - now))
            now = clock.nowMillis()
        }
    }
    Text(text = "$label：${view.statusText(now)}", modifier = modifier)
}

internal fun ChannelView.statusText(nowMillis: Long): String {
    val remaining = (retryAtMillis?.minus(nowMillis) ?: 0).coerceAtLeast(0)
    val seconds = (remaining + 999) / 1_000
    return when (phase) {
        ChannelPhase.IDLE -> "未连接"
        ChannelPhase.CONNECTING -> "连接中"
        ChannelPhase.CONNECTED -> "已连接"
        ChannelPhase.RETRYING -> if (seconds > 0) "重试中，$seconds 秒后重试" else "重试中"
        ChannelPhase.UNAVAILABLE -> if (failure == ChannelFailure.FIRST_CONNECT_FAILED) "连接失败" else "不可用"
    }
}
