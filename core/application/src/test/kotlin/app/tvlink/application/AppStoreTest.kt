package app.tvlink.application

import app.tvlink.apps.AppsRefresh
import app.tvlink.connection.ConnectionPorts
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.ChannelPhase
import app.tvlink.device.DeviceTarget
import app.tvlink.history.HistoryStatus
import app.tvlink.history.HistoryStorage
import app.tvlink.history.StorageResult
import app.tvlink.history.StoredTargetResult
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcConst
import app.tvlink.proto.idc.OpCmdKey
import app.tvlink.proto.idc.lpBytesSize
import app.tvlink.proto.idc.lpStringSize
import app.tvlink.proto.idc.putLPBytes
import app.tvlink.proto.idc.putLPString
import app.tvlink.screenshot.CaptureAvailability
import app.tvlink.screenshot.CaptureEndReason
import app.tvlink.screenshot.CaptureProgress
import app.tvlink.screenshot.ImageRead
import app.tvlink.screenshot.ImageReadAdmission
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.ScreenshotAction
import app.tvlink.screenshot.ScreenshotImages
import java.io.DataInputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class AppStoreTest {
    private val unusedIdc = ServerSocket(0)
    private val unusedIb = ServerSocket(0)

    @AfterTest
    fun releaseUnusedPeers() {
        unusedIdc.close()
        unusedIb.close()
    }

    @Test
    fun assemblyMustExplicitlyStartBeforeHistoryOrUserWorkAndStartupRunsOnce() =
        runBlocking<Unit> {
            val loads = AtomicInteger()
            val entered = CountDownLatch(1)
            val storage =
                object : HistoryStorage {
                    override suspend fun load(): StoredTargetResult {
                        loads.incrementAndGet()
                        entered.countDown()
                        return StoredTargetResult.Empty
                    }

                    override suspend fun replace(target: DeviceTarget?): StorageResult = StorageResult.SAVED
                }
            val store =
                AppStore(
                    AppStoreTestImages,
                    history = storage,
                    ports = ConnectionPorts(unusedIdc.localPort, unusedIb.localPort),
                )
            try {
                assertEquals(DispatchResult.NOT_STARTED, store.choose(DeviceTarget("127.0.0.1")))
                assertEquals(DispatchResult.NOT_STARTED, store.dispatch(ScreenshotAction.Capture(0)))
                assertEquals(0, store.view.value.revision)
                assertEquals(0, loads.get())
                assertEquals(DispatchResult.ACCEPTED, store.start())
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                assertEquals(DispatchResult.ACCEPTED, store.start())
                store.disconnect()
                withTimeout(2_000) { store.view.first { it.selection.selectionId != 0L } }
                assertEquals(1, loads.get())
            } finally {
                store.close()
            }
            assertEquals(DispatchResult.CLOSED, store.start())
        }

    @Test
    fun lateStartupReadCannotTakeOverAProcessedManualDisconnect() =
        runBlocking<Unit> {
            val loadStarted = CompletableDeferred<Unit>()
            val loadResult = CompletableDeferred<StoredTargetResult>()
            val target = DeviceTarget("127.0.0.1")
            val storage =
                object : HistoryStorage {
                    override suspend fun load(): StoredTargetResult {
                        loadStarted.complete(Unit)
                        return loadResult.await()
                    }

                    override suspend fun replace(target: DeviceTarget?): StorageResult = StorageResult.SAVED
                }
            val store =
                AppStore(
                    AppStoreTestImages,
                    history = storage,
                    ports = ConnectionPorts(unusedIdc.localPort, unusedIb.localPort),
                ).also {
                    it.start()
                }
            try {
                withTimeout(2_000) { loadStarted.await() }
                val initialSelectionId = store.view.value.selection.selectionId
                assertEquals(DispatchResult.ACCEPTED, store.disconnect())
                val disconnected =
                    withTimeout(2_000) {
                        store.view.first { it.selection.selectionId != initialSelectionId }
                    }
                loadResult.complete(StoredTargetResult.Found(target))
                // StateFlow can conflate the load and restore publications, so count from the disconnect.
                val settled = withTimeout(2_000) { store.view.first { it.revision >= disconnected.revision + 2 } }
                assertEquals(target, settled.history.target)
                assertEquals(disconnected.selection, settled.selection)
                assertEquals(null, settled.selection.target)
            } finally {
                store.close()
            }
        }

    @Test
    fun wifiLossBeforeStartRetainsHistoryButCancelsItsLateStartupProposal() =
        runBlocking<Unit> {
            val loadStarted = CompletableDeferred<Unit>()
            val stored = CompletableDeferred<StoredTargetResult>()
            val target = DeviceTarget("127.0.0.1")
            val storage =
                object : HistoryStorage {
                    override suspend fun load(): StoredTargetResult {
                        loadStarted.complete(Unit)
                        return stored.await()
                    }

                    override suspend fun replace(target: DeviceTarget?): StorageResult = StorageResult.SAVED
                }
            val store =
                AppStore(
                    AppStoreTestImages,
                    history = storage,
                    capacity = 1,
                    ports = ConnectionPorts(unusedIdc.localPort, unusedIb.localPort),
                )
            try {
                assertEquals(DispatchResult.ACCEPTED, store.wifiRouteInvalidated())
                assertEquals(DispatchResult.ACCEPTED, store.wifiRouteInvalidated())
                assertEquals(DispatchResult.NOT_STARTED, store.choose(target))
                assertFalse(loadStarted.isCompleted)
                assertEquals(DispatchResult.ACCEPTED, store.start())

                val invalidated =
                    withTimeout(2_000) {
                        loadStarted.await()
                        store.view.first { it.revision >= 2 }
                    }
                stored.complete(StoredTargetResult.Found(target))
                val settled = withTimeout(2_000) { store.view.first { it.revision >= invalidated.revision + 2 } }
                assertEquals(target, settled.history.target)
                assertEquals(AppScreen.DevicePicker, settled.screen)
                assertEquals(invalidated.selection, settled.selection)
                assertEquals(0L, settled.routeDisconnectSequence)
            } finally {
                store.close()
            }
            assertEquals(DispatchResult.CLOSED, store.wifiRouteInvalidated())
        }

    @Test
    fun wifiLossDisconnectsActiveSelectionRevokesPermitReturnsToDevicePickerAndPreservesHistory() =
        runBlocking<Unit> {
            ManualTv().use { tv ->
                val target = DeviceTarget("127.0.0.1", "living-room")
                val storage =
                    object : HistoryStorage {
                        override suspend fun load(): StoredTargetResult = StoredTargetResult.Empty

                        override suspend fun replace(target: DeviceTarget?): StorageResult = StorageResult.SAVED
                    }
                val store =
                    AppStore(
                        AppStoreTestImages,
                        history = storage,
                        ports = ConnectionPorts(idc = tv.server.localPort, ib = unusedIb.localPort),
                    ).also { it.start() }
                try {
                    assertEquals(DispatchResult.ACCEPTED, store.choose(target))
                    val connected =
                        withTimeout(2_000) {
                            store.view.first {
                                it.selection.idc.phase == ChannelPhase.READY &&
                                    it.history.status == HistoryStatus.SAVED &&
                                    it.screen is AppScreen.Main
                            }
                        }
                    val oldId = connected.selection.selectionId
                    assertEquals(DispatchResult.ACCEPTED, store.navigate(NavigationAction.SelectTab(MainTab.CAST)))
                    val onCast = withTimeout(2_000) { store.view.first { it.castVisit != null } }
                    assertNotNull(onCast.castVisit)
                    assertTrue(store.permitsTarget(oldId))

                    assertEquals(DispatchResult.ACCEPTED, store.wifiRouteInvalidated())
                    val disconnected = withTimeout(2_000) { store.view.first { it.routeDisconnectSequence == 1L } }
                    assertEquals(AppScreen.DevicePicker, disconnected.screen)
                    assertEquals(null, disconnected.castVisit)
                    assertEquals(null, disconnected.dongleVisit)
                    assertEquals(null, disconnected.selection.target)
                    assertFalse(store.permitsTarget(oldId))
                    assertNotNull(disconnected.history.target)

                    val beforeSecondInvalidation = disconnected.revision
                    assertEquals(DispatchResult.ACCEPTED, store.wifiRouteInvalidated())
                    val afterSecondInvalidation =
                        withTimeout(2_000) { store.view.first { it.revision > beforeSecondInvalidation } }
                    assertEquals(1L, afterSecondInvalidation.routeDisconnectSequence)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun firstAcceptedSessionRemembersTheCommittedTargetWithoutASecondSelection() =
        runBlocking<Unit> {
            ManualTv().use { tv ->
                val loadResult = CompletableDeferred<StoredTargetResult>()
                val saved = LinkedBlockingQueue<DeviceTarget>()
                val storage =
                    object : HistoryStorage {
                        override suspend fun load(): StoredTargetResult = loadResult.await()

                        override suspend fun replace(target: DeviceTarget?): StorageResult {
                            saved.add(checkNotNull(target))
                            return StorageResult.SAVED
                        }
                    }
                val store =
                    AppStore(
                        AppStoreTestImages,
                        history = storage,
                        ports = ConnectionPorts(idc = tv.server.localPort, ib = unusedIb.localPort),
                    ).also { it.start() }
                try {
                    store.choose(DeviceTarget("127.0.0.1", "manual B"))
                    val ready =
                        withTimeout(2_000) { store.view.first { it.selection.idc.phase == ChannelPhase.READY } }
                    loadResult.complete(StoredTargetResult.Found(DeviceTarget("127.0.0.2", "old A")))
                    val persisted = withTimeout(2_000) { store.view.first { it.history.status == HistoryStatus.SAVED } }
                    assertEquals(ready.selection.selectionId, persisted.selection.selectionId)
                    assertEquals("manual B", assertNotNull(saved.poll(2, TimeUnit.SECONDS)).name)
                    assertEquals(null, saved.poll())
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun transportReceiptsUseTheApplicationsInjectedMonotonicClock() =
        runBlocking<Unit> {
            ManualTv().use { tv ->
                val clock = ManualClock()
                val store =
                    AppStore(
                        AppStoreTestImages,
                        clock = clock,
                        ports = ConnectionPorts(idc = tv.server.localPort, ib = unusedIb.localPort),
                    ).also { it.start() }
                try {
                    store.choose(DeviceTarget("127.0.0.1"))
                    withTimeout(3_000) { store.view.first { it.selection.idc.phase == ChannelPhase.READY } }
                    val change = withTimeout(3_000) { store.connectionChanges.first { it.context.session != null } }
                    val session = checkNotNull(change.context.session)
                    val writer = assertIs<WriterAdmission.Created>(store.idcAccess.writer(session)).writer
                    try {
                        clock.advance(1_234)
                        val result = assertIs<IdcConnection.WriteResult.Written>(writer.writeCommand(OpCmdKey(23, 0)))
                        assertEquals(clock.now(), result.completedAt)
                    } finally {
                        writer.revoke()
                    }
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun closingRejectsAChooseAlreadyRemovedFromTheQueue() =
        runBlocking<Unit> {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val saved = AtomicInteger()
            val store =
                AppStore(
                    AppStoreTestImages,
                    ports = ConnectionPorts(unusedIdc.localPort, unusedIb.localPort),
                    history =
                        object : HistoryStorage {
                            override suspend fun load(): StoredTargetResult = StoredTargetResult.Empty

                            override suspend fun replace(target: DeviceTarget?): StorageResult {
                                saved.incrementAndGet()
                                return StorageResult.SAVED
                            }
                        },
                ).also { it.start() }
            store.beforeChoose = {
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
            }
            try {
                store.choose(DeviceTarget("127.0.0.1"))
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val closing = store.requestClose()
                release.countDown()
                assertEquals(CloseReport.Closed, withTimeout(3_000) { closing.await() })
                assertEquals(0, saved.get(), "An already dequeued action must not restore a target after close")
            } finally {
                release.countDown()
                store.close()
            }
        }

    @Test
    fun networkWorkFollowsPublicationAndChangingTargetPublishesOneConsistentView() =
        runBlocking<Unit> {
            ManualTv().use { tv ->
                val store =
                    AppStore(
                        AppStoreTestImages,
                        ports = ConnectionPorts(idc = tv.server.localPort, ib = unusedIb.localPort),
                    ).also { it.start() }
                tv.onRequest = { assertIs<CaptureProgress.Running>(store.view.value.screenshot.capture) }
                try {
                    store.choose(DeviceTarget("127.0.0.1", name = "A"))
                    val ready =
                        withTimeout(3_000) { store.view.first { it.selection.idc.phase == ChannelPhase.READY } }
                    val a = ready.selection.selectionId
                    assertEquals(CaptureAvailability.AVAILABLE, ready.screenshot.availability)
                    store.dispatch(ScreenshotAction.Capture(a))
                    val request = assertNotNull(tv.requests.poll(2, TimeUnit.SECONDS))
                    tv.respond(request, byteArrayOf(1))
                    val completed = withTimeout(3_000) { store.view.first { it.screenshot.latest != null } }
                    val image = assertNotNull(completed.screenshot.latest)
                    store.dispatch(ScreenshotAction.Burst(a))
                    assertNotNull(tv.requests.poll(2, TimeUnit.SECONDS))
                    val oldView = store.view.value
                    store.choose(DeviceTarget("127.0.0.1", name = "B"))
                    val changed = withTimeout(3_000) { store.view.first { it.selection.target?.name == "B" } }
                    assertTrue(changed.selection.selectionId != a)
                    val finished = assertIs<CaptureProgress.Finished>(changed.screenshot.capture)
                    assertEquals(CaptureEndReason.TARGET_CHANGED, finished.reason)
                    assertEquals(a, finished.source.selectionId)
                    assertEquals(a, assertNotNull(changed.screenshot.latest).source.selectionId)
                    assertIs<CaptureProgress.Running>(oldView.screenshot.capture)
                    val read = assertIs<ImageReadAdmission.Acquired>(store.acquireImage(image.ref)).read
                    assertContentEquals(
                        byteArrayOf(1),
                        read.use {
                            it.openStream().use { stream ->
                                stream.readBytes()
                            }
                        },
                    )
                } finally {
                    assertEquals(CloseReport.Closed, store.close())
                }
            }
        }

    @Test
    fun appsNavigationPublishesItsLoadDemandInTheSameRevision() =
        runBlocking<Unit> {
            ManualTv().use { tv ->
                val store =
                    AppStore(
                        AppStoreTestImages,
                        ports = ConnectionPorts(idc = tv.server.localPort, ib = unusedIb.localPort),
                    ).also { it.start() }
                try {
                    assertEquals(DispatchResult.ACCEPTED, store.choose(DeviceTarget("127.0.0.1")))
                    val ready = withTimeout(3_000) { store.view.first { it.selection.idc.phase == ChannelPhase.READY } }
                    assertEquals(AppScreen.Main(), ready.screen)

                    val appsPage = AppScreen.Main(MainTab.MORE, MoreSub.APPS)
                    assertEquals(DispatchResult.ACCEPTED, store.navigate(NavigationAction.OpenMore(MoreSub.APPS)))
                    val opened = withTimeout(3_000) { store.view.first { it.screen == appsPage } }
                    assertIs<AppsRefresh.Running>(opened.apps.refresh)

                    assertEquals(DispatchResult.ACCEPTED, store.disconnect())
                    val disconnected = withTimeout(3_000) { store.view.first { it.screen == AppScreen.DevicePicker } }
                    assertEquals(null, disconnected.selection.target)
                    assertEquals(null, disconnected.apps.source)
                } finally {
                    store.close()
                }
            }
        }

    @Test
    fun provisioningDiscoveryRunsOnceAfterCommittingTheCurrentVisit() =
        runBlocking<Unit> {
            val discoveries = Channel<AppView>(2)
            val store =
                AppStore(
                    AppStoreTestImages,
                    ports = ConnectionPorts(unusedIdc.localPort, unusedIb.localPort),
                ).also { app ->
                    app.start { check(discoveries.trySend(app.view.value).isSuccess) }
                }
            try {
                store.choose(DeviceTarget("127.0.0.1"))
                withTimeout(3_000) { store.view.first { it.screen is AppScreen.Main } }
                store.navigate(NavigationAction.OpenMore(MoreSub.DONGLE))
                val old = withTimeout(3_000) { store.view.first { it.dongleVisit != null } }
                val oldVisit = assertNotNull(old.dongleVisit)
                val disposed = assertNotNull(store.openProvisioningPage(oldVisit))
                disposed.close()
                val replacement = assertNotNull(store.openProvisioningPage(oldVisit))
                store.navigate(NavigationAction.FindProvisionedDevice(disposed))
                val stillOpen = withTimeout(3_000) { store.view.first { it.revision > old.revision } }
                assertEquals(oldVisit, stillOpen.dongleVisit)
                assertTrue(discoveries.tryReceive().isFailure)

                store.navigate(NavigationAction.Back)
                withTimeout(3_000) { store.view.first { it.dongleVisit == null } }
                assertFalse(replacement.isActive())
                store.navigate(NavigationAction.OpenMore(MoreSub.DONGLE))
                val current = withTimeout(3_000) { store.view.first { it.dongleVisit != null } }
                val currentVisit = assertNotNull(current.dongleVisit)
                assertTrue(oldVisit != currentVisit)
                val page = assertNotNull(store.openProvisioningPage(currentVisit))

                store.navigate(NavigationAction.FindProvisionedDevice(replacement))
                val ignored = withTimeout(3_000) { store.view.first { it.revision > current.revision } }
                assertEquals(currentVisit, ignored.dongleVisit)
                assertTrue(discoveries.tryReceive().isFailure)

                val handoff = NavigationAction.FindProvisionedDevice(page)
                store.navigate(handoff)
                val committed = withTimeout(3_000) { discoveries.receive() }
                assertEquals(AppScreen.DevicePicker, committed.screen)
                assertEquals(null, committed.dongleVisit)
                assertFalse(page.isActive())
                assertEquals(current.selection.selectionId, committed.selection.selectionId)
                store.navigate(handoff)
                withTimeout(3_000) { store.view.first { it.revision > committed.revision } }
                assertTrue(discoveries.tryReceive().isFailure)
            } finally {
                store.close()
            }
        }

    @Test
    fun queuePressureIsBoundedAndCloseWatchdogDoesNotDependOnTheBlockedControlLoop() =
        runBlocking<Unit> {
            val executor = Executors.newSingleThreadExecutor()
            val occupied = CountDownLatch(1)
            val release = CountDownLatch(1)
            executor.execute {
                occupied.countDown()
                release.await()
            }
            assertTrue(occupied.await(2, TimeUnit.SECONDS))
            val dispatcher = executor.asCoroutineDispatcher()
            val clock = ManualClock()
            val serviceStopped = CompletableDeferred<Unit>()
            val store =
                AppStore(
                    AppStoreTestImages,
                    clock = clock,
                    capacity = 2,
                    dispatcher = dispatcher,
                    ports = ConnectionPorts(unusedIdc.localPort, unusedIb.localPort),
                ).also {
                    it.start(mapOf("Discovery" to suspend { check(serviceStopped.complete(Unit)) }))
                }
            try {
                assertEquals(DispatchResult.ACCEPTED, store.choose(DeviceTarget("127.0.0.1")))
                assertEquals(DispatchResult.ACCEPTED, store.choose(DeviceTarget("127.0.0.2")))
                assertEquals(DispatchResult.BUSY, store.choose(DeviceTarget("127.0.0.3")))
                assertEquals(DispatchResult.BUSY, store.navigate(NavigationAction.OpenMore(MoreSub.APPS)))
                assertEquals(AppScreen.DevicePicker, store.view.value.screen)
                val closing = store.requestClose()
                assertEquals(DispatchResult.CLOSED, store.choose(DeviceTarget("127.0.0.4")))
                withTimeout(2_000) { serviceStopped.await() }
                clock.advance(5_000)
                val deadlineReport = assertIs<CloseReport.Failed>(withTimeout(2_000) { closing.await() })
                assertTrue(deadlineReport.owner.contains("ApplicationControlLoop"))
                release.countDown()
                val settled = withTimeout(3_000) { store.closing.first { it?.settlement == CloseReport.Closed } }
                assertEquals(deadlineReport, settled?.report)
            } finally {
                release.countDown()
                dispatcher.close()
            }
        }

    @Test
    fun timedOutServiceSettlesWithoutOverwritingTheDeadlineReport() =
        runBlocking<Unit> {
            val clock = ManualClock()
            val started = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val store = AppStore(AppStoreTestImages, clock = clock)
            store.start(
                mapOf(
                    "Cast" to
                        suspend {
                            started.complete(Unit)
                            release.await()
                        },
                ),
            )
            try {
                val result = store.requestClose()
                assertSame(result, store.requestClose())
                withTimeout(2_000) { started.await() }
                clock.advance(4_999)
                assertFalse(result.isCompleted)
                clock.advance(5_000)
                val deadlineReport = assertIs<CloseReport.Failed>(withTimeout(2_000) { result.await() })
                assertTrue(deadlineReport.owner.split(", ").contains("Cast"))
                release.complete(Unit)
                val settled = withTimeout(3_000) { store.closing.first { it?.settlement == CloseReport.Closed } }
                assertEquals(deadlineReport, settled?.report)
                assertEquals(deadlineReport, store.close())
            } finally {
                release.complete(Unit)
                store.close()
            }
        }

    @Test
    fun controlFaultClosesServicesAndReportsOwnerFailures() =
        runBlocking<Unit> {
            val store = AppStore(AppStoreTestImages)
            val discoveryStopped = CompletableDeferred<Unit>()
            store.beforeChoose = { throw AssertionError("broken control turn") }
            store.start(
                mapOf(
                    "Cast" to suspend { throw AssertionError("cast cleanup failed") },
                    "Remote" to suspend { currentCoroutineContext().cancel() },
                    "Discovery" to suspend { check(discoveryStopped.complete(Unit)) },
                ),
            )
            try {
                assertEquals(DispatchResult.ACCEPTED, store.choose(DeviceTarget("127.0.0.1")))
                val settled =
                    assertNotNull(withTimeout(3_000) { store.closing.first { it?.settlement != null } })
                assertEquals("AssertionError", settled.cause)
                assertTrue(discoveryStopped.isCompleted)
                val failure = assertIs<CloseReport.Failed>(store.close())
                assertTrue("Cast (AssertionError)" in failure.owner)
                assertTrue("Remote (" in failure.owner)
                assertEquals(2, failure.unsettled)
                assertEquals(failure, settled.settlement)
            } finally {
                store.close()
            }
        }

    @Test
    @Suppress("InjectDispatcher") // The observer must be able to block its publisher.
    fun aBlockedPresentationObserverCannotDelayTheDeadlineReport() =
        runBlocking<Unit> {
            val clock = ManualClock()
            val store = AppStore(AppStoreTestImages, clock = clock)
            val releaseService = CompletableDeferred<Unit>()
            val observerEntered = CountDownLatch(1)
            val releaseObserver = CountDownLatch(1)
            store.start(mapOf("Cast" to suspend { releaseService.await() }))
            val observer =
                launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                    store.closing.first { it?.report != null }
                    observerEntered.countDown()
                    check(releaseObserver.await(3, TimeUnit.SECONDS))
                }
            try {
                val closing = store.requestClose()
                clock.advance(5_000)
                assertTrue(observerEntered.await(2, TimeUnit.SECONDS))
                assertIs<CloseReport.Failed>(withTimeout(1_000) { closing.await() })
            } finally {
                releaseObserver.countDown()
                releaseService.complete(Unit)
                observer.join()
                withTimeout(3_000) { store.closing.first { it?.settlement != null } }
            }
        }

    @Test
    fun cancellingACloseWaiterDoesNotCancelTheSingleCleanup() =
        runBlocking<Unit> {
            val store =
                AppStore(
                    AppStoreTestImages,
                    ports = ConnectionPorts(unusedIdc.localPort, unusedIb.localPort),
                ).also {
                    it.start()
                }
            val request = store.requestClose()
            val waiter = async(start = CoroutineStart.UNDISPATCHED) { request.await() }
            waiter.cancelAndJoin()
            assertSame(request, store.requestClose())
            assertEquals(CloseReport.Closed, withTimeout(3_000) { store.close() })
        }
}

private class ManualClock : MonotonicClock {
    private val start = SystemMonotonicClock.now()
    private val time = MutableStateFlow(start)

    override fun now(): Long = time.value

    override suspend fun waitUntil(deadline: Long) {
        time.first { it >= deadline }
    }

    fun advance(milliseconds: Long) {
        time.value = start + milliseconds
    }
}

private data class ShotRequest(
    val socket: Socket,
    val command: String,
)

private class ManualTv : AutoCloseable {
    val server = ServerSocket(0)
    val requests = LinkedBlockingQueue<ShotRequest>()
    var onRequest: () -> Unit = {}
    private val sockets = LinkedBlockingQueue<Socket>()
    private val acceptor =
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                sockets.add(socket)
                thread(isDaemon = true) { runCatching { serve(socket) } }
            }
        }

    private fun serve(socket: Socket) {
        val input = DataInputStream(socket.getInputStream())
        while (!socket.isClosed) {
            val header = ByteArray(IdcConst.HEADER_LEN)
            input.readFully(header)
            val buffer = ByteBuffer.wrap(header)
            buffer.int
            buffer.int
            val id = buffer.int
            val body = ByteArray(buffer.int - IdcConst.HEADER_LEN)
            input.readFully(body)
            if (id == IdcConst.ID_LOGIN_REQ) {
                write(
                    socket,
                    IdcConst.ID_LOGIN_RESP,
                    ByteBuffer
                        .allocate(12)
                        .putInt(IdcConst.SCREENSHOT_MIN_RCS_VERSION)
                        .putInt(4242)
                        .putInt(0)
                        .array(),
                )
            }
            if (id == IdcConst.ID_CMD_SCREENSHOT_REQ) {
                onRequest()
                val data = ByteBuffer.wrap(body)
                val command = ByteArray(data.int).also { data.get(it) }.toString(Charsets.UTF_8)
                requests.add(ShotRequest(socket, command))
            }
        }
    }

    fun respond(
        request: ShotRequest,
        jpeg: ByteArray,
    ) {
        val dummy = "{\"dummy\":0}"
        val body = ByteBuffer.allocate(lpStringSize(request.command) + lpStringSize(dummy) + lpBytesSize(jpeg))
        body.putLPString(request.command)
        body.putLPString(dummy)
        body.putLPBytes(jpeg)
        write(request.socket, IdcConst.ID_CMD_SCREENSHOT_RESP, body.array())
    }

    private fun write(
        socket: Socket,
        id: Int,
        body: ByteArray,
    ) {
        val response = ByteBuffer.allocate(IdcConst.HEADER_LEN + body.size)
        response
            .putInt(IdcConst.MAGIC)
            .putInt(4242)
            .putInt(id)
            .putInt(response.capacity())
            .put(body)
        socket.getOutputStream().write(response.array())
        socket.getOutputStream().flush()
    }

    override fun close() {
        server.close()
        sockets.forEach { runCatching { it.close() } }
        acceptor.join(2_000)
    }
}

private object AppStoreTestImages : ScreenshotImages {
    override fun isDecodable(bytes: ByteArray): Boolean = bytes.isNotEmpty()

    override suspend fun save(image: ImageRead): ImageSaveResult = ImageSaveResult.Saved("saved")
}
