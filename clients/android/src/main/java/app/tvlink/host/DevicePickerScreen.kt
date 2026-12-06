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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.tvlink.app.DeviceCard
import app.tvlink.app.TvLinkApp

/** Device page: search/stop, the cards found so far, and one line per pending notice. */
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
fun DevicePickerScreen(
    app: TvLinkApp,
    modifier: Modifier = Modifier,
) {
    val snapshot by app.state.collectAsStateWithLifecycle()
    Column(modifier = modifier.fillMaxSize().padding(16.dp)) {
        if (snapshot.searching) {
            Button(onClick = { app.stopSearch() }) { Text("停止搜索") }
        } else {
            Button(onClick = { app.searchDevices() }) { Text("搜索设备") }
        }
        for (notice in snapshot.notices) {
            Text(text = notice.text, modifier = Modifier.padding(top = 8.dp))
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
