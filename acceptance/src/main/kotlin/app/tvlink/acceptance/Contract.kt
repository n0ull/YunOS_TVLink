package app.tvlink.acceptance

import app.tvlink.app.BytesMediaSource
import app.tvlink.app.FileCastCache
import app.tvlink.app.HistoryStorage
import app.tvlink.app.ScreenshotImages
import app.tvlink.app.ScreenshotSaveResult
import app.tvlink.app.createApp as createProductApp
import app.tvlink.link.ConnectionPorts
import app.tvlink.link.DiscoveryInput
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IbConst
import app.tvlink.protocol.IdcConst
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow

// External contract observed by the acceptance tests.
//
// COMPAT(R6 旧代码整体删除时): product types now live in :application (app.tvlink.app); the
// aliases below keep the test-facing names stable until the harness imports them directly.
// Types in this file are the test boundaries themselves:
// the platform environment, the scripted LAN/TV, and the messages a TV observes.

// ---------------------------------------------------------------------------
// Deterministic inputs (platform boundaries replaced by test doubles)
// ---------------------------------------------------------------------------

/** Time as seen by the app. Tests use virtual time; the app must not read the wall clock. */
interface Clock {
    fun nowMillis(): Long

    suspend fun sleep(millis: Long)
}

typealias WifiObservation = app.tvlink.link.WifiObservation

typealias WifiIdentity = app.tvlink.link.WifiIdentity

/** Raw platform Wi-Fi observations; DeviceLink merges them into its one valid identity. */
interface NetworkMonitor {
    val events: Flow<WifiObservation>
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

    /** Loopback port of the host's scripted IDC server, when it has one. */
    fun idcPortFor(ip: String): Int? = null

    /** Loopback port of the host's scripted IB server, when it has one. */
    fun ibPortFor(ip: String): Int? = null

    /** Loopback port of the host's scripted cast control server, when it has one. */
    fun castPortFor(ip: String): Int? = null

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

    /** Cast path recorded, then closed with no response (uncertain-write scripting). */
    var closeCastWithoutResponseTarget: String?
        get() = null
        set(value) = Unit

    /** Loopback port of the scripted cast control server, when it has one. */
    val castPort: Int?
        get() = null

    val modules: MutableSet<String>
    val received: List<TvMessage>

    fun dropConnections()

    fun queueScreenshot(jpeg: ByteArray)

    fun queueAppsPage(page: AppsPage)

    fun queueProperty(
        key: String,
        value: String?,
    )

    /** Pushes one RPM install-status frame (type 9, request 0) on the appstore module. */
    fun pushAppsStatus(
        packageName: String,
        appStatus: Int,
        errorCode: Int = 0,
    ) = Unit

    /** Pushes one raw RPM payload on the appstore module, for stale-frame checks. */
    fun pushAppsPayload(
        type: Int,
        requestId: Int,
        bodyJson: String,
    ) = Unit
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

    /** Per-write deadline of the cast HTTP server; tests shrink it to keep runs fast. */
    val castWriteTimeoutMillis: Long
        get() = 3_000L
}

// COMPAT(R6 旧代码整体删除时): acceptance harness keeps its AcceptanceEnvironment entry;
// 本适配把环境转成产品 PlatformServices 后委托 :application，R6 一并收口时删除本文件该入口。

/**
 * Adapts the acceptance environment onto the product's PlatformServices and starts the real app.
 * Scripted TVs listen on loopback; the session route maps the advertised LAN address to the
 * host's loopback port while the target identity stays put.
 */
fun createApp(
    environment: AcceptanceEnvironment,
    historyStorage: HistoryStorage = FileHistoryStorage(environment.filesDir.resolve("history.properties")),
): TvLinkApp =
    createProductApp(
        object : app.tvlink.app.PlatformServices {
            override val clock: MonotonicClock =
                object : MonotonicClock {
                    override fun nowMillis(): Long = environment.clock.nowMillis()

                    override suspend fun sleep(millis: Long) = environment.clock.sleep(millis)
                }
            override val discoveryInput: DiscoveryInput = LanDiscoveryInput(environment.lan, environment.dispatcher)
            override val wifiObservations: Flow<WifiObservation> = environment.network.events
            override val dispatcher: CoroutineDispatcher = environment.dispatcher
            override val historyStorage: HistoryStorage = historyStorage
            override val appVersion: String = environment.appVersion
            override val screenshotImages: ScreenshotImages =
                object : ScreenshotImages {
                    override fun isDecodable(jpeg: ByteArray): Boolean =
                        runCatching { ImageIO.read(ByteArrayInputStream(jpeg)) != null }
                            .getOrDefault(false)

                    override suspend fun save(jpeg: ByteArray): ScreenshotSaveResult =
                        runCatching {
                            var millis = environment.clock.nowMillis()
                            var target = environment.picturesDir.resolve("tv-shot-$millis.jpg")
                            while (Files.exists(target)) {
                                millis++
                                target = environment.picturesDir.resolve("tv-shot-$millis.jpg")
                            }
                            Files.createDirectories(environment.picturesDir)
                            Files.write(target, jpeg)
                            ScreenshotSaveResult.Saved
                        }.getOrElse { error -> ScreenshotSaveResult.Failed(error.javaClass.simpleName) }
                }
            override val ports: ConnectionPorts =
                ConnectionPorts(
                    sessionEndpoint = { ip, defaultPort -> sessionRoute(environment, ip, defaultPort) },
                    castPortFor = { ip -> environment.lan.castPortFor(ip) },
                )
            override val mediaPicker: app.tvlink.app.MediaPicker =
                object : app.tvlink.app.MediaPicker {
                    override suspend fun pick(kind: app.tvlink.app.MediaKind): app.tvlink.app.MediaSource? {
                        val next = environment.picker.next ?: return null
                        environment.picker.next = null
                        return BytesMediaSource(next.displayName, next.mimeType, next.bytes)
                    }
                }
            override val castCache: app.tvlink.app.CastCache =
                FileCastCache(environment.cacheDir.resolve("cast").toFile())
            override val castWriteTimeoutMillis: Long
                get() = environment.castWriteTimeoutMillis
        },
    )

/**
 * Routes each lane to its own scripted loopback server; the target identity stays put.
 * An IPv6 target keeps its own address (only the port is overridden); an IPv4 LAN target
 * dials the IPv4 loopback alias of its scripted server.
 */
private fun sessionRoute(
    environment: AcceptanceEnvironment,
    ip: String,
    defaultPort: Int,
): Pair<String, Int> {
    val scriptedPort =
        when (defaultPort) {
            IdcConst.TCP_PORT -> environment.lan.idcPortFor(ip)
            IbConst.PORT -> environment.lan.ibPortFor(ip)
            else -> null
        } ?: return ip to defaultPort
    val dialHost = if (':' in ip) ip else "127.0.0.1"
    return dialHost to scriptedPort
}

// ---------------------------------------------------------------------------
// Messages observed by the TV
// ---------------------------------------------------------------------------

typealias Channel = app.tvlink.link.Channel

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

    /** A Cmd_LaunchSth wake frame (20400) the app sent to wake a TV service. */
    data class LaunchSth(
        val launchType: Int,
        val action: String,
        val extraStr: String,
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
// Product types (single source: :application)
// ---------------------------------------------------------------------------

typealias Tab = app.tvlink.app.Tab

typealias MorePage = app.tvlink.app.MorePage

typealias RemoteMode = app.tvlink.app.RemoteMode

typealias RemoteKey = app.tvlink.app.RemoteKey

typealias MediaKind = app.tvlink.app.MediaKind

typealias CastAction = app.tvlink.app.CastAction

typealias ChannelPhase = app.tvlink.app.ChannelPhase

typealias DeviceSource = app.tvlink.app.DeviceSource

typealias Severity = app.tvlink.app.Severity

typealias CaptureAvailability = app.tvlink.app.CaptureAvailability

typealias AppsReadiness = app.tvlink.app.AppsReadiness

typealias AppsStage = app.tvlink.app.AppsStage

typealias AppsOperationKind = app.tvlink.app.AppsOperationKind

typealias ChannelFailure = app.tvlink.app.ChannelFailure

typealias ChannelView = app.tvlink.app.ChannelView

typealias DeviceCard = app.tvlink.app.DeviceCard

typealias Notice = app.tvlink.app.Notice

typealias DeviceTarget = app.tvlink.app.DeviceTarget

typealias Screen = app.tvlink.app.Screen

typealias RemoteView = app.tvlink.app.RemoteView

typealias CastView = app.tvlink.app.CastView

typealias ScreenshotView = app.tvlink.app.ScreenshotView

typealias TvApp = app.tvlink.app.TvApp

typealias AppsOperation = app.tvlink.app.AppsOperation

typealias UninstallConfirmation = app.tvlink.app.UninstallConfirmation

typealias AppsView = app.tvlink.app.AppsView

typealias PropertyResult = app.tvlink.app.PropertyResult

typealias SettingsView = app.tvlink.app.SettingsView

typealias GamepadAxes = app.tvlink.app.GamepadAxes

typealias AppSnapshot = app.tvlink.app.AppSnapshot

typealias CloseReport = app.tvlink.link.CloseReport

typealias AppsAction = app.tvlink.app.AppsAction

typealias TvLinkApp = app.tvlink.app.TvLinkApp

typealias ScreenshotImageLease = app.tvlink.app.ScreenshotImageLease

// ---------------------------------------------------------------------------
// Notice policy (S15)
// ---------------------------------------------------------------------------

/** Bounded, newest-last notice queue: capacity 3, errors first, duplicates merged. */
interface NoticePolicy {
    fun push(notice: Notice)

    fun drain(): List<Notice>
}

/** The acceptance policy is the product queue itself, exercised through the test boundary. */
fun createNoticePolicy(): NoticePolicy =
    object : NoticePolicy {
        private val queue = app.tvlink.app.NoticeQueue()

        override fun push(notice: Notice) {
            queue.push(notice.text, notice.severity)
        }

        override fun drain(): List<Notice> = queue.drain()
    }
