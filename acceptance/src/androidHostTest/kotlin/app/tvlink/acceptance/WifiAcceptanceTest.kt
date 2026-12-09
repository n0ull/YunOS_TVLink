// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.acceptance

import app.tvlink.app.Channel
import app.tvlink.app.ChannelPhase
import app.tvlink.app.Screen.DevicePicker
import app.tvlink.app.Screen.Main
import app.tvlink.app.Tab
import app.tvlink.app.WifiIdentity
import app.tvlink.app.WifiObservation.Available
import app.tvlink.app.WifiObservation.Lost
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * S6 Wi-Fi 变化：断开、提示与重扫；同网络重复观测保留扫描/连接；
 * 地址与前缀相同且 SSID 缺失时换网同样失效；旧网络迟到观测被丢弃。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WifiAcceptanceTest {
    // ------------------------------------------------------------------ S6

    private fun wifiAvailable(
        networkId: String,
        address: String = "127.0.0.50",
        prefixLength: Int = 24,
    ): Available =
        Available(
            networkId,
            WifiIdentity(address = address, prefixLength = prefixLength, ssid = null),
        )

    /** S6 Wi-Fi 变化：断开、回设备页、提示并自动重扫，历史保留，不自动恢复上一台设备。 */
    @Test
    fun `S6 a Wi-Fi loss disconnects rescans and keeps history`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                app.start()
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                app.connect("127.0.0.1")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                awaitCondition { env.readHistory().getProperty("ip") == "127.0.0.1" }
                val attemptsBefore = host.attempts(Channel.IDC) + host.attempts(Channel.IB)

                env.sendWifi(Lost("wifi-a"))
                runCurrent()

                assertEquals(DevicePicker, app.state.value.screen)
                assertEquals(
                    1,
                    app.state.value.notices
                        .count { it.text == "Wi-Fi 已变化，已断开当前设备，请重新搜索" },
                )
                assertEquals(
                    "127.0.0.1",
                    app.state.value.history
                        ?.ip,
                )
                // The automatic rescan finds the TV again without reconnecting to it.
                awaitCondition {
                    app.state.value.devices
                        .any { it.ip == host.ip }
                }
                assertEquals(DevicePicker, app.state.value.screen)
                advance(5_000)
                assertEquals(attemptsBefore, host.attempts(Channel.IDC) + host.attempts(Channel.IB))
            }
        }

    /** S6 Wi-Fi 变化：丢失触发的重扫随后由新网络的 Available 建立身份并刷新，不二次断开或误连。 */
    @Test
    fun `S6 a loss followed by a new network available rescans on the new network`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                app.start()
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                app.connect("127.0.0.1")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                awaitCondition { env.readHistory().getProperty("ip") == "127.0.0.1" }
                val attemptsBefore = host.attempts(Channel.IDC) + host.attempts(Channel.IB)

                env.sendWifi(Lost("wifi-a"))
                runCurrent()

                assertEquals(DevicePicker, app.state.value.screen)

                // The rescan above started with no current identity; the new network's
                // Available establishes one and refreshes that still-running scan.
                env.sendWifi(wifiAvailable("wifi-b", address = "127.0.0.51"))
                runCurrent()

                awaitCondition {
                    app.state.value.devices
                        .any { it.ip == host.ip }
                }
                assertEquals(DevicePicker, app.state.value.screen)
                assertEquals(
                    1,
                    app.state.value.notices
                        .count { it.text == "Wi-Fi 已变化，已断开当前设备，请重新搜索" },
                )
                assertEquals(
                    "127.0.0.1",
                    app.state.value.history
                        ?.ip,
                )
                advance(5_000)
                assertEquals(attemptsBefore, host.attempts(Channel.IDC) + host.attempts(Channel.IB))
            }
        }

    /** S6 Wi-Fi 变化：同地址同前缀且 SSID 缺失时换网，已连接仍断开、提示、重扫且不自动恢复。 */
    @Test
    fun `S6 a network switch with the same address and missing SSID disconnects and rescans`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                app.start()
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                app.connect("127.0.0.1")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                awaitCondition { env.readHistory().getProperty("ip") == "127.0.0.1" }
                val attemptsBefore = host.attempts(Channel.IDC) + host.attempts(Channel.IB)

                env.sendWifi(wifiAvailable("wifi-b"))
                runCurrent()

                assertEquals(DevicePicker, app.state.value.screen)
                assertEquals(
                    1,
                    app.state.value.notices
                        .count { it.text == "Wi-Fi 已变化，已断开当前设备，请重新搜索" },
                )
                assertEquals(
                    "127.0.0.1",
                    app.state.value.history
                        ?.ip,
                )
                awaitCondition {
                    app.state.value.devices
                        .any { it.ip == host.ip }
                }
                assertEquals(DevicePicker, app.state.value.screen)
                assertEquals(attemptsBefore, host.attempts(Channel.IDC) + host.attempts(Channel.IB))
            }
        }

    /** S6 Wi-Fi 变化：同网络重复观测不改变当前扫描结果。 */
    @Test
    fun `S6 repeated observations from the same network keep the current scan`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                app.start()
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                app.searchDevices()
                awaitCondition {
                    app.state.value.devices
                        .isNotEmpty()
                }

                env.sendWifi(wifiAvailable("wifi-a"))
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()

                assertEquals(
                    listOf(host.ip),
                    app.state.value.devices
                        .map { it.ip },
                )
                assertTrue(
                    app.state.value.notices
                        .none { it.text.contains("Wi-Fi") },
                )
            }
        }

    /** S6 Wi-Fi 变化：同网络重复观测不打断已建立的连接。 */
    @Test
    fun `S6 repeated observations from the same network keep the connection`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                app.start()
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                app.connect("127.0.0.1")
                awaitCondition {
                    app.state.value.idc.phase == ChannelPhase.CONNECTED &&
                        app.state.value.ib.phase == ChannelPhase.CONNECTED
                }
                val attemptsBefore = host.attempts(Channel.IDC) + host.attempts(Channel.IB)

                env.sendWifi(wifiAvailable("wifi-a"))
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                advance(1_000)

                assertEquals(Main(Tab.REMOTE), app.state.value.screen)
                assertEquals(ChannelPhase.CONNECTED, app.state.value.idc.phase)
                assertEquals(ChannelPhase.CONNECTED, app.state.value.ib.phase)
                assertTrue(
                    app.state.value.notices
                        .none { it.text.contains("Wi-Fi") },
                )
                assertEquals(attemptsBefore, host.attempts(Channel.IDC) + host.attempts(Channel.IB))
            }
        }

    /** S6 Wi-Fi 变化：扫描中换网（地址/前缀相同、SSID 缺失）清除候选并作废旧扫描。 */
    @Test
    fun `S6 a network switch while searching clears the candidates`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("127.0.0.1", "TV")
                app.start()
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                app.searchDevices()
                awaitCondition {
                    app.state.value.devices
                        .isNotEmpty()
                }

                env.sendWifi(wifiAvailable("wifi-b"))
                runCurrent()

                assertFalse(app.state.value.searching)
                assertTrue(
                    app.state.value.devices
                        .isEmpty(),
                )
                assertEquals(DevicePicker, app.state.value.screen)
                assertTrue(
                    app.state.value.notices
                        .isEmpty(),
                )
            }
        }

    /** S6 Wi-Fi 变化：旧网络的迟到观测被所有者丢弃，不清除新网络的扫描结果。 */
    @Test
    fun `S6 a late observation from the old network is discarded`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "TV")
                app.start()
                env.sendWifi(wifiAvailable("wifi-a"))
                runCurrent()
                app.connect("127.0.0.1")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }

                env.sendWifi(wifiAvailable("wifi-b"))
                runCurrent()
                awaitCondition {
                    app.state.value.devices
                        .any { it.ip == host.ip }
                }

                env.sendWifi(wifiAvailable("wifi-a", address = "127.0.0.59"))
                env.sendWifi(Lost("wifi-a"))
                runCurrent()

                assertEquals(DevicePicker, app.state.value.screen)
                assertEquals(
                    listOf(host.ip),
                    app.state.value.devices
                        .map { it.ip },
                )
                assertEquals(
                    1,
                    app.state.value.notices
                        .count { it.text == "Wi-Fi 已变化，已断开当前设备，请重新搜索" },
                )
            }
        }

    /** S6 Wi-Fi 变化：启动前只处理一次失效，取消历史恢复且历史保留，等待用户重新选台。 */
    @Test
    fun `S6 a Wi-Fi change before start cancels the history restore`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.writeHistory("127.0.0.1")
                val host = env.lan.addHost("127.0.0.1", "TV")
                env.sendWifi(wifiAvailable("wifi-a"))
                env.sendWifi(wifiAvailable("wifi-b"))

                app.start()
                advance(5_000)

                assertTrue(host.received.none { it is TvMessage.ConnectionAttempt })
                assertEquals(DevicePicker, app.state.value.screen)
                assertFalse(app.state.value.searching)
                assertEquals(
                    "127.0.0.1",
                    app.state.value.history
                        ?.ip,
                )
                assertEquals("127.0.0.1", env.readHistory().getProperty("ip"))
            }
        }
}
