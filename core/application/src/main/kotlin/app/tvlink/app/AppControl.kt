package app.tvlink.app

import app.tvlink.link.Channel
import app.tvlink.link.CloseReport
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

fun createApp(services: PlatformServices): TvLinkApp = AppControl(services)

/**
 * Serial application turn over DeviceLink state.
 *
 * Discovery, the IDC connection lane, notices, navigation and the common close deadline
 * live here. Later slices add their domains behind the same turn; their actions stay
 * inert until their slice lands.
 */
internal class AppControl(
    private val services: PlatformServices,
) : TvLinkApp {
    private val controlLoop = ControlLoop()
    private val discovery = Discovery(services.discoveryInput)
    private val selection = DeviceSelection(services.ports, services.clock)
    private val scope = CoroutineScope(SupervisorJob() + services.dispatcher)
    private val noticeQueue = NoticeQueue()
    private val remote =
        RcController(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            requireTurn = { controlLoop.requireTurn() },
            laneContext = { selectionId -> selection.laneContext(selectionId) },
            writeIb = { selectionId, commands -> selection.writeIb(selectionId, commands) },
            writeIdcKey = { selectionId, keyCode -> selection.writeIdcKey(selectionId, keyCode) },
            vibrateKeyPress = services.keyVibrate,
            notify = { text -> addNotice(text) },
        )

    private val mutableState =
        MutableStateFlow(AppSnapshot(settings = SettingsView(appVersion = services.appVersion)))
    override val state: StateFlow<AppSnapshot> = mutableState

    private var isStarted = false
    private var isClosed = false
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
        scope.launch {
            services.networkEvents.collect {
                controlLoop.turn { discovery.invalidateNetwork() }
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
            mutableState.value = mutableState.value.copy(manualInputError = null)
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
            val settled = selection.disconnect()
            applySelection(settled)
            val current = mutableState.value
            mutableState.value =
                current.copy(
                    screen = Screen.DevicePicker,
                    idc = ChannelView(selectionId = settled.selectionId),
                    ib = ChannelView(selectionId = settled.selectionId),
                    remote = RemoteView(),
                    settings = SettingsView(appVersion = current.settings.appVersion),
                )
        }
    }

    override fun forgetHistory() {
        // History lands in its own slice; inert until then.
    }

    override fun openTab(tab: Tab) {
        controlLoop.turn {
            if (isClosed) return@turn
            if (mutableState.value.screen is Screen.Main) {
                mutableState.value = mutableState.value.copy(screen = Screen.Main(tab))
            }
        }
    }

    override fun openMore(page: MorePage) {
        controlLoop.turn {
            if (isClosed) return@turn
            if (mutableState.value.screen is Screen.Main) {
                mutableState.value = mutableState.value.copy(screen = Screen.Main(Tab.MORE, page))
            }
        }
    }

    override fun back() {
        controlLoop.turn {
            if (isClosed) return@turn
            val current = mutableState.value
            val main = current.screen as? Screen.Main ?: return@turn
            val next =
                when {
                    main.more != null -> Screen.Main(Tab.MORE)
                    main.tab != Tab.REMOTE -> Screen.Main(Tab.REMOTE)
                    else -> return@turn
                }
            mutableState.value = current.copy(screen = next)
        }
    }

    override fun setRemoteMode(mode: RemoteMode) = Unit

    override fun keyDown(key: RemoteKey) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.keyDown(key, mutableState.value.idc.selectionId)
            syncPowerConfirmation()
        }
    }

    override fun keyUp(key: RemoteKey) {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.keyUp(key)
            syncPowerConfirmation()
        }
    }

    override fun confirmPower() {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.confirmPower(mutableState.value.idc.selectionId)
            syncPowerConfirmation()
        }
    }

    override fun dismissPower() {
        controlLoop.turn {
            if (isClosed) return@turn
            remote.dismissPower()
            syncPowerConfirmation()
        }
    }

    private fun syncPowerConfirmation() {
        controlLoop.requireTurn()
        val current = mutableState.value
        val isPendingChanged = current.remote.pendingPowerConfirmation != remote.powerConfirmationPending
        if (isPendingChanged) {
            mutableState.value =
                current.copy(
                    remote = current.remote.copy(pendingPowerConfirmation = remote.powerConfirmationPending),
                )
        }
    }

    override fun touchpadMove(
        dx: Int,
        dy: Int,
    ) = Unit

    override fun touchpadClick() = Unit

    override fun joystick(
        axes: GamepadAxes,
        release: Boolean,
    ) = Unit

    override fun wheelMove(
        dx: Int,
        dy: Int,
    ) = Unit

    override fun wheelClick() = Unit

    override fun textCommand(text: String) = Unit

    override fun pickMedia(kind: MediaKind) = Unit

    override fun cancelMediaPreparation() = Unit

    override fun cast(action: CastAction) = Unit

    override fun seekTo(millis: Long) = Unit

    override fun setRate(rate: Int) = Unit

    override fun setVolume(volume: Int) = Unit

    override fun capture(burst: Boolean) = Unit

    override fun cancelCapture() = Unit

    override fun saveScreenshot() = Unit

    override fun apps(action: AppsAction) = Unit

    override fun openInstallDialog() = Unit

    override fun submitInstall(
        packageName: String,
        url: String,
    ) = Unit

    override fun dismissInstallDialog() = Unit

    override fun queryProperty(key: String) = Unit

    /**
     * Seal first (closing is visible at once), then stop discovery and the session under one
     * shared five-second deadline taken from the injected monotonic clock. The report
     * describes what actually stopped before the deadline, never what was merely requested.
     * Blocking component closes run on their own threads; settlement is polled on the clock
     * so a virtual clock in tests drives the same deadline as the real one in production.
     */
    override suspend fun close(): CloseReport {
        val (deferred, isFirstCaller, deadlineMillis) =
            controlLoop.turn {
                val existing = closeDeferred
                if (existing != null) {
                    Triple(existing, false, 0L)
                } else {
                    isClosed = true
                    remote.reset()
                    mutableState.value = mutableState.value.copy(closing = true)
                    val created = CompletableDeferred<CloseReport>()
                    closeDeferred = created
                    Triple(created, true, services.clock.nowMillis() + CLOSE_DEADLINE_MS)
                }
            }
        if (!isFirstCaller) return deferred.await()
        scope.launch {
            val discoveryDone = CompletableDeferred<CloseReport>()
            val selectionDone = CompletableDeferred<CloseReport>()
            Thread({
                discoveryDone.complete(runBlockingClose { discovery.close() })
            }, "app-close-discovery").apply { isDaemon = true }.start()
            Thread({
                selectionDone.complete(runBlockingClose { selection.close() })
            }, "app-close-selection").apply { isDaemon = true }.start()
            var report: CloseReport? = null
            while (report == null) {
                services.clock.sleep(CLOSE_POLL_MS)
                report = settledReport(discoveryDone, selectionDone, deadlineMillis)
            }
            deferred.complete(report)
            scope.cancel()
        }
        return deferred.await()
    }

    private suspend fun settledReport(
        discoveryDone: CompletableDeferred<CloseReport>,
        selectionDone: CompletableDeferred<CloseReport>,
        deadlineMillis: Long,
    ): CloseReport? {
        val isDiscoveryDone = discoveryDone.isCompleted
        val isSelectionDone = selectionDone.isCompleted
        if (isDiscoveryDone && isSelectionDone) {
            val failedReports = listOf(discoveryDone.await(), selectionDone.await()).filter { !it.closed }
            return if (failedReports.isEmpty()) {
                CloseReport(closed = true)
            } else {
                CloseReport(
                    closed = false,
                    failedOwner = failedReports.first().failedOwner,
                    unsettled = failedReports.sumOf { it.unsettled },
                )
            }
        }
        if (services.clock.nowMillis() >= deadlineMillis) {
            val unsettled = listOf(isDiscoveryDone, isSelectionDone).count { !it }
            return CloseReport(closed = false, failedOwner = "DeviceLink", unsettled = unsettled)
        }
        return null
    }

    private fun runBlockingClose(block: () -> CloseReport): CloseReport =
        try {
            block()
        } catch (_: Exception) {
            CloseReport(closed = false, failedOwner = "DeviceLink", unsettled = 1)
        }

    private fun selectTarget(target: DeviceSelection.Target) {
        controlLoop.requireTurn()
        val connecting =
            selection.select(target, controlLoop) { settled ->
                applySelection(settled)
            }
        applySelection(connecting)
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
        val current = mutableState.value
        val target = settled.target
        val deviceName =
            settled.deviceName
                .ifBlank { target?.name.orEmpty() }
                .ifBlank { target?.ip.orEmpty() }
        val isSelectionChanged = settled.selectionId != current.idc.selectionId
        if (isSelectionChanged) remote.reset()
        val isIbConnected = settled.ibPhase == LanePhase.CONNECTED
        val hasConnectedLane = settled.phase == LanePhase.CONNECTED || isIbConnected
        val remoteView =
            if (isSelectionChanged) {
                RemoteView(ibReady = isIbConnected)
            } else {
                current.remote.copy(
                    ibReady = isIbConnected,
                    pendingPowerConfirmation = remote.powerConfirmationPending,
                )
            }
        mutableState.value =
            current.copy(
                screen = if (hasConnectedLane) Screen.Main(Tab.REMOTE) else current.screen,
                idc = settled.toChannelView(),
                ib = settled.toIbChannelView(),
                remote = remoteView,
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
                    ),
            )
    }

    private fun DeviceSelection.State.toChannelView(): ChannelView {
        val failure =
            when (failure) {
                LaneFailure.FIRST_CONNECT_FAILED -> ChannelFailure.FIRST_CONNECT_FAILED
                null -> null
            }
        return ChannelView(
            phase = phase.toSnapshotPhase(),
            failure = failure,
            selectionId = selectionId,
        )
    }

    private fun DeviceSelection.State.toIbChannelView(): ChannelView {
        val failure =
            when (ibFailure) {
                LaneFailure.FIRST_CONNECT_FAILED -> ChannelFailure.FIRST_CONNECT_FAILED
                null -> null
            }
        return ChannelView(
            phase = ibPhase.toSnapshotPhase(),
            failure = failure,
            selectionId = selectionId,
        )
    }

    private fun LanePhase.toSnapshotPhase(): ChannelPhase =
        when (this) {
            LanePhase.IDLE -> ChannelPhase.IDLE
            LanePhase.CONNECTING -> ChannelPhase.CONNECTING
            LanePhase.CONNECTED -> ChannelPhase.CONNECTED
            LanePhase.UNAVAILABLE -> ChannelPhase.UNAVAILABLE
        }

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

    private fun addNotice(
        text: String,
        severity: Severity = Severity.NORMAL,
    ) {
        controlLoop.requireTurn()
        noticeQueue.push(text, severity)
        mutableState.value = mutableState.value.copy(notices = noticeQueue.snapshot())
    }

    private companion object {
        const val CLOSE_DEADLINE_MS = 5_000L
        const val CLOSE_POLL_MS = 10L
    }
}
