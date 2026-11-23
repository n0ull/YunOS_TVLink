package app.tvlink.desktop.smoke

import app.tvlink.application.AppStore
import app.tvlink.application.DispatchResult
import app.tvlink.application.MoreSub
import app.tvlink.application.NavigationAction
import app.tvlink.apps.AppsAction
import app.tvlink.apps.AppsOperationStage
import app.tvlink.apps.AppsRefresh
import app.tvlink.connection.ConnectionPorts
import app.tvlink.coordination.CloseReport
import app.tvlink.device.ChannelPhase
import app.tvlink.device.DeviceTarget
import app.tvlink.screenshot.ImageRead
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.ScreenshotImages
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** Exercises the copied desktop artifact's real clients before any GUI is launched. */
fun main(arguments: Array<String>) =
    runBlocking {
        val store =
            AppStore(
                ProbeImages,
                ports = ConnectionPorts(arguments[0].toInt(), arguments[1].toInt()),
            )
        try {
            check(store.start() == DispatchResult.ACCEPTED)
            check(store.choose(DeviceTarget("127.0.0.1")) == DispatchResult.ACCEPTED)
            check(store.navigate(NavigationAction.OpenMore(MoreSub.APPS)) == DispatchResult.ACCEPTED)
            val ready =
                withTimeout(10_000) {
                    store.view.first {
                        it.apps.refresh is AppsRefresh.Finished &&
                            it.apps.apps.size == 2 &&
                            it.selection.ib.phase == ChannelPhase.READY
                    }
                }
            check(
                ready.apps.apps
                    .map { it.packageName }
                    .toSet() == setOf("com.example.alpha", "com.example.beta"),
            )
            check(
                store.dispatch(AppsAction.Open(ready.selection.selectionId, "com.example.alpha")) ==
                    DispatchResult.ACCEPTED,
            )
            withTimeout(5_000) {
                store.view.first { view -> view.apps.operations.any { it.stage == AppsOperationStage.CONFIRMED } }
            }
        } finally {
            check(withTimeout(6_000) { store.close() } == CloseReport.Closed)
        }
        println("SMOKE_PROBE_OK: IDC/IB, module SYN, system info, pagination, request echo and close")
    }

private object ProbeImages : ScreenshotImages {
    override fun isDecodable(bytes: ByteArray): Boolean = bytes.isNotEmpty()

    override suspend fun save(image: ImageRead): ImageSaveResult = error("The headless probe does not save images")
}
