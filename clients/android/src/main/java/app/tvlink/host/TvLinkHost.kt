package app.tvlink.host

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelFailure
import app.tvlink.app.ChannelPhase
import app.tvlink.app.ChannelView
import app.tvlink.app.MorePage
import app.tvlink.app.RemoteKey
import app.tvlink.app.Screen
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp
import app.tvlink.app.createApp
import app.tvlink.app.historyFailureMessage
import app.tvlink.link.Channel
import app.tvlink.link.MonotonicClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * New-path host entry: builds the app on Android platform services, owns the
 * multicast lock for the picker lifetime, and closes the app on dispose.
 * Wiring MainActivity to this entry is deferred with the old-code removal (R6).
 */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
fun TvLinkHost() {
    val context = LocalContext.current
    val services = remember { AndroidPlatformServices(context) }
    val app = remember { createApp(services) }
    val multicastLock = remember { MulticastLock(context) }
    LaunchedEffect(app) {
        multicastLock.acquire()
        app.start()
    }
    DisposableEffect(app) {
        onDispose {
            multicastLock.release()
            CoroutineScope(services.dispatcher).launch {
                val message = app.close().historyFailureMessage ?: return@launch
                withContext(Dispatchers.Main) {
                    Toast.makeText(context.applicationContext, message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }
    val snapshot by app.state.collectAsStateWithLifecycle()
    val mainScreen = snapshot.screen as? Screen.Main
    // 返回键：子页回上一级、非遥控根页回遥控页；遥控根页与设备页交给系统退出。
    val canGoBack =
        mainScreen != null && (mainScreen.more != null || mainScreen.tab != Tab.REMOTE)
    BackHandler(enabled = canGoBack) { app.back() }
    if (mainScreen != null) {
        ConnectedScreen(snapshot = snapshot, app = app, clock = services.clock)
    } else {
        DevicePickerScreen(app)
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ConnectedScreen(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
) {
    val settings = snapshot.settings
    val mainScreen = snapshot.screen as Screen.Main
    val isSettings = mainScreen.more == MorePage.SETTINGS
    val modifier = Modifier.fillMaxSize().padding(16.dp)
    Column(modifier = if (isSettings) modifier.verticalScroll(rememberScrollState()) else modifier) {
        Text(text = settings.deviceName.ifBlank { "已连接" })
        snapshot.notices.firstOrNull()?.let { notice ->
            Text(
                text = notice.text,
                modifier =
                    Modifier
                        .padding(top = 8.dp)
                        .clickable { app.acknowledgeNotice(notice.id) },
            )
        }
        ChannelStatus("电视控制通道", snapshot.idc, clock, Modifier.padding(top = 12.dp))
        ChannelStatus("遥控通道", snapshot.ib, clock)
        if (isSettings) {
            SettingsSection(
                ip = settings.ip,
                deviceName = settings.deviceName,
                deviceModel = settings.deviceModel,
                mac = settings.mac,
                ibVersion = settings.ibVersion,
                mediaServerUrl = settings.mediaServerUrl,
                appVersion = settings.appVersion,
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
        } else {
            Button(
                onClick = { app.openMore(MorePage.SETTINGS) },
                modifier = Modifier.padding(top = 16.dp),
            ) {
                Text("设置")
            }
        }
        if (mainScreen.tab == Tab.REMOTE && mainScreen.more == null) {
            KeypadPanel(app)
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
