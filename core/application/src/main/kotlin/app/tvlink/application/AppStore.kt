package app.tvlink.application

import app.tvlink.apps.Apps
import app.tvlink.apps.AppsAction
import app.tvlink.apps.AppsInput
import app.tvlink.apps.AppsView
import app.tvlink.apps.isValidAppsAction
import app.tvlink.connection.ConnectionPorts
import app.tvlink.connection.IbAccess
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.isValidTarget
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlLoop
import app.tvlink.coordination.MonotonicClock
import app.tvlink.coordination.SystemMonotonicClock
import app.tvlink.device.ConnectionChange
import app.tvlink.device.ConnectionInput
import app.tvlink.device.DeviceSelection
import app.tvlink.device.DeviceTarget
import app.tvlink.device.SelectionSnapshot
import app.tvlink.history.History
import app.tvlink.history.HistoryInput
import app.tvlink.history.HistoryStorage
import app.tvlink.history.HistoryView
import app.tvlink.history.NoHistoryStorage
import app.tvlink.history.RestoreProposal
import app.tvlink.screenshot.ImageRef
import app.tvlink.screenshot.Screenshot
import app.tvlink.screenshot.ScreenshotAction
import app.tvlink.screenshot.ScreenshotImages
import app.tvlink.screenshot.ScreenshotInput
import app.tvlink.screenshot.ScreenshotView
import java.util.ArrayDeque
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

data class AppView(
    val revision: Long = 0,
    val screen: AppScreen = AppScreen.DevicePicker,
    val castVisit: Long? = null,
    val selection: SelectionSnapshot = SelectionSnapshot(),
    val screenshot: ScreenshotView = ScreenshotView(),
    val history: HistoryView = HistoryView(),
    val apps: AppsView = AppsView(),
    val dongleVisit: Long? = null,
    val routeDisconnectSequence: Long = 0,
)

enum class DispatchResult { ACCEPTED, BUSY, CLOSED, INVALID_INPUT, NOT_STARTED }

/** Publishes the migrated connection, history, screenshot and Apps domains in one control turn. */
class AppStore(
    images: ScreenshotImages,
    history: HistoryStorage = NoHistoryStorage,
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val capacity: Int = 128,
    dispatcher: CoroutineDispatcher = Dispatchers.Default,
    watchdogDispatcher: CoroutineDispatcher = Dispatchers.Default,
    ports: ConnectionPorts = ConnectionPorts(),
) {
    private sealed interface Input {
        data class Choose(
            val target: DeviceTarget,
        ) : Input

        data object Disconnect : Input

        data object WifiRouteInvalidated : Input

        data class Connection(
            val input: ConnectionInput,
        ) : Input

        data class Remember(
            val input: HistoryInput,
        ) : Input

        data class Restore(
            val proposal: RestoreProposal,
        ) : Input

        data class Applications(
            val input: AppsInput,
        ) : Input

        data class Navigate(
            val action: NavigationAction,
        ) : Input

        data class Shot(
            val input: ScreenshotInput,
        ) : Input
    }

    private val control = ControlLoop()
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private val permitsRevoked = CompletableDeferred<CloseReport>()
    private val shutdown = AppShutdown(clock, watchdogDispatcher, permitsRevoked)
    val closing = shutdown.view
    private val lock = Any()
    private val queue = ArrayDeque<Input>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var isAccepting = true
    private var isStartRequested = false
    private var isStartupPending = false
    private val closeTurn = CompletableDeferred<CloseReport>()
    private var serviceStops = emptyMap<String, suspend () -> Unit>()
    private var discoverProvisionedDevice: () -> Unit = {}
    private var context = IdcContext()
    private val navigation = AppNavigation()
    private var provisioningPage: ProvisioningPage? = null
    internal var beforeChoose: () -> Unit = {}
    private var isStartupEligible = true
    private val selection =
        DeviceSelection(control.access, { offerResult(Input.Connection(it)) }, ports = ports, clock = clock)
    private val historyOwner = History(control.access, history, clock, { offerResult(Input.Remember(it)) })
    val idcAccess: IdcAccess get() = selection.idcAccess
    val ibAccess: IbAccess get() = selection.ibAccess
    val connectionChanges: StateFlow<ConnectionChange> get() = selection.changes
    private val screenshot =
        Screenshot(control.access, idcAccess, clock, images, { offerResult(Input.Shot(it)) })
    private val apps = Apps(control.access, idcAccess, clock, { offerResult(Input.Applications(it)) })
    private val state = MutableStateFlow(AppView(screenshot = screenshot.initialView, apps = apps.initialView))
    val view: StateFlow<AppView> = state

    private val controlJob =
        scope.launch {
            for (ignored in wake) {
                if (synchronized(lock) { !isAccepting }) {
                    permitsRevoked.await()
                    finishCloseTurn()
                    return@launch
                }
                val isStarting = synchronized(lock) { isStartupPending.also { isStartupPending = false } }
                if (isStarting) processSafely(Input.Remember(HistoryInput.Load))
                while (true) {
                    val input = synchronized(lock) { if (isAccepting) queue.pollFirst() else null } ?: break
                    processSafely(input)
                }
                if (synchronized(lock) { !isAccepting }) wake.trySend(Unit)
            }
        }

    private fun processSafely(input: Input) {
        try {
            control.turn { process(input) }
        } catch (error: Throwable) {
            requestClose(error.javaClass.simpleName)
        }
    }

    /** Assembly calls once, after every consumer and UI collector is installed. */
    fun start(
        stopServices: Map<String, suspend () -> Unit> = emptyMap(),
        startDiscoveryAfterProvisioning: () -> Unit = {},
    ): DispatchResult =
        synchronized(lock) {
            if (!isAccepting) return@synchronized DispatchResult.CLOSED
            if (!isStartRequested) {
                serviceStops = stopServices.toMap()
                discoverProvisionedDevice = startDiscoveryAfterProvisioning
                isStartRequested = true
                isStartupPending = true
                wake.trySend(Unit)
            }
            DispatchResult.ACCEPTED
        }

    fun choose(target: DeviceTarget): DispatchResult =
        if (isValidTarget(target)) offer(Input.Choose(target)) else DispatchResult.INVALID_INPUT

    fun retry(
        expectedSelectionId: Long,
        channel: app.tvlink.device.ConnectionChannel,
    ): DispatchResult = offer(Input.Connection(ConnectionInput.Retry(expectedSelectionId, channel)))

    fun disconnect(): DispatchResult = offer(Input.Disconnect)

    fun wifiRouteInvalidated(): DispatchResult = offerCritical(Input.WifiRouteInvalidated)

    fun forgetHistory(): DispatchResult = offer(Input.Remember(HistoryInput.Forget))

    fun dispatch(action: ScreenshotAction): DispatchResult = offer(Input.Shot(ScreenshotInput.Action(action)))

    fun dispatch(action: AppsAction): DispatchResult =
        if (isValidAppsAction(
                action,
            )
        ) {
            offer(Input.Applications(AppsInput.Action(action)))
        } else {
            DispatchResult.INVALID_INPUT
        }

    fun navigate(action: NavigationAction): DispatchResult = offer(Input.Navigate(action))

    fun openProvisioningPage(visitId: Long): ProvisioningPage? =
        synchronized(lock) {
            if (!isAccepting || navigation.dongleVisit != visitId) return null
            ProvisioningPage(visitId, ::permitsProvisioning, ::releaseProvisioning).also { provisioningPage = it }
        }

    private fun permitsProvisioning(page: ProvisioningPage): Boolean =
        synchronized(lock) { isAccepting && provisioningPage === page }

    private fun releaseProvisioning(page: ProvisioningPage) {
        synchronized(lock) {
            if (provisioningPage === page) provisioningPage = null
        }
    }

    fun acquireImage(ref: ImageRef) = screenshot.acquireImage(ref)

    fun permitsTarget(selectionId: Long): Boolean = selection.permitsTarget(selectionId)

    private fun offer(input: Input): DispatchResult =
        synchronized(lock) {
            if (!isAccepting) return@synchronized DispatchResult.CLOSED
            if (!isStartRequested) {
                if (input != Input.WifiRouteInvalidated) return@synchronized DispatchResult.NOT_STARTED
                // Before startup there is no selection or history proposal for another loss to supersede.
                if (queue.isEmpty()) queue.addLast(input)
                return@synchronized DispatchResult.ACCEPTED
            }
            if (queue.size >= capacity) return@synchronized DispatchResult.BUSY
            queue.addLast(input)
            wake.trySend(Unit)
            DispatchResult.ACCEPTED
        }

    private fun offerResult(input: Input): Boolean = offerCritical(input) == DispatchResult.ACCEPTED

    private fun offerCritical(input: Input): DispatchResult {
        val result = offer(input)
        if (result == DispatchResult.BUSY) requestClose("ResultQueueFull")
        return result
    }

    private data class TurnInput(
        val connection: ConnectionInput? = null,
        val history: HistoryInput? = null,
        val screenshot: ScreenshotInput = ScreenshotInput.ContextChanged,
        val apps: AppsInput = AppsInput.ContextChanged,
        val navigation: NavigationAction? = null,
        val routeDisconnectDelta: Int = 0,
    )

    private fun route(input: Input): TurnInput =
        when (input) {
            is Input.Choose -> {
                beforeChoose()
                isStartupEligible = false
                val choice = synchronized(lock) { if (isAccepting) ConnectionInput.Choose(input.target) else null }
                TurnInput(connection = choice)
            }

            Input.Disconnect -> {
                isStartupEligible = false
                TurnInput(connection = ConnectionInput.Disconnect)
            }

            Input.WifiRouteInvalidated -> {
                isStartupEligible = false
                if (state.value.selection.target != null) {
                    TurnInput(connection = ConnectionInput.Disconnect, routeDisconnectDelta = 1)
                } else {
                    TurnInput()
                }
            }

            is Input.Connection -> {
                TurnInput(connection = input.input)
            }

            is Input.Remember -> {
                if (input.input == HistoryInput.Forget) isStartupEligible = false
                TurnInput(history = input.input)
            }

            is Input.Restore -> {
                TurnInput(history = HistoryInput.ConfirmRestore(input.proposal))
            }

            is Input.Shot -> {
                TurnInput(screenshot = input.input)
            }

            is Input.Applications -> {
                TurnInput(apps = input.input)
            }

            is Input.Navigate -> {
                TurnInput(navigation = input.action)
            }
        }

    private fun process(input: Input) {
        val routed = route(input)
        var connectionInput = routed.connection
        var historyUpdate = routed.history?.let(historyOwner::handle)
        if (historyUpdate?.restore != null && isStartupEligible && synchronized(lock) { isAccepting }) {
            isStartupEligible = false
            connectionInput = ConnectionInput.Choose(checkNotNull(historyUpdate.restore))
        }
        val connectionUpdate = connectionInput?.let(selection::handle)
        if (connectionUpdate != null) context = connectionUpdate.change.context
        connectionUpdate?.remember?.let {
            check(historyUpdate == null)
            historyUpdate = historyOwner.handle(HistoryInput.Remember(it))
        }
        try {
            val previous = state.value
            val selected = connectionUpdate?.change?.snapshot ?: previous.selection
            val isProvisioningHandoff = updateNavigation(routed.navigation, previous.selection, selected)
            val now = clock.now()
            val update = screenshot.handle(context, routed.screenshot, now)
            val appsUpdate = apps.handle(context, routed.apps, now, navigation.appsVisit)
            state.value =
                previous.copy(
                    revision = previous.revision + 1,
                    screen = navigation.screen,
                    castVisit = navigation.castVisit,
                    selection = selected,
                    screenshot = update.view,
                    apps = appsUpdate.view,
                    history = historyUpdate?.view ?: state.value.history,
                    dongleVisit = navigation.dongleVisit,
                    routeDisconnectSequence = previous.routeDisconnectSequence + routed.routeDisconnectDelta,
                )
            connectionUpdate?.let(selection::afterCommit)
            historyUpdate?.let(historyOwner::afterCommit)
            screenshot.afterCommit(update)
            apps.afterCommit(appsUpdate)
            if (isProvisioningHandoff && synchronized(lock) { isAccepting }) discoverProvisionedDevice()
            historyUpdate?.proposal?.let { offerResult(Input.Restore(it)) }
        } finally {
            if (input is Input.Shot) screenshot.discard(input.input)
            if (input is Input.Applications) apps.discard(input.input)
        }
    }

    private fun updateNavigation(
        action: NavigationAction?,
        previous: SelectionSnapshot,
        current: SelectionSnapshot,
    ): Boolean =
        synchronized(lock) {
            val isStaleHandoff =
                action is NavigationAction.FindProvisionedDevice && (!isAccepting || provisioningPage !== action.page)
            val accepted = if (isStaleHandoff) null else action
            val isProvisioningHandoff = navigation.update(accepted, previous, current)
            if (provisioningPage?.visitId != navigation.dongleVisit) provisioningPage = null
            isProvisioningHandoff
        }

    fun requestClose(): Deferred<CloseReport> = requestClose(null)

    private fun requestClose(cause: String?): Deferred<CloseReport> {
        val (deadline, stops) =
            synchronized(lock) {
                if (!isAccepting) return shutdown.report
                isAccepting = false
                provisioningPage = null
                (clock.now() + 5_000) to serviceStops
            }
        shutdown.begin(deadline, cause, closeTasks(deadline, stops))
        permitsRevoked.complete(revokePermits())
        wake.trySend(Unit)
        return shutdown.report
    }

    suspend fun close(): CloseReport = requestClose().await()

    private fun revokePermits(): CloseReport {
        val revocations =
            listOf(
                "Connection" to selection::beginClose,
                "Screenshot" to screenshot::revokeResources,
                "Apps" to apps::beginClose,
                "History" to historyOwner::beginClose,
            )
        val failures =
            revocations.mapNotNull { (owner, revoke) ->
                runCatching(revoke).exceptionOrNull()?.let { "$owner (${it.javaClass.simpleName})" }
            }
        if (failures.isEmpty()) return CloseReport.Closed
        return CloseReport.Failed(failures.joinToString(), failures.size)
    }

    private fun closeTasks(
        deadline: Long,
        stops: Map<String, suspend () -> Unit>,
    ): List<Pair<String, suspend () -> CloseReport>> =
        listOf(
            "ResourceRevocation" to suspend { permitsRevoked.await() },
            "ApplicationControlLoop" to
                suspend {
                    controlJob.join()
                    closeTurn.await()
                },
            "Connection" to
                suspend {
                    closeTurn.await()
                    if (selection.close(deadline) is CloseReport.Failed) selection.awaitStopped()
                    CloseReport.Closed
                },
            "Screenshot" to
                suspend {
                    closeTurn.await()
                    if (screenshot.close(deadline) is CloseReport.Failed) screenshot.awaitStopped()
                    CloseReport.Closed
                },
            "History" to
                suspend {
                    closeTurn.await()
                    val report = historyOwner.close(deadline)
                    if (report is CloseReport.Failed) historyOwner.awaitStopped() else report
                },
            "Apps" to
                suspend {
                    closeTurn.await()
                    if (apps.close(deadline) is CloseReport.Failed) apps.awaitStopped()
                    CloseReport.Closed
                },
        ) +
            stops.map { (owner, stop) ->
                owner to
                    suspend {
                        permitsRevoked.await()
                        stop()
                        CloseReport.Closed
                    }
            }

    private fun finishCloseTurn() {
        val report =
            try {
                try {
                    control.turn { commitClose() }
                } finally {
                    val discarded = synchronized(lock) { queue.toList().also { queue.clear() } }
                    discarded.filterIsInstance<Input.Shot>().forEach { screenshot.discard(it.input) }
                    discarded.filterIsInstance<Input.Applications>().forEach { apps.discard(it.input) }
                }
                CloseReport.Closed
            } catch (error: Throwable) {
                CloseReport.Failed("ApplicationControlLoop (${error.javaClass.simpleName})", 1)
            }
        closeTurn.complete(report)
        scope.cancel()
    }

    private fun commitClose() {
        val connectionUpdate = selection.handle(ConnectionInput.Closing)
        val historyUpdate = historyOwner.handle(HistoryInput.Closing)
        updateNavigation(null, state.value.selection, connectionUpdate.change.snapshot)
        val update = screenshot.handle(IdcContext(), ScreenshotInput.Closing, clock.now())
        val appsUpdate = apps.handle(IdcContext(), AppsInput.Closing, clock.now(), null)
        state.value =
            state.value.copy(
                revision = state.value.revision + 1,
                screen = navigation.screen,
                castVisit = null,
                dongleVisit = null,
                selection = connectionUpdate.change.snapshot,
                history = historyUpdate.view,
                screenshot = update.view,
                apps = appsUpdate.view,
            )
        selection.afterCommit(connectionUpdate)
        historyOwner.afterCommit(historyUpdate)
        screenshot.afterCommit(update)
        apps.afterCommit(appsUpdate)
    }
}
