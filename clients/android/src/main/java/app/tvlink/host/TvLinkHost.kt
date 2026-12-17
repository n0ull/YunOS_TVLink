package app.tvlink.host

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelPhase
import app.tvlink.app.MonotonicClock
import app.tvlink.app.PropertyResult
import app.tvlink.app.PropertyView
import app.tvlink.app.RemoteMode
import app.tvlink.app.Screen
import app.tvlink.app.Severity
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp

private val LightColors =
    lightColorScheme(
        primary = Color(0xFF954609),
        background = Color(0xFFE9EAEE),
        surface = Color(0xFFF9F9FA),
        surfaceContainerHigh = Color(0xFFF9F9FA),
        surfaceContainerHighest = Color(0xFFF9F9FA),
        surfaceVariant = Color(0xFFDDDEE3),
        onSurface = Color(0xFF25262B),
        onSurfaceVariant = Color(0xFF595A62),
        onBackground = Color(0xFF25262B),
    )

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
    val headNotice = snapshot.notices.firstOrNull()
    val currentHeadNotice by rememberUpdatedState(headNotice)
    LaunchedEffect(headNotice?.id) {
        val notice = currentHeadNotice ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(
            message = notice.text,
            duration = if (notice.severity == Severity.ERROR) SnackbarDuration.Long else SnackbarDuration.Short,
        )
        app.acknowledgeNotice(notice.id)
    }
    val mainScreen = snapshot.screen as? Screen.Main
    val canGoBack = mainScreen != null && mainScreen.tab != Tab.REMOTE
    BackHandler(enabled = canGoBack) { app.back() }
    val dark = mainScreen?.tab == Tab.REMOTE || isSystemInDarkTheme()
    val colors = if (dark) RemoteColors else LightColors
    val gamepad = mainScreen?.tab == Tab.REMOTE && snapshot.remote.mode == RemoteMode.JOYSTICK
    MaterialTheme(colorScheme = colors) {
        Scaffold(
            snackbarHost = { SnackbarHost(snackbarHostState) },
            bottomBar = {
                if (mainScreen != null && !gamepad) MainTabRow(mainScreen.tab, app::openTab)
            },
        ) { innerPadding ->
            Box(modifier = Modifier.fillMaxSize().padding(innerPadding)) {
                if (mainScreen != null) {
                    ConnectedScreen(
                        snapshot = snapshot,
                        app = app,
                        clock = services.clock,
                    )
                } else {
                    DevicePickerScreen(snapshot, app, services.clock)
                }
            }
        }
    }
}

/**
 * Launches the system picker for the app's in-flight request at the host root and
 * delivers the result tagged with the request that actually owns the launch, so a
 * stale result (picker opened for a cancelled/superseded pick) is dropped instead
 * of completing a later pick.
 *
 * Launch ownership lives in the stable [AndroidMediaPicker]: this composition only
 * claims a launch the owner has not granted yet. An Activity rebuild re-runs this
 * effect but the claim fails for the already-launched request, so the same
 * unfinished request is never launched twice; a logically cancelled request keeps
 * the native occupancy until its late callback arrives, and only then may the
 * queued next request claim the launch. The occupied-request effect key makes
 * that freeing re-run this effect for the queued request.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun MediaPickerLauncher(picker: AndroidMediaPicker) {
    val pendingPick by picker.pendingPick.collectAsState()
    val nativeOccupiedPick by picker.nativeOccupiedPick.collectAsState()
    val launcher =
        rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            picker.deliverNativeResult(uri)
        }
    LaunchedEffect(pendingPick, nativeOccupiedPick) {
        val pick = pendingPick ?: return@LaunchedEffect
        if (!picker.tryClaimLaunch(pick.requestId)) return@LaunchedEffect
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
) {
    val mainScreen = snapshot.screen as Screen.Main
    var leftHand by rememberSaveable { mutableStateOf(false) }
    var order by rememberSaveable { mutableStateOf(BackPosition.FOLLOW) }
    val page = Modifier.fillMaxSize().background(pageBackdrop()).padding(horizontal = 16.dp, vertical = 8.dp)
    when (mainScreen.tab) {
        Tab.REMOTE -> {
            RemoteScreen(snapshot, app, clock, leftHand, order, onSwap = { leftHand = !leftHand })
        }

        Tab.CAST -> {
            Column(page) {
                var showDevice by remember { mutableStateOf(false) }
                DeviceButton(snapshot, Modifier.fillMaxWidth()) { showDevice = true }
                if (showDevice) DeviceSheet(snapshot, app, clock) { showDevice = false }
                CastHostPanel(
                    app = app,
                    cast = snapshot.cast,
                    canPick = snapshot.idc.phase == ChannelPhase.CONNECTED,
                )
            }
        }

        Tab.SETTINGS -> {
            Column(page.verticalScroll(rememberScrollState())) {
                Text("设置", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.padding(top = 8.dp))
                SettingsPanel(snapshot, app, clock, order) { order = it }
            }
        }
    }
}

/**
 * Text-command dialog: the entered text is forwarded to the TV's ASR module as-is;
 * no recording or local speech recognition happens on the phone.
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
internal fun TextCommandDialog(
    app: TvLinkApp,
    available: Boolean,
    onDismiss: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文本指令") },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                label = { Text("输入指令文本，如“打开优酷”") },
                supportingText =
                    if (available) {
                        null
                    } else {
                        { Text("电视语音助手暂不可用") }
                    },
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(
                enabled = available && text.isNotBlank(),
                onClick = {
                    if (!app.state.value.remote.textCommandAvailable) return@TextButton
                    app.textCommand(text)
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
private fun SettingsPanel(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    order: BackPosition,
    onChange: (BackPosition) -> Unit,
) {
    val settings = snapshot.settings
    DeviceInformation(snapshot, app, clock)
    BackPositionSetting(order, onChange = onChange)
    Card(modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("已保存的设备", style = MaterialTheme.typography.titleMedium)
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
    Card(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("关于 TVLink", style = MaterialTheme.typography.titleMedium)
            InfoLine("应用版本", settings.appVersion)
            CastServerInfoLines(serverInfo = settings.serverInfo)
        }
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
private fun DeviceInformation(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
) {
    val device = snapshot.settings
    Card(Modifier.fillMaxWidth().padding(top = 12.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text("设备信息", style = MaterialTheme.typography.titleMedium)
            InfoLine("名称", device.deviceName.ifBlank { device.ip })
            InfoLine("IP 地址", device.ip)
            InfoLine("型号", device.deviceModel.orEmpty().ifBlank { "未知" })
            InfoLine("MAC 地址", device.mac ?: "仅通过 mDNS 发现时可用")
            InfoLine("IB 版本", device.ibVersion ?: "未知")
            InfoLine("媒体服务", device.mediaServerUrl ?: "不可用")
            HorizontalDivider(Modifier.padding(top = 8.dp))
            ConnectionChannels(snapshot, app, clock)
            TextButton(onClick = app::disconnect, modifier = Modifier.fillMaxWidth()) { Text("断开当前设备") }
        }
    }
}
