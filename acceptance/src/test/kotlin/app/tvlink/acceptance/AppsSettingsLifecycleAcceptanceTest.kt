package app.tvlink.acceptance

import app.tvlink.app.AppsAction.AskUninstall
import app.tvlink.app.AppsAction.ConfirmUninstall
import app.tvlink.app.AppsAction.Open
import app.tvlink.app.PropertyResult.Unconfirmed
import app.tvlink.app.PropertyResult.Value
import app.tvlink.app.Screen.Main
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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

                app.openMore(MorePage.APPS)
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

                app.openMore(MorePage.APPS)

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
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                app.openMore(MorePage.APPS)

                app.apps(Open("a.pkg", app.state.value.idc.selectionId))
                advance(100)

                assertTrue(host.received.none { it is TvMessage.AppsFrame && it.type == 14 })
            }
        }

    /** S12 应用管理：卸载确认 30 秒后过期且只能使用一次。 */
    @Test
    fun `S12 the uninstall confirmation expires after thirty seconds`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                host.queueAppsPage(AppsPage(listOf(TvApp("a.pkg", "Alpha")), isFinished = true))
                app.openMore(MorePage.APPS)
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
            }
        }

    /** S12 应用管理：非法安装输入就地报错，对话框保持打开。 */
    @Test
    fun `S12 invalid install input keeps the dialog open`() =
        runTest {
            withAcceptanceApp { env, app ->
                val host = connect(app, env, ib = false) { modules += appStoreModule }
                app.openMore(MorePage.APPS)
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
                app.openMore(MorePage.APPS)
                awaitCondition { app.state.value.apps.readiness == AppsReadiness.READY }
                app.openInstallDialog()

                app.submitInstall("a.pkg", "http://192.168.1.10/a.apk", app.state.value.idc.selectionId)
                advance(1_000)

                val install =
                    app.state.value.apps.operations
                        .lastOrNull { it.kind == AppsOperationKind.INSTALL }
                assertEquals(AppsStage.DOWNLOAD_STARTED, install?.stage)
            }
        }

    /** S12 应用管理：切换电视后，旧电视的卸载确认令牌不能在新电视上使用。 */
    @Test
    fun `S12 switching TV invalidates an uninstall confirmation`() =
        runTest {
            withAcceptanceApp { env, app ->
                val first = connect(app, env, ib = false) { modules += appStoreModule }
                first.queueAppsPage(AppsPage(listOf(TvApp("a.pkg", "Alpha")), isFinished = true))
                app.openMore(MorePage.APPS)
                awaitCondition {
                    app.state.value.apps.apps
                        .isNotEmpty() &&
                        app.state.value.apps.readiness == AppsReadiness.READY
                }
                app.apps(AskUninstall("a.pkg", app.state.value.idc.selectionId))
                advance(10)
                val confirmation = assertNotNull(app.state.value.apps.confirmation)

                val second = connect(app, env, ip = "192.168.1.21", ib = false) { modules += appStoreModule }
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
                app.openMore(MorePage.APPS)
                awaitCondition { app.state.value.apps.readiness == AppsReadiness.READY }

                app.openInstallDialog()
                app.submitInstall("a.pkg", "http://192.168.1.10/a.apk", app.state.value.idc.selectionId)
                advance(1_000)
                val installed =
                    app.state.value.apps.operations.filter {
                        it.kind == AppsOperationKind.INSTALL && it.packageName == "a.pkg"
                    }
                assertEquals(AppsStage.DOWNLOAD_STARTED, installed.singleOrNull()?.stage)

                host.pushAppsStatus("a.pkg", 18)
                awaitCondition {
                    app.state.value.apps.operations.any {
                        it.kind == AppsOperationKind.INSTALL &&
                            it.packageName == "a.pkg" &&
                            it.stage == AppsStage.CONFIRMED
                    }
                }
                host.pushAppsStatus("a.pkg", 18)
                advance(200)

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
                app.openMore(MorePage.APPS)
                awaitCondition { app.state.value.apps.readiness == AppsReadiness.READY }
                advance(200)
                job.cancel()
                runCurrent()

                assertTrue(
                    recorded.none { snapshot ->
                        snapshot.idc.phase == ChannelPhase.CONNECTED &&
                            snapshot.apps.readiness == AppsReadiness.WAITING_FOR_MODULE
                    },
                    "torn acceptance snapshot must never be published",
                )
                val readinessSequence = recorded.map { snapshot -> snapshot.apps.readiness }
                val firstLoading = readinessSequence.indexOf(AppsReadiness.LOADING)
                val firstReady = readinessSequence.indexOf(AppsReadiness.READY)
                assertTrue(
                    firstLoading >= 0 && (firstReady < 0 || firstLoading < firstReady),
                    "READY must not precede the first LOADING: $readinessSequence",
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
                assertEquals("属性键无效", app.state.value.propertyView.errorText)
                assertNull(app.state.value.property)
            }
        }

    // ------------------------------------------------------------------ S14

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

    /** S14 设置与关于：设备名缺失时回退到 IP。 */
    @Test
    fun `S14 settings fall back to the IP as device name`() =
        runTest {
            withAcceptanceApp { env, app ->
                env.lan.addHost("192.168.1.20", "")
                app.start()
                app.connect("192.168.1.20")
                awaitCondition { app.state.value.idc.phase == ChannelPhase.CONNECTED }

                assertEquals("192.168.1.20", app.state.value.settings.deviceName)
            }
        }

    // ------------------------------------------------------------------ S15

    /** S15 提示：容量 3，普通提示满时丢弃最旧的。 */
    @Test
    fun `S15 notices keep at most three and drop the oldest`() {
        val policy = createNoticePolicy()
        listOf("a", "b", "c", "d").forEach { policy.push(Notice(it)) }

        assertEquals(listOf("b", "c", "d"), policy.drain().map { it.text })
    }

    /** S15 提示：新错误清空排队中的普通提示。 */
    @Test
    fun `S15 an error clears queued normal notices`() {
        val policy = createNoticePolicy()
        policy.push(Notice("a"))
        policy.push(Notice("b"))

        policy.push(Notice("boom", Severity.ERROR))
        policy.push(Notice("c"))

        assertEquals(listOf("boom", "c"), policy.drain().map { it.text })
    }

    /** S15 提示：连续相同文本合并为一条。 */
    @Test
    fun `S15 identical consecutive notices are merged`() {
        val policy = createNoticePolicy()
        policy.push(Notice("same"))
        policy.push(Notice("same"))

        assertEquals(listOf("same"), policy.drain().map { it.text })
    }

    // ------------------------------------------------------------------ S16

    /** S16 返回：子页 → 更多根 → 遥控根。 */
    @Test
    fun `S16 back walks from a subpage to the remote root`() =
        runTest {
            withAcceptanceApp { env, app ->
                connect(app, env, ib = false)
                app.openMore(MorePage.APPS)

                app.back()
                assertEquals(Main(Tab.MORE), app.state.value.screen)
                app.back()
                assertEquals(Main(Tab.REMOTE), app.state.value.screen)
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
                assertFalse(closing.isCompleted)

                advance(5_000)

                assertTrue(closing.isCompleted)
                assertTrue(closing.await().closed)
            }
        }
}
