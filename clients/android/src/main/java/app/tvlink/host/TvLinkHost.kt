package app.tvlink.host

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelPhase
import app.tvlink.app.MorePage
import app.tvlink.app.Screen
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp
import app.tvlink.app.createApp
import app.tvlink.link.Channel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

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
            CoroutineScope(services.dispatcher).launch { app.close() }
        }
    }
    val snapshot by app.state.collectAsStateWithLifecycle()
    val mainScreen = snapshot.screen as? Screen.Main
    // 返回键：子页回上一级、非遥控根页回遥控页；遥控根页与设备页交给系统退出。
    val canGoBack =
        mainScreen != null && (mainScreen.more != null || mainScreen.tab != Tab.REMOTE)
    BackHandler(enabled = canGoBack) { app.back() }
    if (mainScreen != null) {
        ConnectedScreen(snapshot = snapshot, app = app)
    } else {
        DevicePickerScreen(app)
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ConnectedScreen(
    snapshot: AppSnapshot,
    app: TvLinkApp,
) {
    val settings = snapshot.settings
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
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
        Text(text = "电视控制通道：${snapshot.idc.phase.statusText()}", modifier = Modifier.padding(top = 12.dp))
        Text(text = "遥控通道：${snapshot.ib.phase.statusText()}")
        val mainScreen = snapshot.screen as Screen.Main
        if (mainScreen.more == MorePage.SETTINGS) {
            SettingsSection(
                ip = settings.ip,
                deviceName = settings.deviceName,
                deviceModel = settings.deviceModel,
                mac = settings.mac,
                ibVersion = settings.ibVersion,
                mediaServerUrl = settings.mediaServerUrl,
                appVersion = settings.appVersion,
            )
        }
        if (mainScreen.more != MorePage.SETTINGS) {
            Button(
                onClick = { app.openMore(MorePage.SETTINGS) },
                modifier = Modifier.padding(top = 16.dp),
            ) {
                Text("设置")
            }
        }
        Button(
            onClick = { app.retry(Channel.IDC, snapshot.idc.selectionId) },
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("重试电视控制通道")
        }
        Button(
            onClick = { app.disconnect() },
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("断开当前设备")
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

private fun ChannelPhase.statusText(): String =
    when (this) {
        ChannelPhase.IDLE -> "未连接"
        ChannelPhase.CONNECTING -> "连接中"
        ChannelPhase.CONNECTED -> "已连接"
        ChannelPhase.RETRYING -> "重试中"
        ChannelPhase.UNAVAILABLE -> "不可用"
    }
