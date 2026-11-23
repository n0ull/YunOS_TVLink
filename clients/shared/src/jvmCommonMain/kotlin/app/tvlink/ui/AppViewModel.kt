package app.tvlink.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.tvlink.application.AppStore
import app.tvlink.application.AppView
import app.tvlink.application.DispatchResult
import app.tvlink.application.MainTab
import app.tvlink.application.MoreSub
import app.tvlink.application.NavigationAction
import app.tvlink.application.ProvisioningPage
import app.tvlink.apps.AppsAction
import app.tvlink.cast.CastFeature
import app.tvlink.connection.ConnectionPorts
import app.tvlink.device.AsrTextService
import app.tvlink.device.DeviceTarget
import app.tvlink.device.DongleSettingService
import app.tvlink.device.ImeController
import app.tvlink.device.RcController
import app.tvlink.device.SysPropService
import app.tvlink.discovery.Discovery
import app.tvlink.discovery.DiscoveryState
import app.tvlink.discovery.localLanAddress
import app.tvlink.history.HistoryLoadFailure
import app.tvlink.history.HistoryStatus
import app.tvlink.history.HistoryStorage
import app.tvlink.history.HistoryView
import app.tvlink.platform.platformDiscovery
import app.tvlink.platform.platformHistoryStorage
import app.tvlink.screenshot.ImageRef
import app.tvlink.screenshot.ScreenshotAction
import app.tvlink.ui.widgets.platformScreenshotImages
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.plus

data class AppNotice(
    val id: Long,
    val message: String,
)

/**
 * App 级装配者：协调应用作用域、服务生命周期与全局提示；领域快照与提示均经 StateFlow 向页面暴露。
 */
class AppViewModel(
    history: HistoryStorage = platformHistoryStorage(),
    ports: ConnectionPorts = ConnectionPorts(),
    discovery: Discovery? = null,
    hasMotionSensor: Boolean =
        app.tvlink.ui.widgets
            .hasMotionSensor(),
    feedbackDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {
    fun navTab(tab: MainTab) = reportDispatch(appStore.navigate(NavigationAction.SelectTab(tab)))

    fun navMore(sub: MoreSub) = reportDispatch(appStore.navigate(NavigationAction.OpenMore(sub)))

    fun openProvisioningPage(visitId: Long) = appStore.openProvisioningPage(visitId)

    fun findProvisionedDevice(page: ProvisioningPage) =
        reportDispatch(appStore.navigate(NavigationAction.FindProvisionedDevice(page)))

    fun navBack() = reportDispatch(appStore.navigate(NavigationAction.Back))

    // ---- services ----
    private val appStore = AppStore(platformScreenshotImages(), history, ports = ports)
    private val deviceDiscovery = discovery ?: platformDiscovery(::onWifiRouteInvalidated)
    private val connectionChanges = appStore.connectionChanges
    val rc =
        RcController(
            appStore.idcAccess,
            appStore.ibAccess,
            connectionChanges,
            permitsTarget = appStore::permitsTarget,
            hasMotionSensor = hasMotionSensor,
        )
    private val asr = AsrTextService(appStore.idcAccess, connectionChanges)
    val props = SysPropService(appStore.idcAccess, connectionChanges)
    val dongleSettings = DongleSettingService(appStore.idcAccess, connectionChanges)
    val ime = ImeController(appStore.idcAccess, connectionChanges)

    val cast =
        CastFeature(
            viewModelScope,
            appStore::permitsTarget,
            { appStore.view.value.castVisit == it },
            mediaHost = { localLanAddress()?.hostAddress },
            showNotice = ::showNotice,
        )
    val appView: StateFlow<AppView> get() = appStore.view
    private val feedbackScope = viewModelScope + feedbackDispatcher
    val remote = RemoteFeature(feedbackScope, connectionChanges, rc, asr, appStore::permitsTarget, ::showNotice)

    val closing = appStore.closing
    val discoveryState: StateFlow<DiscoveryState> get() = deviceDiscovery.state

    fun onPause() = rc.setForeground(false)

    fun onResume() {
        if (closing.value != null) return
        rc.setForeground(true)
        cast.ensureAlive(appStore.view.value.selection)
    }

    // ---- toast-ish ----
    private val noticeLock = Any()
    private var nextNoticeId = 0L
    private val noticeState = MutableStateFlow<AppNotice?>(null)
    val notice: StateFlow<AppNotice?> = noticeState

    fun showNotice(message: String) {
        if (message.isEmpty()) return
        synchronized(noticeLock) {
            noticeState.value = AppNotice(++nextNoticeId, message)
        }
    }

    fun dismissNotice(id: Long) {
        synchronized(noticeLock) {
            if (noticeState.value?.id == id) noticeState.value = null
        }
    }

    private fun clearNoticeIfMessage(message: String) {
        synchronized(noticeLock) {
            if (noticeState.value?.message == message) noticeState.value = null
        }
    }

    init {
        feedbackScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var previous = appStore.view.value
            appStore.view.collect { updated ->
                val selectionChanged = updated.selection != previous.selection
                val routeDisconnected = updated.routeDisconnectSequence != previous.routeDisconnectSequence
                historyFeedback(previous.history, updated.history)
                if (routeDisconnected) showNotice("Wi-Fi 已变化，已断开当前设备，请重新搜索")
                val previousRetry = previous.selection.retryFeedback
                previous = updated
                cast.picker.cancel(onlyStale = true)
                if (!selectionChanged) return@collect
                val snapshot = updated.selection
                cast.onSelectionChanged(snapshot)
                val feedback = snapshot.retryFeedback
                when (feedback?.takeIf { it != previousRetry }?.outcome) {
                    app.tvlink.device.RetryOutcome.BUSY -> showNotice("通道正在连接或关闭，请稍后重试")
                    app.tvlink.device.RetryOutcome.ALREADY_READY -> showNotice("通道已经连接")
                    else -> Unit
                }
            }
        }
        feedbackScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val deliveries = dongleSettings.view.map { it.module to it.isSubmitted }.distinctUntilChanged()
            deliveries.collect { (module, isSubmitted) ->
                if (isSubmitted != null && module?.session == connectionChanges.value.context.session) {
                    showNotice(if (isSubmitted) "设置指令已写出，设备执行未确认" else "设置指令发送结果未确认")
                }
            }
        }
        reportDispatch(appStore.start(serviceStops()) { deviceDiscovery.start() })
    }

    private fun historyFeedback(
        previous: HistoryView,
        current: HistoryView,
    ) {
        val failure = current.loadFailure
        if (failure != null && failure != previous.loadFailure) {
            showNotice(
                when (failure) {
                    HistoryLoadFailure.UNSUPPORTED -> "设备历史版本暂不支持，请重新选择设备"
                    HistoryLoadFailure.CORRUPT -> "设备历史已损坏，请重新选择设备"
                    HistoryLoadFailure.FAILED -> "无法读取设备历史，可以手动选择设备"
                    HistoryLoadFailure.TIMEOUT -> "读取设备历史超时，可以手动选择设备"
                },
            )
        }
        if (current.status == previous.status) return
        val saveNotice = "设备历史尚未保存，下次启动可能需要重新选择"
        when (current.status) {
            HistoryStatus.FAILED, HistoryStatus.UNCONFIRMED -> showNotice(saveNotice)
            HistoryStatus.SAVED -> clearNoticeIfMessage(saveNotice)
            else -> Unit
        }
    }

    fun appsAction(action: AppsAction) = reportDispatch(appStore.dispatch(action))

    fun queryProperty(key: String) {
        if (!props.getProp(key.trim(), appStore.view.value.selection.selectionId)) {
            showNotice("无法接纳属性查询，请检查连接、键名或等待上次查询")
        }
    }

    // ---- actions ----

    internal fun onWifiRouteInvalidated() {
        appStore.wifiRouteInvalidated()
    }

    fun startDiscovery() {
        if (closing.value == null) deviceDiscovery.start()
    }

    fun connectTo(d: Discovery.FoundDevice) {
        val candidate = deviceDiscovery.resolve(d)
        if (candidate == null) {
            showNotice("搜索结果已失效，请重新选择设备")
            return
        }
        val result =
            appStore.choose(
                DeviceTarget(
                    ip = candidate.ip,
                    name = candidate.name,
                    model = candidate.model,
                    uuid = candidate.uuid,
                    mac = candidate.mac,
                    projectionPort = candidate.projectionPort,
                    ibVer = candidate.ibVer,
                    ibSid = candidate.ibSid,
                ),
            )
        reportDispatch(result)
    }

    fun connectToIp(ip: String) = appStore.choose(DeviceTarget(ip = ip)).also(::reportDispatch)

    fun retryConnection(channel: app.tvlink.device.ConnectionChannel) =
        reportDispatch(appStore.retry(appStore.view.value.selection.selectionId, channel))

    fun capture(burst: Boolean = false) {
        val id = appStore.view.value.selection.selectionId
        val action = if (burst) ScreenshotAction.Burst(id) else ScreenshotAction.Capture(id)
        reportDispatch(appStore.dispatch(action))
    }

    fun saveScreenshot(image: ImageRef) = reportDispatch(appStore.dispatch(ScreenshotAction.Save(image)))

    fun cancelScreenshot(operationId: Long) = reportDispatch(appStore.dispatch(ScreenshotAction.Cancel(operationId)))

    private fun reportDispatch(result: DispatchResult) {
        when (result) {
            DispatchResult.ACCEPTED -> Unit
            DispatchResult.BUSY -> showNotice("操作繁忙，请稍后重试")
            DispatchResult.CLOSED -> showNotice("连接流程已停止，请重新打开应用")
            DispatchResult.INVALID_INPUT -> showNotice("输入内容无效")
            DispatchResult.NOT_STARTED -> showNotice("应用尚未就绪，请稍后重试")
        }
    }

    fun acquireScreenshot(image: ImageRef) = appStore.acquireImage(image)

    fun disconnect() {
        reportDispatch(appStore.disconnect())
    }

    private fun serviceStops(): Map<String, suspend () -> Unit> =
        mapOf(
            "Remote" to
                suspend {
                    rc.destroy()
                    rc.awaitStopped()
                },
            "Ime" to
                suspend {
                    ime.destroy()
                    ime.awaitStopped()
                },
            "Properties" to
                suspend {
                    props.destroy()
                    props.awaitStopped()
                },
            "DongleSettings" to
                suspend {
                    dongleSettings.destroy()
                    dongleSettings.awaitStopped()
                },
            "Voice" to
                suspend {
                    asr.destroy()
                    asr.awaitStopped()
                },
            "Cast" to
                suspend {
                    cast.destroy()
                    cast.awaitStopped()
                },
            "Discovery" to
                suspend {
                    deviceDiscovery.destroy()
                    deviceDiscovery.awaitStopped()
                },
        )

    fun requestClose() = appStore.requestClose()

    override fun onCleared() {
        requestClose()
        super.onCleared()
    }
}
