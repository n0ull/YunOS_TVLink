@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.acceptance

import app.tvlink.app.ChannelPhase
import app.tvlink.app.DeviceTarget
import app.tvlink.app.HistoryRead
import app.tvlink.app.HistoryStorage
import app.tvlink.app.MorePage
import app.tvlink.app.Screen.DevicePicker
import app.tvlink.app.Screen.Main
import app.tvlink.app.Severity
import app.tvlink.app.Tab
import app.tvlink.app.createApp
import app.tvlink.app.historyFailureMessage
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class HistoryAcceptanceTest {
    @Test
    fun `S3 upgrading ignores both old history sources and leaves their data intact`() =
        runTest {
            TestEnvironment(this).use { env ->
                val preferences = env.writeOldPreferences("127.0.0.2")
                val oldFile = "schema=1\nip=127.0.0.1\nname=Old TV\n"
                Files.writeString(env.historyFile(), oldFile)
                val oldTv = env.lan.addHost("127.0.0.1", "Old TV")
                val preferenceTv = env.lan.addHost("127.0.0.2", "Preference TV")
                assertEquals(LegacyRead.Found("127.0.0.1"), readAsLegacy(env, preferences))
                val originalPreferences = Files.readString(preferences)

                val upgraded = createApp(env.platformServices())
                try {
                    upgraded.start()
                    runCurrent()
                    assertNull(upgraded.state.value.history)
                    assertEquals(DevicePicker, upgraded.state.value.screen)
                    assertEquals(ChannelPhase.IDLE, upgraded.state.value.idc.phase)
                    assertEquals(ChannelPhase.IDLE, upgraded.state.value.ib.phase)
                    assertEquals(oldFile, Files.readString(env.historyFile()))
                    assertTrue(oldTv.received.isEmpty())
                    assertTrue(preferenceTv.received.isEmpty())
                } finally {
                    assertTrue(upgraded.close().closed)
                }
                assertEquals(oldFile, Files.readString(env.historyFile()))
                assertEquals(originalPreferences, Files.readString(preferences))
            }
        }

    @Test
    fun `S3 startup with only the old preference does not import it`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "Preference TV")
                val preferences = env.writeOldPreferences(host.ip)
                assertEquals(LegacyRead.Found(host.ip), readAsLegacy(env, preferences))

                app.start()
                runCurrent()

                assertNull(app.state.value.history)
                assertEquals(DevicePicker, app.state.value.screen)
                assertEquals(ChannelPhase.IDLE, app.state.value.idc.phase)
                assertEquals(ChannelPhase.IDLE, app.state.value.ib.phase)
                assertTrue(host.received.isEmpty())
                assertFalse(Files.exists(env.historyFile()))
            }
        }

    @Test
    fun `S3 first save and forget both keep the old reader from falling back`() =
        runTest {
            TestEnvironment(this).use { env ->
                val preferences = env.writeOldPreferences("127.0.0.2")
                val originalPreferences = Files.readString(preferences)
                Files.writeString(env.historyFile(), "schema=1\nip=127.0.0.2\n")
                val host = env.lan.addHost("127.0.0.1", "New TV")
                val oldTv = env.lan.addHost("127.0.0.2", "Old TV")
                val app = createApp(env.platformServices())
                try {
                    app.start()
                    runCurrent()
                    assertEquals(LegacyRead.Found(oldTv.ip), readAsLegacy(env, preferences))

                    app.connect(host.ip)
                    awaitCondition { env.readHistory().getProperty("ip") == host.ip }
                    assertEquals("2", env.readHistory().getProperty("schema"))
                    assertEquals(LegacyRead.Unsupported, readAsLegacy(env, preferences))

                    app.openMore(MorePage.SETTINGS)
                    val shownHistory = app.state.value.history
                    assertEquals(host.ip, shownHistory?.ip)
                    app.forgetHistory()
                    awaitCondition { env.readHistory().stringPropertyNames() == setOf("schema") }
                    assertNull(app.state.value.history)
                    assertEquals(Main(Tab.MORE, MorePage.SETTINGS), app.state.value.screen)
                    assertEquals("2", env.readHistory().getProperty("schema"))
                } finally {
                    assertTrue(app.close().closed)
                }
                assertTrue(Files.isRegularFile(env.historyFile()))
                assertEquals(LegacyRead.Unsupported, readAsLegacy(env, preferences))
                assertEquals(originalPreferences, Files.readString(preferences))

                val attempts = host.received.size
                val restarted = createApp(env.platformServices())
                try {
                    restarted.start()
                    runCurrent()
                    assertNull(restarted.state.value.history)
                    assertEquals(DevicePicker, restarted.state.value.screen)
                    assertEquals(ChannelPhase.IDLE, restarted.state.value.idc.phase)
                    assertEquals(ChannelPhase.IDLE, restarted.state.value.ib.phase)
                    assertEquals(attempts, host.received.size)
                    assertTrue(oldTv.received.isEmpty())
                } finally {
                    assertTrue(restarted.close().closed)
                }
            }
        }

    @Test
    fun `S3 IDC enriches the IB history for the same selection while settings stay open`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host =
                    env.lan.addHost("127.0.0.1", "客厅电视").apply {
                        model = "YunOS TV"
                        uuid = "tv-42"
                        projectionPort = 13521
                    }
                val login = CountDownLatch(1)
                host.idcLoginGate = login
                try {
                    app.start()
                    app.connect(host.ip)
                    awaitCondition { env.readHistory().getProperty("ip") == host.ip }
                    assertEquals(ChannelPhase.CONNECTED, app.state.value.ib.phase)
                    assertEquals(ChannelPhase.CONNECTING, app.state.value.idc.phase)
                    assertEquals("0", env.readHistory().getProperty("projectionPort"))
                    assertEquals("", env.readHistory().getProperty("uuid"))
                    val selectionId = app.state.value.idc.selectionId
                    app.openMore(MorePage.SETTINGS)

                    login.countDown()

                    awaitCondition { env.readHistory().getProperty("uuid") == "tv-42" }
                    assertEquals(selectionId, app.state.value.idc.selectionId)
                    assertEquals(Main(Tab.MORE, MorePage.SETTINGS), app.state.value.screen)
                    val enriched = DeviceTarget(host.ip, "客厅电视", "YunOS TV", "tv-42", projectionPort = 13521)
                    assertEquals(enriched, app.state.value.history)
                    val record = env.readHistory()
                    assertEquals(host.name, record.getProperty("name"))
                    assertEquals(host.model, record.getProperty("model"))
                    assertEquals("13521", record.getProperty("projectionPort"))
                    assertFalse(record.containsKey("ibVer"))
                    assertFalse(record.containsKey("ibSid"))
                } finally {
                    login.countDown()
                }
            }
        }

    @Test
    fun `S3 forgetting an IB history discards the same selection's late IDC metadata`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                val login = CountDownLatch(1)
                host.idcLoginGate = login
                try {
                    app.start()
                    app.connect(host.ip)
                    awaitCondition { env.readHistory().getProperty("ip") == host.ip }
                    val selectionId = app.state.value.idc.selectionId
                    app.forgetHistory()
                    awaitCondition { env.readHistory().stringPropertyNames() == setOf("schema") }

                    login.countDown()

                    awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                    assertEquals(selectionId, app.state.value.idc.selectionId)
                    assertNull(app.state.value.history)
                    val record = env.readHistory()
                    assertEquals(setOf("schema"), record.stringPropertyNames())
                    assertEquals("2", record.getProperty("schema"))

                    app.disconnect()
                    app.connect(host.ip)
                    awaitCondition { env.readHistory().getProperty("ip") == host.ip }
                    assertTrue(app.state.value.idc.selectionId > selectionId)
                } finally {
                    login.countDown()
                }
            }
        }

    @Test
    fun `S3 a delayed history read cannot override a manual choice`() =
        runTest {
            TestEnvironment(this).use { env ->
                val oldTv = env.lan.addHost("127.0.0.1", "Old TV")
                val newTv = env.lan.addHost("127.0.0.2", "New TV")
                env.writeHistory(oldTv.ip)
                val file = FileHistoryStorage(env.historyFile())
                val finishRead = CompletableDeferred<Unit>()
                val storage =
                    object : HistoryStorage by file {
                        override suspend fun load(): HistoryRead {
                            finishRead.await()
                            return file.load()
                        }
                    }
                val login = CountDownLatch(1)
                newTv.ibAvailable = false
                newTv.idcLoginGate = login
                val app = createApp(env.platformServices(storage))
                try {
                    app.start()
                    runCurrent()
                    app.connect(newTv.ip)
                    val selectionId = app.state.value.idc.selectionId

                    finishRead.complete(Unit)
                    runCurrent()

                    val beforeLogin = app.state.value
                    assertEquals(oldTv.ip, beforeLogin.history?.ip)
                    assertEquals(newTv.ip, beforeLogin.settings.ip)
                    assertEquals(selectionId, beforeLogin.idc.selectionId)
                    assertTrue(oldTv.received.isEmpty())
                    login.countDown()
                    awaitCondition { env.readHistory().getProperty("ip") == newTv.ip }
                    val afterLogin = app.state.value.history
                    assertEquals(newTv.ip, afterLogin?.ip)
                } finally {
                    finishRead.complete(Unit)
                    login.countDown()
                    app.close()
                }
            }
        }

    @Test
    fun `S3 corrupt history produces one notice and the next success replaces it`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                Files.writeString(env.historyFile(), "schema=2\nip=${host.ip}\nname=\\uZZZZ")

                app.start()
                runCurrent()
                val notices = app.state.value.notices
                val notice = notices.single()
                assertEquals(Severity.ERROR, notice.severity)
                assertTrue(notice.text.contains("无法读取设备历史"))
                assertNull(app.state.value.history)
                assertTrue(host.received.isEmpty())
                app.acknowledgeNotice(notice.id)
                app.start()
                runCurrent()
                val remaining = app.state.value.notices
                assertTrue(remaining.isEmpty())

                app.connect(host.ip)
                awaitCondition {
                    val saved = app.state.value.history
                    saved?.ip == host.ip
                }
                // Wait for the replacement before parsing the external file again.
                awaitCondition { !Files.readString(env.historyFile()).contains("\\uZZZZ") }
                assertEquals(host.ip, env.readHistory().getProperty("ip"))
            }
        }

    @Test
    fun `S16 close waits for the latest history write including a pending forget`() =
        runTest {
            TestEnvironment(this).use { env ->
                val firstWrite = CompletableDeferred<Boolean>()
                val file = FileHistoryStorage(env.historyFile())
                val storage =
                    object : HistoryStorage by file {
                        var attempts = 0
                            private set

                        override suspend fun replace(target: DeviceTarget?): Boolean {
                            attempts++
                            return if (attempts == 1) firstWrite.await() else file.replace(target)
                        }
                    }
                val app = createApp(env.platformServices(storage))
                try {
                    val host = env.lan.addHost("127.0.0.1", "TV")
                    app.start()
                    app.connect(host.ip)
                    awaitCondition { storage.attempts == 1 }
                    app.forgetHistory()
                    val closing = async { app.close() }
                    runCurrent()
                    assertTrue(app.state.value.closing)
                    assertFalse(closing.isCompleted)

                    firstWrite.complete(false)
                    awaitCondition { closing.isCompleted }

                    assertTrue(closing.await().closed)
                    assertEquals(2, storage.attempts)
                    val record = env.readHistory()
                    assertEquals(setOf("schema"), record.stringPropertyNames())
                    assertEquals("2", record.getProperty("schema"))
                } finally {
                    firstWrite.complete(false)
                    app.close()
                }
            }
        }

    @Test
    fun `S16 the shared five second deadline reports an unfinished history write`() =
        runTest {
            TestEnvironment(this).use { env ->
                val writeStarted = CompletableDeferred<Unit>()
                val file = FileHistoryStorage(env.historyFile())
                val finishWrite = CompletableDeferred<Boolean>()
                val storage =
                    object : HistoryStorage by file {
                        override suspend fun replace(target: DeviceTarget?): Boolean {
                            writeStarted.complete(Unit)
                            return finishWrite.await()
                        }
                    }
                val app = createApp(env.platformServices(storage))
                try {
                    val host = env.lan.addHost("127.0.0.1", "TV")
                    app.start()
                    app.connect(host.ip)
                    awaitCondition { writeStarted.isCompleted }
                    val closing = async { app.close() }
                    runCurrent()
                    advance(4999)
                    assertFalse(closing.isCompleted)
                    advance(1)

                    assertTrue(closing.isCompleted)
                    val report = closing.await()
                    assertFalse(report.closed)
                    assertEquals("HistoryPersistence", report.failedOwner)
                    assertTrue(report.unsettled >= 1)
                    assertNotNull(report.historyFailureMessage)
                    finishWrite.complete(true)
                    runCurrent()
                    assertEquals(report, app.close())
                } finally {
                    finishWrite.complete(false)
                    app.close()
                }
            }
        }
}

private sealed interface LegacyRead {
    data class Found(
        val ip: String,
    ) : LegacyRead

    data object Unsupported : LegacyRead
}

private fun TestEnvironment.writeOldPreferences(ip: String): Path {
    val directory = Files.createDirectories(filesDir.resolveSibling("shared_prefs"))
    val path = directory.resolve("device-history.xml")
    return Files.writeString(path, """<map><string name="last.ip">$ip</string></map>""")
}

private fun readAsLegacy(
    env: TestEnvironment,
    preferences: Path,
): LegacyRead {
    // The old reader checks schema 1 whenever the file exists. Only absence can reach preferences.
    if (Files.notExists(env.historyFile())) {
        val xml = Files.readString(preferences)
        val savedIp = xml.substringAfter("""<string name="last.ip">""").substringBefore("</string>")
        return LegacyRead.Found(savedIp)
    }
    val properties = env.readHistory()
    return if (properties.getProperty("schema") == "1") {
        LegacyRead.Found(properties.getProperty("ip"))
    } else {
        LegacyRead.Unsupported
    }
}
