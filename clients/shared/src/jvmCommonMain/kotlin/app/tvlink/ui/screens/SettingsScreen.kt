// Compose 约定可组合函数为 PascalCase，本文件含多个可组合函数，统一文件级抑制
@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.tvlink.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import app.tvlink.connection.ModuleRef
import app.tvlink.device.DongleConfirmation
import app.tvlink.device.DongleDisruption
import app.tvlink.device.DongleSettingService
import app.tvlink.device.PropertyQuery
import app.tvlink.ui.AppViewModel
import app.tvlink.ui.icons.AppIcons

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(vm: AppViewModel) {
    var propKey by remember { mutableStateOf("") }
    val appView by vm.appView.collectAsState()
    val selection = appView.selection
    val device = selection.target
    val prop by vm.props.state.collectAsState()
    val dongle by vm.dongleSettings.view.collectAsState()
    val castState by vm.cast.state.collectAsState()
    Column(Modifier.fillMaxSize()) {
        TopAppBar(
            title = { Text("设置") },
            navigationIcon = {
                IconButton(onClick = { vm.navBack() }) {
                    Icon(AppIcons.ArrowBack, contentDescription = "返回")
                }
            },
        )
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
            ElevatedCard(Modifier.fillMaxWidth()) {
                Column {
                    GroupHeader("当前连接")
                    SettingItem(AppIcons.Tv, "设备", device?.name.orEmpty())
                    SettingItem(AppIcons.Memory, "型号", fieldValue(device?.model, "未知"))
                    SettingItem(AppIcons.Wifi, "IP", device?.ip.orEmpty())
                    SettingItem(AppIcons.Link, "MAC", fieldValue(device?.mac, "未获取（仅 mDNS 发现携带）"))
                    val isIbConnected = selection.ib.phase == app.tvlink.device.ChannelPhase.READY
                    val ibVersion = selection.ibVersion ?: if (isIbConnected) "未知（握手未报告版本）" else "未连接"
                    SettingItem(AppIcons.Memory, "IB 版本", ibVersion)
                    SettingItem(AppIcons.Wifi, "媒体服务", castState.mediaServerUrl.ifEmpty { "未启动" })
                    ChannelConnection(vm, app.tvlink.device.ConnectionChannel.IDC, selection.idc)
                    ChannelConnection(vm, app.tvlink.device.ConnectionChannel.IB, selection.ib)
                    // 断开 = 结束本次会话；历史直连记录保留（原 App 语义），冷启动仍自动直连
                    FilledTonalButton(
                        onClick = { vm.disconnect() },
                        modifier = Modifier.fillMaxWidth().padding(16.dp),
                    ) { Text("断开当前设备") }
                }
            }

            Spacer(Modifier.height(12.dp))

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column {
                    GroupHeader("系统属性")
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = propKey,
                            onValueChange = { propKey = it },
                            label = { Text("prop key,如 ro.product.model") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        val propBusy = prop is PropertyQuery.Loading
                        FilledTonalButton(
                            onClick = { vm.queryProperty(propKey) },
                            enabled = propKey.isNotBlank() && !propBusy,
                        ) {
                            Text(if (propBusy) "查询中…" else "查询")
                        }
                    }
                    val propResult = prop as? PropertyQuery.Result
                    if (propResult != null) {
                        Text(
                            "${propResult.key} = ${propResult.value.ifEmpty { "(空)" }}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                        )
                    } else if (prop is PropertyQuery.Unconfirmed) {
                        Text("查询结果未确认", modifier = Modifier.padding(16.dp))
                    } else {
                        Spacer(Modifier.height(12.dp))
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            dongle.module?.let { module ->
                DongleSettingsCard(vm, module, dongle.info)
                Spacer(Modifier.height(12.dp))
            }

            ElevatedCard(Modifier.fillMaxWidth()) {
                Column {
                    GroupHeader("关于")
                    SettingItem(AppIcons.Info, "TVLink 1.0", "YunOS 电视局域网控制客户端")
                    castState.serverInfo?.let { si ->
                        SettingItem(AppIcons.Cast, "投屏服务", si.serverVers.ifEmpty { "未知" })
                        SettingItem(AppIcons.Link, "投屏协议版本", si.protocolVers.ifEmpty { "未知" })
                        SettingItem(AppIcons.Tv, "投屏服务标识", si.displayName.ifEmpty { si.serverCode }.ifEmpty { "—" })
                        SettingItem(AppIcons.Memory, "投屏能力", si.features.ifEmpty { "—" })
                    }
                }
            }
        }
    }
}

/**
 * 魔投设置卡（仅当 dongle 设置模块在线时出现，docs/re/03 §B.3）：系统信息 + 分辨率切换
 * （列表下标即分辨率 id）+ 重启/恢复出厂（二次确认）/网络诊断/重新连网。
 */
@Composable
private fun DongleSettingsCard(
    vm: AppViewModel,
    module: ModuleRef,
    info: DongleSettingService.SysInfo?,
) {
    var expanded by remember(module) { mutableStateOf(false) }
    var confirm by remember(module) { mutableStateOf<DongleConfirmation?>(null) }
    val settings = vm.dongleSettings
    DisposableEffect(module) {
        onDispose { confirm?.let { settings.dismiss(it.id) } }
    }
    ElevatedCard(Modifier.fillMaxWidth()) {
        Column {
            GroupHeader("魔投设置")
            SettingItem(AppIcons.Memory, "固件版本", fieldValue(info?.firmware, "获取中…"))
            SettingItem(AppIcons.Wifi, "IP", fieldValue(info?.ip))
            SettingItem(AppIcons.Link, "MAC", fieldValue(info?.mac))
            SettingItem(AppIcons.Info, "SN", fieldValue(info?.sn))
            SettingItem(AppIcons.Tv, "UUID", fieldValue(info?.uuid))
            Box {
                ListItem(
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    headlineContent = { Text("分辨率") },
                    supportingContent = {
                        Text(fieldValue(info?.current, if (info == null) "获取中…" else "未知"))
                    },
                    modifier = Modifier.clickable(enabled = info != null) { expanded = true },
                )
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    info?.resolutions?.forEachIndexed { i, des ->
                        DropdownMenuItem(
                            text = { Text(des) },
                            onClick = {
                                expanded = false
                                if (!settings.adjustResolution(module, i)) vm.showNotice("当前模块无法接纳分辨率切换")
                            },
                        )
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = { confirm = settings.ask(module, DongleDisruption.REBOOT) },
                    Modifier.weight(1f),
                ) { Text("重启") }
                TextButton(onClick = {
                    confirm = settings.ask(module, DongleDisruption.FACTORY_RESET)
                }, Modifier.weight(1f)) { Text("恢复出厂") }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(
                    onClick = {
                        if (!settings.netDiagnosis(module)) vm.showNotice("当前模块无法接纳网络诊断")
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("网络诊断") }
                TextButton(
                    onClick = {
                        confirm = settings.ask(module, DongleDisruption.RECONNECT)
                    },
                    modifier = Modifier.weight(1f),
                ) { Text("重新连网") }
            }
        }
    }
    confirm?.let { DongleConfirmDialog(vm, it) { confirm = null } }
}

/** 空/未获取字段的占位显示。 */
private fun fieldValue(
    v: String?,
    fallback: String = "—",
): String = v?.takeIf { it.isNotEmpty() } ?: fallback

@Composable
private fun DongleConfirmDialog(
    vm: AppViewModel,
    confirmation: DongleConfirmation,
    onClose: () -> Unit,
) {
    val title =
        when (confirmation.command) {
            DongleDisruption.REBOOT -> "重启魔投"
            DongleDisruption.FACTORY_RESET -> "恢复出厂设置"
            DongleDisruption.RECONNECT -> "重新连网"
        }
    val dismiss = {
        vm.dongleSettings.dismiss(confirmation.id)
        onClose()
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(title) },
        text = { Text(if (confirmation.command == DongleDisruption.FACTORY_RESET) "设备配置将被清空。确定继续？" else "确定$title？") },
        confirmButton = {
            TextButton(
                onClick = {
                    if (!vm.dongleSettings.confirm(confirmation.id)) vm.showNotice("确认已失效或模块正忙")
                    onClose()
                },
            ) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
private fun GroupHeader(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, top = 12.dp, bottom = 4.dp),
    )
}

@Composable
private fun SettingItem(
    icon: ImageVector,
    label: String,
    value: String,
) {
    ListItem(
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        headlineContent = { Text(label) },
        supportingContent = { Text(value) },
        leadingContent = {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        },
    )
}

@Composable
private fun ChannelConnection(
    vm: AppViewModel,
    channel: app.tvlink.device.ConnectionChannel,
    status: app.tvlink.device.ChannelStatus,
) {
    val label =
        when (status.phase) {
            app.tvlink.device.ChannelPhase.IDLE -> "未选择设备"
            app.tvlink.device.ChannelPhase.CONNECTING -> "连接中"
            app.tvlink.device.ChannelPhase.READY -> "已连接"
            app.tvlink.device.ChannelPhase.WAITING_TO_RETRY -> "等待恢复"
            app.tvlink.device.ChannelPhase.UNAVAILABLE -> "不可用"
            app.tvlink.device.ChannelPhase.RETIRING -> "等待旧连接关闭"
        }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("$channel：$label", Modifier.weight(1f))
        TextButton(
            onClick = { vm.retryConnection(channel) },
            enabled =
                status.phase == app.tvlink.device.ChannelPhase.WAITING_TO_RETRY ||
                    status.phase == app.tvlink.device.ChannelPhase.UNAVAILABLE,
        ) {
            Text("重试")
        }
    }
}
