package app.tvlink.host

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.ChannelFailure
import app.tvlink.app.ChannelPhase
import app.tvlink.app.ChannelView
import app.tvlink.app.DeviceCard
import app.tvlink.app.ScreenshotPinLease
import app.tvlink.app.TvLinkApp
import app.tvlink.link.Channel

/** Device page: search/stop, the cards found so far, manual IP entry, and the current notice. */
@Suppress(
    "FunctionNaming",
    "ktlint:standard:function-naming",
    "CyclomaticComplexMethod",
) // Compose 约定可组合函数为 PascalCase；页面状态分支集中在此组合函数。
@Composable
fun DevicePickerScreen(
    app: TvLinkApp,
    modifier: Modifier = Modifier,
) {
    val snapshot by app.state.collectAsStateWithLifecycle()
    var manualAddress by remember { mutableStateOf("") }
    val context = LocalContext.current
    var offlineSavePendingId by remember { mutableStateOf<Long?>(null) }
    var offlineSavePin by remember { mutableStateOf<ScreenshotPinLease?>(null) }
    var offlinePermissionDenied by remember { mutableStateOf(false) }
    var offlineSaveExpired by remember { mutableStateOf(false) }
    val currentOfflinePin by rememberUpdatedState(offlineSavePin)
    DisposableEffect(Unit) {
        onDispose { currentOfflinePin?.close() }
    }
    val offlinePermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val imageId = offlineSavePendingId
            offlineSavePendingId = null
            val pin = offlineSavePin
            offlineSavePin = null
            try {
                if (granted) {
                    imageId?.let { app.saveScreenshot(it) }
                } else if (imageId != null) {
                    offlinePermissionDenied = true
                }
            } finally {
                pin?.close()
            }
        }

    fun saveOffline(imageId: Long) {
        offlinePermissionDenied = false
        offlineSaveExpired = false
        val needsLegacyPermission =
            Build.VERSION.SDK_INT <= Build.VERSION_CODES.P &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
        if (needsLegacyPermission) {
            // Confirm the pin first; without it no system popup is ever shown.
            val pin = app.pinScreenshot(imageId)
            if (pin == null) {
                offlineSaveExpired = true
                return
            }
            offlineSavePin = pin
            offlineSavePendingId = imageId
            offlinePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            app.saveScreenshot(imageId)
        }
    }
    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        if (snapshot.searching) {
            Button(onClick = { app.stopSearch() }) { Text("停止搜索") }
        } else {
            Button(onClick = { app.searchDevices() }) { Text("搜索设备") }
        }
        snapshot.notices.firstOrNull()?.let { notice ->
            Text(
                text = notice.text,
                modifier =
                    Modifier
                        .padding(top = 8.dp)
                        // 界面按提示标识确认：点掉的是看到的那一条，不会误关后来者。
                        .clickable { app.acknowledgeNotice(notice.id) },
            )
        }
        // A selection whose first connections have not succeeded yet stays here:
        // both channels and their single-channel retries (carrying this snapshot's
        // selectionId) remain reachable without leaving the device page.
        if (snapshot.settings.ip.isNotEmpty()) {
            Column(modifier = Modifier.padding(top = 12.dp)) {
                Text("当前目标：${snapshot.settings.deviceName.ifBlank { snapshot.settings.ip }}")
                Text("电视控制通道：${channelPhaseText(snapshot.idc)}")
                Button(onClick = { app.retry(Channel.IDC, snapshot.idc.selectionId) }) {
                    Text("重试电视控制通道")
                }
                Text("遥控通道：${channelPhaseText(snapshot.ib)}")
                Button(onClick = { app.retry(Channel.IB, snapshot.ib.selectionId) }) {
                    Text("重试遥控通道")
                }
            }
        }
        // Q2: a retained screenshot survives disconnect; it can be saved from here
        // without reconnecting the TV first.
        val offlineImageId = snapshot.screenshot.displayedId ?: snapshot.screenshot.latestId
        if (offlineImageId != null) {
            Column(modifier = Modifier.padding(top = 12.dp)) {
                Text("离线截屏")
                Text("已保留一张截屏，可直接保存")
                Button(
                    onClick = { saveOffline(offlineImageId) },
                    enabled = offlineSavePendingId == null,
                    modifier = Modifier.padding(top = 8.dp),
                ) {
                    Text("保存截屏")
                }
                if (offlinePermissionDenied) {
                    Text(text = "未获得写外部存储权限，截图未保存", modifier = Modifier.padding(top = 4.dp))
                }
                if (offlineSaveExpired) {
                    Text(text = "截图已过期，无法保存", modifier = Modifier.padding(top = 4.dp))
                }
            }
        }
        if (!snapshot.searching) {
            val resultText =
                if (snapshot.devices.isEmpty()) "未发现设备" else "发现 ${snapshot.devices.size} 个设备"
            Text(text = resultText, modifier = Modifier.padding(top = 8.dp))
        }
        LazyColumn {
            items(snapshot.devices, key = { it.ip }) { card ->
                DeviceCardRow(card = card, onClick = { app.connect(card) })
            }
        }
        OutlinedTextField(
            value = manualAddress,
            onValueChange = { manualAddress = it },
            label = { Text("手动输入 IP") },
            isError = snapshot.manualInputError != null,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
        )
        snapshot.manualInputError?.let { error ->
            Text(text = error, modifier = Modifier.padding(top = 4.dp))
        }
        Button(
            onClick = { app.connect(manualAddress.trim()) },
            modifier = Modifier.padding(top = 8.dp),
        ) {
            Text("连接")
        }
    }
}

private fun channelPhaseText(view: ChannelView): String =
    when (view.phase) {
        ChannelPhase.IDLE -> {
            "未连接"
        }

        ChannelPhase.CONNECTING -> {
            "连接中"
        }

        ChannelPhase.CONNECTED -> {
            "已连接"
        }

        ChannelPhase.RETRYING -> {
            "重试中"
        }

        ChannelPhase.UNAVAILABLE -> {
            if (view.failure == ChannelFailure.FIRST_CONNECT_FAILED) "连接失败" else "不可用"
        }
    }

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun DeviceCardRow(
    card: DeviceCard,
    onClick: () -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickable(onClick = onClick)
                .padding(vertical = 12.dp),
    ) {
        Column {
            Text(card.title)
            Text(card.ip)
            if (card.model.isNotEmpty()) Text(card.model)
            if (card.mac.isNotEmpty()) Text(card.mac)
            if (card.ibVersion.isNotEmpty()) Text("IB 版本 ${card.ibVersion}")
            card.badge?.let { Text(it) }
            card.detail?.let { Text(it) }
        }
    }
}
