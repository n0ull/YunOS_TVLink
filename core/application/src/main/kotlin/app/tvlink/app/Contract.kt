package app.tvlink.app

import app.tvlink.link.Channel
import app.tvlink.link.CloseReport
import app.tvlink.link.ConnectionPorts
import app.tvlink.link.DiscoveryInput
import app.tvlink.link.MonotonicClock
import app.tvlink.link.WifiObservation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

// Product contract of the new TVLink app: what a user (or the TV on the network) can observe.
// Platform boundaries enter only through PlatformServices, in common Kotlin types.

/** Environment the app needs, supplied by the Android host or by a test double. */
interface PlatformServices {
    val clock: MonotonicClock

    /**
     * Scripted discovery input for test doubles. Null (the default) means DeviceLink
     * assembles production socket discovery from its current Wi-Fi identity; the Host
     * never constructs it.
     */
    val discoveryInput: DiscoveryInput?
        get() = null

    /**
     * Raw Wi-Fi observations from the platform. DeviceLink merges them into its one
     * valid Wi-Fi identity and publishes each route invalidation once to the app turn.
     */
    val wifiObservations: Flow<WifiObservation>
    val dispatcher: CoroutineDispatcher
    val historyStorage: HistoryStorage
    val ports: ConnectionPorts
        get() = ConnectionPorts()

    /** Build version shown on the settings page; supplied by the host, never hardcoded in app code. */
    val appVersion: String
        get() = ""

    /**
     * One short vibration per remote key press. The host implementation vibrates directly,
     * bypassing the system haptic-feedback toggle; tests may leave the silent default.
     */
    val keyVibrate: () -> Unit
        get() = { }
}

/** Access to the single history file. The app serializes the calls and runs them off the UI thread. */
interface HistoryStorage {
    suspend fun load(): HistoryRead

    /** Atomically replaces the record (a null target writes an empty record). True requires readback. */
    suspend fun replace(target: DeviceTarget?): Boolean
}

sealed interface HistoryRead {
    data class Found(
        val target: DeviceTarget,
    ) : HistoryRead

    data object Empty : HistoryRead

    data object Unsupported : HistoryRead

    data object Corrupt : HistoryRead

    data object Failed : HistoryRead
}

/** The host can show this after close while its process is still running. */
val CloseReport.historyFailureMessage: String?
    get() = HISTORY_SAVE_FAILED.takeIf { failedOwner == HISTORY_PERSISTENCE }

enum class Tab { REMOTE, CAST, MORE }

enum class MorePage { SCREENSHOT, APPS, SETTINGS }

enum class RemoteMode { KEYPAD, TOUCHPAD, JOYSTICK, WHEEL }

enum class RemoteKey {
    POWER,
    MAGIC,
    UP,
    DOWN,
    LEFT,
    RIGHT,
    OK,
    BACK,
    HOME,
    MENU,
    VOLUME_DOWN,
    VOLUME_UP,
    A,
    B,
    X,
    Y,
    LB,
    RB,
    LT,
    RT,
    SELECT,
    START,
}

enum class MediaKind { IMAGE, VIDEO, AUDIO }

enum class CastAction { PLAY, PAUSE, STOP }

enum class ChannelPhase { IDLE, CONNECTING, CONNECTED, RETRYING, UNAVAILABLE }

enum class DeviceSource { MDNS, SCAN, IB_SCAN, MANUAL }

enum class Severity { NORMAL, ERROR }

enum class CaptureAvailability { NO_CONNECTION, UNSUPPORTED, UNKNOWN, AVAILABLE }

enum class AppsReadiness { NO_CONNECTION, WAITING_FOR_MODULE, WAITING_FOR_SYSTEM_INFO, READY }

enum class AppsStage {
    SENDING,
    SENT,
    ACKNOWLEDGED,
    DOWNLOAD_STARTED,
    CONFIRMED,
    REJECTED,
    NOT_WRITTEN,
    UNCONFIRMED,
    CANCELLED,
}

enum class AppsOperationKind { OPEN, INSTALL, UNINSTALL }

enum class ChannelFailure { FIRST_CONNECT_FAILED, RETRIES_EXHAUSTED }

data class ChannelView(
    val phase: ChannelPhase = ChannelPhase.IDLE,
    /** Deadline on PlatformServices.clock. Present while waiting for an automatic retry. */
    val retryAtMillis: Long? = null,
    val failure: ChannelFailure? = null,
    /** Selection this view belongs to; retry actions carry it back for the owner to check. */
    val selectionId: Long = 0,
)

data class DeviceCard(
    val ip: String,
    val name: String,
    val source: DeviceSource,
    val title: String = name,
    val badge: String? = null,
    /** Scan generation the card belongs to; the owner checks it before connecting. */
    val scanId: Long = 0,
    val model: String = "",
    val mac: String = "",
    val ibVersion: String = "",
    /** Extra line shown under the card when the discovery path carries a caveat. */
    val detail: String? = null,
)

data class Notice(
    val text: String,
    val severity: Severity = Severity.NORMAL,
    /** Monotonic identity assigned by the queue owner; the UI confirms by id. */
    val id: Long = 0,
)

data class DeviceTarget(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val uuid: String = "",
    val mac: String = "",
    val projectionPort: Int = 0,
)

sealed interface Screen {
    data object DevicePicker : Screen

    data class Main(
        val tab: Tab,
        val more: MorePage? = null,
    ) : Screen
}

data class RemoteView(
    val mode: RemoteMode = RemoteMode.KEYPAD,
    val ibReady: Boolean = false,
    val pointerEnabled: Boolean = false,
    val pendingPowerConfirmation: Boolean = false,
)

data class CastView(
    val preparingBytes: Long? = null,
    val canCancelPreparation: Boolean = false,
    val title: String? = null,
    val playState: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val volume: Int = 0,
    val rate: Int = 1,
    val mediaServerUrl: String? = null,
)

data class ScreenshotView(
    val availability: CaptureAvailability = CaptureAvailability.NO_CONNECTION,
    val latestId: Long? = null,
    val displayedId: Long? = null,
    val planned: Int = 0,
    val received: Int = 0,
    val running: Boolean = false,
    val endReason: String? = null,
)

data class TvApp(
    val packageName: String,
    val name: String = "",
    val versionName: String = "",
)

data class AppsOperation(
    val kind: AppsOperationKind,
    val packageName: String,
    val stage: AppsStage,
)

data class UninstallConfirmation(
    val id: Long,
    val packageName: String,
    val remainingMillis: Long,
)

data class AppsView(
    val readiness: AppsReadiness = AppsReadiness.NO_CONNECTION,
    val apps: List<TvApp> = emptyList(),
    val operations: List<AppsOperation> = emptyList(),
    val confirmation: UninstallConfirmation? = null,
    val installDialogOpen: Boolean = false,
    val installError: String? = null,
)

sealed interface PropertyResult {
    data class Value(
        val key: String,
        val value: String,
    ) : PropertyResult

    data object Unconfirmed : PropertyResult
}

data class SettingsView(
    val ip: String = "",
    val deviceName: String = "",
    val deviceModel: String? = null,
    val mac: String? = null,
    val ibVersion: String? = null,
    val mediaServerUrl: String? = null,
    val appVersion: String = "",
)

data class GamepadAxes(
    val leftX: Float,
    val leftY: Float,
    val rightX: Float,
    val rightY: Float,
) {
    init {
        require(leftX in -1f..1f && leftY in -1f..1f && rightX in -1f..1f && rightY in -1f..1f) {
            "axes must be in -1..1"
        }
    }
}

data class AppSnapshot(
    val screen: Screen = Screen.DevicePicker,
    val searching: Boolean = false,
    val devices: List<DeviceCard> = emptyList(),
    val manualInputError: String? = null,
    val idc: ChannelView = ChannelView(),
    val ib: ChannelView = ChannelView(),
    val remote: RemoteView = RemoteView(),
    val cast: CastView = CastView(),
    val screenshot: ScreenshotView = ScreenshotView(),
    val apps: AppsView = AppsView(),
    val property: PropertyResult? = null,
    val settings: SettingsView = SettingsView(),
    val history: DeviceTarget? = null,
    /** Notice queue, newest policy order: the first entry is the one being shown. */
    val notices: List<Notice> = emptyList(),
    val closing: Boolean = false,
)

sealed interface AppsAction {
    data object Refresh : AppsAction

    data class Open(
        val packageName: String,
    ) : AppsAction

    data class AskUninstall(
        val packageName: String,
    ) : AppsAction

    data class ConfirmUninstall(
        val id: Long,
    ) : AppsAction

    data class DismissUninstall(
        val id: Long,
    ) : AppsAction

    data object Cancel : AppsAction
}

interface TvLinkApp {
    val state: StateFlow<AppSnapshot>

    /** Starts the app: history restore and all background services begin here. */
    suspend fun start()

    // Device selection
    fun searchDevices()

    fun stopSearch()

    /** Connects the tapped card; the owner checks its scan identity before selecting. */
    fun connect(candidate: DeviceCard)

    fun connect(ip: String)

    /** Retries one channel for the selection the caller saw; the owner checks the id first. */
    fun retry(
        channel: Channel,
        selectionId: Long,
    )

    /** Confirms (dismisses) the notice with this id; unknown ids are ignored. */
    fun acknowledgeNotice(id: Long)

    fun disconnect()

    fun forgetHistory()

    // Navigation
    fun openTab(tab: Tab)

    fun openMore(page: MorePage)

    fun back()

    // Remote
    fun setRemoteMode(mode: RemoteMode)

    fun keyDown(key: RemoteKey)

    fun keyUp(key: RemoteKey)

    fun confirmPower()

    fun dismissPower()

    fun touchpadMove(
        dx: Int,
        dy: Int,
    )

    fun touchpadClick()

    fun joystick(
        axes: GamepadAxes,
        release: Boolean = false,
    )

    fun wheelMove(
        dx: Int,
        dy: Int,
    )

    fun wheelClick()

    fun textCommand(text: String)

    // Cast
    fun pickMedia(kind: MediaKind)

    fun cancelMediaPreparation()

    fun cast(action: CastAction)

    fun seekTo(millis: Long)

    fun setRate(rate: Int)

    fun setVolume(volume: Int)

    // Screenshot
    fun capture(burst: Boolean = false)

    fun cancelCapture()

    fun saveScreenshot()

    // Apps and properties
    fun apps(action: AppsAction)

    fun openInstallDialog()

    fun submitInstall(
        packageName: String,
        url: String,
    )

    fun dismissInstallDialog()

    fun queryProperty(key: String)

    /** Stops everything and reports what actually settled. */
    suspend fun close(): CloseReport
}
