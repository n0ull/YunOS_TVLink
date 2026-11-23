package app.tvlink.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.lifecycle.ViewModelStore
import app.tvlink.coordination.CloseReport
import app.tvlink.ui.App
import app.tvlink.ui.AppViewModel

fun main() {
    System.setProperty("java.awt.headless", "false")
    try {
        application {
            val vm = remember { AppViewModel() }
            val viewModels = remember { ViewModelStore().apply { put("TVLink", vm) } }
            DisposableEffect(viewModels) {
                onDispose { viewModels.clear() }
            }
            var isExitRequested by remember { mutableStateOf(false) }
            LaunchedEffect(isExitRequested) {
                if (!isExitRequested) return@LaunchedEffect
                val report = vm.requestClose().await()
                if (report is CloseReport.Failed) {
                    System.err.println("TVLink close incomplete: ${report.owner} (${report.unsettled})")
                }
                exitApplication()
            }
            Window(
                onCloseRequest = { isExitRequested = true },
                title = "TVLink",
                resizable = true,
            ) {
                App(vm)
            }
        }
    } catch (e: Throwable) {
        System.err.println("TVLink failed to start: ${e.javaClass.simpleName}: ${e.message}")
        System.err.println(e.stackTraceToString())
        if (java.awt.GraphicsEnvironment.isHeadless()) {
            System.err.println("This application requires a display/GUI environment.")
        }
        System.exit(1)
    }
}
