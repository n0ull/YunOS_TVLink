package app.tvlink.host

import app.tvlink.app.AppSnapshot
import app.tvlink.app.AppsAction
import app.tvlink.app.CastAction
import app.tvlink.app.Channel
import app.tvlink.app.CloseReport
import app.tvlink.app.DeviceCard
import app.tvlink.app.GamepadAxes
import app.tvlink.app.MediaKind
import app.tvlink.app.MorePage
import app.tvlink.app.RemoteKey
import app.tvlink.app.RemoteMode
import app.tvlink.app.ScreenshotImageLease
import app.tvlink.app.ScreenshotPinLease
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The ViewModel owner's lifecycle rules, exercised through its pure-Kotlin delegate:
 * start and lock acquisition happen once, pause only releases inputs, and true
 * destruction closes the app once (shared 5s deadline inside the app) and surfaces
 * only a history-persistence failure.
 */
class TvLinkHostViewModelTest {
    private class FakeApp(
        var closeReport: CloseReport = CloseReport(closed = true),
    ) : TvLinkApp {
        override val state: StateFlow<AppSnapshot> = MutableStateFlow(AppSnapshot())

        var startCount = 0
        var pauseCount = 0
        var closeCount = 0
        val acknowledged = mutableListOf<Long>()

        override suspend fun start() {
            startCount++
        }

        override fun searchDevices() = Unit

        override fun stopSearch() = Unit

        override fun connect(candidate: DeviceCard) = Unit

        override fun connect(ip: String) = Unit

        override fun retry(
            channel: Channel,
            selectionId: Long,
        ) = Unit

        override fun acknowledgeNotice(id: Long) {
            acknowledged += id
        }

        override fun disconnect() = Unit

        override fun forgetHistory() = Unit

        override fun openTab(tab: Tab) = Unit

        override fun openMore(page: MorePage) = Unit

        override fun back() = Unit

        override fun pauseRemoteInputs() {
            pauseCount++
        }

        override fun setRemoteMode(mode: RemoteMode) = Unit

        override fun keyDown(key: RemoteKey) = Unit

        override fun keyUp(key: RemoteKey) = Unit

        override fun confirmPower() = Unit

        override fun dismissPower() = Unit

        override fun touchpadMove(
            dx: Int,
            dy: Int,
            modeEpoch: Long,
        ) = Unit

        override fun touchpadClick(modeEpoch: Long) = Unit

        override fun joystick(
            axes: GamepadAxes,
            release: Boolean,
            modeEpoch: Long,
        ) = Unit

        override fun wheelMove(
            dx: Int,
            dy: Int,
            modeEpoch: Long,
        ) = Unit

        override fun wheelClick(modeEpoch: Long) = Unit

        override fun textCommand(text: String) = Unit

        override fun pickMedia(kind: MediaKind) = Unit

        override fun cancelMediaPreparation() = Unit

        override fun cast(action: CastAction) = Unit

        override fun seekTo(millis: Long) = Unit

        override fun setRate(rate: Int) = Unit

        override fun setVolume(volume: Int) = Unit

        override fun capture(burst: Boolean) = Unit

        override fun cancelCapture() = Unit

        override fun saveScreenshot(imageId: Long) = Unit

        override fun acquireScreenshot(imageId: Long): ScreenshotImageLease? = null

        override fun pinScreenshot(imageId: Long): ScreenshotPinLease? = null

        override fun apps(action: AppsAction) = Unit

        override fun openInstallDialog() = Unit

        override fun submitInstall(
            packageName: String,
            url: String,
            selectionId: Long,
        ) = Unit

        override fun dismissInstallDialog() = Unit

        override fun queryProperty(key: String) = Unit

        override suspend fun close(): CloseReport {
            closeCount++
            return closeReport
        }
    }

    private class Fixture(
        scopeTest: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        closeReport: CloseReport = CloseReport(closed = true),
    ) {
        val app = FakeApp(closeReport)
        var acquireCount = 0
        var releaseCount = 0
        val historyMessages = mutableListOf<String>()
        val owner =
            HostAppOwner(
                app = app,
                acquireMulticastLock = { acquireCount++ },
                releaseMulticastLock = { releaseCount++ },
                scope = scopeTest,
                showHistoryFailure = { message -> historyMessages += message },
            )
    }

    @Test
    fun ownerAcquiresLockAndStartsAppOnce() {
        val fixture = Fixture()

        assertEquals(1, fixture.acquireCount)
        assertEquals(1, fixture.app.startCount)
        assertEquals(0, fixture.releaseCount)
    }

    @Test
    fun pauseReleasesRemoteInputsWithoutClosing() {
        val fixture = Fixture()

        fixture.owner.pauseRemoteInputs()
        fixture.owner.pauseRemoteInputs()

        assertEquals(2, fixture.app.pauseCount)
        assertEquals(0, fixture.app.closeCount)
        assertEquals(0, fixture.releaseCount)
    }

    @Test
    fun closeReleasesLockClosesOnceAndStaysSilentOnCleanReport() {
        val fixture = Fixture()

        fixture.owner.close()
        fixture.owner.close()

        assertEquals(1, fixture.releaseCount)
        assertEquals(1, fixture.app.closeCount)
        assertEquals(emptyList(), fixture.historyMessages)
    }

    @Test
    fun closeSurfacesOnlyTheHistoryFailureMessage() {
        val fixture =
            Fixture(
                closeReport = CloseReport(closed = false, failedOwner = "HistoryPersistence", unsettled = 1),
            )

        fixture.owner.close()

        assertEquals(listOf("设备历史尚未保存，下次启动可能需要重新选择"), fixture.historyMessages)
    }
}
