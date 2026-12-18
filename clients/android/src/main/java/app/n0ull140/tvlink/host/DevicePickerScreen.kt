@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.n0ull140.tvlink.host

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.AppSnapshot
import app.tvlink.app.Channel
import app.tvlink.app.ChannelPhase
import app.tvlink.app.DeviceCard
import app.tvlink.app.MonotonicClock
import app.tvlink.app.TvLinkApp

private val LightBackdrop = Brush.verticalGradient(listOf(Color(0xFFF6F7F9), Color(0xFFE1E2E7)))
internal val LightCap = Brush.linearGradient(listOf(Color.White, Color(0xFFF6F6F8), Color(0xFFE3E4E9)))

@Composable
internal fun pageBackdrop(): Brush = if (isSystemInDarkTheme()) RemoteBackdrop else LightBackdrop

@Composable
internal fun Modifier.deviceKey(shape: Shape): Modifier =
    if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) {
        keyCap(shape, raised = false)
    } else {
        keyCap(shape, raised = false, brush = LightCap)
    }

@Composable
internal fun DevicePickerScreen(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
) {
    var manual by rememberSaveable { mutableStateOf(false) }
    var address by rememberSaveable { mutableStateOf("") }
    var searched by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(snapshot.searching) {
        if (snapshot.searching) searched = true
    }

    Box(Modifier.fillMaxSize().background(pageBackdrop()), contentAlignment = Alignment.Center) {
        val content = Modifier.widthIn(max = 480.dp).fillMaxSize().padding(horizontal = 20.dp)
        when {
            manual -> {
                ManualAddress(
                    snapshot,
                    app,
                    clock,
                    content,
                    address,
                    onChange = { address = it },
                    onClose = { manual = false },
                )
            }

            snapshot.settings.ip.isNotBlank() -> {
                SelectedDevice(snapshot, app, clock, content)
            }

            else -> {
                Discovery(
                    snapshot,
                    app,
                    content,
                    searched,
                    onManual = { manual = true },
                )
            }
        }
    }
}

@Composable
private fun DeviceHeading(
    title: String,
    hint: String,
) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(RemoteIcons.Tv, null, Modifier.size(30.dp), tint = colors.primary)
        Spacer(Modifier.width(12.dp))
        Text(title, fontSize = 22.sp, lineHeight = 29.sp, fontWeight = FontWeight.SemiBold)
    }
    if (hint.isNotEmpty()) {
        Text(hint, Modifier.padding(top = 10.dp), color = colors.onSurfaceVariant, fontSize = 15.sp, lineHeight = 24.sp)
    }
}

@Composable
private fun Discovery(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    modifier: Modifier,
    searched: Boolean,
    onManual: () -> Unit,
) {
    val searching = snapshot.searching
    val results = snapshot.devices
    val first = !searched && !searching && results.isEmpty()
    val layout = if (first) modifier.verticalScroll(rememberScrollState()) else modifier
    Column(
        layout.padding(vertical = 20.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (first) {
            Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
                DeviceHeading("连接电视", "打开电视，确保手机和电视连到同一局域网。")
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                item {
                    val hint =
                        when {
                            searching -> "正在搜索附近的电视…"
                            results.isEmpty() -> "未发现设备。请确认电视已开机，手机和电视在同一局域网。"
                            else -> "发现 ${results.size} 个设备"
                        }
                    DeviceHeading("连接电视", hint)
                }
                items(results, key = { it.ip }) { card -> DeviceCardRow(card) { app.connect(card) } }
            }
            Spacer(Modifier.height(12.dp))
        }
        if (searching) {
            ActionKey("停止搜索", busy = true, onClick = app::stopSearch)
        } else {
            ActionKey(
                if (first) "搜索设备" else "重新搜索",
                primary = results.isEmpty(),
                icon = RemoteIcons.Search,
                onClick = app::searchDevices,
            )
        }
        TextButton(onClick = onManual, modifier = Modifier.padding(top = 8.dp).heightIn(min = 48.dp)) {
            val tint = MaterialTheme.colorScheme.onSurfaceVariant
            Icon(RemoteIcons.Keyboard, null, Modifier.size(20.dp), tint = tint)
            Spacer(Modifier.width(8.dp))
            Text("手动输入 IP", fontSize = 14.sp, color = tint)
        }
    }
}

@Composable
internal fun ActionKey(
    label: String,
    primary: Boolean = false,
    enabled: Boolean = true,
    busy: Boolean = false,
    icon: ImageVector? = null,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val shape = RoundedCornerShape(18.dp)
    val face =
        when {
            !enabled -> Modifier.background(colors.surfaceVariant, shape)
            primary -> Modifier.keyCap(shape, raised = !pressed, brush = Amber)
            else -> Modifier.deviceKey(shape)
        }
    val tint =
        when {
            !enabled -> colors.onSurfaceVariant
            primary -> RemoteColors.onPrimary
            danger -> colors.error
            else -> colors.onSurface
        }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 54.dp)
            .offset(y = if (pressed) 2.dp else 0.dp)
            .then(face)
            .clickable(source, indication = null, enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), color = tint, strokeWidth = 2.dp)
        } else if (icon != null) {
            Icon(icon, null, Modifier.size(21.dp), tint = tint)
        }
        Text(label, color = tint, fontSize = 15.sp, fontWeight = FontWeight.Medium)
    }
}

private val AppSnapshot.connecting: Boolean
    get() = idc.phase == ChannelPhase.CONNECTING || ib.phase == ChannelPhase.CONNECTING

@Composable
private fun SelectedDevice(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    modifier: Modifier,
) {
    val settings = snapshot.settings
    val name = settings.deviceName.ifBlank { settings.ip }
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(vertical = 24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        DeviceHeading(name, if (name == settings.ip) "" else settings.ip)
        Spacer(Modifier.height(24.dp))
        if (snapshot.connecting) {
            ActionKey("正在连接…", enabled = false, busy = true, onClick = {})
        } else {
            Text("未能连接电视", fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(
                "请确认电视已开机，手机和电视在同一局域网。",
                Modifier.padding(top = 6.dp, bottom = 22.dp),
                color = colors.onSurfaceVariant,
                fontSize = 14.sp,
            )
            ActionKey("重新连接", primary = true, icon = RemoteIcons.Refresh) {
                if (snapshot.idc.canRetry) app.retry(Channel.IDC, snapshot.idc.selectionId)
                if (snapshot.ib.canRetry) app.retry(Channel.IB, snapshot.ib.selectionId)
            }
        }
        TextButton(onClick = app::disconnect, modifier = Modifier.fillMaxWidth().padding(top = 6.dp)) {
            Text(if (snapshot.connecting) "取消连接" else "重新选择设备", color = colors.onSurfaceVariant)
        }
        ChannelDetails(snapshot, app, clock)
    }
}

@Composable
private fun ChannelDetails(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
) {
    val colors = MaterialTheme.colorScheme
    var expanded by rememberSaveable(snapshot.idc.selectionId) { mutableStateOf(false) }
    if (snapshot.connecting && !expanded) return
    Column(
        Modifier
            .padding(top = 18.dp)
            .background(colors.surface, RoundedCornerShape(20.dp))
            .padding(horizontal = 16.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(
                    min = 52.dp,
                ).clickable(role = Role.Button) { expanded = !expanded },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("连接详情", Modifier.weight(1f), color = colors.onSurfaceVariant, fontSize = 14.sp)
            Icon(
                RemoteIcons.KeyboardArrowRight,
                if (expanded) "收起" else "展开",
                Modifier.rotate(if (expanded) 90f else 0f),
            )
        }
        if (expanded) ConnectionChannels(snapshot, app, clock)
    }
}

@Composable
private fun DeviceCardRow(
    card: DeviceCard,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .deviceKey(RoundedCornerShape(20.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(RemoteIcons.Tv, null, Modifier.size(30.dp), tint = colors.primary)
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(card.title, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
            Text(card.ip, color = colors.onSurfaceVariant, fontSize = 14.sp)
            card.badge?.let { Text(it, color = colors.primary, fontSize = 13.sp) }
            card.detail?.let { Text(it, color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 18.sp) }
        }
        Icon(RemoteIcons.KeyboardArrowRight, null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
    }
}

internal data class AddressFeedback(
    val action: String = "连接",
    val error: String? = null,
    val pending: Boolean = false,
)

internal fun AppSnapshot.addressFeedback(
    address: String,
    submitted: Boolean,
): AddressFeedback {
    if (!submitted) return AddressFeedback()
    if (manualInputError != null) return AddressFeedback(error = manualInputError)
    if (settings.ip != address.trim()) return AddressFeedback()
    if (connecting) return AddressFeedback("正在连接…", pending = true)
    if (idc.canRetry && ib.canRetry) {
        return AddressFeedback("重试", "未能连接电视。请检查电视和网络，或修改地址后重试。")
    }
    return AddressFeedback()
}

@Composable
private fun ManualAddress(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    clock: MonotonicClock,
    modifier: Modifier,
    address: String,
    onChange: (String) -> Unit,
    onClose: () -> Unit,
) {
    var submitted by rememberSaveable { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val target = snapshot.settings.ip
    val (label, error, pending) = snapshot.addressFeedback(address, submitted)
    val enabled = address.isNotBlank() && !pending

    fun connect() {
        if (!enabled) return
        focusManager.clearFocus()
        submitted = true
        app.connect(address.trim())
    }

    fun leave() {
        if (target.isNotBlank()) app.disconnect()
        onClose()
    }

    BackHandler { leave() }
    Column(modifier.imePadding().verticalScroll(rememberScrollState()).padding(vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { leave() }) {
                Icon(RemoteIcons.KeyboardArrowRight, "返回", Modifier.rotate(180f))
            }
            Text("手动输入 IP", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.weight(1f))
        OutlinedTextField(
            value = address,
            onValueChange = {
                submitted = false
                onChange(it)
            },
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp).focusRequester(focus),
            label = { Text("电视 IP 地址") },
            placeholder = { Text("192.168.1.100") },
            singleLine = true,
            enabled = !pending,
            isError = error != null,
            shape = RoundedCornerShape(15.dp),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { connect() }),
        )
        val colors = MaterialTheme.colorScheme
        Text(
            error ?: "在电视的网络设置中查看 IP 地址。",
            Modifier.padding(top = 6.dp, bottom = 22.dp),
            color = if (error == null) colors.onSurfaceVariant else colors.error,
            fontSize = 14.sp,
        )
        ActionKey(label, primary = true, enabled = enabled, busy = pending, onClick = { connect() })
        TextButton(
            onClick = {
                if (pending) {
                    submitted = false
                    app.disconnect()
                } else {
                    leave()
                }
            },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
        ) {
            Text(if (pending) "取消连接" else "返回设备列表", color = colors.onSurfaceVariant)
        }
        if (submitted && target == address.trim() && target.isNotBlank()) {
            ChannelDetails(snapshot, app, clock)
        }
        Spacer(Modifier.weight(1f))
    }
    LaunchedEffect(Unit) {
        if (!submitted) focus.requestFocus()
    }
}
