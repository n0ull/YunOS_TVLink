package app.tvlink.host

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
import app.tvlink.app.Screen
import app.tvlink.app.createApp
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
    if (snapshot.screen is Screen.Main) {
        ConnectedScreen(
            deviceName = snapshot.settings.deviceName,
            onDisconnect = { app.disconnect() },
        )
    } else {
        DevicePickerScreen(app)
    }
}

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
private fun ConnectedScreen(
    deviceName: String,
    onDisconnect: () -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text(text = deviceName.ifBlank { "已连接" })
        Button(onClick = onDisconnect, modifier = Modifier.padding(top = 16.dp)) {
            Text("断开当前设备")
        }
    }
}
