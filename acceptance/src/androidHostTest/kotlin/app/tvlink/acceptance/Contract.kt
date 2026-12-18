package app.tvlink.acceptance

import app.tvlink.app.WifiObservation
import java.nio.file.Path
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow

// Acceptance harness boundaries, living in the test source set only: the scripted LAN/TV
// surface tests drive, plus the messages a TV observes. Product types are imported
// directly from app.tvlink.app by each test; no compatibility aliases remain here.

/** Time as seen by the app. Tests use virtual time; the app must not read the wall clock. */
interface Clock {
    fun nowMillis(): Long

    suspend fun sleep(millis: Long)
}

/** Raw platform Wi-Fi observations; DeviceLink merges them into its one valid identity. */
interface NetworkMonitor {
    val events: Flow<WifiObservation>
}

/** The local network as seen by discovery and connection. Hosts use real loopback addresses. */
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
    var mac: String
        get() = ""
        set(value) = Unit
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

    /** Closes only the scripted TV's cast control sockets and waits for the peer close. */
    fun dropCastConnections() = dropConnections()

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

/** One picked medium as plain bytes; the harness wraps it into the product media contract. */
class MediaSource(
    val displayName: String,
    val mimeType: String?,
    val bytes: ByteArray,
) {
    val closed =
        java.util.concurrent.atomic
            .AtomicBoolean()
}

/** Everything the acceptance harness needs; implemented by the test environment in Harness.kt. */
interface AcceptanceEnvironment : AutoCloseable {
    val filesDir: Path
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

// ---------------------------------------------------------------------------
// Messages observed by the TV (channel is the product contract's Channel)
// ---------------------------------------------------------------------------

sealed interface TvMessage {
    /** A key frame. [pressed] is null for an IDC click, true/false for IB down/up. */
    data class Key(
        val channel: app.tvlink.app.Channel,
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
        val channel: app.tvlink.app.Channel,
    ) : TvMessage

    /** The app opened a cast control connection to this host. */
    data object CastConnectionAttempt : TvMessage
}

data class AppsPage(
    val apps: List<app.tvlink.app.TvApp>,
    val isFinished: Boolean,
    val isInterrupt: Boolean = false,
)
