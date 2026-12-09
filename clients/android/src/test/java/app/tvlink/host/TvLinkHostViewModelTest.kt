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
import app.tvlink.app.Tab
import app.tvlink.app.TvLinkApp
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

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

        val startCount = AtomicInteger()
        val pauseCount = AtomicInteger()
        val closeCount = AtomicInteger()
        val startCompleted = CompletableDeferred<Unit>()
        val closeCompleted = CompletableDeferred<Unit>()
        val acknowledged = CopyOnWriteArrayList<Long>()

        override suspend fun start() {
            startCount.incrementAndGet()
            startCompleted.complete(Unit)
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
            pauseCount.incrementAndGet()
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

        override fun screenshotBytes(imageId: Long): ByteArray? = null

        override fun displayScreenshot(imageId: Long) = Unit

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
            closeCount.incrementAndGet()
            closeCompleted.complete(Unit)
            return closeReport
        }
    }

    @Suppress("InjectDispatcher") // Real background pool verifies async start/close scheduling.
    private class Fixture(
        closeReport: CloseReport = CloseReport(closed = true),
    ) : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = FakeApp(closeReport)
        val acquireCount = AtomicInteger()
        val releaseCount = AtomicInteger()
        val historyMessages = CopyOnWriteArrayList<String>()
        val historyMessageShown = CompletableDeferred<String>()
        val owner =
            HostAppOwner(
                app = app,
                acquireMulticastLock = { acquireCount.incrementAndGet() },
                releaseMulticastLock = { releaseCount.incrementAndGet() },
                scope = scope,
                showHistoryFailure = { message ->
                    historyMessages += message
                    historyMessageShown.complete(message)
                },
            )

        override fun close() {
            scope.cancel()
        }
    }

    @Test
    fun ownerAcquiresLockAndStartsAppOnce() =
        runBlocking {
            Fixture().use { fixture ->
                withTimeout(5_000) { fixture.app.startCompleted.await() }
                assertEquals(1, fixture.acquireCount.get())
                assertEquals(1, fixture.app.startCount.get())
                assertEquals(0, fixture.releaseCount.get())
            }
        }

    @Test
    fun pauseReleasesRemoteInputsWithoutClosing() =
        runBlocking {
            Fixture().use { fixture ->
                withTimeout(5_000) { fixture.app.startCompleted.await() }
                fixture.owner.pauseRemoteInputs()
                fixture.owner.pauseRemoteInputs()

                assertEquals(2, fixture.app.pauseCount.get())
                assertEquals(0, fixture.app.closeCount.get())
                assertEquals(0, fixture.releaseCount.get())
            }
        }

    @Test
    fun closeReleasesLockClosesOnceAndStaysSilentOnCleanReport() =
        runBlocking {
            Fixture().use { fixture ->
                withTimeout(5_000) { fixture.app.startCompleted.await() }
                fixture.owner.close()
                fixture.owner.close()
                withTimeout(5_000) { fixture.app.closeCompleted.await() }

                assertEquals(1, fixture.releaseCount.get())
                assertEquals(1, fixture.app.closeCount.get())
                assertEquals(emptyList(), fixture.historyMessages.toList())
            }
        }

    @Test
    fun closeSurfacesOnlyTheHistoryFailureMessage() =
        runBlocking {
            Fixture(closeReport = CloseReport(closed = false, historySaved = false)).use { fixture ->
                withTimeout(5_000) { fixture.app.startCompleted.await() }
                fixture.owner.close()
                val shown = withTimeout(5_000) { fixture.historyMessageShown.await() }

                assertTrue(shown.isNotBlank())
                assertEquals(listOf(shown), fixture.historyMessages.toList())
            }
        }
}
