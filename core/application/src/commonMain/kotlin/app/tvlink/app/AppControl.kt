package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.DeviceSelection
import app.tvlink.link.DiscoveredDevice
import app.tvlink.link.DiscoveredSource
import app.tvlink.link.Discovery
import app.tvlink.link.LaneFailure
import app.tvlink.link.LanePhase
import app.tvlink.link.RetryOutcome
import app.tvlink.protocol.IpLiterals
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

internal interface AppTurn : ControlAccess {
    fun requireTurn()

    fun setOnTurnEnd(hook: (() -> Unit)?)
}

/**
 * Serial application turn over DeviceLink and the feature owners.
 *
 * Every mutation happens inside [controlLoop]; [flushSnapshot] runs once at turn end so
 * observers always receive one consistent [AppSnapshot] per turn.
 */
internal class AppControl(
    private val services: PlatformServices,
    private val scope: CoroutineScope,
    private val controlLoop: AppTurn,
    private val discovery: Discovery,
    private val selection: DeviceSelection,
    mediaServer: CastMediaServer,
    newController: (String, Int) -> CastController,
    parseUrl: (String) -> UrlAuthority?,
) : TvLinkApp {
    private val noticeQueue = NoticeQueue()

    private val asrText =
        AsrTextService(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeModule = selection::writeIdcModule,
            notify = ::addNotice,
        )
    private val sysProp =
        SysPropService(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeFrame = selection::writeIdcFrame,
            notify = ::addNotice,
        )
    private val screenshot =
        ScreenshotService(
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeFrame = selection::writeIdcFrame,
            screenshotImages = services.screenshotImages,
            notify = ::addNotice,
        )
    private val castFeature =
        CastFeature(
            mediaServer = mediaServer,
            newController = newController,
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            picker = services.mediaPicker,
            cache = services.castCache,
            ports = services.ports,
            writeTimeoutMillis = { services.castWriteTimeoutMillis },
            notify = ::addNotice,
        )
    private val apps =
        AppsService(
            parseUrl = parseUrl,
            scope = scope,
            clock = services.clock,
            control = controlLoop,
            observeInboundFiltered = selection::observeIdcInboundFiltered,
            writeFrame = selection::writeIdcFrame,
            writeModule = selection::writeIdcModule,
            notify = ::addNotice,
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
            laneContext = selection::laneContext,
            writeIbBatch = selection::writeIb,
            writeIdcKey = selection::writeIdcKey,
            vibrateKeyPress = services.keyVibrate,
            notify = ::addNotice,
        )

    private var draft = AppSnapshot(settings = SettingsView(appVersion = services.appVersion))
    private val mutableState = MutableStateFlow(draft)
    override val state: StateFlow<AppSnapshot> = mutableState

    private var isStarted = false
    private var isClosed = false
    private var canRestoreOnStartup = true
    private var closeDeferred: CompletableDeferred<CloseReport>? = null
    private val mdnsNoticedScanIds = mutableSetOf<Long>()

    init {
        controlLoop.setOnTurnEnd(::flushSnapshot)
    }

    override suspend fun start() {
        val shouldStart =
            controlLoop.turn {
                if (isStarted || isClosed) {
                    false
                } else {
                    isStarted = true
                    true
                }
            }
        if (!shouldStart) return
        scope.launch {
            discovery.state.collect {
                inTurn { applyDiscovery(discovery.state.value) }
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            services.wifiObservations.collect { observation ->
                inTurn { applyWifiObservation(observation) }
            }
        }
        inTurn {
            castFeature.onStart()
            history.loadOnce()
        }
    }

    // ------------------------------------------------------------------ discovery & selection

    override fun searchDevices() =
        inTurn {
            if (!isStarted || draft.searching) return@inTurn
            discovery.start()
            draft = draft.copy(searching = true, devices = emptyList())
        }

    override fun stopSearch() =
        inTurn {
            discovery.stop()
            draft = draft.copy(searching = false)
        }

    override fun connect(candidate: DeviceCard) =
        inTurn {
            val resolved = discovery.resolve(candidate.scanId, candidate.ip)
            if (resolved == null) {
                addNotice("搜索结果已失效，请重新选择设备")
                return@inTurn
            }
            discovery.stop()
            draft = draft.copy(searching = false)
            selectTarget(resolved.toTarget())
        }

    override fun connect(ip: String) =
        inTurn {
            if (!IpLiterals.isIpLiteral(ip)) {
                draft = draft.copy(manualInputError = "地址格式不正确，请输入 IP 地址")
                return@inTurn
            }
            discovery.stop()
            draft = draft.copy(manualInputError = null, searching = false)
            selectTarget(DeviceSelection.Target(ip = ip, name = ip))
        }

    override fun retry(
        channel: Channel,
        selectionId: Long,
    ) = inTurn {
        val (outcome, connecting) =
            when (channel) {
                Channel.IDC -> selection.retry(selectionId, controlLoop, ::applySelection)
                Channel.IB -> selection.retryIb(selectionId, controlLoop, ::applySelection)
            }
        when (outcome) {
            RetryOutcome.STALE -> addNotice("设备已切换，请重试")
            RetryOutcome.BUSY -> addNotice("连接正在进行，请稍候")
            RetryOutcome.ALREADY_CONNECTED -> Unit
            RetryOutcome.STARTED -> connecting?.let(::applySelection)
        }
    }

    override fun acknowledgeNotice(id: Long) =
        inTurn {
            noticeQueue.remove(id)
        }

    override fun disconnect() =
        inTurn {
            canRestoreOnStartup = false
            applyDisconnected(selection.disconnect())
        }

    override fun forgetHistory() =
        inTurn {
            canRestoreOnStartup = false
            history.forget(selection.currentSelectionId())
        }

    // ------------------------------------------------------------------ navigation

    override fun openTab(tab: Tab) =
        inTurn {
            if (draft.screen is Screen.Main) setScreen(Screen.Main(tab))
        }

    override fun openMore(page: MorePage) =
        inTurn {
            if (draft.screen is Screen.Main) setScreen(Screen.Main(Tab.MORE, page))
        }

    override fun back() =
        inTurn {
            val main = draft.screen as? Screen.Main ?: return@inTurn
            val next =
                when {
                    main.more != null -> Screen.Main(Tab.MORE)
                    main.tab != Tab.REMOTE -> Screen.Main(Tab.REMOTE)
                    else -> return@inTurn
                }
            setScreen(next)
        }

    private fun setScreen(nextScreen: Screen) {
        draft = draft.copy(screen = nextScreen)
        apps.setPageActive((nextScreen as? Screen.Main)?.more == MorePage.APPS)
    }

    // ------------------------------------------------------------------ remote, cast, screenshot, apps, property

    override fun pauseRemoteInputs() = inTurn { remote.pauseInputs() }

    override fun setRemoteMode(mode: RemoteMode) = inTurn { remote.setMode(mode, draft.idc.selectionId) }

    override fun keyDown(key: RemoteKey) = inTurn { remote.keyDown(key, draft.idc.selectionId) }

    override fun keyUp(key: RemoteKey) = inTurn { remote.keyUp(key) }

    override fun confirmPower() = inTurn { remote.confirmPower(draft.idc.selectionId) }

    override fun dismissPower() = inTurn { remote.dismissPower() }

    override fun touchpadMove(
        dx: Int,
        dy: Int,
        modeEpoch: Long,
    ) = inTurn { remote.touchpadMove(dx, dy, draft.idc.selectionId, modeEpoch) }

    override fun touchpadClick(modeEpoch: Long) = inTurn { remote.touchpadClick(draft.idc.selectionId, modeEpoch) }

    override fun joystick(
        axes: GamepadAxes,
        release: Boolean,
        modeEpoch: Long,
    ) = inTurn { remote.joystick(axes, release, draft.idc.selectionId, modeEpoch) }

    override fun wheelMove(
        dx: Int,
        dy: Int,
        modeEpoch: Long,
    ) = inTurn { remote.wheelMove(dx, dy, draft.idc.selectionId, modeEpoch) }

    override fun wheelClick(modeEpoch: Long) = inTurn { remote.wheelClick(draft.idc.selectionId, modeEpoch) }

    override fun textCommand(text: String) = inTurn { asrText.send(text, draft.idc.selectionId) }

    override fun pickMedia(kind: MediaKind) = inTurn { castFeature.pickMedia(kind, draft.idc.selectionId) }

    override fun cancelMediaPreparation() = inTurn { castFeature.cancelPreparation() }

    override fun cast(action: CastAction) = inTurn { castFeature.cast(action, draft.idc.selectionId) }

    override fun seekTo(millis: Long) = inTurn { castFeature.seekTo(millis, draft.idc.selectionId) }

    override fun setRate(rate: Int) = inTurn { castFeature.setRate(rate, draft.idc.selectionId) }

    override fun setVolume(volume: Int) = inTurn { castFeature.setVolume(volume, draft.idc.selectionId) }

    override fun capture(burst: Boolean) = inTurn { screenshot.capture(burst, draft.idc.selectionId) }

    override fun cancelCapture() = inTurn { screenshot.cancelCapture() }

    override fun saveScreenshot(imageId: Long) = inTurn { screenshot.save(imageId) }

    override fun screenshotBytes(imageId: Long): ByteArray? =
        controlLoop.turn { if (isClosed) null else screenshot.screenshotBytes(imageId) }

    override fun displayScreenshot(imageId: Long) = inTurn { screenshot.displayScreenshot(imageId) }

    override fun apps(action: AppsAction) = inTurn { apps.action(action) }

    override fun openInstallDialog() = inTurn { apps.openInstallDialog() }

    override fun submitInstall(
        packageName: String,
        url: String,
        selectionId: Long,
    ) = inTurn { apps.submitInstall(packageName, url, selectionId) }

    override fun dismissInstallDialog() = inTurn { apps.dismissInstallDialog() }

    override fun queryProperty(key: String) = inTurn { sysProp.query(key, draft.idc.selectionId) }

    // ------------------------------------------------------------------ close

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
        draft = draft.copy(closing = true)
        discovery.close()
        selection.close()
        remote.reset()
        asrText.reset()
        sysProp.reset()
        screenshot.close()
        castFeature.close()
        apps.close()
        val historyDone = history.beginClose(deadlineMillis)
        val result = CompletableDeferred<CloseReport>()
        scope.launch {
            val saved = historyDone.await()
            result.complete(CloseReport(closed = saved, historySaved = saved))
            scope.cancel()
        }
        return result
    }

    // ------------------------------------------------------------------ turn state updates

    private fun selectTarget(target: DeviceSelection.Target) {
        canRestoreOnStartup = false
        applySelection(selection.select(target, controlLoop, ::applySelection))
    }

    private fun applyHistoryLoad(result: HistoryRead) {
        if (result is HistoryRead.Found) {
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
        applySelection(settled, screenOverride = Screen.DevicePicker)
        draft =
            draft.copy(
                screen = Screen.DevicePicker,
                idc = ChannelView(selectionId = settled.selectionId),
                ib = ChannelView(selectionId = settled.selectionId),
                settings = SettingsView(appVersion = services.appVersion),
            )
    }

    private fun applyWifiObservation(observation: WifiObservation) {
        if (!discovery.onWifiObservation(observation.toLinkObservation())) return
        canRestoreOnStartup = false
        if (!selection.hasSelection()) {
            draft = draft.copy(searching = false, devices = emptyList())
            return
        }
        applyDisconnected(selection.disconnect())
        addNotice("Wi-Fi 已变化，已断开当前设备，请重新搜索")
        discovery.start()
        draft = draft.copy(searching = true, devices = emptyList())
    }

    private fun applyDiscovery(discoveryState: Discovery.State) {
        draft = draft.copy(searching = discoveryState.scanning, devices = discoveryState.devices.map(::toCard))
        if (discoveryState.mdnsFailed && mdnsNoticedScanIds.add(discoveryState.scanId)) {
            addNotice("mDNS 不可用，已使用子网扫描")
        }
    }

    private fun applySelection(
        settled: DeviceSelection.State,
        screenOverride: Screen? = null,
    ) {
        if (isClosed) return
        val target = settled.target
        val deviceName =
            settled.deviceName
                .ifBlank { target?.name.orEmpty() }
                .ifBlank { target?.ip.orEmpty() }
        val selectionChanged = settled.selectionId != draft.idc.selectionId
        val hasConnectedLane = settled.phase == LanePhase.CONNECTED || settled.ibPhase == LanePhase.CONNECTED
        val nextScreen =
            screenOverride
                ?: if (hasConnectedLane &&
                    draft.screen == Screen.DevicePicker
                ) {
                    Screen.Main(Tab.REMOTE)
                } else {
                    draft.screen
                }
        val idcConnected = settled.phase == LanePhase.CONNECTED

        remote.onSelectionState(settled.selectionId)
        asrText.onSelectionState(settled.selectionId, settled.idcSessionId, idcConnected)
        sysProp.onSelectionState(settled.selectionId, settled.idcSessionId, idcConnected)
        screenshot.onSelectionState(settled.selectionId, settled.idcSessionId, idcConnected, settled.rcsVersion)
        castFeature.onSelectionState(settled.selectionId, selection.effectiveRoute())
        apps.onSelectionState(
            selectionId = settled.selectionId,
            idcSessionId = settled.idcSessionId,
            connected = idcConnected,
            pageActive = (nextScreen as? Screen.Main)?.more == MorePage.APPS,
        )

        if (settled.failure == LaneFailure.RETRIES_EXHAUSTED &&
            (selectionChanged || draft.idc.failure != ChannelFailure.RETRIES_EXHAUSTED)
        ) {
            noticeQueue.push("电视控制通道重试失败，请手动重试", Severity.ERROR)
        }
        if (settled.ibFailure == LaneFailure.RETRIES_EXHAUSTED &&
            (selectionChanged || draft.ib.failure != ChannelFailure.RETRIES_EXHAUSTED)
        ) {
            noticeQueue.push("遥控通道重试失败，请手动重试", Severity.ERROR)
        }
        if (hasConnectedLane && target != null) {
            history.remember(settled.selectionId, target.toHistoryTarget())
        }

        draft =
            draft.copy(
                screen = nextScreen,
                idc = settled.phase.toChannelView(settled.retryAtMillis, settled.failure, settled.selectionId),
                ib = settled.ibPhase.toChannelView(settled.ibRetryAtMillis, settled.ibFailure, settled.selectionId),
                settings =
                    draft.settings.copy(
                        ip = target?.ip.orEmpty(),
                        deviceName = deviceName,
                        deviceModel = settled.deviceModel.ifBlank { target?.model.orEmpty() }.ifBlank { null },
                        mac = target?.mac?.ifBlank { null },
                        ibVersion = settled.ibVersionText,
                    ),
            )
    }

    private fun flushSnapshot() {
        val castView = castFeature.view
        val next =
            draft.copy(
                remote = remote.view,
                cast = castView,
                screenshot = screenshot.view,
                apps = apps.view,
                propertyView = PropertyView(result = sysProp.result, errorText = sysProp.errorText),
                history = history.record,
                notices = noticeQueue.snapshot(),
                settings =
                    draft.settings.copy(
                        mediaServerUrl = castView.mediaServerUrl,
                        serverInfo = castView.serverInfo,
                    ),
            )
        draft = next
        if (mutableState.value != next) {
            mutableState.value = next
        }
    }

    private fun addNotice(
        text: String,
        severity: Severity = Severity.NORMAL,
    ) {
        controlLoop.requireTurn()
        noticeQueue.push(text, severity)
    }

    private inline fun inTurn(crossinline block: () -> Unit) {
        controlLoop.turn {
            if (!isClosed) block()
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

    private fun toCard(device: DiscoveredDevice): DeviceCard =
        DeviceCard(
            ip = device.ip,
            name = device.name,
            source =
                when (device.source) {
                    DiscoveredSource.MDNS -> DeviceSource.MDNS
                    DiscoveredSource.SCAN -> DeviceSource.SCAN
                    DiscoveredSource.IB_SCAN -> DeviceSource.IB_SCAN
                },
            title = device.name.ifBlank { "未命名设备" },
            badge = if (device.source == DiscoveredSource.IB_SCAN) "遥控扫描" else null,
            scanId = device.scanId,
            model = device.model,
            mac = device.mac,
            ibVersion = device.ibVersion,
            detail = if (device.source == DiscoveredSource.IB_SCAN) "连接后以实际可用通道为准" else null,
        )

    private fun DiscoveredDevice.toTarget() = DeviceSelection.Target(ip, name, model, uuid, mac, projectionPort)

    private fun DeviceTarget.toSelectionTarget() = DeviceSelection.Target(ip, name, model, uuid, mac, projectionPort)

    private fun DeviceSelection.Target.toHistoryTarget() = DeviceTarget(ip, name, model, uuid, mac, projectionPort)

    private companion object {
        const val CLOSE_DEADLINE_MS = 5_000L
    }
}
