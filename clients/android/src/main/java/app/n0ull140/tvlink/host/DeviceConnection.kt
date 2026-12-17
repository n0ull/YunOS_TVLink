@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.n0ull140.tvlink.host

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.AppSnapshot
import app.tvlink.app.Channel
import app.tvlink.app.ChannelFailure
import app.tvlink.app.ChannelPhase
import app.tvlink.app.ChannelView
import app.tvlink.app.MonotonicClock
import app.tvlink.app.TvLinkApp

internal val ChannelView.canRetry: Boolean
    get() = phase == ChannelPhase.RETRYING || phase == ChannelPhase.UNAVAILABLE

internal fun AppSnapshot.connectionSummary(): String {
    val control = idc.phase == ChannelPhase.CONNECTED
    val remote = ib.phase == ChannelPhase.CONNECTED
    return when {
        control && remote -> "已连接"
        control -> "遥控通道 · ${ib.statusText()}"
        remote -> "电视控制通道 · ${idc.statusText()}"
        idc.phase == ChannelPhase.CONNECTING || ib.phase == ChannelPhase.CONNECTING -> "连接中"
        idc.phase == ChannelPhase.RETRYING || ib.phase == ChannelPhase.RETRYING -> "正在重连"
        else -> "连接已断开，点此重连"
    }
}

@Composable
internal fun DeviceButton(
    snapshot: AppSnapshot,
    modifier: Modifier,
    expanded: Boolean? = null,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val connected = snapshot.idc.phase == ChannelPhase.CONNECTED && snapshot.ib.phase == ChannelPhase.CONNECTED
    Row(
        modifier
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(
                horizontal =
                    if (expanded ==
                        null
                    ) {
                        0.dp
                    } else {
                        16.dp
                    },
                vertical = if (expanded == null) 4.dp else 14.dp,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(RemoteIcons.Tv, null, Modifier.size(26.dp), tint = colors.primary)
        val title = if (expanded == null) Modifier else Modifier.weight(1f)
        Column(title.padding(horizontal = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    snapshot.settings.deviceName.ifBlank { snapshot.settings.ip },
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                )
                if (expanded == null) Icon(RemoteIcons.KeyboardArrowRight, null, Modifier.size(16.dp).rotate(90f))
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                val dot = if (connected) connectedColor() else colors.primary
                Box(Modifier.size(6.dp).background(dot, CircleShape))
                Spacer(Modifier.width(6.dp))
                Text(
                    snapshot.connectionSummary(),
                    color = colors.onSurfaceVariant,
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    maxLines = if (expanded == null) 1 else 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (expanded != null) {
            Icon(
                RemoteIcons.KeyboardArrowRight,
                if (expanded) "收起设备信息" else "展开设备信息",
                Modifier.size(20.dp).rotate(if (expanded) -90f else 90f),
                tint = colors.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun connectedColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) Color(0xFF96D9B6) else Color(0xFF20734F)

@Composable
internal fun ConnectionChannels(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
) {
    ConnectionRow(Channel.IDC, snapshot.idc, app, clock)
    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
    ConnectionRow(Channel.IB, snapshot.ib, app, clock)
}

@Composable
private fun ConnectionRow(
    channel: Channel,
    view: ChannelView,
    app: TvLinkApp,
    clock: MonotonicClock,
) {
    val label = if (channel == Channel.IDC) "电视控制通道" else "遥控通道"
    val colors = MaterialTheme.colorScheme
    val color =
        when (view.phase) {
            ChannelPhase.CONNECTED -> connectedColor()
            ChannelPhase.UNAVAILABLE -> colors.error
            else -> colors.onSurfaceVariant
        }
    val retryAt = view.retryAtMillis
    var now by remember(retryAt, clock) { mutableStateOf(clock.nowMillis()) }
    LaunchedEffect(retryAt, clock) {
        if (retryAt == null) return@LaunchedEffect
        while (now < retryAt) {
            clock.sleep(minOf(1_000L, retryAt - now))
            now = clock.nowMillis()
        }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 68.dp), verticalAlignment = Alignment.CenterVertically) {
        val icon = if (channel == Channel.IDC) RemoteIcons.Tv else RemoteIcons.TvRemote
        Icon(icon, null, Modifier.size(22.dp), tint = colors.onSurfaceVariant)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(view.statusText(now), color = color, fontSize = 13.sp, lineHeight = 19.sp)
        }
        if (view.canRetry) {
            TextButton(
                onClick = { app.retry(channel, view.selectionId) },
                modifier = Modifier.semantics { contentDescription = "重连$label" },
            ) {
                Icon(RemoteIcons.Refresh, null, Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("重连")
            }
        } else if (view.phase == ChannelPhase.CONNECTED) {
            Icon(RemoteIcons.Check, null, Modifier.padding(end = 12.dp).size(20.dp), tint = color)
        }
    }
}

@Composable
internal fun InfoLine(
    label: String,
    value: String,
) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(label, Modifier.width(84.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        SelectionContainer {
            Text(value, fontSize = 14.sp)
        }
    }
}

internal fun ChannelView.statusText(nowMillis: Long? = null): String {
    val retryAt = retryAtMillis
    val remaining =
        if (nowMillis != null && retryAt != null) {
            (retryAt - nowMillis).coerceAtLeast(0)
        } else {
            0L
        }
    val seconds = (remaining + 999) / 1_000
    return when (phase) {
        ChannelPhase.IDLE -> "未连接"
        ChannelPhase.CONNECTING -> "连接中"
        ChannelPhase.CONNECTED -> "已连接"
        ChannelPhase.RETRYING -> if (seconds > 0) "重试中，$seconds 秒后重试" else "重试中"
        ChannelPhase.UNAVAILABLE -> if (failure == ChannelFailure.FIRST_CONNECT_FAILED) "连接失败" else "不可用"
    }
}
