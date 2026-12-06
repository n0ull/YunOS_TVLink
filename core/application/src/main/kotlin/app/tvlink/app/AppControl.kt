package app.tvlink.app

import app.tvlink.link.Channel
import app.tvlink.link.CloseReport
import app.tvlink.link.DeviceSelection
import app.tvlink.link.DiscoveredDevice
import app.tvlink.link.DiscoveredSource
import app.tvlink.link.Discovery
import app.tvlink.link.LanePhase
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
 * This slice wires discovery and the minimal IDC selection only. Later slices add their
 * domains behind the same turn; their actions stay inert until their slice lands.
 */
internal class AppControl(
    private val services: PlatformServices,
) : TvLinkApp {
    private val controlLoop = ControlLoop()
    private val discovery = Discovery(services.discoveryInput)
    private val selection = DeviceSelection(services.ports)
    private val scope = CoroutineScope(SupervisorJob() + services.dispatcher)

    private val mutableState = MutableStateFlow(AppSnapshot())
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

    override fun retry(channel: Channel) {
        // Channel retry lands with the connection slice; inert until then.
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
                    idc = ChannelView(),
                    settings = SettingsView(appVersion = current.settings.appVersion),
                )
        }
    }

    override fun forgetHistory() {
        // History lands in its own slice; inert until then.
    }

    override fun openTab(tab: Tab) {
        // Navigation beyond the device picker lands with later slices.
    }

    override fun openMore(page: MorePage) {
        // Navigation beyond the device picker lands with later slices.
    }

    override fun back() {
        // Back handling lands with the lifecycle slice.
    }

    override fun setRemoteMode(mode: RemoteMode) = Unit

    override fun keyDown(key: RemoteKey) = Unit

    override fun keyUp(key: RemoteKey) = Unit

    override fun confirmPower() = Unit

    override fun dismissPower() = Unit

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
     * Seal first, then stop discovery and the session, then wait for settlement.
     * The report describes what actually stopped, never what was merely requested.
     */
    override suspend fun close(): CloseReport {
        val (deferred, isFirstCaller) =
            controlLoop.turn {
                val existing = closeDeferred
                if (existing != null) {
                    existing to false
                } else {
                    isClosed = true
                    mutableState.value = mutableState.value.copy(closing = true)
                    val created = CompletableDeferred<CloseReport>()
                    closeDeferred = created
                    created to true
                }
            }
        if (!isFirstCaller) return deferred.await()
        val discoveryReport = discovery.close()
        val selectionReport = selection.close()
        scope.cancel()
        val failedReports = listOf(discoveryReport, selectionReport).filter { !it.closed }
        val report =
            if (failedReports.isEmpty()) {
                CloseReport(closed = true)
            } else {
                CloseReport(
                    closed = false,
                    failedOwner = failedReports.first().failedOwner,
                    unsettled = failedReports.sumOf { it.unsettled },
                )
            }
        deferred.complete(report)
        return report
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
        mutableState.value =
            current.copy(
                screen = if (settled.phase == LanePhase.CONNECTED) Screen.Main(Tab.REMOTE) else current.screen,
                idc = settled.toChannelView(),
                settings =
                    current.settings.copy(
                        deviceName = deviceName,
                        deviceModel = settled.deviceModel.ifBlank { target?.model.orEmpty() },
                        mac = target?.mac?.ifBlank { null },
                    ),
            )
    }

    private fun DeviceSelection.State.toChannelView(): ChannelView {
        val failure =
            if (phase == LanePhase.UNAVAILABLE) ChannelFailure.FIRST_CONNECT_FAILED else null
        return ChannelView(phase = phase.toSnapshotPhase(), failure = failure)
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

    private fun addNotice(text: String) {
        controlLoop.requireTurn()
        val notices = mutableState.value.notices
        if (notices.lastOrNull()?.text == text) return
        mutableState.value = mutableState.value.copy(notices = notices + Notice(text))
    }
}
