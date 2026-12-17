// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.acceptance

import app.tvlink.app.AppSnapshot
import app.tvlink.app.AppsAction.AskUninstall
import app.tvlink.app.AppsAction.ConfirmUninstall
import app.tvlink.app.AppsAction.Open
import app.tvlink.app.AppsOperationKind
import app.tvlink.app.AppsReadiness
import app.tvlink.app.AppsStage
import app.tvlink.app.Channel
import app.tvlink.app.ChannelPhase
import app.tvlink.app.DeviceCard
import app.tvlink.app.DeviceProperty
import app.tvlink.app.DeviceSource
import app.tvlink.app.MediaKind
import app.tvlink.app.PropertyResult.Unconfirmed
import app.tvlink.app.PropertyResult.Value
import app.tvlink.app.Screen.Main
import app.tvlink.app.Severity
import app.tvlink.app.Tab
import app.tvlink.app.TvApp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * S12 应用管理 / S13 系统属性 / S14 设置与关于 / S15 提示 / S16 关闭与返回。
 */
class AppsSettingsLifecycleAcceptanceTest {
    private val appStoreModule = "com.yunos.idc.appstore"

    // ------------------------------------------------------------------ S12

    /** S12 应用管理：电视没有 appstore 模块时说明不支持。 */
    @Test
    fun `S12 apps require the appstore module`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)

                app.setAppsPageActive(true)
                advance(10_000)

                assertEquals(AppsReadiness.UNSUPPORTED, app.state.value.apps.readiness)
                assertTrue(
                    app.state.value.apps.apps
                        .isEmpty(),
                )
                assertTrue(
                    app.state.value.notices
                        .isNotEmpty(),
                )
            }
        }

    @Test
    fun `S12 reentering after module timeout starts a fresh wait`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)
                app.setAppsPageActive(true)
                advance(10_000)
                assertEquals(AppsReadiness.UNSUPPORTED, app.state.value.apps.readiness)

                app.setAppsPageActive(false)
                app.setAppsPageActive(true)
                assertEquals(AppsReadiness.WAITING_FOR_MODULE, app.state.value.apps.readiness)
                advance(10_000)
                assertEquals(AppsReadiness.UNSUPPORTED, app.state.value.apps.readiness)
            }
        }

    @Test
    fun `S12 leaving during module discovery cancels only that visit's timeout`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)
                app.setAppsPageActive(true)
                advance(2_000)
                app.setAppsPageActive(false)
                app.setAppsPageActive(true)

                advance(9_999)
                assertEquals(AppsReadiness.WAITING_FOR_MODULE, app.state.value.apps.readiness)
                advance(1)
                assertEquals(AppsReadiness.UNSUPPORTED, app.state.value.apps.readiness)
            }
        }

    /** S12 应用管理：分页合并后按显示名排序。 */
    @Test
    fun `S12 apps pages are merged and sorted by display name`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                host.queueAppsPage(
                    AppsPage(listOf(TvApp("b.pkg", "Beta"), TvApp("a.pkg", "Alpha")), isFinished = false),
                )
                host.queueAppsPage(AppsPage(listOf(TvApp("c.pkg", "Charlie")), isFinished = true))

                app.setAppsPageActive(true)

                awaitCondition { app.state.value.apps.apps.size == 3 }
                assertEquals(
                    listOf("Alpha", "Beta", "Charlie"),
                    app.state.value.apps.apps
                        .map { it.name },
                )
            }
        }

    /** S12 应用管理：未就绪时不发送打开请求。 */
    @Test
    fun `S12 actions are not sent before the module is ready`() =
        runTest {
            withAcceptanceApp { env, app ->
                // Hold the system-info reply from the start so readiness cannot
                // race the Open action below.
                val systemGate = java.util.concurrent.CountDownLatch(1)
                val host =
                    connect(app, env, ib = false) {
                        modules += appStoreModule
                        (this as FakeHost).appsSystemGate = systemGate
                    }
                app.setAppsPageActive(true)

                app.apps(Open("a.pkg", app.state.value.idc.selectionId))
                advance(100)

                assertTrue(host.received.none { it is TvMessage.AppsFrame && it.type == 14 })
                systemGate.countDown()
            }
        }

    /** S12 应用管理：卸载确认 30 秒后过期且只能使用一次。 */
    @Test
    fun `S12 the uninstall confirmation expires after thirty seconds`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                host.queueAppsPage(AppsPage(listOf(TvApp("a.pkg", "Alpha")), isFinished = true))
                app.setAppsPageActive(true)
                awaitCondition {
                    app.state.value.apps.apps
                        .isNotEmpty()
                }
                app.apps(AskUninstall("a.pkg", app.state.value.idc.selectionId))
                advance(10)
                val confirmation = assertNotNull(app.state.value.apps.confirmation)
                assertTrue(confirmation.remainingMillis > 0)

                advance(30_000)
                app.apps(ConfirmUninstall(confirmation.id))
                advance(100)

                assertTrue(host.received.none { it is TvMessage.AppsFrame && it.type == 11 })
                assertNull(app.state.value.apps.confirmation)

                // A fresh token works once and cannot be replayed a second time.
                app.apps(AskUninstall("a.pkg", app.state.value.idc.selectionId))
                advance(10)
                val singleUse = assertNotNull(app.state.value.apps.confirmation)
                app.apps(ConfirmUninstall(singleUse.id))
                awaitCondition { host.received.count { it is TvMessage.AppsFrame && it.type == 11 } == 1 }
                app.apps(ConfirmUninstall(singleUse.id))
                advance(100)
                assertEquals(1, host.received.count { it is TvMessage.AppsFrame && it.type == 11 })
            }
        }

    /** S12 应用管理：非法安装输入就地报错，对话框保持打开。 */
    @Test
    fun `S12 invalid install input keeps the dialog open`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                app.setAppsPageActive(true)
                app.openInstallDialog()

                app.submitInstall("", "not-a-url", app.state.value.idc.selectionId)
                advance(100)

                assertTrue(app.state.value.apps.installDialogOpen)
                assertNotNull(app.state.value.apps.installError)
                assertTrue(host.received.none { it is TvMessage.AppsFrame && it.type == 7 })
            }
        }

    /** S12 应用管理：安装应答 2 只表示下载已开始，不表示已安装。 */
    @Test
    fun `S12 a successful install request reports download started`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                host.queueAppsPage(AppsPage(emptyList(), isFinished = true))
                app.setAppsPageActive(true)
                awaitCondition { app.state.value.apps.readiness == AppsReadiness.READY }
                app.openInstallDialog()

                app.submitInstall("a.pkg", "http://127.0.0.10/a.apk", app.state.value.idc.selectionId)
                awaitCondition {
                    app.state.value.apps.operations
                        .lastOrNull { it.kind == AppsOperationKind.INSTALL }
                        ?.stage == AppsStage.DOWNLOAD_STARTED
                }
            }
        }

    /** S12 应用管理：切换电视后，旧电视的卸载确认令牌不能在新电视上使用。 */
    @Test
    fun `S12 switching TV invalidates an uninstall confirmation`() =
        runTest {
            withAcceptanceApp { env, app ->
                val first = connect(app, env, ib = false) { modules += appStoreModule }
                first.queueAppsPage(AppsPage(listOf(TvApp("a.pkg", "Alpha")), isFinished = true))
                app.setAppsPageActive(true)
                awaitCondition {
                    app.state.value.apps.apps
                        .isNotEmpty() &&
                        app.state.value.apps.readiness == AppsReadiness.READY
                }
                app.apps(AskUninstall("a.pkg", app.state.value.idc.selectionId))
                advance(10)
                val confirmation = assertNotNull(app.state.value.apps.confirmation)

                val second = connect(app, env, ip = "127.0.0.2", ib = false) { modules += appStoreModule }
                advance(100)

                assertNull(app.state.value.apps.confirmation)
                app.apps(ConfirmUninstall(confirmation.id))
                advance(100)

                assertTrue(first.received.none { it is TvMessage.AppsFrame && it.type == 11 })
                assertTrue(second.received.none { it is TvMessage.AppsFrame && it.type == 11 })
            }
        }

    /** S12 应用管理：安装推送按包名合并为最新一条，相同内容重复推送不去重，旧页被丢弃。 */
    @Test
    fun `S12 install status pushes merge by package and stale pages are discarded`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                host.queueAppsPage(AppsPage(emptyList(), isFinished = true))
                app.setAppsPageActive(true)
                awaitCondition { app.state.value.apps.readiness == AppsReadiness.READY }

                app.openInstallDialog()
                app.submitInstall("a.pkg", "http://127.0.0.10/a.apk", app.state.value.idc.selectionId)
                awaitCondition {
                    app.state.value.apps.operations.any {
                        it.kind == AppsOperationKind.INSTALL &&
                            it.packageName == "a.pkg" &&
                            it.stage == AppsStage.DOWNLOAD_STARTED
                    }
                }

                host.pushAppsStatus("a.pkg", 18)
                awaitCondition {
                    app.state.value.apps.operations.any {
                        it.kind == AppsOperationKind.INSTALL &&
                            it.packageName == "a.pkg" &&
                            it.stage == AppsStage.CONFIRMED
                    }
                }
                // Interleave another package so repeating a.pkg's status 18 visibly refreshes its tail position.
                host.pushAppsStatus("b.pkg", 10)
                awaitCondition {
                    app.state.value.apps.operations
                        .map { it.packageName } == listOf("a.pkg", "b.pkg")
                }

                host.pushAppsStatus("a.pkg", 18)
                awaitCondition {
                    app.state.value.apps.operations
                        .map { it.packageName } == listOf("b.pkg", "a.pkg")
                }

                val merged =
                    app.state.value.apps.operations.filter {
                        it.kind == AppsOperationKind.INSTALL && it.packageName == "a.pkg"
                    }
                assertEquals(1, merged.size)
                assertEquals(AppsStage.CONFIRMED, merged.single().stage)

                host.pushAppsPayload(
                    type = 5,
                    requestId = 999_999,
                    bodyJson = """{"apps":[{"packageName":"stale.pkg","appName":"Stale"}],"isFinished":true}""",
                )
                advance(200)

                assertTrue(
                    app.state.value.apps.apps
                        .none { it.packageName == "stale.pkg" },
                )
            }
        }

    /** C6 单次公开快照：接纳回合只发布一致快照（无撕裂），Apps 不闪 READY。 */
    @Test
    fun `S12 acceptance publishes one consistent snapshot without a ready flash`() =
        runTest {
            withAcceptanceApp { env, app ->
                val recorded = mutableListOf<AppSnapshot>()
                val job = backgroundScope.launch { app.state.collect { recorded += it } }
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                host.queueAppsPage(AppsPage(emptyList(), isFinished = true))
                // Hold the list reply until LOADING is observed: StateFlow collection
                // would otherwise legally conflate the LOADING publication away.
                val listGate = java.util.concurrent.CountDownLatch(1)
                (host as FakeHost).appsListGate = listGate
                app.setAppsPageActive(true)
                awaitCondition {
                    recorded.any { it.apps.readiness == AppsReadiness.LOADING }
                }
                listGate.countDown()
                awaitCondition { app.state.value.apps.readiness == AppsReadiness.READY }
                advance(200)
                job.cancel()
                runCurrent()

                // C6 torn = a new channel view beside a stale apps view (NO_CONNECTION),
                // or the module waiting regressing after system-info progress. Whether the
                // first CONNECTED snapshot already knows the module depends on the race
                // between the broadcast frame's turn and the acceptance turn, so
                // WAITING_FOR_MODULE is only legitimate before that progress.
                assertTrue(
                    recorded.none { snapshot ->
                        snapshot.idc.phase == ChannelPhase.CONNECTED &&
                            snapshot.apps.readiness == AppsReadiness.NO_CONNECTION
                    },
                    "torn acceptance snapshot must never be published",
                )
                val firstWaitingSystem =
                    recorded.indexOfFirst {
                        it.apps.readiness == AppsReadiness.WAITING_FOR_SYSTEM_INFO
                    }
                assertTrue(
                    recorded.withIndex().none { (index, snapshot) ->
                        snapshot.apps.readiness == AppsReadiness.WAITING_FOR_MODULE &&
                            firstWaitingSystem >= 0 &&
                            index > firstWaitingSystem
                    },
                    "apps readiness must not regress to waiting-for-module: " +
                        recorded.map { it.apps.readiness },
                )
                val readinessSequence = recorded.map { snapshot -> snapshot.apps.readiness }
                val firstLoading = readinessSequence.indexOf(AppsReadiness.LOADING)
                val firstReady = readinessSequence.indexOf(AppsReadiness.READY)
                assertTrue(
                    firstLoading >= 0 && (firstReady < 0 || firstLoading < firstReady),
                    "READY must not precede the first LOADING: $readinessSequence",
                )
                assertTrue(
                    firstLoading < 0 ||
                        readinessSequence
                            .drop(firstLoading + 1)
                            .none { it == AppsReadiness.WAITING_FOR_MODULE },
                    "WAITING_FOR_MODULE must not reappear after LOADING: $readinessSequence",
                )
            }
        }

    // ------------------------------------------------------------------ S13

    /** S13 系统属性：查询返回 key = value。 */
    @Test
    fun `S13 a property query returns the TV value`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                host.queueProperty("ro.product.model", "M638_ALI")

                app.queryProperty("ro.product.model")

                // The reply arrives on real socket threads; wait for it deterministically
                // instead of assuming a fixed virtual advance covers the round trip.
                awaitCondition { app.state.value.property == Value("ro.product.model", "M638_ALI") }
            }
        }

    /** S13 系统属性：5 秒无应答显示未确认。 */
    @Test
    fun `S13 a property query times out as unconfirmed`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)
                host.queueProperty("ro.product.model", null)

                app.queryProperty("ro.product.model")
                advance(5_000)

                assertEquals(Unconfirmed, app.state.value.property)
            }
        }

    /** S13 系统属性：空键、超长键、含 NUL 的键在本地拒绝。 */
    @Test
    fun `S13 invalid property keys are rejected locally`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false)

                app.queryProperty(" ")
                app.queryProperty("a".repeat(1_025))
                app.queryProperty("a\u0000b")
                advance(100)

                assertTrue(host.received.none { it is TvMessage.PropertyRequest })
                // The rejection is published inline on the property card state as well.
                assertNotNull(app.state.value.propertyView.errorText)
                assertNull(app.state.value.property)
            }
        }

    // ------------------------------------------------------------------ S14

    @Test
    fun `S14 expanding the television loads details once without replacing the manual result`() =
        runTest {
            withAcceptanceApp { env, app ->
                val expected =
                    mapOf(
                        DeviceProperty.BRAND to "TV",
                        DeviceProperty.SYSTEM_VERSION to "4.4.4",
                        DeviceProperty.BUILD_ID to "build",
                    )
                connect(app, env, ib = false) {
                    for ((field, value) in expected) queueProperty(field.key, value)
                    queueProperty("ro.custom", "user")
                }
                app.queryProperty("ro.custom")
                awaitConditionWithoutAdvancingTime { app.state.value.property == Value("ro.custom", "user") }
                assertTrue(
                    app.state.value.settings.details
                        .isEmpty(),
                )
                val selection = app.state.value.idc.selectionId
                app.loadDeviceDetails(selection)
                awaitConditionWithoutAdvancingTime { app.state.value.settings.details == expected }
                app.loadDeviceDetails(selection)
                assertTrue(!app.state.value.settings.loadingDetails)
                assertEquals(Value("ro.custom", "user"), app.state.value.property)
                app.disconnect()
                assertTrue(
                    app.state.value.settings.details
                        .isEmpty(),
                )
            }
        }

    /** S14 设置与关于：版本来自构建配置，MAC 未知时为空并由 UI 显示占位。 */
    @Test
    fun `S14 settings show the build version and no MAC when unknown`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)

                assertEquals(env.appVersion, app.state.value.settings.appVersion)
                assertNull(app.state.value.settings.mac)
            }
        }

    /** S14 设置与关于：发现卡片携带 MAC，连接后设置页快照齐全，投屏服务信息同步进设置。 */
    @Test
    fun `S14 settings show the discovered device snapshot and cast server info`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = env.lan.addHost("127.0.0.1", "客厅电视")
                host.model = "M638_ALI"
                host.mac = "AA:BB:CC:DD:EE:FF"
                host.ibVersion = 329
                app.start()
                app.searchDevices()
                awaitCondition { app.state.value.devices.size == 1 }

                val card =
                    app.state.value.devices
                        .single()
                assertEquals("AA:BB:CC:DD:EE:FF", card.mac)
                app.connect(card)
                awaitCondition {
                    app.state.value.idc.phase == ChannelPhase.CONNECTED &&
                        app.state.value.ib.phase == ChannelPhase.CONNECTED
                }

                val settings = app.state.value.settings
                assertEquals("127.0.0.1", settings.ip)
                assertEquals("客厅电视", settings.deviceName)
                assertEquals("M638_ALI", settings.deviceModel)
                assertEquals("AA:BB:CC:DD:EE:FF", settings.mac)
                assertEquals("3.29", settings.ibVersion)
                assertEquals(env.appVersion, settings.appVersion)

                env.picker.next = MediaSource("clip.mp4", "video/mp4", "hello".toByteArray())
                app.pickMedia(MediaKind.VIDEO)
                awaitCondition { app.state.value.settings.serverInfo != null }
                val serverInfo = assertNotNull(app.state.value.settings.serverInfo)
                assertEquals("127", serverInfo.features)
                assertEquals("1.0", serverInfo.protocolVers)
                assertEquals("3.2.0", serverInfo.serverVers)
                assertEquals("2100302020", serverInfo.serverCode)
                assertEquals("客厅电视", serverInfo.displayName)
                assertNotNull(app.state.value.settings.mediaServerUrl)
            }
        }

    /** S14 设置与关于：设备名缺失时回退到 IP。 */
    @Test
    fun `S14 settings fall back to the IP as device name`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("127.0.0.1", "")
                app.start()
                app.connect("127.0.0.1")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }

                assertEquals("127.0.0.1", app.state.value.settings.deviceName)
            }
        }

    // ------------------------------------------------------------------ S15

    /** S15 提示（经产品入口）：容量 3 丢弃最旧、连续相同合并、按 ID 确认且迟到 ID 被忽略。 */
    @Test
    fun `S15 notices keep at most three drop the oldest merge duplicates and ignore late ids`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.mdnsResponds = false
                env.lan.addHost("127.0.0.1", "TV")
                app.start()
                app.searchDevices()
                awaitCondition {
                    app.state.value.notices
                        .isNotEmpty()
                }
                val mdnsNotice =
                    app.state.value.notices
                        .single()

                // Same text twice in a row merges into the first entry (one id).
                val staleCard =
                    DeviceCard(ip = "127.0.0.1", name = "TV", source = DeviceSource.SCAN, scanId = 999_999)
                app.connect(staleCard)
                app.connect(staleCard)
                advance(10)
                assertEquals(
                    listOf(mdnsNotice.text, "搜索结果已失效，请重新选择设备"),
                    app.state.value.notices
                        .map { it.text },
                )

                // A third distinct normal notice fills the queue; a fourth drops the oldest.
                app.retry(Channel.IDC, 999_999)
                advance(10)
                app.stopSearch()
                app.searchDevices()
                awaitCondition {
                    app.state.value.notices.size == 3 &&
                        app.state.value.notices
                            .last()
                            .text == mdnsNotice.text &&
                        !app.state.value.notices
                            .any { it.id == mdnsNotice.id }
                }
                assertEquals(
                    listOf("搜索结果已失效，请重新选择设备", "设备已切换，请重试", mdnsNotice.text),
                    app.state.value.notices
                        .map { it.text },
                )
                val ids =
                    app.state.value.notices
                        .map { it.id }
                assertTrue(ids.zipWithNext().all { (a, b) -> b > a }, "notice ids must increase: $ids")

                // The evicted head's late acknowledgement is ignored, newer notices stay.
                app.acknowledgeNotice(mdnsNotice.id)
                advance(10)
                assertEquals(3, app.state.value.notices.size)

                // Acknowledging the current head by id removes exactly that notice.
                val head =
                    app.state.value.notices
                        .first()
                app.acknowledgeNotice(head.id)
                assertEquals(
                    listOf("设备已切换，请重试", mdnsNotice.text),
                    app.state.value.notices
                        .map { it.text },
                )
            }
        }

    /** S15 提示（经产品入口）：错误提示清空排队中的普通提示。 */
    @Test
    fun `S15 an error notice clears queued normal notices`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.mdnsResponds = false
                env.lan.addHost("127.0.0.1", "TV")
                app.start()
                app.searchDevices()
                awaitCondition {
                    app.state.value.notices
                        .isNotEmpty()
                }
                app.connect(
                    DeviceCard(ip = "127.0.0.1", name = "TV", source = DeviceSource.SCAN, scanId = 999_999),
                )
                advance(10)
                assertEquals(2, app.state.value.notices.size)

                // A failing history save after connect raises the error notice,
                // which must clear both queued normal notices.
                env.failHistorySaves = true
                app.connect("127.0.0.1")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }
                awaitCondition {
                    app.state.value.notices
                        .any { it.severity == Severity.ERROR }
                }
                val notices = app.state.value.notices
                assertEquals(1, notices.size)
                assertEquals("设备历史尚未保存，下次启动可能需要重新选择", notices.single().text)
            }
        }

    // ------------------------------------------------------------------ S16

    @Test
    fun `S16 cast and settings return directly to the remote`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)
                assertEquals(listOf(Tab.REMOTE, Tab.CAST, Tab.SETTINGS), Tab.entries)
                for (tab in listOf(Tab.CAST, Tab.SETTINGS)) {
                    app.openTab(tab)
                    assertEquals(Main(tab), app.state.value.screen)
                    app.back()
                    assertEquals(Main(Tab.REMOTE), app.state.value.screen)
                }
            }
        }

    /** S16 关闭：异步关闭，界面立即可见 closing，报告在截止前完成。 */
    @Test
    fun `S16 closing is asynchronous and reports settlement`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)

                val closing = async { app.close() }
                runCurrent()

                assertTrue(app.state.value.closing)

                advance(5_000)

                assertTrue(closing.isCompleted)
                assertTrue(closing.await().closed)
            }
        }
}
