@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.n0ull140.tvlink.host

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelPhase
import app.tvlink.app.DeviceProperty
import app.tvlink.app.MonotonicClock
import app.tvlink.app.RemoteKey
import app.tvlink.app.TvLinkApp

private enum class SettingsPanel { CONNECTION, PROPERTY, HISTORY }

@Composable
internal fun SettingsScreen(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    leftHand: Boolean,
    order: BackPosition,
    onChange: (BackPosition) -> Unit,
) {
    var panel by rememberSaveable { mutableStateOf<SettingsPanel?>(null) }
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(20.dp)
    val group =
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surface)
            .border(1.dp, colors.onSurface.copy(alpha = 0.045f), shape)
    Column(
        Modifier
            .fillMaxSize()
            .background(pageBackdrop())
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth()) {
            Text("设置", fontSize = 24.sp, fontWeight = FontWeight.Bold)
            SectionTitle("电视")
            Column(group) {
                Television(snapshot, app) { panel = it }
                Divider()
                val saved = snapshot.history
                SettingsLink("已保存的设备", RemoteIcons.History, saved?.name?.ifBlank { saved.ip } ?: "无") {
                    panel = SettingsPanel.HISTORY
                }
            }
            SectionTitle("遥控")
            Column(group.padding(16.dp)) {
                BackPositionSetting(order, leftHand, onChange)
            }
        }
        Text(
            "TVLink  ${snapshot.settings.appVersion}",
            Modifier.padding(top = 26.dp),
            color = colors.onSurfaceVariant,
            fontSize = 13.sp,
        )
    }
    val close = { panel = null }
    when (panel) {
        SettingsPanel.CONNECTION -> ConnectionSheet(snapshot, app, clock, close)
        SettingsPanel.PROPERTY -> PropertySheet(snapshot, app, close)
        SettingsPanel.HISTORY -> HistorySheet(snapshot, app, close)
        null -> Unit
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        Modifier.padding(start = 4.dp, top = 24.dp, bottom = 9.dp),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.Medium,
    )
}

@Composable
private fun Divider(start: Int = 16) {
    HorizontalDivider(
        Modifier.padding(start = start.dp, end = 16.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f),
    )
}

@Composable
private fun Television(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    open: (SettingsPanel) -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    DeviceButton(snapshot, Modifier.fillMaxWidth(), expanded) { expanded = !expanded }
    if (!expanded) return
    val device = snapshot.settings
    val idc = snapshot.idc
    LaunchedEffect(idc.selectionId, idc.phase) {
        if (idc.phase == ChannelPhase.CONNECTED) app.loadDeviceDetails(idc.selectionId)
    }
    val loading = if (device.loadingDetails) "读取中…" else null
    val brand = device.details[DeviceProperty.BRAND] ?: loading
    val version = device.details[DeviceProperty.SYSTEM_VERSION]
    val system =
        when {
            version == null -> loading
            version.isBlank() -> null
            else -> "Android $version"
        }
    Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
        Facts(
            "型号" to device.deviceModel.orEmpty().ifBlank { "未知" },
            "IP 地址" to device.ip,
            "品牌" to brand,
            "系统" to system,
        )
    }
    val retry = idc.canRetry || snapshot.ib.canRetry
    SettingsLink(if (retry) "连接详情与重连" else "连接与服务详情", RemoteIcons.Cast) { open(SettingsPanel.CONNECTION) }
    Divider(start = 51)
    SettingsLink("系统属性查询", RemoteIcons.Terminal) { open(SettingsPanel.PROPERTY) }
}

@Composable
private fun SettingsLink(
    label: String,
    icon: ImageVector,
    value: String? = null,
    onClick: () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = if (value == null) 50.dp else 60.dp)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(23.dp), tint = muted)
        Spacer(Modifier.width(12.dp))
        Text(label, Modifier.weight(1f), fontSize = 15.sp)
        if (value != null) {
            Text(
                value,
                Modifier.weight(0.65f),
                color = muted,
                fontSize = 14.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.End,
            )
        }
        Icon(RemoteIcons.KeyboardArrowRight, null, Modifier.padding(start = 6.dp).size(20.dp), tint = muted)
    }
}

@Composable
private fun Facts(vararg rows: Pair<String, String?>) {
    Column(
        Modifier
            .fillMaxWidth()
            .background(
                MaterialTheme.colorScheme.background,
                RoundedCornerShape(15.dp),
            ).padding(horizontal = 14.dp),
    ) {
        val visible = rows.filterNot { it.second.isNullOrBlank() }
        visible.forEachIndexed { index, (label, value) ->
            if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            Fact(label, value.orEmpty())
        }
    }
}

@Composable
private fun Fact(
    label: String,
    value: String,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, Modifier.weight(1f), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        SelectionContainer(Modifier.weight(2f)) {
            Text(value, Modifier.fillMaxWidth(), textAlign = TextAlign.End, fontSize = 14.sp)
        }
    }
}

@Composable
private fun ConnectionSheet(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    close: () -> Unit,
) {
    val device = snapshot.settings
    RemoteSheet("连接与服务详情", close) {
        ConnectionChannels(snapshot, app, clock)
        Spacer(Modifier.height(12.dp))
        Facts(
            "MAC 地址" to (device.mac ?: "仅通过 mDNS 发现时可用"),
            "IB 版本" to (device.ibVersion ?: "未知"),
            "IDC 版本" to device.idcVersion?.toString(),
            "构建标识" to device.details[DeviceProperty.BUILD_ID],
        )
        SectionTitle("投屏服务")
        val server = device.serverInfo
        Facts(
            "服务地址" to (device.mediaServerUrl ?: "不可用"),
            "显示名" to server?.displayName,
            "服务器版本" to server?.serverVers,
            "协议版本" to server?.protocolVers,
            "服务特性" to server?.features,
        )
        Spacer(Modifier.height(22.dp))
        ActionKey("断开当前设备", icon = RemoteIcons.LinkOff, onClick = app::disconnect)
    }
}

@Composable
private fun HistorySheet(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    close: () -> Unit,
) {
    RemoteSheet("已保存的设备", close) {
        val saved = snapshot.history
        if (saved == null) {
            Text("暂无已保存的设备。连接成功后，TVLink 会记住最近使用的电视。")
            return@RemoteSheet
        }
        Facts("设备" to saved.name.ifBlank { saved.ip }, "IP 地址" to saved.ip)
        Text(
            "下次打开 TVLink 会尝试连接这台电视。忘记后，当前连接仍然保留。",
            Modifier.padding(vertical = 18.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp,
        )
        ActionKey("忘记此设备", danger = true) {
            app.forgetHistory()
            close()
        }
    }
}

@Composable
private fun BackPositionSetting(
    order: BackPosition,
    leftHand: Boolean,
    onChange: (BackPosition) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text("返回键位置", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
        for (key in order.keys(leftHand)) {
            val icon =
                when (key) {
                    RemoteKey.BACK -> RemoteIcons.Undo
                    RemoteKey.HOME -> RemoteIcons.Home
                    else -> RemoteIcons.Menu
                }
            Icon(
                icon,
                null,
                Modifier.size(18.dp),
                tint =
                    if (key ==
                        RemoteKey.BACK
                    ) {
                        colors.primary
                    } else {
                        colors.onSurfaceVariant
                    },
            )
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 14.dp).selectableGroup()) {
        if (maxWidth < 280.dp * LocalDensity.current.fontScale) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in BackPosition.entries) {
                    PositionKey(
                        option,
                        option == order,
                        Modifier.fillMaxWidth(),
                        onChange,
                    )
                }
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (option in BackPosition.entries) PositionKey(option, option == order, Modifier.weight(1f), onChange)
            }
        }
    }
    val hint =
        when (order) {
            BackPosition.FOLLOW -> "换手时，返回键跟着拇指换边。"
            BackPosition.LEFT -> "换手时，返回键仍在左侧。"
            BackPosition.RIGHT -> "换手时，返回键仍在右侧。"
        }
    Text(hint, color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 19.sp)
}

@Composable
private fun PositionKey(
    option: BackPosition,
    selected: Boolean,
    modifier: Modifier,
    onChange: (BackPosition) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(15.dp)
    val face = if (selected) Modifier.background(colors.background, shape) else Modifier.deviceKey(shape)
    val tint = if (selected) colors.primary else colors.onSurface
    Row(
        modifier
            .heightIn(min = 48.dp)
            .then(face)
            .clip(shape)
            .selectable(selected, role = Role.RadioButton) { onChange(option) },
        horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selected) Icon(RemoteIcons.Check, null, Modifier.size(16.dp), tint = tint)
        Text(option.label, color = tint, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}
