package app.tvlink.acceptance

import app.tvlink.app.PlatformServices
import app.tvlink.app.Screen.DevicePicker
import app.tvlink.app.Screen.Main
import app.tvlink.app.createApp as createProductApp
import app.tvlink.link.ConnectionPorts
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * S1 发现设备 / S2 手动 IP 连接 / S3 历史与冷启动 / S4 连接与通道状态 / S5 掉线与重连。
 * S6 Wi-Fi 变化见 [WifiAcceptanceTest]。
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // 连接场景全集共用同一回环夹具，按场景分节而非拆类。
class ConnectionAcceptanceTest {
    // ------------------------------------------------------------------ S1

    /** S1 发现设备：搜索列出局域网中的设备，结束后给出结果状态。 */
    @Test
    fun `S1 searching lists the devices found on the LAN`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "客厅电视")
                app.start()

                app.searchDevices()

                assertTrue(app.state.value.searching)
                advance(35_000)
                val snapshot = app.state.value
                assertFalse(snapshot.searching)
                assertEquals(listOf("192.168.1.20"), snapshot.devices.map { it.ip })
                assertEquals("客厅电视", snapshot.devices.single().name)
            }
        }

    /** S1 发现设备：停止搜索后已显示的设备卡片仍可点击。 */
    @Test
    fun `S1 stopping a search keeps already found cards`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.searchDevices()
                awaitCondition {
                    app.state.value.devices
                        .isNotEmpty()
                }

                app.stopSearch()

                assertFalse(app.state.value.searching)
                assertEquals(1, app.state.value.devices.size)
            }
        }

    /** S1 发现设备：mDNS 失败不阻止子网扫描，并给出非阻塞提示。 */
    @Test
    fun `S1 mDNS failure falls back to the subnet scan with a notice`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.mdnsResponds = false
                env.lan.addHost("192.168.1.20", "TV")
                app.start()

                app.searchDevices()
                advance(35_000)

                assertEquals(1, app.state.value.devices.size)
                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("mDNS") },
                )
            }
        }

    /** S1 发现设备：再次搜索时清空旧列表。 */
    @Test
    fun `S1 a new search clears the previous results`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.searchDevices()
                advance(35_000)
                assertEquals(1, app.state.value.devices.size)

                env.lan.clearHosts()
                app.searchDevices()

                assertTrue(
                    app.state.value.devices
                        .isEmpty(),
                )
                advance(35_000)
                assertTrue(
                    app.state.value.devices
                        .isEmpty(),
                )
            }
        }

    /** S1 发现设备：IDC 与 mDNS 都不可用时，仍能通过 IB 探测发现并标注“遥控扫描”。 */
    @Test
    fun `S1 an IB only TV is discovered and marked as remote scan`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "")
                host.idcAvailable = false
                host.ibAvailable = true
                env.lan.mdnsResponds = false
                app.start()

                app.searchDevices()
                advance(35_000)

                val device =
                    app.state.value.devices
                        .single()
                assertEquals(DeviceSource.IB_SCAN, device.source)
                assertEquals("未命名设备", device.title)
                assertEquals("遥控扫描", device.badge)
            }
        }

    // ------------------------------------------------------------------ S2

    /** S2 手动 IP 连接：非法地址就地报错，不发起连接。 */
    @Test
    fun `S2 an invalid manual address is rejected inline without connecting`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                app.start()

                app.connect("living-room-tv.local")

                assertNotNull(app.state.value.manualInputError)
                assertTrue(host.received.isEmpty())
            }
        }

    /** S2 手动 IP 连接：合法地址走正常连接；没有名称时用 IP 作为显示名。 */
    @Test
    fun `S2 a valid manual address connects and falls back to the IP as name`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "")
                app.start()

                app.connect("192.168.1.20")

                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                assertEquals("192.168.1.20", app.state.value.settings.deviceName)
            }
        }

    // ------------------------------------------------------------------ S3

    /** S3 历史与冷启动：成功连接后保存唯一一条 schema 2 记录。 */
    @Test
    fun `S3 a successful connection stores exactly one schema 2 record`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()

                app.connect("192.168.1.20")

                awaitCondition { env.readHistory().getProperty("ip") != null }
                val record = env.readHistory()
                assertEquals("2", record.getProperty("schema"))
                assertEquals("192.168.1.20", record.getProperty("ip"))
            }
        }

    /** S3 历史与冷启动：连接新电视替换旧记录。 */
    @Test
    fun `S3 connecting a new TV replaces the old record`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV A")
                env.lan.addHost("192.168.1.21", "TV B")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { env.readHistory().getProperty("ip") == "192.168.1.20" }

                app.disconnect()
                app.connect("192.168.1.21")

                awaitCondition { env.readHistory().getProperty("ip") == "192.168.1.21" }
                assertFalse(
                    env
                        .historyFile()
                        .toFile()
                        .readText()
                        .contains("192.168.1.20"),
                )
            }
        }

    /** S3 历史与冷启动：冷启动自动恢复保存的目标。 */
    @Test
    fun `S3 cold start restores the stored target`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.writeHistory("192.168.1.20", name = "客厅电视")
                env.lan.addHost("192.168.1.20", "客厅电视")

                app.start()

                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                assertEquals(
                    "192.168.1.20",
                    app.state.value.history
                        ?.ip,
                )
            }
        }

    /** S3 历史与冷启动：保存失败提示，但不阻断当前连接。 */
    @Test
    fun `S3 a failed history save is reported without blocking the connection`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { env.readHistory().getProperty("ip") == "192.168.1.20" }
                app.disconnect()

                // Make the history location unwritable: a regular file where the app expects a directory.
                env.filesDir.toFile().deleteRecursively()
                Files.writeString(env.filesDir, "not a directory")
                app.connect("192.168.1.20")

                awaitCondition {
                    app.state.value.notices
                        .any { it.text == "设备历史尚未保存，下次启动可能需要重新选择" }
                }
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
            }
        }

    /** S3 历史与冷启动：忘记历史后记录清空。 */
    @Test
    fun `S3 forgetting history clears the record`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.writeHistory("192.168.1.20")
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }

                app.forgetHistory()
                awaitCondition { env.readHistory().stringPropertyNames() == setOf("schema") }

                assertNull(app.state.value.history)
                val record = env.readHistory()
                assertEquals("2", record.getProperty("schema"))
                assertNull(record.getProperty("ip"))
                assertTrue(env.historyFile().toFile().isFile)
            }
        }

    /** S3 历史与冷启动：断开连接保留历史。 */
    @Test
    fun `S3 disconnecting keeps the history`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { env.readHistory().getProperty("ip") == "192.168.1.20" }

                app.disconnect()
                advance(100)

                assertEquals("192.168.1.20", env.readHistory().getProperty("ip"))
                assertEquals(DevicePicker, app.state.value.screen)
            }
        }

    // ------------------------------------------------------------------ S4

    /** S4 连接与通道状态：IDC 与 IB 独立并行连接。 */
    @Test
    fun `S4 IDC and IB connect independently`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()

                app.connect("192.168.1.20")

                awaitCondition {
                    app.state.value.idc.phase == ChannelPhase.CONNECTED &&
                        app.state.value.ib.phase == ChannelPhase.CONNECTED
                }
                assertEquals(Main(Tab.REMOTE), app.state.value.screen)
            }
        }

    /** S4 连接与通道状态：首次连接失败不自动重试。 */
    @Test
    fun `S4 a first connection failure is not retried automatically`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                host.idcAvailable = false
                host.ibAvailable = false
                app.start()
                app.connect("192.168.1.20")
                awaitCondition {
                    app.state.value.idc.phase == ChannelPhase.UNAVAILABLE &&
                        app.state.value.ib.phase == ChannelPhase.UNAVAILABLE
                }
                assertEquals(ChannelFailure.FIRST_CONNECT_FAILED, app.state.value.idc.failure)
                assertEquals(ChannelFailure.FIRST_CONNECT_FAILED, app.state.value.ib.failure)
                val idcAttempts = host.attempts(Channel.IDC)
                val ibAttempts = host.attempts(Channel.IB)

                advance(60_000)

                assertEquals(idcAttempts, host.attempts(Channel.IDC))
                assertEquals(ibAttempts, host.attempts(Channel.IB))
            }
        }

    /** S4 连接与通道状态：只有 IB 成功时遥控仍可用，IDC 页面不可用。 */
    @Test
    fun `S4 IB only keeps the remote usable`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                host.idcAvailable = false
                app.start()

                app.connect("192.168.1.20")

                awaitCondition {
                    app.state.value.ib.phase == ChannelPhase.CONNECTED &&
                        app.state.value.idc.phase == ChannelPhase.UNAVAILABLE
                }
                assertEquals(Main(Tab.REMOTE), app.state.value.screen)
                assertTrue(app.state.value.remote.ibReady)
                assertEquals(AppsReadiness.NO_CONNECTION, app.state.value.apps.readiness)
            }
        }

    /** S4 连接与通道状态：断开后重试旧选台给出提示。 */
    @Test
    fun `S4 retrying after a disconnect reports a stale selection`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                val selectionId = app.state.value.idc.selectionId
                app.disconnect()

                app.retry(Channel.IDC, selectionId)

                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("设备已切换") },
                )
            }
        }

    /** C9 设备页：双通道首连均失败时留在设备页，并按原 selectionId 单通道重试；旧 id 被拒。 */
    @Test
    fun `S4 dual first-connect failure stays on the device page and retries one channel`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                host.idcAvailable = false
                host.ibAvailable = false
                app.start()
                app.connect("192.168.1.20")
                awaitCondition {
                    app.state.value.idc.phase == ChannelPhase.UNAVAILABLE &&
                        app.state.value.ib.phase == ChannelPhase.UNAVAILABLE
                }
                assertEquals(DevicePicker, app.state.value.screen)
                assertEquals(ChannelFailure.FIRST_CONNECT_FAILED, app.state.value.idc.failure)
                assertEquals(ChannelFailure.FIRST_CONNECT_FAILED, app.state.value.ib.failure)
                val selectionId = app.state.value.idc.selectionId
                assertEquals(selectionId, app.state.value.ib.selectionId)
                assertTrue(selectionId != 0L)

                app.retry(Channel.IDC, selectionId + 99)
                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("设备已切换") },
                )

                host.ibAvailable = true
                app.retry(Channel.IB, selectionId)
                awaitCondition { app.state.value.ib.phase == ChannelPhase.CONNECTED }
                assertEquals(Main(Tab.REMOTE), app.state.value.screen)
            }
        }

    /** C9 手动 IP：选台前先停止正在进行的发现搜索（与点击候选一致）。 */
    @Test
    fun `S2 a manual IP connection stops an ongoing search`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.searchDevices()
                assertTrue(app.state.value.searching)

                app.connect("192.168.1.20")
                assertFalse(app.state.value.searching)
            }
        }

    /** C9 IB-only：遥控按键仍经 IB 送达，IDC 依赖在产品层报告不可用且无投屏会话。 */
    @Test
    fun `S4 IB-only remote sends keys while IDC pages report unavailable`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, idc = false)
                awaitCondition { app.state.value.idc.phase == ChannelPhase.UNAVAILABLE }
                assertEquals(Main(Tab.REMOTE), app.state.value.screen)

                app.keyDown(RemoteKey.UP)
                app.keyUp(RemoteKey.UP)
                advance(100)
                val keys = host.received.filterIsInstance<TvMessage.Key>()
                assertEquals(
                    listOf(
                        TvMessage.Key(Channel.IB, 103, true),
                        TvMessage.Key(Channel.IB, 103, false),
                    ),
                    keys,
                )

                app.queryProperty("ro.product.model")
                advance(10)
                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("电视控制通道不可用") },
                )
                assertNull(app.state.value.cast.title)
            }
        }

    // ------------------------------------------------------------------ S5

    @Test
    fun `S5 a dropped IDC retries after five then fifteen seconds and gives up`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.idcAvailable = false
                tv.dropConnection(Channel.IDC)

                verifyRetrySchedule(app, tv, Channel.IDC, attemptsAtStart = 1)
                assertEquals(ChannelPhase.CONNECTED, app.state.value.ib.phase)
                assertTrue(app.state.value.remote.ibReady)
            }
        }

    @Test
    fun `S5 a dropped IB uses the same bounded retry schedule`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.ibAvailable = false
                tv.dropConnection(Channel.IB)

                verifyRetrySchedule(app, tv, Channel.IB, attemptsAtStart = 1)
                assertEquals(ChannelPhase.CONNECTED, app.state.value.idc.phase)
                assertFalse(app.state.value.remote.ibReady)
            }
        }

    @Test
    fun `S5 a manual retry during the wait does not add budget`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.idcAvailable = false
                tv.dropConnection(Channel.IDC)
                awaitRetryAt(app, Channel.IDC, 5_000)

                advance(1_000)
                app.retry(Channel.IDC, app.state.value.idc.selectionId)
                awaitRetryAt(app, Channel.IDC, 16_000)
                assertEquals(2, tv.attempts(Channel.IDC))

                advance(14_999)
                assertEquals(2, tv.attempts(Channel.IDC))
                advance(1)
                awaitExhausted(app, Channel.IDC)
                advance(30_000)
                assertEquals(3, tv.attempts(Channel.IDC))
            }
        }

    @Test
    fun `S5 a manual retry when unavailable starts a fresh budget`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.idcAvailable = false
                tv.dropConnection(Channel.IDC)
                verifyRetrySchedule(app, tv, Channel.IDC, attemptsAtStart = 1)
                val firstError =
                    app.state.value.notices
                        .single()
                app.acknowledgeNotice(firstError.id)

                app.retry(Channel.IDC, app.state.value.idc.selectionId)

                verifyRetrySchedule(app, tv, Channel.IDC, attemptsAtStart = 4)
                val nextError =
                    app.state.value.notices
                        .single()
                assertTrue(nextError.id > firstError.id)
            }
        }

    @Test
    fun `S5 an acknowledged exhaustion error stays dismissed when the other lane changes`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.idcAvailable = false
                tv.dropConnection(Channel.IDC)
                verifyRetrySchedule(app, tv, Channel.IDC, attemptsAtStart = 1)
                val error =
                    app.state.value.notices
                        .single()
                app.acknowledgeNotice(error.id)

                tv.dropConnection(Channel.IB)
                awaitRetryAt(app, Channel.IB, testScheduler.currentTime + 5_000)
                advance(5_000)
                awaitSocketEvent { app.state.value.ib.phase == ChannelPhase.CONNECTED }

                assertEquals(ChannelFailure.RETRIES_EXHAUSTED, app.state.value.idc.failure)
                assertTrue(
                    app.state.value.notices
                        .isEmpty(),
                )
            }
        }

    @Test
    fun `S5 a manual retry while the handshake is in flight reports busy`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.dropConnection(Channel.IDC)
                awaitRetryAt(app, Channel.IDC, 5_000)
                val login = CountDownLatch(1)
                tv.idcLoginGate = login
                try {
                    advance(5_000)
                    awaitSocketEvent { tv.attempts(Channel.IDC) == 2 }

                    app.retry(Channel.IDC, app.state.value.idc.selectionId)

                    assertEquals(ChannelPhase.RETRYING, app.state.value.idc.phase)
                    assertNull(app.state.value.idc.retryAtMillis)
                    val notices = app.state.value.notices
                    assertEquals("连接正在进行，请稍候", notices.first().text)
                } finally {
                    login.countDown()
                }
                awaitSocketEvent { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                assertEquals(2, tv.attempts(Channel.IDC))
            }
        }

    @Test
    fun `S5 a successful retry restores the lane and resets its budget`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.ibAvailable = false
                tv.dropConnection(Channel.IB)
                awaitRetryAt(app, Channel.IB, 5_000)
                advance(5_000)
                awaitRetryAt(app, Channel.IB, 20_000)
                tv.ibAvailable = true

                advance(15_000)
                awaitSocketEvent { app.state.value.ib.phase == ChannelPhase.CONNECTED }
                assertNull(app.state.value.ib.retryAtMillis)
                assertNull(app.state.value.ib.failure)
                assertTrue(app.state.value.remote.ibReady)

                tv.dropConnection(Channel.IB)
                awaitRetryAt(app, Channel.IB, 25_000)
                assertEquals(3, tv.attempts(Channel.IB))
            }
        }

    @Test
    fun `S5 disconnecting cancels the scheduled retry`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.dropConnections()
                awaitRetryAt(app, Channel.IDC, 5_000)
                awaitRetryAt(app, Channel.IB, 5_000)

                app.disconnect()
                advance(30_000)

                assertEquals(1, tv.attempts(Channel.IDC))
                assertEquals(1, tv.attempts(Channel.IB))
                assertEquals(DevicePicker, app.state.value.screen)
            }
        }

    @Test
    fun `S5 switching targets revokes both retries and rejects a stale manual retry`() =
        runTest {
            withConnectedTv { app, tv ->
                val previous = app.state.value.idc.selectionId
                tv.dropConnections()
                awaitRetryAt(app, Channel.IDC, 5_000)
                awaitRetryAt(app, Channel.IB, 5_000)

                app.connect("127.0.0.2")
                awaitSocketEvent {
                    app.state.value.idc.phase == ChannelPhase.CONNECTED &&
                        app.state.value.ib.phase == ChannelPhase.CONNECTED
                }
                app.retry(Channel.IDC, previous)
                advance(30_000)

                assertEquals("127.0.0.2", app.state.value.settings.ip)
                assertEquals(2, tv.attempts(Channel.IDC))
                assertEquals(2, tv.attempts(Channel.IB))
                val notices = app.state.value.notices
                assertEquals("设备已切换，请重试", notices.first().text)
            }
        }

    @Test
    fun `S5 closing revokes both retries before waiting for settlement`() =
        runTest {
            withConnectedTv { app, tv ->
                tv.dropConnections()
                awaitRetryAt(app, Channel.IDC, 5_000)
                awaitRetryAt(app, Channel.IB, 5_000)

                assertTrue(app.close().closed)
                advance(30_000)

                assertEquals(1, tv.attempts(Channel.IDC))
                assertEquals(1, tv.attempts(Channel.IB))
            }
        }

    private suspend fun TestScope.withConnectedTv(block: suspend TestScope.(TvLinkApp, FakeHost) -> Unit) {
        TestEnvironment(this).use { env ->
            val tv = env.lan.addHost("127.0.0.1", "TV")
            val app =
                createProductApp(
                    object : PlatformServices {
                        override val clock = env.clock
                        override val discoveryInput = LanDiscoveryInput(env.lan, env.dispatcher)
                        override val wifiObservations = env.network.events
                        override val dispatcher = env.dispatcher
                        override val historyStorage = FileHistoryStorage(env.historyFile())
                        override val ports = ConnectionPorts(idc = tv.idcPort, ib = tv.ibPort)
                    },
                )
            try {
                app.start()
                app.connect(tv.ip)
                awaitSocketEvent {
                    app.state.value.idc.phase == ChannelPhase.CONNECTED &&
                        app.state.value.ib.phase == ChannelPhase.CONNECTED
                }
                block(app, tv)
            } finally {
                app.close()
            }
        }
    }

    private fun TestScope.verifyRetrySchedule(
        app: TvLinkApp,
        tv: FakeHost,
        channel: Channel,
        attemptsAtStart: Int,
    ) {
        val startedAt = testScheduler.currentTime
        awaitRetryAt(app, channel, startedAt + 5_000)
        assertEquals(attemptsAtStart, tv.attempts(channel))

        advance(4_999)
        assertEquals(attemptsAtStart, tv.attempts(channel))
        assertEquals(startedAt + 5_000, app.channel(channel).retryAtMillis)
        advance(1)
        awaitRetryAt(app, channel, startedAt + 20_000)
        assertEquals(attemptsAtStart + 1, tv.attempts(channel))

        advance(14_999)
        assertEquals(attemptsAtStart + 1, tv.attempts(channel))
        assertEquals(startedAt + 20_000, app.channel(channel).retryAtMillis)
        advance(1)
        awaitExhausted(app, channel)
        assertEquals(attemptsAtStart + 2, tv.attempts(channel))

        advance(30_000)
        assertEquals(attemptsAtStart + 2, tv.attempts(channel))
    }

    private fun TestScope.awaitRetryAt(
        app: TvLinkApp,
        channel: Channel,
        deadline: Long,
    ) {
        awaitSocketEvent {
            val retryAt = app.channel(channel).retryAtMillis
            retryAt != null && retryAt > testScheduler.currentTime
        }
        val view = app.channel(channel)
        assertEquals(ChannelPhase.RETRYING, view.phase)
        assertEquals(deadline, view.retryAtMillis)
        assertNull(view.failure)
    }

    private fun TestScope.awaitExhausted(
        app: TvLinkApp,
        channel: Channel,
    ) {
        awaitSocketEvent { app.channel(channel).phase == ChannelPhase.UNAVAILABLE }
        assertEquals(ChannelFailure.RETRIES_EXHAUSTED, app.channel(channel).failure)
        assertNull(app.channel(channel).retryAtMillis)
        val name = if (channel == Channel.IDC) "电视控制通道" else "遥控通道"
        val notices = app.state.value.notices
        assertTrue(
            notices.any { it.severity == Severity.ERROR && it.text == "${name}重试失败，请手动重试" },
            "Missing retry exhaustion error: $notices",
        )
    }

    private fun TvLinkApp.channel(channel: Channel): ChannelView =
        if (channel == Channel.IDC) state.value.idc else state.value.ib

    private fun TestScope.awaitSocketEvent(condition: () -> Boolean) {
        // Let the socket threads report their outcome without spending any of the retry budget.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Loopback TV outcome was not published" }
            runCurrent()
            LockSupport.parkNanos(1_000_000)
        }
    }
}
