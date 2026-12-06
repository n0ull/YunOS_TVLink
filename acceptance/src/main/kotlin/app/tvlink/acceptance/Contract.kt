package app.tvlink.acceptance

import java.nio.file.Path
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

// External contract of the new TVLink app.
//
// These types describe only what a user (or the TV on the network) can observe:
// UI actions, the resulting snapshot, data files, and the messages the TV receives.
// Nothing here exposes how the app is structured internally.

// ---------------------------------------------------------------------------
// Deterministic inputs (platform boundaries replaced by test doubles)
// ---------------------------------------------------------------------------

/** Time as seen by the app. Tests use virtual time; the app must not read the wall clock. */
interface Clock {
    fun nowMillis(): Long

    suspend fun sleep(millis: Long)
}

sealed interface NetworkEvent {
    data object WifiLost : NetworkEvent

    data class WifiChanged(
        val ssid: String?,
    ) : NetworkEvent
}

/** Android connectivity callbacks reduced to the events the app reacts to. */
interface NetworkMonitor {
    val events: Flow<NetworkEvent>
}

/** The local network as seen by discovery and connection. */
interface Lan {
    val phoneAddress: String
    var mdnsResponds: Boolean
    val hosts: List<Host>

    fun addHost(
        ip: String,
        name: String,
    ): Host

    fun removeHost(ip: String)

    fun clearHosts()
}

/** One TV reachable on the LAN. Tests script its behaviour and observe what it receives. */
interface Host {
    val ip: String
    var name: String
    var model: String
    var idcAvailable: Boolean
    var ibAvailable: Boolean
    var ibVersion: Int?
    var rcsVersion: Long?
    var playbackPositionMs: Long
    var playbackDurationMs: Long
    var playbackState: String
    var playbackVolume: Int
    var playbackRate: Int
    val modules: MutableSet<String>
    val received: List<TvMessage>

    fun dropConnections()

    fun queueScreenshot(jpeg: ByteArray)

    fun queueAppsPage(page: AppsPage)

    fun queueProperty(
        key: String,
        value: String?,
    )
}

/** The platform file picker. [next] is what the next pick returns; null means the user cancelled. */
interface MediaPicker {
    var next: MediaSource?
}

class MediaSource(
    val displayName: String,
    val mimeType: String?,
    val bytes: ByteArray,
)

/** Everything the app needs from its environment; tests provide deterministic doubles. */
interface AcceptanceEnvironment : AutoCloseable {
    val filesDir: Path
    val cacheDir: Path
    val picturesDir: Path
    val clock: Clock
    val dispatcher: CoroutineDispatcher
    val network: NetworkMonitor
    val lan: Lan
    val picker: MediaPicker
    val appVersion: String
}

/** The product under test. The new implementation does not exist yet. */
fun createApp(environment: AcceptanceEnvironment): TvLinkApp = TODO("The new TVLink implementation does not exist yet")

// ---------------------------------------------------------------------------
// Messages observed by the TV
// ---------------------------------------------------------------------------

enum class Channel { IDC, IB }

sealed interface TvMessage {
    /** A key frame. [pressed] is null for an IDC click, true/false for IB down/up. */
    data class Key(
        val channel: Channel,
        val code: Int,
        val pressed: Boolean?,
    ) : TvMessage

    data class MouseMove(
        val dx: Int,
        val dy: Int,
    ) : TvMessage

    data class ChangeType(
        val mode: Int,
    ) : TvMessage

    data class Joystick(
        val axes: List<Int>,
    ) : TvMessage

    data class ModulePayload(
        val module: String,
        val payload: String,
    ) : TvMessage

    data class CastRequest(
        val path: String,
    ) : TvMessage

    data class SetMedia(
        val url: String,
        val name: String,
        val mediaType: String?,
    ) : TvMessage

    data class ScreenshotRequest(
        val requestId: Int,
    ) : TvMessage

    data class AppsFrame(
        val type: Int,
        val requestId: Int,
        val body: String,
    ) : TvMessage

    data class PropertyRequest(
        val key: String,
    ) : TvMessage

    /** The app opened (or tried to open) a control channel to this host. */
    data class ConnectionAttempt(
        val channel: Channel,
    ) : TvMessage

    /** The app opened a cast control connection to this host. */
    data object CastConnectionAttempt : TvMessage
}

data class AppsPage(
    val apps: List<TvApp>,
    val isFinished: Boolean,
    val isInterrupt: Boolean = false,
)

// ---------------------------------------------------------------------------
// UI snapshot (what the user sees)
// ---------------------------------------------------------------------------

enum class Tab { REMOTE, CAST, MORE }

enum class MorePage { SCREENSHOT, APPS, SETTINGS }

enum class RemoteMode { KEYPAD, TOUCHPAD, JOYSTICK, WHEEL }

enum class RemoteKey { POWER, MAGIC, UP, DOWN, LEFT, RIGHT, OK, BACK, HOME, MENU, VOLUME_DOWN, VOLUME_UP }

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
    val retryAtMillis: Long? = null,
    val failure: ChannelFailure? = null,
)

data class DeviceCard(
    val ip: String,
    val name: String,
    val source: DeviceSource,
    val title: String = name,
    val badge: String? = null,
)

data class Notice(
    val text: String,
    val severity: Severity = Severity.NORMAL,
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
    val notices: List<Notice> = emptyList(),
    val closing: Boolean = false,
)

data class CloseReport(
    val closed: Boolean,
    val failedOwner: String? = null,
    val unsettled: Int = 0,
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

// ---------------------------------------------------------------------------
// Product actions
// ---------------------------------------------------------------------------

interface TvLinkApp {
    val state: StateFlow<AppSnapshot>

    /** Starts the app: history restore and all background services begin here. */
    suspend fun start()

    // Device selection
    fun searchDevices()

    fun stopSearch()

    fun connect(ip: String)

    fun retry(channel: Channel)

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

// ---------------------------------------------------------------------------
// Notice policy (S15)
// ---------------------------------------------------------------------------

/** Bounded, newest-last notice queue: capacity 3, errors first, duplicates merged. */
interface NoticePolicy {
    fun push(notice: Notice)

    fun drain(): List<Notice>
}

fun createNoticePolicy(): NoticePolicy = TODO("Notice policy is not implemented yet")
