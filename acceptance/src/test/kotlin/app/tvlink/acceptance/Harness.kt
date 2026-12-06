@file:OptIn(ExperimentalCoroutinesApi::class)

package app.tvlink.acceptance

import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

class VirtualClock(
    private val scope: TestScope,
) : Clock {
    override fun nowMillis(): Long = scope.testScheduler.currentTime

    override suspend fun sleep(millis: Long) = delay(millis)
}

/** Buffers events sent before the app starts collecting, like a real callback queue. */
class FakeNetworkMonitor : NetworkMonitor {
    private val channel =
        kotlinx.coroutines.channels.Channel<NetworkEvent>(
            kotlinx.coroutines.channels.Channel.UNLIMITED,
        )
    override val events: Flow<NetworkEvent> = channel.receiveAsFlow()

    fun emit(event: NetworkEvent) {
        check(channel.trySend(event).isSuccess) { "network event channel is closed" }
    }
}

class FakeHost(
    override val ip: String,
    override var name: String,
) : Host {
    override var model: String = ""
    override var idcAvailable: Boolean = true
    override var ibAvailable: Boolean = true
    override var ibVersion: Int? = 329
    override var rcsVersion: Long? = 2_100_200_800L
    override var playbackPositionMs: Long = 0
    override var playbackDurationMs: Long = 0
    override var playbackState: String = "idle"
    override var playbackVolume: Int = 0
    override var playbackRate: Int = 1
    override val modules: MutableSet<String> = mutableSetOf()

    private val messages = mutableListOf<TvMessage>()
    private val screenshots = ArrayDeque<ByteArray>()
    private val appsPages = ArrayDeque<AppsPage>()
    private val properties = mutableMapOf<String, String?>()

    var dropped: Boolean = false
        private set

    override val received: List<TvMessage>
        get() = synchronized(messages) { messages.toList() }

    fun record(message: TvMessage) {
        synchronized(messages) { messages += message }
    }

    override fun dropConnections() {
        dropped = true
    }

    override fun queueScreenshot(jpeg: ByteArray) {
        screenshots.addLast(jpeg)
    }

    fun takeScreenshot(): ByteArray? = screenshots.removeFirstOrNull()

    override fun queueAppsPage(page: AppsPage) {
        appsPages.addLast(page)
    }

    fun takeAppsPage(): AppsPage? = appsPages.removeFirstOrNull()

    override fun queueProperty(
        key: String,
        value: String?,
    ) {
        properties[key] = value
    }

    fun takeProperty(key: String): String? = properties.remove(key)
}

class FakeLan : Lan {
    override val phoneAddress: String = "127.0.0.1"
    override var mdnsResponds: Boolean = true

    private val hostsByIp = linkedMapOf<String, FakeHost>()

    override val hosts: List<Host>
        get() = hostsByIp.values.toList()

    override fun addHost(
        ip: String,
        name: String,
    ): Host = hostsByIp.getOrPut(ip) { FakeHost(ip, name) }

    override fun removeHost(ip: String) {
        hostsByIp.remove(ip)
    }

    override fun clearHosts() {
        hostsByIp.clear()
    }

    fun host(ip: String): FakeHost = hostsByIp.getValue(ip)
}

class FakeMediaPicker : MediaPicker {
    override var next: MediaSource? = null
}

class TestEnvironment(
    scope: TestScope,
) : AcceptanceEnvironment {
    private val root = Files.createTempDirectory("tvlink-acceptance")

    override val filesDir: Path = Files.createDirectories(root.resolve("files"))
    override val cacheDir: Path = Files.createDirectories(root.resolve("cache"))
    override val picturesDir: Path = Files.createDirectories(root.resolve("pictures"))
    override val clock: Clock = VirtualClock(scope)
    override val dispatcher = StandardTestDispatcher(scope.testScheduler)
    override val network = FakeNetworkMonitor()
    override val lan = FakeLan()
    override val picker = FakeMediaPicker()
    override val appVersion = "2.0.0-test"

    override fun close() {
        root.toFile().deleteRecursively()
    }
}

/**
 * Runs [block] against a fresh app, then closes it. The app does not exist yet,
 * so every test stops at [createApp] with NotImplementedError.
 */
suspend fun TestScope.withAcceptanceApp(block: suspend TestScope.(AcceptanceEnvironment, TvLinkApp) -> Unit) {
    TestEnvironment(this).use { environment ->
        val app = createApp(environment)
        try {
            block(environment, app)
        } finally {
            app.close()
        }
    }
}

/** Advances virtual time by [millis] and runs everything scheduled up to that point. */
fun TestScope.advance(millis: Long) {
    advanceTimeBy(millis)
    runCurrent()
}

/**
 * Advances virtual time in small steps until [condition] holds. Fails deterministically
 * when the condition is never reached, instead of hanging on an infinite retry loop.
 */
fun TestScope.awaitCondition(
    timeoutMillis: Long = 60_000,
    condition: () -> Boolean,
) {
    val start = testScheduler.currentTime
    while (!condition()) {
        check(testScheduler.currentTime - start <= timeoutMillis) {
            "condition was not met within $timeoutMillis ms of virtual time"
        }
        advance(10)
    }
}

fun AcceptanceEnvironment.sendNetwork(event: NetworkEvent) {
    (network as FakeNetworkMonitor).emit(event)
}

fun Host.attempts(channel: Channel): Int = received.count { it == TvMessage.ConnectionAttempt(channel) }

/** Connects to a scripted TV and waits until the requested channels are ready. */
suspend fun TestScope.connect(
    app: TvLinkApp,
    env: AcceptanceEnvironment,
    ip: String = "192.168.1.20",
    idc: Boolean = true,
    ib: Boolean = true,
    configure: Host.() -> Unit = {},
): Host {
    val host = env.lan.addHost(ip, "TV")
    host.idcAvailable = idc
    host.ibAvailable = ib
    host.configure()
    app.start()
    app.connect(ip)
    if (idc) awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
    if (ib) awaitCondition { app.state.value.ib.phase == ChannelPhase.CONNECTED }
    return host
}

fun Host.modulePayloads(module: String? = null): List<TvMessage.ModulePayload> =
    received.filterIsInstance<TvMessage.ModulePayload>().filter { module == null || it.module == module }

fun AcceptanceEnvironment.historyFile(): Path = filesDir.resolve("history.properties")

fun AcceptanceEnvironment.readHistory(): Properties =
    Properties().apply {
        historyFile()
            .toFile()
            .takeIf { it.isFile }
            ?.inputStream()
            ?.use { load(it) }
    }

fun AcceptanceEnvironment.writeHistory(
    ip: String,
    name: String = "",
    model: String = "",
    uuid: String = "",
    mac: String = "",
    projectionPort: Int = 0,
) {
    val record =
        Properties().apply {
            setProperty("schema", "2")
            setProperty("ip", ip)
            setProperty("name", name)
            setProperty("model", model)
            setProperty("uuid", uuid)
            setProperty("mac", mac)
            setProperty("projectionPort", projectionPort.toString())
        }
    historyFile().toFile().outputStream().use { record.store(it, null) }
}
