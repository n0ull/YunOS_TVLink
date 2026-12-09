package app.tvlink.app

import app.tvlink.link.DeviceSelection
import app.tvlink.link.DiscoveredDevice
import app.tvlink.link.DiscoveredSource
import app.tvlink.link.Discovery
import app.tvlink.link.LaneFailure
import app.tvlink.link.LanePhase
import app.tvlink.link.RetryOutcome
import app.tvlink.link.isIpLiteral
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

fun createApp(services: PlatformServices): TvLinkApp = AppControl(services)

/**
 * Serial application turn over DeviceLink state.
 *
 * Applies selection, discovery and history results in the same turn that publishes the
 * snapshot, with one close deadline shared by their owners.
 */
@Suppress("LargeClass") // 串行回合是全部领域所有者的装配与生命周期协调点，按架构归属集中于此。
internal class AppControl(
    private val services: PlatformServices,
) : TvLinkApp {
    private val controlLoop = ControlLoop()

    // DeviceLink owns the Wi-Fi identity and assembles production discovery when the
    // platform supplies no scripted input; this turn only forwards raw observations.
    // The public contract types are mapped to DeviceLink's internal mirrors here, at
    // the assembly seam; everything below works in the contract's own types.
    private val linkPorts = services.linkPorts()
    private val discovery = Discovery(services.linkDiscoveryInput(), linkPorts)
    private val scope = CoroutineScope(SupervisorJob() + services.dispatcher)
    private val selection = DeviceSelection(linkPorts, services.linkClock(), retryScope = scope)
    private val noticeQueue = NoticeQueue()
    private val asrText =
        AsrTextService(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            requireTurn = { controlLoop.requireTurn() },
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeModule = { module, payload -> selection.writeIdcModule(module, payload) },
            notify = { text -> addNotice(text) },
        )
    private val sysProp =
        SysPropService(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            requireTurn = { controlLoop.requireTurn() },
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeFrame = { selectionId, idcSessionId, packetId, body ->
                selection.writeIdcFrame(selectionId, idcSessionId, packetId, body)
            },
            notify = { text -> addNotice(text) },
            onStateChanged = { syncPropertyView() },
        )
    private val screenshot =
        ScreenshotService(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            requireTurn = { controlLoop.requireTurn() },
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeFrame = { selectionId, idcSessionId, packetId, body ->
                selection.writeIdcFrame(selectionId, idcSessionId, packetId, body)
            },
            screenshotImages = services.screenshotImages,
            notify = { text -> addNotice(text) },
            onStateChanged = { syncScreenshotView() },
        )
    private val castFeature =
        CastFeature(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            requireTurn = { controlLoop.requireTurn() },
            picker = services.mediaPicker,
            cache = services.castCache,
            ports = services.ports,
            writeTimeoutMillis = { services.castWriteTimeoutMillis },
            notify = { text -> addNotice(text) },
            onStateChanged = { syncCastView() },
        )
    private val apps =
        AppsService(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            requireTurn = { controlLoop.requireTurn() },
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeFrame = { selectionId, idcSessionId, packetId, body ->
                selection.writeIdcFrame(selectionId, idcSessionId, packetId, body)
            },
            writeModule = { module, payload -> selection.writeIdcModule(module, payload) },
            notify = { text -> addNotice(text) },
            onStateChanged = { syncAppsView() },
        )
    private val history =
        HistoryStore(
            control = controlLoop,
            scope = scope,
            clock = services.clock,
            storage = services.historyStorage,
            onLoaded = ::applyHistoryLoad,
            onSaveFailed = { addNotice(HISTORY_SAVE_FAILED, Severity.ERROR) },
        )
    private val remote =
        RcController(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            requireTurn = { controlLoop.requireTurn() },
            laneContext = { selectionId -> selection.laneContext(selectionId) },
            writeIbBatch = { selectionId, ibSessionId, commands ->
                adaptIbAdmission(selection.writeIb(selectionId, ibSessionId, commands))
            },
            writeIdcKey = { selectionId, keyCode -> selection.writeIdcKey(selectionId, keyCode) },
            vibrateKeyPress = services.keyVibrate,
            notify = { text -> addNotice(text) },
            onStateChanged = { syncRemoteView() },
        )

    private val mutableState =
        MutableStateFlow(AppSnapshot(settings = SettingsView(appVersion = services.appVersion)))
    override val state: StateFlow<AppSnapshot> = mutableState

    init {
        controlLoop.setOnTurnEnd { flushDeferredSnapshot() }
    }

    private var isStarted = false
    private var isClosed = false

    /**
     * Above zero while one selection merge owns the next publish: domain owners
     * still update their own state and queue notices, but their sync callbacks
     * stay silent so no observer can read a half-merged snapshot in this turn.
     */
    private var snapshotBatchDepth = 0

    /**
     * A merged IDC-acceptance snapshot held until the end of its control turn: the
     * same turn still delivers SessionAccepted plus the initial module directory,
     * whose owner updates fold into this snapshot, so observers see exactly one
     * consistent publication for the acceptance instead of a torn pair.
     */
    private var deferredSnapshot: AppSnapshot? = null
    private var lastAcceptedIdcSessionId = 0L
    private var canRestoreOnStartup = true
    private var closeDeferred: CompletableDeferred<CloseReport>? = null
    private val mdnsNoticedScanIds = mutableSetOf<Long>()

    override suspend fun start() {
        val shouldLaunchCollectors =
            controlLoop.turn {
                if (isStarted || isClosed) {
                    false
                } else {
                    isStarted = true
                    true
                }
            }
        if (!shouldLaunchCollectors) return
        scope.launch {
            discovery.state.collect {
                // Read the current state inside the turn: a snapshot captured before waiting
                // for the turn could already be stale (scan stopped or restarted meanwhile).
                controlLoop.turn { applyDiscovery(discovery.state.value) }
            }
        }
        // A Wi-Fi invalidation already waiting at startup must reach the turn ahead of the disk read.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            services.wifiObservations.collect { observation ->
                controlLoop.turn { applyWifiObservation(observation) }
            }
        }
        controlLoop.turn {
            if (!isClosed) {
                castFeature.onStart()
                history.loadOnce()
            }
        }
    }

    override fun searchDevices() {
        controlLoop.turn {
            if (isClosed || !isStarted || mutableState.value.searching) return@turn
            discovery.start()
            mutableState.value = mutableState.value.copy(searching = true, devices = emptyList())
        }
    }

    override fun stopSearch() {
        controlLoop.turn {
            if (isClosed) return@turn
            discovery.stop()
            mutableState.value = mutableState.value.copy(searching = false)
        }
    }

    override fun connect(candidate: DeviceCard) {
        controlLoop.turn {
            if (isClosed) return@turn
            val resolved = discovery.resolve(candidate.scanId, candidate.ip)
            if (resolved == null) {
                addNotice("搜索结果已失效，请重新选择设备")
                return@turn
            }
            discovery.stop()
            mutableState.value = mutableState.value.copy(searching = false)
            selectTarget(resolved.toTarget())
        }
    }

    override fun connect(ip: String) {
        controlLoop.turn {
            if (isClosed) return@turn
            val isValidAddress = isIpLiteral(ip)
            if (!isValidAddress) {
                mutableState.value = mutableState.value.copy(manualInputError = "地址格式不正确，请输入 IP 地址")
                return@turn
            }
            // Same stop-search step as tapping a candidate card, before selecting.
            discovery.stop()
            mutableState.value = mutableState.value.copy(manualInputError = null, searching = false)
            selectTarget(DeviceSelection.Target(ip = ip, name = ip))
        }
    }

    override fun retry(
        channel: Channel,
        selectionId: Long,
    ) {
        controlLoop.turn {
            if (isClosed) return@turn
            when (channel) {
                Channel.IDC -> {
                    val (outcome, connecting) =
                        selection.retry(selectionId, controlLoop) { settled -> applySelection(settled) }
                    when (outcome) {
                        RetryOutcome.STALE -> addNotice("设备已切换，请重试")
                        RetryOutcome.BUSY -> addNotice("连接正在进行，请稍候")
                        RetryOutcome.ALREADY_CONNECTED -> Unit
                        RetryOutcome.STARTED -> connecting?.let { applySelection(it) }
                    }
                }

                Channel.IB -> {
                    val (outcome, connecting) =
                        selection.retryIb(selectionId, controlLoop) { settled -> applySelection(settled) }
                    when (outcome) {
                        RetryOutcome.STALE -> addNotice("设备已切换，请重试")
                        RetryOutcome.BUSY -> addNotice("连接正在进行，请稍候")
                        RetryOutcome.ALREADY_CONNECTED -> Unit
                        RetryOutcome.STARTED -> connecting?.let { applySelection(it) }
                    }
                }
            }
        }
    }

    override fun acknowledgeNotice(id: Long) {
        controlLoop.turn {
            if (isClosed) return@turn
            if (noticeQueue.remove(id)) {
                mutableState.value = mutableState.value.copy(notices = noticeQueue.snapshot())
            }
        }
    }

    override fun disconnect() {
        controlLoop.turn {
            if (isClosed) return@turn
            canRestoreOnStartup = false
            applyDisconnected(selection.disconnect())
        }
    }

    override fun forgetHistory() {
        controlLoop.turn {
            if (isClosed) return@turn
            canRestoreOnStartup = false
            history.forget(selection.currentSelectionId())
            mutableState.value = mutableState.value.copy(history = history.record)
        }
    }

    override fun openTab(tab: Tab) {
        controlLoop.turn {
            if (isClosed) return@turn
            if (mutableState.value.screen is Screen.Main) {
                publishScreen(Screen.Main(tab))
            }
        }
    }

    override fun openMore(page: MorePage) {
        controlLoop.turn {
            if (isClosed) return@turn
            if (mutableState.value.screen is Screen.Main) {
                publishScreen(Screen.Main(Tab.MORE, page))
            }
        }
    }

    override fun back() {
        controlLoop.turn {
            if (isClosed) return@turn
            val main = mutableState.value.screen as? Screen.Main ?: return@turn
            val next =
                when {
                    main.more != null -> Screen.Main(Tab.MORE)
                    main.tab != Tab.REMOTE -> Screen.Main(Tab.REMOTE)
                    else -> return@turn
                }
            publishScreen(next)
        }
    }

    /**
     * Publishes one navigation step together with the apps-page activation it
     * causes, so the screen and the apps view in one snapshot always agree
     * about whether the application page is showing.
     */
    private fun publishScreen(nextScreen: Screen) {
        controlLoop.requireTurn()
        val isAppsPage = (nextScreen as? Screen.Main)?.more == MorePage.APPS
        snapshotBatchDepth++
        try {
            apps.setPageActive(isAppsPage)
        } finally {
            snapshotBatchDepth--
        }
        val pendingScreen = deferredSnapshot
        if (pendingScreen != null) {
            deferredSnapshot =
                pendingScreen.copy(
                    screen = nextScreen,
                    apps = apps.view,
                    notices = noticeQueue.snapshot(),
                )
            return
        }
        mutableState.value =
            mutableState.value.copy(
                screen = nextScreen,
                apps = apps.view,
                notices = noticeQueue.snapshot(),
            )
    }

    override fun pauseRemoteInputs() {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.pauseInputs()
            syncRemoteView()
        }
    }

    override fun setRemoteMode(mode: RemoteMode) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.setMode(mode, mutableState.value.idc.selectionId)
            syncRemoteView()
        }
    }

    override fun keyDown(key: RemoteKey) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.keyDown(key, mutableState.value.idc.selectionId)
            syncRemoteView()
        }
    }

    override fun keyUp(key: RemoteKey) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.keyUp(key)
            syncRemoteView()
        }
    }

    override fun confirmPower() {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.confirmPower(mutableState.value.idc.selectionId)
            syncRemoteView()
        }
    }

    override fun dismissPower() {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.dismissPower()
            syncRemoteView()
        }
    }

    /** Publishes Remote-owned mode/readiness state into the snapshot; runs only in the turn. */
    private fun syncRemoteView() {
        controlLoop.requireTurn()
        if (snapshotBatchDepth > 0) return
        val remoteView = buildRemoteView()
        val pendingRemote = deferredSnapshot
        if (pendingRemote != null) {
            if (pendingRemote.remote != remoteView) deferredSnapshot = pendingRemote.copy(remote = remoteView)
            return
        }
        if (mutableState.value.remote != remoteView) {
            mutableState.value = mutableState.value.copy(remote = remoteView)
        }
    }

    private fun buildRemoteView(): RemoteView =
        RemoteView(
            mode = remote.publishedMode,
            ibReady = remote.ibReady,
            pointerEnabled = remote.pointerEnabled,
            pendingPowerConfirmation = remote.powerConfirmationPending,
            modeEpoch = remote.modeEpoch,
        )

    override fun touchpadMove(
        dx: Int,
        dy: Int,
        modeEpoch: Long,
    ) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.touchpadMove(dx, dy, mutableState.value.idc.selectionId, modeEpoch)
        }
    }

    override fun touchpadClick(modeEpoch: Long) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.touchpadClick(mutableState.value.idc.selectionId, modeEpoch)
        }
    }

    override fun joystick(
        axes: GamepadAxes,
        release: Boolean,
        modeEpoch: Long,
    ) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.joystick(axes, release, mutableState.value.idc.selectionId, modeEpoch)
        }
    }

    override fun wheelMove(
        dx: Int,
        dy: Int,
        modeEpoch: Long,
    ) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.wheelMove(dx, dy, mutableState.value.idc.selectionId, modeEpoch)
        }
    }

    override fun wheelClick(modeEpoch: Long) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.wheelClick(mutableState.value.idc.selectionId, modeEpoch)
        }
    }

    override fun textCommand(text: String) {
        controlLoop.turn {
            if (isClosed) return@turn
            asrText.send(text, mutableState.value.idc.selectionId)
        }
    }

    override fun pickMedia(kind: MediaKind) {
        controlLoop.turn {
            if (isClosed) return@turn
            castFeature.pickMedia(kind, mutableState.value.idc.selectionId)
        }
    }

    override fun cancelMediaPreparation() {
        controlLoop.turn {
            if (isClosed) return@turn
            castFeature.cancelPreparation()
            syncCastView()
        }
    }

    override fun cast(action: CastAction) {
        controlLoop.turn {
            if (isClosed) return@turn
            castFeature.cast(action, mutableState.value.idc.selectionId)
            syncCastView()
        }
    }

    override fun seekTo(millis: Long) {
        controlLoop.turn {
            if (isClosed) return@turn
            castFeature.seekTo(millis, mutableState.value.idc.selectionId)
        }
    }

    override fun setRate(rate: Int) {
        controlLoop.turn {
            if (isClosed) return@turn
            castFeature.setRate(rate, mutableState.value.idc.selectionId)
        }
    }

    override fun setVolume(volume: Int) {
        controlLoop.turn {
            if (isClosed) return@turn
            castFeature.setVolume(volume, mutableState.value.idc.selectionId)
        }
    }

    /** Publishes Cast-owned playback/preparation state; runs only in the turn. */
    private fun syncCastView() {
        controlLoop.requireTurn()
        if (snapshotBatchDepth > 0) return
        val castView = castFeature.view
        val pendingCast = deferredSnapshot
        if (pendingCast != null) {
            if (pendingCast.cast != castView || pendingCast.settings.mediaServerUrl != castView.mediaServerUrl ||
                pendingCast.settings.serverInfo != castView.serverInfo
            ) {
                deferredSnapshot =
                    pendingCast.copy(
                        cast = castView,
                        settings =
                            pendingCast.settings.copy(
                                mediaServerUrl = castView.mediaServerUrl,
                                serverInfo = castView.serverInfo,
                            ),
                    )
            }
            return
        }
        val current = mutableState.value
        if (current.cast != castView || current.settings.mediaServerUrl != castView.mediaServerUrl ||
            current.settings.serverInfo != castView.serverInfo
        ) {
            mutableState.value =
                current.copy(
                    cast = castView,
                    settings =
                        current.settings.copy(
                            mediaServerUrl = castView.mediaServerUrl,
                            serverInfo = castView.serverInfo,
                        ),
                )
        }
    }

    override fun capture(burst: Boolean) {
        controlLoop.turn {
            if (isClosed) return@turn
            screenshot.capture(burst, mutableState.value.idc.selectionId)
            syncScreenshotView()
        }
    }

    override fun cancelCapture() {
        controlLoop.turn {
            if (isClosed) return@turn
            screenshot.cancelCapture()
            syncScreenshotView()
        }
    }

    override fun saveScreenshot(imageId: Long) {
        controlLoop.turn {
            if (isClosed) return@turn
            screenshot.save(imageId)
        }
    }

    override fun acquireScreenshot(imageId: Long): ScreenshotImageLease? =
        controlLoop.turn {
            if (isClosed) null else screenshot.acquire(imageId)
        }

    override fun pinScreenshot(imageId: Long): ScreenshotPinLease? =
        controlLoop.turn {
            if (isClosed) null else screenshot.pin(imageId)
        }

    /** Publishes Screenshot-owned capture state; runs only in the turn. */
    private fun syncScreenshotView() {
        controlLoop.requireTurn()
        if (snapshotBatchDepth > 0) return
        val screenshotView = screenshot.view
        val pendingShot = deferredSnapshot
        if (pendingShot != null) {
            if (pendingShot.screenshot !=
                screenshotView
            ) {
                deferredSnapshot = pendingShot.copy(screenshot = screenshotView)
            }
            return
        }
        if (mutableState.value.screenshot != screenshotView) {
            mutableState.value = mutableState.value.copy(screenshot = screenshotView)
        }
    }

    override fun apps(action: AppsAction) {
        controlLoop.turn {
            if (isClosed) return@turn
            apps.action(action)
            syncAppsView()
        }
    }

    override fun openInstallDialog() {
        controlLoop.turn {
            if (isClosed) return@turn
            apps.openInstallDialog()
            syncAppsView()
        }
    }

    override fun submitInstall(
        packageName: String,
        url: String,
        selectionId: Long,
    ) {
        controlLoop.turn {
            if (isClosed) return@turn
            apps.submitInstall(packageName, url, selectionId)
            syncAppsView()
        }
    }

    override fun dismissInstallDialog() {
        controlLoop.turn {
            if (isClosed) return@turn
            apps.dismissInstallDialog()
            syncAppsView()
        }
    }

    /** Publishes Apps-owned readiness, list and operation state; runs only in the turn. */
    private fun syncAppsView() {
        controlLoop.requireTurn()
        if (snapshotBatchDepth > 0) return
        val appsView = apps.view
        val pendingApps = deferredSnapshot
        if (pendingApps != null) {
            if (pendingApps.apps != appsView) deferredSnapshot = pendingApps.copy(apps = appsView)
            return
        }
        if (mutableState.value.apps != appsView) {
            mutableState.value = mutableState.value.copy(apps = appsView)
        }
    }

    override fun queryProperty(key: String) {
        controlLoop.turn {
            if (isClosed) return@turn
            sysProp.query(key, mutableState.value.idc.selectionId)
            syncPropertyView()
        }
    }

    /** The property card view owned by SysPropService: last result plus its inline error. */
    private fun buildPropertyView(): PropertyView = PropertyView(result = sysProp.result, errorText = sysProp.errorText)

    /** Publishes the system-property result owned by SysPropService; runs only in the turn. */
    private fun syncPropertyView() {
        controlLoop.requireTurn()
        if (snapshotBatchDepth > 0) return
        val propertyView = buildPropertyView()
        val pendingProperty = deferredSnapshot
        if (pendingProperty != null) {
            if (pendingProperty.propertyView != propertyView) {
                deferredSnapshot =
                    pendingProperty.copy(property = propertyView.result, propertyView = propertyView)
            }
            return
        }
        if (mutableState.value.propertyView != propertyView) {
            mutableState.value = mutableState.value.copy(property = propertyView.result, propertyView = propertyView)
        }
    }

    override suspend fun close(): CloseReport {
        val report =
            controlLoop.turn {
                closeDeferred ?: beginClose().also { closeDeferred = it }
            }
        return report.await()
    }

    private fun beginClose(): CompletableDeferred<CloseReport> {
        val deadlineMillis = services.clock.nowMillis() + CLOSE_DEADLINE_MS
        isClosed = true
        selection.beginClose(deadlineMillis)
        remote.reset()
        asrText.reset()
        sysProp.reset()
        screenshot.beginClose(deadlineMillis)
        castFeature.beginClose(deadlineMillis)
        apps.beginClose(deadlineMillis)
        mutableState.value = mutableState.value.copy(closing = true)
        val historyDone = history.beginClose(deadlineMillis)
        val deferred = CompletableDeferred<CloseReport>()
        scope.launch {
            val discoveryDone = CompletableDeferred<CloseReport>()
            Thread({
                discoveryDone.complete(closeDiscovery(deadlineMillis))
            }, "app-close-discovery").apply { isDaemon = true }.start()
            var report: CloseReport? = null
            while (report == null) {
                services.clock.sleep(CLOSE_POLL_MS)
                report = settledReport(historyDone, discoveryDone, deadlineMillis)
            }
            deferred.complete(report)
            scope.cancel()
        }
        return deferred
    }

    private suspend fun settledReport(
        historyDone: CompletableDeferred<CloseReport>,
        discoveryDone: CompletableDeferred<CloseReport>,
        deadlineMillis: Long,
    ): CloseReport? {
        val isDeadlineReached = services.clock.nowMillis() >= deadlineMillis
        // Persistence comes first so its failure can still reach the host if another owner also fails.
        val reports =
            listOf(
                HISTORY_PERSISTENCE to historyDone.takeIf { it.isCompleted }?.await(),
                "DeviceLink" to discoveryDone.takeIf { it.isCompleted }?.await(),
                "DeviceLink" to selection.closeResult()?.toAppCloseReport(),
                "Screenshot" to screenshot.closeResult(),
                "Cast" to castFeature.closeResult(),
                "Apps" to apps.closeResult(),
            )
        if (!isDeadlineReached && reports.any { (_, report) -> report == null }) return null
        val failures =
            reports.mapNotNull { (owner, report) ->
                if (report == null) CloseReport(false, owner, 1) else report.takeUnless { it.closed }
            }
        if (failures.isEmpty()) return CloseReport(closed = true)
        return CloseReport(
            closed = false,
            failedOwner = failures.first().failedOwner,
            unsettled = failures.sumOf { it.unsettled },
            items =
                failures.map { failure ->
                    CloseItem(
                        owner = failure.failedOwner ?: "Unknown",
                        closed = failure.closed,
                        unsettled = failure.unsettled,
                    )
                },
        )
    }

    private fun closeDiscovery(deadlineMillis: Long): CloseReport {
        val remainingMs = (deadlineMillis - services.clock.nowMillis()).coerceAtLeast(0L)
        val report =
            try {
                discovery.close(remainingMs).toAppCloseReport()
            } catch (_: Exception) {
                return CloseReport(false, "DeviceLink", 1)
            }
        val settledAt = services.clock.nowMillis()
        return if (report.closed && settledAt >= deadlineMillis) CloseReport(false, "DeviceLink", 1) else report
    }

    private fun selectTarget(target: DeviceSelection.Target) {
        controlLoop.requireTurn()
        canRestoreOnStartup = false
        val connecting =
            selection.select(target, controlLoop) { settled ->
                applySelection(settled)
            }
        applySelection(connecting)
    }

    private fun applyHistoryLoad(result: HistoryRead) {
        controlLoop.requireTurn()
        if (result is HistoryRead.Found) {
            mutableState.value = mutableState.value.copy(history = history.record)
            if (canRestoreOnStartup) selectTarget(result.target.toSelectionTarget())
            return
        }
        if (result == HistoryRead.Empty) return
        val message =
            if (result == HistoryRead.Unsupported) {
                "设备历史版本不支持，请重新选择设备"
            } else {
                "无法读取设备历史，请重新选择设备"
            }
        addNotice(message, Severity.ERROR)
    }

    private fun applyDisconnected(settled: DeviceSelection.State) {
        controlLoop.requireTurn()
        lastAcceptedIdcSessionId = 0L
        val merged = mergedSelectionSnapshot(settled, screenOverride = Screen.DevicePicker)
        mutableState.value =
            merged.copy(
                screen = Screen.DevicePicker,
                idc = ChannelView(selectionId = settled.selectionId),
                ib = ChannelView(selectionId = settled.selectionId),
                remote = buildRemoteView(),
                property = sysProp.result,
                propertyView = buildPropertyView(),
                settings = SettingsView(appVersion = merged.settings.appVersion),
            )
    }

    /**
     * One merged Wi-Fi route invalidation, applied in this turn: DeviceLink has already
     * merged the observation, discarded duplicates and late old-network reports, and
     * invalidated the old scan. The selection owner decides whether a target was live:
     * only then disconnect, prompt and rescan.
     * History is retained and startup restore is permanently cancelled either way.
     */
    private fun applyWifiObservation(observation: WifiObservation) {
        controlLoop.requireTurn()
        if (isClosed) return
        if (!discovery.onWifiObservation(observation.toLinkObservation())) return
        canRestoreOnStartup = false
        val current = mutableState.value
        if (!selection.hasSelection()) {
            mutableState.value = current.copy(searching = false, devices = emptyList())
            return
        }
        applyDisconnected(selection.disconnect())
        addNotice("Wi-Fi 已变化，已断开当前设备，请重新搜索")
        discovery.start()
        mutableState.value = mutableState.value.copy(searching = true, devices = emptyList())
    }

    private fun applyDiscovery(discoveryState: Discovery.State) {
        controlLoop.requireTurn()
        if (isClosed) return
        mutableState.value =
            mutableState.value.copy(
                searching = discoveryState.scanning,
                devices = discoveryState.devices.map(::toCard),
            )
        val shouldNoticeMdnsFailure =
            discoveryState.mdnsFailed && mdnsNoticedScanIds.add(discoveryState.scanId)
        if (shouldNoticeMdnsFailure) {
            addNotice("mDNS 不可用，已使用子网扫描")
        }
    }

    private fun applySelection(settled: DeviceSelection.State) {
        controlLoop.requireTurn()
        if (isClosed) return
        val merged = mergedSelectionSnapshot(settled)
        val isIdcAcceptance =
            settled.phase == LanePhase.CONNECTED &&
                settled.idcSessionId != 0L &&
                settled.idcSessionId != lastAcceptedIdcSessionId
        if (settled.phase == LanePhase.CONNECTED && settled.idcSessionId != 0L) {
            lastAcceptedIdcSessionId = settled.idcSessionId
        }
        if (isIdcAcceptance) {
            // DeviceSelection delivers SessionAccepted + the initial directory in
            // this same turn, right after this callback. Holding the merged
            // snapshot until turn end folds those owner updates into one
            // publication; sync callbacks below redirect into it meanwhile.
            deferredSnapshot = merged
        } else {
            mutableState.value = merged
        }
    }

    /**
     * Publishes the held acceptance snapshot; runs at the end of its turn, inside it.
     * [ControlLoop.turn] invokes it from finally, so a turn whose block threw still
     * settles (publishes and clears) its own held snapshot here: a stale snapshot
     * can never survive into a later turn and overwrite that turn's direct publish.
     * Clearing before publishing keeps a re-entrant flush from republishing it.
     */
    private fun flushDeferredSnapshot() {
        val pending = deferredSnapshot ?: return
        deferredSnapshot = null
        mutableState.value = pending
    }

    /**
     * Runs every domain owner's selection update for [settled] and returns the
     * one snapshot that carries them all. Domain sync callbacks stay silent
     * while the batch depth is raised, so the caller can publish this result
     * exactly once: no observer ever reads a new domain view beside the old
     * channel view, or the reverse.
     */
    private fun mergedSelectionSnapshot(
        settled: DeviceSelection.State,
        screenOverride: Screen? = null,
    ): AppSnapshot {
        controlLoop.requireTurn()
        snapshotBatchDepth++
        try {
            val current = mutableState.value
            val target = settled.target
            val deviceName =
                settled.deviceName
                    .ifBlank { target?.name.orEmpty() }
                    .ifBlank { target?.ip.orEmpty() }
            val isSelectionChanged = settled.selectionId != current.idc.selectionId
            val isIbConnected = settled.ibPhase == LanePhase.CONNECTED
            val hasConnectedLane = settled.phase == LanePhase.CONNECTED || isIbConnected
            val isEnteringMain = hasConnectedLane && current.screen == Screen.DevicePicker
            val mergedScreen =
                screenOverride
                    ?: if (isEnteringMain) Screen.Main(Tab.REMOTE) else current.screen
            val isAppsPage = (mergedScreen as? Screen.Main)?.more == MorePage.APPS
            remote.onSelectionState(
                selectionId = settled.selectionId,
                ibSessionId = settled.ibSessionId,
                ibConnected = settled.ibPhase == LanePhase.CONNECTED,
            )
            asrText.onSelectionState(
                selectionId = settled.selectionId,
                idcSessionId = settled.idcSessionId,
                connected = settled.phase == LanePhase.CONNECTED,
            )
            sysProp.onSelectionState(
                selectionId = settled.selectionId,
                idcSessionId = settled.idcSessionId,
                connected = settled.phase == LanePhase.CONNECTED,
            )
            screenshot.onSelectionState(
                selectionId = settled.selectionId,
                idcSessionId = settled.idcSessionId,
                connected = settled.phase == LanePhase.CONNECTED,
                version = settled.rcsVersion,
            )
            castFeature.onSelectionState(
                selectionId = settled.selectionId,
                route = selection.effectiveRoute(),
            )
            apps.onSelectionState(
                selectionId = settled.selectionId,
                idcSessionId = settled.idcSessionId,
                connected = settled.phase == LanePhase.CONNECTED,
                pageActive = isAppsPage,
            )
            notifyExhaustedLanes(settled, current, isSelectionChanged)
            if (hasConnectedLane && target != null) {
                history.remember(settled.selectionId, target.toHistoryTarget())
            }
            val remoteView = buildRemoteView()
            return current.copy(
                screen = mergedScreen,
                idc = settled.phase.toChannelView(settled.retryAtMillis, settled.failure, settled.selectionId),
                ib = settled.ibPhase.toChannelView(settled.ibRetryAtMillis, settled.ibFailure, settled.selectionId),
                remote = remoteView,
                property = sysProp.result,
                propertyView = buildPropertyView(),
                screenshot = screenshot.view,
                cast = castFeature.view,
                apps = apps.view,
                history = history.record,
                notices = noticeQueue.snapshot(),
                settings =
                    current.settings.copy(
                        ip = target?.ip.orEmpty(),
                        deviceName = deviceName,
                        deviceModel =
                            settled.deviceModel
                                .ifBlank { target?.model.orEmpty() }
                                .ifBlank { null },
                        mac = target?.mac?.ifBlank { null },
                        ibVersion = settled.ibVersionText,
                        mediaServerUrl = castFeature.view.mediaServerUrl,
                        serverInfo = castFeature.view.serverInfo,
                    ),
            )
        } finally {
            snapshotBatchDepth--
        }
    }

    private fun notifyExhaustedLanes(
        settled: DeviceSelection.State,
        current: AppSnapshot,
        isSelectionChanged: Boolean,
    ) {
        val isIdcExhausted = settled.failure == LaneFailure.RETRIES_EXHAUSTED
        val isIbExhausted = settled.ibFailure == LaneFailure.RETRIES_EXHAUSTED
        if (isIdcExhausted && (isSelectionChanged || current.idc.failure != ChannelFailure.RETRIES_EXHAUSTED)) {
            noticeQueue.push("电视控制通道重试失败，请手动重试", Severity.ERROR)
        }
        if (isIbExhausted && (isSelectionChanged || current.ib.failure != ChannelFailure.RETRIES_EXHAUSTED)) {
            noticeQueue.push("遥控通道重试失败，请手动重试", Severity.ERROR)
        }
    }

    private fun LanePhase.toChannelView(
        retryAtMillis: Long?,
        failure: LaneFailure?,
        selectionId: Long,
    ): ChannelView =
        ChannelView(
            phase =
                when (this) {
                    LanePhase.IDLE -> ChannelPhase.IDLE
                    LanePhase.CONNECTING -> ChannelPhase.CONNECTING
                    LanePhase.CONNECTED -> ChannelPhase.CONNECTED
                    LanePhase.RETRYING -> ChannelPhase.RETRYING
                    LanePhase.UNAVAILABLE -> ChannelPhase.UNAVAILABLE
                },
            retryAtMillis = retryAtMillis,
            failure =
                when (failure) {
                    LaneFailure.FIRST_CONNECT_FAILED -> ChannelFailure.FIRST_CONNECT_FAILED
                    LaneFailure.RETRIES_EXHAUSTED -> ChannelFailure.RETRIES_EXHAUSTED
                    null -> null
                },
            selectionId = selectionId,
        )

    private fun toCard(device: DiscoveredDevice): DeviceCard {
        val source =
            when (device.source) {
                DiscoveredSource.MDNS -> DeviceSource.MDNS
                DiscoveredSource.SCAN -> DeviceSource.SCAN
                DiscoveredSource.IB_SCAN -> DeviceSource.IB_SCAN
            }
        return DeviceCard(
            ip = device.ip,
            name = device.name,
            source = source,
            title = device.name.ifBlank { "未命名设备" },
            badge = if (device.source == DiscoveredSource.IB_SCAN) "遥控扫描" else null,
            scanId = device.scanId,
            model = device.model,
            mac = device.mac,
            ibVersion = device.ibVersion,
            detail =
                if (device.source == DiscoveredSource.IB_SCAN) {
                    "连接后以实际可用通道为准"
                } else {
                    null
                },
        )
    }

    private fun DiscoveredDevice.toTarget(): DeviceSelection.Target =
        DeviceSelection.Target(
            ip = ip,
            name = name,
            model = model,
            uuid = uuid,
            mac = mac,
            projectionPort = projectionPort,
        )

    private fun DeviceTarget.toSelectionTarget(): DeviceSelection.Target =
        DeviceSelection.Target(ip, name, model, uuid, mac, projectionPort)

    private fun DeviceSelection.Target.toHistoryTarget(): DeviceTarget =
        DeviceTarget(ip, name, model, uuid, mac, projectionPort)

    private fun addNotice(
        text: String,
        severity: Severity = Severity.NORMAL,
    ) {
        controlLoop.requireTurn()
        noticeQueue.push(text, severity)
        if (snapshotBatchDepth > 0) return
        val pendingNotice = deferredSnapshot
        if (pendingNotice != null) {
            deferredSnapshot = pendingNotice.copy(notices = noticeQueue.snapshot())
            return
        }
        mutableState.value = mutableState.value.copy(notices = noticeQueue.snapshot())
    }

    private companion object {
        const val CLOSE_DEADLINE_MS = 5_000L
        const val CLOSE_POLL_MS = 10L
    }
}
