package app.tvlink.acceptance

import app.tvlink.app.Screen.DevicePicker
import app.tvlink.app.Screen.Main
import app.tvlink.link.NetworkEvent.WifiChanged
import app.tvlink.link.NetworkEvent.WifiLost
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * S1 发现设备 / S2 手动 IP 连接 / S3 历史与冷启动 / S4 连接与通道状态 /
 * S5 掉线与重连 / S6 Wi-Fi 变化。
 */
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

    // ------------------------------------------------------------------ S5

    /** S5 掉线与重连：IDC 掉线后 5s、再 15s 重试，两次失败后放弃。 */
    @Test
    fun `S5 a dropped IDC retries after five then fifteen seconds and gives up`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                host.idcAvailable = false

                host.dropConnections()
                runCurrent()
                val droppedAt = testScheduler.currentTime
                assertEquals(ChannelPhase.RETRYING, app.state.value.idc.phase)
                assertEquals(droppedAt + 5_000, app.state.value.idc.retryAtMillis)

                advance(4_999)
                assertEquals(1, host.attempts(Channel.IDC))
                advance(1)
                assertEquals(2, host.attempts(Channel.IDC))
                assertEquals(droppedAt + 20_000, app.state.value.idc.retryAtMillis)

                advance(14_999)
                assertEquals(2, host.attempts(Channel.IDC))
                advance(1)
                assertEquals(3, host.attempts(Channel.IDC))
                assertEquals(ChannelPhase.UNAVAILABLE, app.state.value.idc.phase)
                assertEquals(ChannelFailure.RETRIES_EXHAUSTED, app.state.value.idc.failure)

                advance(30_000)
                assertEquals(3, host.attempts(Channel.IDC))
            }
        }

    /** S5 掉线与重连：IB 使用同一套有界重试。 */
    @Test
    fun `S5 a dropped IB uses the same bounded retry schedule`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.ib.phase == ChannelPhase.CONNECTED }
                host.ibAvailable = false

                host.dropConnections()
                runCurrent()
                val droppedAt = testScheduler.currentTime
                assertEquals(ChannelPhase.RETRYING, app.state.value.ib.phase)
                assertEquals(droppedAt + 5_000, app.state.value.ib.retryAtMillis)

                advance(5_000)
                assertEquals(2, host.attempts(Channel.IB))
                advance(15_000)
                assertEquals(3, host.attempts(Channel.IB))
                assertEquals(ChannelPhase.UNAVAILABLE, app.state.value.ib.phase)
            }
        }

    /** S5 掉线与重连：等待期手动重试立即执行，但不增加剩余次数。 */
    @Test
    fun `S5 a manual retry during the wait does not add budget`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                host.idcAvailable = false

                host.dropConnections()
                runCurrent()
                advance(1_000)
                app.retry(Channel.IDC, app.state.value.idc.selectionId)
                runCurrent()

                assertEquals(2, host.attempts(Channel.IDC))
                // The remaining second retry keeps its 15 s interval from the failure, not a new 5 s cycle.
                assertEquals(testScheduler.currentTime + 15_000, app.state.value.idc.retryAtMillis)
            }
        }

    /** S5 掉线与重连：不可用时手动重试开启一轮新的预算。 */
    @Test
    fun `S5 a manual retry when unavailable starts a fresh budget`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                host.idcAvailable = false
                host.dropConnections()
                advance(20_000)
                assertEquals(ChannelPhase.UNAVAILABLE, app.state.value.idc.phase)
                assertEquals(3, host.attempts(Channel.IDC))

                app.retry(Channel.IDC, app.state.value.idc.selectionId)
                runCurrent()

                assertEquals(4, host.attempts(Channel.IDC))
                assertEquals(testScheduler.currentTime + 5_000, app.state.value.idc.retryAtMillis)
            }
        }

    /** S5 掉线与重连：断开取消已安排的重试。 */
    @Test
    fun `S5 disconnecting cancels the scheduled retry`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                host.idcAvailable = false
                host.dropConnections()
                runCurrent()
                val attempts = host.attempts(Channel.IDC)

                app.disconnect()
                advance(30_000)

                assertEquals(attempts, host.attempts(Channel.IDC))
            }
        }

    // ------------------------------------------------------------------ S6

    /** S6 Wi-Fi 变化：断开、回设备页、提示并自动重扫，历史保留。 */
    @Test
    fun `S6 a Wi-Fi loss disconnects rescans and keeps history`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "TV")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }

                env.sendNetwork(WifiLost)
                runCurrent()

                assertEquals(DevicePicker, app.state.value.screen)
                assertTrue(app.state.value.searching)
                assertEquals(
                    "192.168.1.20",
                    app.state.value.history
                        ?.ip,
                )
                assertTrue(
                    app.state.value.notices
                        .any { it.text.contains("Wi-Fi") },
                )
            }
        }

    /** S6 Wi-Fi 变化：启动前的变化取消本轮历史恢复。 */
    @Test
    fun `S6 a Wi-Fi change before start cancels the history restore`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.writeHistory("192.168.1.20")
                val host = env.lan.addHost("192.168.1.20", "TV")
                env.sendNetwork(WifiChanged("another-network"))

                app.start()
                advance(5_000)

                assertTrue(host.received.none { it is TvMessage.ConnectionAttempt })
            }
        }
}
