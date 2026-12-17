@file:Suppress("FunctionNaming", "ktlint:standard:function-naming")

package app.n0ull140.tvlink.host

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.tvlink.app.AppSnapshot
import app.tvlink.app.ChannelPhase
import app.tvlink.app.DeviceProperty
import app.tvlink.app.PropertyResult
import app.tvlink.app.PropertyView
import app.tvlink.app.TvLinkApp

@Composable
internal fun TextCommandSheet(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    close: () -> Unit,
) {
    var text by rememberSaveable { mutableStateOf("") }
    var rejected by rememberSaveable { mutableStateOf(false) }
    val available = snapshot.remote.textCommandAvailable
    val enabled = available && text.isNotBlank()
    val send = {
        if (enabled) {
            if (app.textCommand(text)) close() else rejected = true
        }
    }
    RemoteSheet("文本指令", close) {
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        val device = snapshot.settings.deviceName.ifBlank { snapshot.settings.ip }
        val hint =
            when {
                !available -> "电视语音助手暂不可用，恢复后可继续发送。"
                rejected -> "暂未发送，请稍后重试或缩短指令。"
                else -> "文字会发送给「$device」的语音助手。"
            }
        val colors = MaterialTheme.colorScheme
        Text(hint, color = if (available && !rejected) colors.onSurfaceVariant else colors.error, fontSize = 14.sp)
        Spacer(Modifier.height(16.dp))
        SheetField(
            label = "指令内容",
            value = text,
            placeholder = "例如，打开优酷",
            modifier = Modifier.focusRequester(focus),
            onChange = {
                text = it
                rejected = false
            },
            action = ImeAction.Send,
            onSubmit = send,
        )
        Spacer(Modifier.height(20.dp))
        ActionKey("发送", primary = true, enabled = enabled, icon = RemoteIcons.Send, onClick = send)
    }
}

@Composable
internal fun PropertySheet(
    snapshot: AppSnapshot,
    app: TvLinkApp,
    close: () -> Unit,
) {
    val view = snapshot.propertyView
    var key by rememberSaveable { mutableStateOf(view.key) }
    val connected = snapshot.idc.phase == ChannelPhase.CONNECTED
    val ready = connected && !view.pending
    RemoteSheet("系统属性查询", close) {
        val focus = LocalFocusManager.current

        fun query(input: String) {
            if (!ready || input.isBlank()) return
            focus.clearFocus()
            key = input.trim()
            app.queryProperty(key)
        }
        PropertyPresets(key, ready, ::query)
        Spacer(Modifier.height(20.dp))
        SheetField(
            label = "属性键",
            value = key,
            placeholder = "例如，ro.product.model",
            modifier = Modifier,
            readOnly = view.pending,
            onChange = { key = it },
            action = ImeAction.Search,
            onSubmit = { query(key) },
        )
        PropertyAnswer(view, key, connected)
        ActionKey(
            if (view.pending) "查询中…" else "查询",
            primary = true,
            enabled = ready && key.isNotBlank(),
            busy = view.pending,
            icon = RemoteIcons.Search,
        ) { query(key) }
    }
}

private val DeviceProperty.label: String
    get() =
        when (this) {
            DeviceProperty.MODEL -> "设备型号"
            DeviceProperty.BRAND -> "设备品牌"
            DeviceProperty.MANUFACTURER -> "制造商"
            DeviceProperty.SYSTEM_VERSION -> "系统版本"
            DeviceProperty.BUILD_ID -> "构建标识"
            DeviceProperty.PRODUCT -> "产品名称"
        }

@Composable
private fun PropertyPresets(
    key: String,
    enabled: Boolean,
    query: (String) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    BoxWithConstraints {
        val columns = if (maxWidth < 255.dp * LocalDensity.current.fontScale) 2 else 3
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            for (line in DeviceProperty.entries.chunked(columns)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (item in line) {
                        val selected = key == item.key
                        val face =
                            if (selected) {
                                Modifier.background(
                                    colors.background,
                                    shape,
                                )
                            } else {
                                Modifier.deviceKey(shape)
                            }
                        val tint =
                            when {
                                !enabled -> colors.onSurfaceVariant
                                selected -> colors.primary
                                else -> colors.onSurface
                            }
                        Row(
                            Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .then(face)
                                .clip(shape)
                                .clickable(enabled = enabled, role = Role.Button) { query(item.key) },
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(item.label, color = tint, fontSize = 14.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PropertyAnswer(
    view: PropertyView,
    key: String,
    connected: Boolean,
) {
    val colors = MaterialTheme.colorScheme
    val result = view.result
    val error =
        when {
            !connected -> "电视控制通道不可用"
            key != view.key -> null
            result == PropertyResult.Unconfirmed -> "查询结果未确认"
            else -> view.errorText
        }
    Column(
        Modifier.fillMaxWidth().heightIn(min = 82.dp).padding(vertical = 14.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        when {
            error != null -> {
                Text(error, color = colors.error)
            }

            view.pending -> {
                Text("正在等待电视回复…", color = colors.onSurfaceVariant)
            }

            result is PropertyResult.Value && key == result.key -> {
                SelectionContainer {
                    Text("${result.key} = ${result.value.ifEmpty { "(空)" }}", fontSize = 15.sp)
                }
            }

            else -> {
                Text("点选上方属性直接查询，或输入其他属性键。", color = colors.onSurfaceVariant, fontSize = 13.sp)
            }
        }
    }
}

@Composable
private fun SheetField(
    label: String,
    value: String,
    placeholder: String,
    modifier: Modifier,
    onChange: (String) -> Unit,
    action: ImeAction,
    readOnly: Boolean = false,
    onSubmit: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Text(label, color = colors.onSurfaceVariant, fontSize = 13.sp)
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth().padding(top = 6.dp),
        singleLine = true,
        readOnly = readOnly,
        shape = RoundedCornerShape(16.dp),
        placeholder = { Text(placeholder) },
        colors =
            OutlinedTextFieldDefaults.colors(
                focusedContainerColor = colors.background,
                unfocusedContainerColor = colors.background,
                unfocusedBorderColor = Color.Transparent,
            ),
        keyboardOptions = KeyboardOptions(imeAction = action),
        keyboardActions = KeyboardActions(onSearch = { onSubmit() }, onSend = { onSubmit() }),
    )
}
