package app.tvlink.host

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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.Channel
import app.tvlink.app.DeviceCard
import app.tvlink.app.TvLinkApp

/** Device page (S1/S2): search/stop, discovered device cards, and manual IP entry. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming")
@Composable
fun DevicePickerScreen(
    app: TvLinkApp,
    modifier: Modifier = Modifier,
) {
    val snapshot by app.state.collectAsStateWithLifecycle()
    var manualAddress by remember { mutableStateOf("") }

    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        if (snapshot.searching) {
            Button(onClick = { app.stopSearch() }) { Text("停止搜索") }
        } else {
            Button(onClick = { app.searchDevices() }) { Text("搜索设备") }
        }
        if (snapshot.settings.ip.isNotEmpty()) {
            Column(modifier = Modifier.padding(top = 12.dp)) {
                Text("当前目标：${snapshot.settings.deviceName.ifBlank { snapshot.settings.ip }}")
                Text("电视控制通道：${snapshot.idc.statusText()}")
                Button(onClick = { app.retry(Channel.IDC, snapshot.idc.selectionId) }) {
                    Text("重试电视控制通道")
                }
                Text("遥控通道：${snapshot.ib.statusText()}")
                Button(onClick = { app.retry(Channel.IB, snapshot.ib.selectionId) }) {
                    Text("重试遥控通道")
                }
            }
        }
        if (!snapshot.searching) {
            val resultText =
                if (snapshot.devices.isEmpty()) "未发现设备" else "发现 ${snapshot.devices.size} 个设备"
            Text(text = resultText, modifier = Modifier.padding(top = 8.dp))
        }
        LazyColumn(modifier = Modifier.weight(1f)) {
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

@Suppress("FunctionNaming", "ktlint:standard:function-naming")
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
