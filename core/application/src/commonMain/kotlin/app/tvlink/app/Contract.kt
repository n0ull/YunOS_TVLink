package app.tvlink.app

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

// Product contract of the new TVLink app: what a user (or the TV on the network) can observe.
// Platform boundaries enter only through PlatformServices, in common Kotlin types.
//
// The boundary types below are owned by this contract in pure Kotlin. DeviceLink keeps its
// internal mirror types; AppControl's assembly maps between the two, so no public signature
// here references a DeviceLink or Protocol type (R6-B can move this file to commonMain as-is).

/** A TV control lane the caller names to retry it; DeviceLink owns lane identity internally. */
enum class Channel { IDC, IB }

/** The one clock the app uses for deadlines; the host or a test double supplies it. */
interface MonotonicClock {
    fun nowMillis(): Long

    suspend fun sleep(millis: Long)
}

/** Observed Wi-Fi route identity: local address, prefix and SSID, each possibly unknown yet. */
data class WifiIdentity(
    val address: String? = null,
    val prefixLength: Int? = null,
    val ssid: String? = null,
)

/**
 * Raw Wi-Fi observations supplied by the platform (Host).
 *
 * [networkId] is the platform's stable identity for one network. A different id is a
 * different network even when address and prefix repeat and the SSID is missing.
 */
sealed interface WifiObservation {
    val networkId: String

    /** The network is available with the reported identity snapshot; fields may still be unknown. */
    data class Available(
        override val networkId: String,
        val identity: WifiIdentity = WifiIdentity(),
    ) : WifiObservation {
        init {
            require(networkId.isNotBlank()) { "networkId must not be blank" }
        }
    }

    /** The network was lost. */
    data class Lost(
        override val networkId: String,
    ) : WifiObservation {
        init {
            require(networkId.isNotBlank()) { "networkId must not be blank" }
        }
    }
}

enum class DiscoveredSource { MDNS, SCAN, IB_SCAN }

/** A probe result with no scan identity yet; DeviceLink stamps the current scan onto it. */
data class RawCandidate(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val mac: String = "",
    val uuid: String = "",
    val projectionPort: Int = 0,
    val source: DiscoveredSource,
    val ibVersion: String = "",
    /** Identity of the sender for mDNS reports (packet source IP); blank for direct probes. */
    val originKey: String = "",
)

fun interface DiscoveryHandle {
    fun stop()

    /** Waits up to [timeoutMs] for started workers to actually exit; false means still running. */
    fun awaitStopped(timeoutMs: Long): Boolean = true
}

/**
 * One controllable discovery run. Production discovery is assembled by DeviceLink;
 * tests substitute a scripted source implementing this same interface.
 */
interface DiscoveryInput {
    fun start(
        onCandidate: (RawCandidate) -> Unit,
        onMdnsFailed: () -> Unit,
        onFinished: () -> Unit,
    ): DiscoveryHandle
}

/**
 * Wire ports, overridable so loopback test TVs can listen on temporary ports.
 *
 * A port of 0 means "protocol default": the public defaults deliberately do not
 * reference Protocol constants, and AppControl's internal assembly fills the real
 * defaults. The dialed host is always the selected target; only the port may be
 * overridden, per target via [idcPortFor]/[ibPortFor] (several scripted TVs on the
 * same loopback address are distinguished by their ports).
 */
data class ConnectionPorts(
    val idc: Int = 0,
    val idcDetect: Int = 0,
    val ib: Int = 0,
    val idcPortFor: (targetIp: String) -> Int? = { null },
    val ibPortFor: (targetIp: String) -> Int? = { null },
    val castPort: Int? = null,
    val castPortFor: (targetIp: String) -> Int? = { castPort },
)

/** One owner's settlement inside a [CloseReport]. */
data class CloseItem(
    val owner: String,
    val closed: Boolean,
    val unsettled: Int = 0,
)

/** Settlement of a close, reported only once resources actually stopped. */
data class CloseReport(
    val closed: Boolean,
    val failedOwner: String? = null,
    val unsettled: Int = 0,
    val items: List<CloseItem> = emptyList(),
)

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

    /**
     * Platform image validation and screenshot-file saving. The Android host supplies the
     * real BitmapFactory/MediaStore implementation; tests supply a file-backed double.
     */
    val screenshotImages: ScreenshotImages
        get() = MarkerOnlyScreenshotImages

    /**
     * System media selection (SAF on Android, a scripted source in tests). Suspending until
     * the user picks or cancels; null means the pick was cancelled or is unavailable.
     */
    val mediaPicker: MediaPicker
        get() = NoopMediaPicker

    /**
     * Cast media cache: the on-disk copies the TV pulls from. Clearing, storing, opening
     * segmented readers and deleting all stay behind this interface; no platform file type
     * crosses the contract.
     */
    val castCache: CastCache
        get() = NoopCastCache

    /**
     * Per-write deadline for the embedded cast HTTP server: one header or body chunk that
     * cannot be written within this budget gets its connection closed (slow-client guard).
     */
    val castWriteTimeoutMillis: Long
        get() = DEFAULT_CAST_WRITE_TIMEOUT_MS
}

internal const val DEFAULT_CAST_WRITE_TIMEOUT_MS = 3_000L

internal object NoopMediaPicker : MediaPicker {
    override suspend fun pick(kind: MediaKind): MediaSource? = null
}

internal object NoopCastCache : CastCache {
    override suspend fun clearOnStartup(): Boolean = true

    override fun begin(): CastCacheWriter =
        object : CastCacheWriter {
            override fun write(
                buffer: ByteArray,
                offset: Int,
                length: Int,
            ) = Unit

            override fun commit(): StoredMedia? = null

            override fun discard() = Unit

            override fun close() = discard()
        }

    override fun open(entryId: String): CastCacheReader? = null

    override fun delete(entryId: String): Boolean = true
}

/** Outcome of writing one screenshot to platform storage; never inferred from a local cache. */
sealed interface ScreenshotSaveResult {
    data object Saved : ScreenshotSaveResult

    /** Legacy external-storage write permission was denied, so nothing was saved. */
    data object PermissionDenied : ScreenshotSaveResult

    data class Failed(
        val reason: String,
    ) : ScreenshotSaveResult
}

/**
 * The platform half of screenshot handling: whether a received JPEG can be decoded within
 * the platform pixel budget, and writing one pinned image to `Pictures/TVLink`. Decoding
 * and file I/O run off the control turn on the app dispatcher; the platform only ever
 * receives the exact bytes of the image the caller pinned, never a "latest" substitute.
 */
interface ScreenshotImages {
    fun isDecodable(jpeg: ByteArray): Boolean

    suspend fun save(jpeg: ByteArray): ScreenshotSaveResult
}

internal object MarkerOnlyScreenshotImages : ScreenshotImages {
    override fun isDecodable(jpeg: ByteArray): Boolean =
        jpeg.size >= 4 &&
            jpeg[0] == 0xFF.toByte() &&
            jpeg[1] == 0xD8.toByte() &&
            jpeg[jpeg.size - 2] == 0xFF.toByte() &&
            jpeg[jpeg.size - 1] == 0xD9.toByte()

    override suspend fun save(jpeg: ByteArray): ScreenshotSaveResult = ScreenshotSaveResult.Failed("Unavailable")
}

/**
 * A counted read lease on one retained screenshot. [jpeg] is a copy owned by the lease;
 * closing it returns the read slot and can unpin the preview frame. At most two leases
 * (preview decode and save) may be outstanding at once. Closing is idempotent; the
 * exactly-once release is owed to the service, which settles it in its control turn.
 */
interface ScreenshotImageLease : AutoCloseable {
    val imageId: Long
    val jpeg: ByteArray

    override fun close()
}

/**
 * A lightweight retention pin on one retained screenshot: while held, the frame cannot be
 * evicted from the image budget. Unlike [ScreenshotImageLease] a pin copies no bytes and
 * occupies no read slot, so a presented preview frame can stay pinned while the next frame
 * decodes and a save still fits the two-reader bound. Closing is idempotent and settles
 * exactly once in the service's control turn.
 */
interface ScreenshotPinLease : AutoCloseable {
    val imageId: Long

    override fun close()
}

/**
 * One picked medium as a segmented, closeable byte stream. [read] copies into the caller's
 * buffer at [offset] and returns the count, or -1 at end of stream. Implementations block;
 * callers run them off the main thread. Pure Kotlin so the contract stays portable.
 */
interface MediaInput : AutoCloseable {
    fun read(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    override fun close()
}

/**
 * A picked medium that can be opened for segmented reading more than once. [mimeType] is
 * the system-provided type when known (preferred over extension inference); [totalBytes]
 * is the full size when known, for preparation progress. [cover] is an optional embedded
 * cover (audio art, still image), itself a [MediaSource] without a further cover.
 */
interface MediaSource {
    val displayName: String
    val mimeType: String?
    val totalBytes: Long?
    val cover: MediaSource?
        get() = null

    fun open(): MediaInput
}

/** System media selection; see [PlatformServices.mediaPicker]. */
interface MediaPicker {
    suspend fun pick(kind: MediaKind): MediaSource?

    /**
     * Drops any in-flight [pick] (the suspended call returns null). The owner calls this
     * on cancel/disconnect/reselection so a late system-picker result can never land on
     * the next pick. Default is a no-op for pickers backed by plain suspension.
     */
    fun cancelPick() = Unit
}

/** One committed cache copy: an opaque entry id plus its exact byte size. */
data class StoredMedia(
    val id: String,
    val size: Long,
)

/**
 * Streaming writer for one cache copy. [write] appends one chunk (blocking; call off the
 * main thread), [commit] settles the copy as servable, [discard] drops the partial file.
 * [close] without a prior settle discards.
 */
interface CastCacheWriter : AutoCloseable {
    fun write(
        buffer: ByteArray,
        offset: Int,
        length: Int,
    )

    fun commit(): StoredMedia?

    fun discard()

    override fun close()
}

/**
 * Random-access reader over one committed cache copy, for HTTP range serving. Each handle
 * has its own positionless [readAt]; closing is idempotent. Blocking; call off main.
 */
interface CastCacheReader : AutoCloseable {
    val size: Long

    /** Copies up to [length] bytes at [position] into [buffer]; -1 when [position] is at end. */
    fun readAt(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int

    override fun close()
}

/**
 * The cast cache directory behind the contract: startup clearing, streaming store, on-demand
 * random-access readers and deletion of individual copies. All operations block on I/O and
 * must run off the main thread; ids are opaque and never expose a platform file type.
 */
interface CastCache {
    /** Deletes every leftover copy from a previous run. False when anything survived. */
    suspend fun clearOnStartup(): Boolean

    /** Begins streaming one new copy towards [CastCacheWriter.commit]. */
    fun begin(): CastCacheWriter

    /** Opens a random-access reader for a committed copy, or null when it is gone. */
    fun open(entryId: String): CastCacheReader?

    /** Deletes one copy; true when it is gone afterwards. */
    fun delete(entryId: String): Boolean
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

internal const val HISTORY_PERSISTENCE = "HistoryPersistence"
internal const val HISTORY_SAVE_FAILED = "设备历史尚未保存，下次启动可能需要重新选择"

/** The host can show this after close while its process is still running. */
val CloseReport.historyFailureMessage: String?
    get() =
        HISTORY_SAVE_FAILED.takeIf {
            failedOwner == HISTORY_PERSISTENCE || items.any { item -> item.owner == HISTORY_PERSISTENCE }
        }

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

enum class AppsReadiness {
    NO_CONNECTION,
    WAITING_FOR_MODULE,
    WAITING_FOR_SYSTEM_INFO,
    LOADING,
    UNSUPPORTED,
    READY,
}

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

    /** Wire status 22: the package is installed no longer (already uninstalled). */
    UNINSTALLED,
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
    /**
     * Gesture generation owned by Remote: it increases on every selection change, IB
     * session change, mode switch and disconnect. Continuous actions carry the epoch they
     * were captured under; a stale epoch is dropped instead of landing on a new session.
     */
    val modeEpoch: Long = 0,
)

/** The TV cast service's self-description from `GET /server-info`, shown on the about page. */
data class CastServerInfo(
    val features: String = "",
    val protocolVers: String = "",
    val serverVers: String = "",
    val serverCode: String = "",
    val displayName: String = "",
)

data class CastView(
    val preparingBytes: Long? = null,
    /** Total bytes of the in-flight preparation when the source reported its size. */
    val preparingTotalBytes: Long? = null,
    val canCancelPreparation: Boolean = false,
    val title: String? = null,
    val playState: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val volume: Int = 0,
    val rate: Int = 1,
    val mediaServerUrl: String? = null,
    /** Cast server description, kept in sync for the settings/about page. */
    val serverInfo: CastServerInfo? = null,
)

data class ScreenshotView(
    val availability: CaptureAvailability = CaptureAvailability.NO_CONNECTION,
    val latestId: Long? = null,
    val displayedId: Long? = null,
    val planned: Int = 0,
    val received: Int = 0,
    val running: Boolean = false,
    /** Unfinished capture groups (including still-decoding retired ones); the service allows two. */
    val activeGroups: Int = 0,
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
    /**
     * The last system-info request certainly failed or timed out, so the page is in a
     * recoverable waiting state: Refresh must stay enabled to retry it instead of
     * stranding the user on a disabled button.
     */
    val canRetrySystemInfo: Boolean = false,
)

sealed interface PropertyResult {
    data class Value(
        val key: String,
        val value: String,
    ) : PropertyResult

    data object Unconfirmed : PropertyResult
}

/**
 * The settings-page property card's published state: the last query [result] plus an inline
 * [errorText] for a locally rejected key, shown in the card itself instead of only as a
 * transient notice.
 */
data class PropertyView(
    val result: PropertyResult? = null,
    val errorText: String? = null,
)

data class SettingsView(
    val ip: String = "",
    val deviceName: String = "",
    val deviceModel: String? = null,
    val mac: String? = null,
    val ibVersion: String? = null,
    val mediaServerUrl: String? = null,
    val appVersion: String = "",
    /** Cast server description mirrored from the cast view for the about page. */
    val serverInfo: CastServerInfo? = null,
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
    /** Inline property-card state; [PropertyView.result] mirrors [property]. */
    val propertyView: PropertyView = PropertyView(),
    val settings: SettingsView = SettingsView(),
    val history: DeviceTarget? = null,
    /** Notice queue, newest policy order: the first entry is the one being shown. */
    val notices: List<Notice> = emptyList(),
    val closing: Boolean = false,
)

sealed interface AppsAction {
    /** List actions carry the selection the caller saw; a stale id is rejected by the owner. */
    data class Refresh(
        val selectionId: Long,
    ) : AppsAction

    data class Open(
        val packageName: String,
        val selectionId: Long,
    ) : AppsAction

    data class AskUninstall(
        val packageName: String,
        val selectionId: Long,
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

    /**
     * Releases held/repeating remote inputs (pressed keys, touchpad and joystick residue)
     * without interrupting cast, a SAF pick or a permission dialog. The host calls this
     * when it pauses; it is a no-op when nothing is held.
     */
    fun pauseRemoteInputs()

    fun setRemoteMode(mode: RemoteMode)

    fun keyDown(key: RemoteKey)

    fun keyUp(key: RemoteKey)

    fun confirmPower()

    fun dismissPower()

    /**
     * Continuous-input actions carry the [RemoteView.modeEpoch] the gesture was captured
     * under; there is no default epoch. A sample, click or release whose epoch is not the
     * current one is dropped instead of landing on a new mode or session, so every caller
     * must bind the epoch it captured when the gesture started.
     */
    fun touchpadMove(
        dx: Int,
        dy: Int,
        modeEpoch: Long,
    )

    fun touchpadClick(modeEpoch: Long)

    fun joystick(
        axes: GamepadAxes,
        release: Boolean = false,
        modeEpoch: Long,
    )

    fun wheelMove(
        dx: Int,
        dy: Int,
        modeEpoch: Long,
    )

    fun wheelClick(modeEpoch: Long)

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

    /** Saves exactly the retained image [imageId] (the preview frame the caller pinned). */
    fun saveScreenshot(imageId: Long)

    /**
     * Acquires a counted read lease on the retained image [imageId] for preview decoding,
     * or null when the image is gone, the read budget is full, or the app is closing.
     * The caller must close the lease; while a preview lease is held its frame stays pinned.
     */
    fun acquireScreenshot(imageId: Long): ScreenshotImageLease?

    /**
     * Pins the retained image [imageId] against eviction without occupying a read slot,
     * or null when the image is gone or the app is closing. The caller must close the pin;
     * the presented preview frame and a legacy-permission save wait keep one.
     */
    fun pinScreenshot(imageId: Long): ScreenshotPinLease?

    // Apps and properties
    fun apps(action: AppsAction)

    fun openInstallDialog()

    /** Install submission carries the selection the dialog was presented under. */
    fun submitInstall(
        packageName: String,
        url: String,
        selectionId: Long,
    )

    fun dismissInstallDialog()

    fun queryProperty(key: String)

    /** Stops everything and reports what actually settled. */
    suspend fun close(): CloseReport
}
