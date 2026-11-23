package app.tvlink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import app.tvlink.application.AppClosing
import app.tvlink.application.AppScreen
import app.tvlink.application.MainTab
import app.tvlink.coordination.CloseReport
import app.tvlink.ui.screens.DevicePickerScreen
import app.tvlink.ui.theme.TvTheme
import app.tvlink.ui.widgets.BackHandler
import app.tvlink.ui.widgets.CastMediaPicker

@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose 约定可组合函数为 PascalCase
@Composable
fun App(vm: AppViewModel) {
    ApplicationLifecycle(vm)
    CastMediaPicker(vm.cast.picker)
    val closing = vm.closing.collectAsState().value
    val appView by vm.appView.collectAsState()
    val currentNotice by vm.notice.collectAsState()
    val screen = appView.screen
    // 遥控 tab 恒深（品类惯例）；其余跟随系统
    val remoteActive = screen is AppScreen.Main && screen.tab == MainTab.REMOTE
    TvTheme(dark = remoteActive || isSystemInDarkTheme()) {
        // Main 根（遥控 tab）不拦截返回键，交系统默认（退出/最小化）
        val canBack =
            closing == null &&
                screen is AppScreen.Main &&
                (screen.moreSub != null || screen.tab != MainTab.REMOTE)
        BackHandler(enabled = canBack) { vm.navBack() }
        val snackbar = remember { SnackbarHostState() }
        LaunchedEffect(currentNotice?.id) {
            val active = currentNotice ?: return@LaunchedEffect
            snackbar.showSnackbar(active.message)
            vm.dismissNotice(active.id)
        }
        Scaffold(
            snackbarHost = { SnackbarHost(snackbar) },
        ) { padding ->
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background)
                    .padding(padding),
            ) {
                if (closing != null) {
                    Text(closingMessage(closing), Modifier.align(Alignment.Center))
                } else {
                    when (screen) {
                        AppScreen.DevicePicker -> DevicePickerScreen(vm)
                        is AppScreen.Main -> MainShell(vm, screen)
                    }
                }
            }
        }
    }
}

private fun closingMessage(closing: AppClosing): String {
    val report = closing.report as? CloseReport.Failed
    return when (val settlement = closing.settlement) {
        CloseReport.Closed -> {
            if (report == null) "连接和本地资源已停止，请重新打开应用" else "资源已停止，关闭曾超过期限"
        }

        is CloseReport.Failed -> {
            "关闭结果未确认：${settlement.owner}"
        }

        null -> {
            if (report == null) "正在关闭连接和本地资源" else "关闭超过期限，仍待结算：${report.owner}"
        }
    }
}

@Composable
@Suppress("FunctionNaming", "ktlint:standard:function-naming") // Compose functions use PascalCase.
private fun ApplicationLifecycle(vm: AppViewModel) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vm) {
        val observer =
            LifecycleEventObserver { _, event ->
                when (event) {
                    Lifecycle.Event.ON_RESUME -> vm.onResume()
                    Lifecycle.Event.ON_PAUSE -> vm.onPause()
                    else -> Unit
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            vm.onPause()
        }
    }
}
