package app.tvlink.app

import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.link.ModuleKey
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcWriteResult
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * RPM application management: wake -> system-info -> paged list readiness, whole
 * page rejection, stale module instance discard, the 30 second uninstall token,
 * install result mapping, install-status pushes, 8-slot concurrency cap, and
 * clean shutdown (依据 spec S12 与 inventory 3.7).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // 应用管理全量单测共用同一套内部替身与驱动夹具。
class AppsServiceTest {
    private class FakeHandle : IdcFrameWriterHandle {
        val outcome = CompletableDeferred<IdcWriteResult>()
        override val result = outcome
        override val selectionId: Long = SELECTION_ID
        override val idcSessionId: Long = IDC_SESSION_ID
        var revoked = false
        var released = false
        var completeNotWrittenOnRevoke = true

        override fun revoke() {
            revoked = true
            if (completeNotWrittenOnRevoke && !outcome.isCompleted) {
                outcome.complete(IdcWriteResult.NotWritten("Revoked"))
            }
        }

        override fun release() {
            released = true
        }

        fun completeWritten() {
            outcome.complete(IdcWriteResult.Written(0))
        }

        fun completeNotWritten() {
            outcome.complete(IdcWriteResult.NotWritten("Revoked"))
        }
    }

    private class FakeModuleWriter {
        var autoComplete = true
        var completeNotWrittenOnRevoke = true
        val unavailableTypes = mutableSetOf<Int>()
        val modules = mutableListOf<IdcModuleRef>()
        val payloads = mutableListOf<ByteArray>()
        val messages = mutableListOf<RpmCodec.Message>()
        val handles = mutableListOf<FakeHandle>()

        fun write(
            module: IdcModuleRef,
            payload: ByteArray,
        ): IdcFrameAdmission {
            modules += module
            payloads += payload.copyOf()
            val decoded = RpmCodec.decode(payload)
            decoded?.let { messages += it }
            if (decoded?.type in unavailableTypes) return IdcFrameAdmission.Unavailable
            val handle = FakeHandle()
            handle.completeNotWrittenOnRevoke = completeNotWrittenOnRevoke
            if (autoComplete) handle.completeWritten()
            handles += handle
            return IdcFrameAdmission.Accepted(handle)
        }

        fun count(type: Int): Int = messages.count { it.type == type }

        fun lastRequestId(type: Int): Int = messages.last { it.type == type }.requestId
    }

    private class FakeCommandWriter {
        var autoOutcome: IdcWriteResult? = IdcWriteResult.Written(0)
        val calls = mutableListOf<Pair<Long, Long>>()
        val packetIds = mutableListOf<Int>()
        val bodies = mutableListOf<ByteArray>()
        val handles = mutableListOf<FakeHandle>()

        fun write(
            selectionId: Long,
            idcSessionId: Long,
            packetId: Int,
            body: ByteArray,
        ): IdcFrameAdmission {
            calls += selectionId to idcSessionId
            packetIds += packetId
            bodies += body.copyOf()
            val handle = FakeHandle()
            autoOutcome?.let { handle.outcome.complete(it) }
            handles += handle
            return IdcFrameAdmission.Accepted(handle)
        }
    }

    private class TestClock(
        private val scope: TestScope,
    ) : MonotonicClock {
        override fun nowMillis(): Long = scope.testScheduler.currentTime

        override suspend fun sleep(millis: Long) = delay(millis)
    }

    private class Fixture(
        scope: TestScope,
    ) {
        val clock = TestClock(scope)
        val moduleWriter = FakeModuleWriter()
        val commandWriter = FakeCommandWriter()
        val notices = mutableListOf<String>()
        val publishedReadiness = mutableListOf<AppsReadiness>()
        val filters = mutableListOf<IdcInboundFilter>()
        private val subscriptions = mutableListOf<Pair<IdcInboundFilter, IdcInboundObserver>>()
        var observer: IdcInboundObserver? = null

        val control = ControlLoop()

        val apps: AppsService =
            AppsService(
                parseUrl = ::parseUrlAuthority,
                scope = scope.backgroundScope,
                clock = clock,
                control = control,
                observeInboundFiltered = { filter, inboundObserver ->
                    filters += filter
                    val entry = filter to inboundObserver
                    subscriptions += entry
                    observer = inboundObserver
                    AutoCloseable {
                        subscriptions.remove(entry)
                        if (observer === inboundObserver) observer = null
                    }
                },
                writeFrame = commandWriter::write,
                writeModule = moduleWriter::write,
                notify = { notices += it },
                onStateChanged = { publishedReadiness += apps.view.readiness },
            )

        fun connected(pageActive: Boolean = true) {
            control.turn {
                apps.onSelectionState(
                    selectionId = SELECTION_ID,
                    idcSessionId = IDC_SESSION_ID,
                    connected = true,
                    pageActive = pageActive,
                )
            }
        }

        fun emit(event: IdcInboundEvent) {
            control.turn {
                subscriptions.toList().forEach { (filter, inboundObserver) ->
                    if (filter.matches(event)) inboundObserver.onEvent(event)
                }
            }
        }

        fun online(ref: IdcModuleRef = MODULE_REF) {
            emit(IdcInboundEvent.ModuleOnline(ref))
        }

        fun emitPayload(
            type: Int,
            requestId: Int,
            bodyJson: String,
            ref: IdcModuleRef = MODULE_REF,
        ) {
            val body = Json.parseToJsonElement(bodyJson) as JsonObject
            emit(IdcInboundEvent.ModulePayload(ref, RpmCodec.encode(type, requestId, body)))
        }

        /** Page active and connected: wake sent, module online, system answered, list requested. */
        fun prepareReady(): Int {
            connected(pageActive = true)
            online()
            val systemRequestId = moduleWriter.lastRequestId(RpmCodec.SYSTEM_REQUEST)
            emitPayload(RpmCodec.SYSTEM_RESPONSE, systemRequestId, "{}")
            return moduleWriter.lastRequestId(RpmCodec.LIST_REQUEST)
        }

        /** A ready service whose first list finished with [apps]. */
        fun readyWith(apps: List<TvApp>) {
            val listRequestId = prepareReady()
            val entries =
                apps.joinToString(",") { app ->
                    """{"packageName":"${app.packageName}","appName":"${app.name}","versionName":"${app.versionName}"}"""
                }
            emitPayload(
                RpmCodec.LIST_RESPONSE,
                listRequestId,
                """{"apps":[$entries],"isFinished":true}""",
            )
        }
    }

    // ------------------------------------------------------------------ flow

    @Test
    fun wakeSystemListFlowMergesPagesSortedByDisplayName() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(pageActive = true)
            runCurrent()

            assertEquals(listOf(IdcConst.ID_CMD_LAUNCH_STH), fixture.commandWriter.packetIds)
            val wake = IdcCodec.decodeLaunchSthBody(fixture.commandWriter.bodies.single())
            assertEquals(1, wake.launchType)
            assertEquals("yunos.appstore.startprocessservice", wake.action)
            assertEquals(AppsReadiness.WAITING_FOR_MODULE, fixture.apps.view.readiness)
            assertEquals(
                ModuleKey("com.yunos.idc.appstore"),
                fixture.filters.single().moduleKey,
            )

            fixture.online()
            fixture.online()
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST), "duplicate online must not resend")
            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)

            val systemRequestId = fixture.moduleWriter.lastRequestId(RpmCodec.SYSTEM_REQUEST)
            fixture.emitPayload(RpmCodec.SYSTEM_RESPONSE, systemRequestId + 100, "{}")
            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)

            fixture.emitPayload(RpmCodec.SYSTEM_RESPONSE, systemRequestId, "{}")
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.LIST_REQUEST))
            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)
            val listRequestId = fixture.moduleWriter.lastRequestId(RpmCodec.LIST_REQUEST)
            assertTrue(listRequestId != systemRequestId)

            // Single-object page (the one-application wire form), then a final array page.
            fixture.emitPayload(
                RpmCodec.LIST_RESPONSE,
                listRequestId,
                """{"apps":{"packageName":"b.pkg","appName":"Beta","versionName":"2"},"isFinished":false}""",
            )
            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)
            fixture.emitPayload(
                RpmCodec.LIST_RESPONSE,
                listRequestId,
                """{"apps":[{"packageName":"a.pkg","appName":"Alpha"},{"packageName":"c.pkg"}],"isFinished":true}""",
            )

            assertEquals(AppsReadiness.READY, fixture.apps.view.readiness)
            assertEquals(
                listOf("Alpha", "Beta", "c.pkg"),
                fixture.apps.view.apps
                    .map { it.name },
            )
            assertEquals(
                listOf("a.pkg", "b.pkg", "c.pkg"),
                fixture.apps.view.apps
                    .map { it.packageName },
            )
        }

    @Test
    fun pageEntryWakesEvenWhenTheModuleIsAlreadyKnown() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(pageActive = false)
            fixture.online()
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
            assertTrue(fixture.commandWriter.packetIds.isEmpty())

            fixture.control.turn { fixture.apps.setPageActive(true) }
            runCurrent()

            assertEquals(listOf(IdcConst.ID_CMD_LAUNCH_STH), fixture.commandWriter.packetIds)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)
        }

    @Test
    fun sessionAcceptanceAloneDoesNotWakeTheAppStore() =
        runTest {
            val fixture = Fixture(this)
            fixture.emit(IdcInboundEvent.SessionAccepted(SELECTION_ID, IDC_SESSION_ID))
            fixture.online()
            runCurrent()

            assertTrue(fixture.commandWriter.packetIds.isEmpty())
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
        }

    @Test
    fun leavingRevokesQueuedWakeAndReentrySendsExactlyOneNewWake() =
        runTest {
            val fixture = Fixture(this)
            fixture.commandWriter.autoOutcome = null
            fixture.connected()
            val first = fixture.commandWriter.handles.single()
            fixture.control.turn { fixture.apps.setPageActive(false) }
            assertTrue(first.revoked)

            fixture.control.turn { fixture.apps.setPageActive(true) }
            fixture.connected()
            runCurrent()
            assertEquals(2, fixture.commandWriter.handles.size)
            val second = fixture.commandWriter.handles.last()
            assertTrue(!second.revoked)
            second.completeWritten()
        }

    @Test
    fun moduleTimeoutMarksUnsupportedAfterTenSeconds() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(pageActive = true)
            runCurrent()

            advanceTimeBy(9_999)
            runCurrent()
            assertEquals(AppsReadiness.WAITING_FOR_MODULE, fixture.apps.view.readiness)

            advanceTimeBy(1)
            runCurrent()
            assertEquals(AppsReadiness.UNSUPPORTED, fixture.apps.view.readiness)
            assertTrue(fixture.notices.contains("电视不支持应用管理"), fixture.notices.toString())
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))

            // A module arriving after the verdict is honored again.
            fixture.online()
            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
        }

    @Test
    fun wholePageRejectionKeepsLastListAndGarbageFramesSettleByDeadline() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(listOf(TvApp("saved.pkg", "Saved", "1")))
            runCurrent()
            assertEquals(
                listOf("saved.pkg"),
                fixture.apps.view.apps
                    .map { it.packageName },
            )

            fixture.control.turn { fixture.apps.action(AppsAction.Refresh(SELECTION_ID)) }
            val invalidListId = fixture.moduleWriter.lastRequestId(RpmCodec.LIST_REQUEST)
            fixture.emitPayload(
                RpmCodec.LIST_RESPONSE,
                invalidListId,
                """{"apps":[{"packageName":"good.pkg"},{"packageName":""}],"isFinished":true}""",
            )
            assertEquals(AppsReadiness.READY, fixture.apps.view.readiness)
            assertEquals(
                listOf("saved.pkg"),
                fixture.apps.view.apps
                    .map { it.packageName },
            )
            assertTrue(fixture.notices.contains("应用列表读取失败"), fixture.notices.toString())
            runCurrent()

            fixture.control.turn { fixture.apps.action(AppsAction.Refresh(SELECTION_ID)) }
            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)
            fixture.emit(IdcInboundEvent.ModulePayload(MODULE_REF, byteArrayOf(1, 2, 3)))
            runCurrent()
            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)

            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(AppsReadiness.READY, fixture.apps.view.readiness)
            assertEquals(
                listOf("saved.pkg"),
                fixture.apps.view.apps
                    .map { it.packageName },
            )
        }

    @Test
    fun staleModuleInstancePagesAreDiscardedAfterReplacement() =
        runTest {
            val fixture = Fixture(this)
            val oldListId = fixture.prepareReady()
            runCurrent()
            val replacementRef = MODULE_REF.copy(instanceId = MODULE_REF.instanceId + 1)

            fixture.emit(IdcInboundEvent.ModuleOffline(MODULE_REF))
            runCurrent()
            assertEquals(AppsReadiness.WAITING_FOR_MODULE, fixture.apps.view.readiness)
            fixture.emit(IdcInboundEvent.ModuleOnline(replacementRef))
            runCurrent()
            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)

            // The old instance's page lands late and must not touch the new list.
            fixture.emitPayload(
                RpmCodec.LIST_RESPONSE,
                oldListId,
                """{"apps":[{"packageName":"stale.pkg","appName":"Stale"}],"isFinished":true}""",
                ref = MODULE_REF,
            )
            assertTrue(
                fixture.apps.view.apps
                    .isEmpty(),
            )

            val newSystemId = fixture.moduleWriter.lastRequestId(RpmCodec.SYSTEM_REQUEST)
            fixture.emitPayload(RpmCodec.SYSTEM_RESPONSE, newSystemId, "{}", ref = replacementRef)
            val newListId = fixture.moduleWriter.lastRequestId(RpmCodec.LIST_REQUEST)
            assertTrue(newListId != oldListId)
            fixture.emitPayload(
                RpmCodec.LIST_RESPONSE,
                newListId,
                """{"apps":[{"packageName":"fresh.pkg","appName":"Fresh"}],"isFinished":true}""",
                ref = replacementRef,
            )
            assertEquals(
                listOf("fresh.pkg"),
                fixture.apps.view.apps
                    .map { it.packageName },
            )
        }

    // ------------------------------------------------------------------ operations

    @Test
    fun openBeforeReadyIsNotSent() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(pageActive = true)
            fixture.online()

            fixture.control.turn { fixture.apps.action(AppsAction.Open("a.pkg", SELECTION_ID)) }
            runCurrent()

            assertEquals(0, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
            assertTrue(
                fixture.apps.view.operations
                    .isEmpty(),
            )
            assertTrue(fixture.notices.contains("等待系统信息"), fixture.notices.toString())
        }

    @Test
    fun uninstallConfirmationCountsDownAndConfirmsOnce() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(listOf(TvApp("a.pkg", "Alpha")))

            fixture.control.turn { fixture.apps.action(AppsAction.AskUninstall("a.pkg", SELECTION_ID)) }
            val confirmation = assertNotNull(fixture.apps.view.confirmation)
            assertEquals("a.pkg", confirmation.packageName)
            assertEquals(30_000L, confirmation.remainingMillis)

            advanceTimeBy(1_000)
            runCurrent()
            val ticking = assertNotNull(fixture.apps.view.confirmation)
            assertTrue(ticking.remainingMillis in 1..29_500, "remaining was ${ticking.remainingMillis}")

            fixture.control.turn { fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id)) }
            assertNull(fixture.apps.view.confirmation)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST))
            val uninstallId = fixture.moduleWriter.lastRequestId(RpmCodec.UNINSTALL_REQUEST)
            fixture.emitPayload(
                RpmCodec.UNINSTALL_RESPONSE,
                uninstallId,
                """{"packageName":"a.pkg","result":0}""",
            )
            val operation =
                fixture.apps.view.operations
                    .single()
            assertEquals(AppsOperationKind.UNINSTALL, operation.kind)
            assertEquals(AppsStage.CONFIRMED, operation.stage)

            fixture.control.turn { fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id)) }
            runCurrent()
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST), "token must be single-use")
        }

    @Test
    fun expiredUninstallConfirmationCannotBeUsed() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(listOf(TvApp("a.pkg", "Alpha")))
            fixture.control.turn { fixture.apps.action(AppsAction.AskUninstall("a.pkg", SELECTION_ID)) }
            val confirmation = assertNotNull(fixture.apps.view.confirmation)

            advanceTimeBy(30_000)
            runCurrent()
            assertNull(fixture.apps.view.confirmation)

            fixture.control.turn { fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id)) }
            runCurrent()
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST))
        }

    @Test
    fun moduleSwitchInvalidatesPendingUninstallConfirmation() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(listOf(TvApp("a.pkg", "Alpha")))
            fixture.control.turn { fixture.apps.action(AppsAction.AskUninstall("a.pkg", SELECTION_ID)) }
            val confirmation = assertNotNull(fixture.apps.view.confirmation)

            fixture.emit(IdcInboundEvent.ModuleOffline(MODULE_REF))
            assertNull(fixture.apps.view.confirmation)

            fixture.control.turn { fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id)) }
            runCurrent()
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST))
        }

    @Test
    fun invalidInstallKeepsDialogOpenAndValidInstallMapsResultTwoToDownloadStarted() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())

            fixture.control.turn {
                fixture.apps.openInstallDialog()
                fixture.apps.submitInstall("", "not-a-url", SELECTION_ID)
            }
            assertTrue(fixture.apps.view.installDialogOpen)
            assertNotNull(fixture.apps.view.installError)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "file:///a.apk", SELECTION_ID) }
            assertTrue(fixture.apps.view.installDialogOpen)
            assertNotNull(fixture.apps.view.installError)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.control.turn {
                fixture.apps.submitInstall("a.pkg", "https://user:pw@example.test/a.apk", SELECTION_ID)
            }
            assertTrue(fixture.apps.view.installDialogOpen)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID) }
            assertTrue(!fixture.apps.view.installDialogOpen)
            assertNull(fixture.apps.view.installError)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))
            val firstId = fixture.moduleWriter.lastRequestId(RpmCodec.INSTALL_REQUEST)
            fixture.emitPayload(
                RpmCodec.INSTALL_RESPONSE,
                firstId,
                """{"packageName":"a.pkg","result":2}""",
            )
            var install =
                fixture.apps.view.operations
                    .single { it.kind == AppsOperationKind.INSTALL }
            assertEquals(AppsStage.DOWNLOAD_STARTED, install.stage)

            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID) }
            val secondId = fixture.moduleWriter.lastRequestId(RpmCodec.INSTALL_REQUEST)
            fixture.emitPayload(RpmCodec.INSTALL_RESPONSE, secondId, """{"packageName":"a.pkg","result":0}""")
            install =
                fixture.apps.view.operations
                    .last { it.kind == AppsOperationKind.INSTALL }
            assertEquals(AppsStage.ACKNOWLEDGED, install.stage)

            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID) }
            val thirdId = fixture.moduleWriter.lastRequestId(RpmCodec.INSTALL_REQUEST)
            fixture.emitPayload(RpmCodec.INSTALL_RESPONSE, thirdId, """{"packageName":"a.pkg","result":99}""")
            install =
                fixture.apps.view.operations
                    .last { it.kind == AppsOperationKind.INSTALL }
            assertEquals(AppsStage.REJECTED, install.stage)
        }

    @Test
    fun installStatusPushesMergeByPackageWithoutDedupingRepeats() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID) }
            val installId = fixture.moduleWriter.lastRequestId(RpmCodec.INSTALL_REQUEST)
            fixture.emitPayload(
                RpmCodec.INSTALL_RESPONSE,
                installId,
                """{"packageName":"a.pkg","result":2}""",
            )

            fixture.emitPayload(
                RpmCodec.INSTALL_STATUS,
                0,
                """{"appInfo":{"packageName":"a.pkg"},"appStatus":18,"errorCode":0}""",
            )
            // Interleave a second package so repeating a.pkg's identical status visibly
            // refreshes its tail position, proving no content-based deduplication dropped it.
            fixture.emitPayload(
                RpmCodec.INSTALL_STATUS,
                0,
                """{"appInfo":{"packageName":"b.pkg"},"appStatus":10,"errorCode":0}""",
            )
            assertEquals(
                listOf("a.pkg", "b.pkg"),
                fixture.apps.view.operations
                    .map { it.packageName },
            )

            fixture.emitPayload(
                RpmCodec.INSTALL_STATUS,
                0,
                """{"appInfo":{"packageName":"a.pkg"},"appStatus":18,"errorCode":0}""",
            )
            assertEquals(
                listOf("b.pkg", "a.pkg"),
                fixture.apps.view.operations
                    .map { it.packageName },
            )
            val aEntries =
                fixture.apps.view.operations.filter {
                    it.kind == AppsOperationKind.INSTALL && it.packageName == "a.pkg"
                }
            assertEquals(1, aEntries.size)
            assertEquals(AppsStage.CONFIRMED, aEntries.single().stage)
            val bEntries =
                fixture.apps.view.operations.filter {
                    it.kind == AppsOperationKind.INSTALL && it.packageName == "b.pkg"
                }
            assertEquals(listOf(AppsStage.DOWNLOAD_STARTED), bEntries.map { it.stage })
        }

    @Test
    fun operationSlotsEnforceMaxEightAndCancelFreesSlots() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = true
            fixture.readyWith(emptyList())
            // From here on writes stay unsettled until the test settles them.
            fixture.moduleWriter.autoComplete = false
            fixture.moduleWriter.completeNotWrittenOnRevoke = false

            fixture.control.turn {
                repeat(8) { index ->
                    fixture.apps.action(AppsAction.Open("pkg.n$index", SELECTION_ID))
                }
            }
            runCurrent()
            assertEquals(8, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
            assertEquals(
                8,
                fixture.apps.view.operations
                    .count { it.stage == AppsStage.SENDING },
            )

            fixture.control.turn { fixture.apps.action(AppsAction.Open("pkg.ninth", SELECTION_ID)) }
            runCurrent()
            assertEquals(8, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
            assertTrue(fixture.notices.contains("操作正忙，请稍后重试"), fixture.notices.toString())

            val cancelledHandles = fixture.moduleWriter.handles.takeLast(8)
            fixture.control.turn { fixture.apps.action(AppsAction.Cancel) }
            runCurrent()
            assertEquals(
                8,
                fixture.apps.view.operations
                    .count { it.stage == AppsStage.CANCELLED },
            )
            assertTrue(cancelledHandles.all { it.revoked })
            assertTrue(
                fixture.notices.any { it.contains("电视端操作可能继续") },
                fixture.notices.toString(),
            )

            // Cancelling frees the local slots immediately; late settlements from the
            // revoked writes must not disturb subsequent operations.
            fixture.control.turn { fixture.apps.action(AppsAction.Open("pkg.ninth", SELECTION_ID)) }
            runCurrent()
            assertEquals(9, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))

            cancelledHandles.forEach { it.completeNotWritten() }
            runCurrent()
            assertEquals(
                1,
                fixture.apps.view.operations
                    .count { it.packageName == "pkg.ninth" && it.stage == AppsStage.SENDING },
            )
        }

    @Test
    fun cancelledListAllowsImmediateRefreshAndIgnoresLateSettlement() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            runCurrent()
            fixture.moduleWriter.autoComplete = false
            fixture.moduleWriter.completeNotWrittenOnRevoke = false

            fixture.control.turn { fixture.apps.action(AppsAction.Refresh(SELECTION_ID)) }
            runCurrent()
            val listCountAfterRefresh = fixture.moduleWriter.count(RpmCodec.LIST_REQUEST)
            val stalledHandle = fixture.moduleWriter.handles.last()

            fixture.control.turn { fixture.apps.action(AppsAction.Cancel) }
            runCurrent()
            assertTrue(stalledHandle.revoked)
            assertEquals(AppsReadiness.READY, fixture.apps.view.readiness)

            fixture.control.turn { fixture.apps.action(AppsAction.Refresh(SELECTION_ID)) }
            runCurrent()
            assertEquals(listCountAfterRefresh + 1, fixture.moduleWriter.count(RpmCodec.LIST_REQUEST))
            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)

            stalledHandle.completeNotWritten()
            runCurrent()
            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)
        }

    @Test
    fun systemRequestUnavailableIsRecoverableByRefresh() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(pageActive = true)
            runCurrent()
            fixture.moduleWriter.unavailableTypes += RpmCodec.SYSTEM_REQUEST

            fixture.online()
            runCurrent()

            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)
            assertTrue(fixture.apps.view.canRetrySystemInfo)

            fixture.moduleWriter.unavailableTypes -= RpmCodec.SYSTEM_REQUEST
            fixture.control.turn { fixture.apps.action(AppsAction.Refresh(SELECTION_ID)) }
            runCurrent()

            assertEquals(2, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
            assertTrue(!fixture.apps.view.canRetrySystemInfo)

            val retriedId = fixture.moduleWriter.lastRequestId(RpmCodec.SYSTEM_REQUEST)
            fixture.emitPayload(RpmCodec.SYSTEM_RESPONSE, retriedId, "{}")
            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)
        }

    @Test
    fun systemRequestTimeoutIsRecoverableByRefresh() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            fixture.connected(pageActive = true)
            fixture.online()
            runCurrent()
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))

            advanceTimeBy(10_000)
            runCurrent()
            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)
            assertTrue(fixture.apps.view.canRetrySystemInfo)

            fixture.moduleWriter.autoComplete = true
            fixture.control.turn { fixture.apps.action(AppsAction.Refresh(SELECTION_ID)) }
            runCurrent()
            assertEquals(2, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
            assertTrue(!fixture.apps.view.canRetrySystemInfo)
        }

    @Test
    fun initialDirectoryOnlineDoesNotRevokeQueuedWake() =
        runTest {
            val fixture = Fixture(this)
            // Keep the wake write genuinely queued (unsettled) so an erroneous revoke on
            // ModuleOnline would actually flip wakeHandle.revoked.
            fixture.commandWriter.autoOutcome = null
            fixture.connected(pageActive = true)
            runCurrent()
            val wakeHandle = fixture.commandWriter.handles.single()
            assertTrue(!wakeHandle.revoked)

            // The module was already known from the initial directory: its online
            // event lands while the wake write is still queued.
            fixture.online()
            runCurrent()

            assertTrue(!wakeHandle.revoked, "queued wake write must survive the directory replay")
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
            wakeHandle.completeWritten()
            runCurrent()
        }

    @Test
    fun systemResponsePublishesLoadingWithoutReadyFlash() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected(pageActive = true)
            fixture.online()
            val systemRequestId = fixture.moduleWriter.lastRequestId(RpmCodec.SYSTEM_REQUEST)

            fixture.emitPayload(RpmCodec.SYSTEM_RESPONSE, systemRequestId, "{}")

            assertEquals(AppsReadiness.LOADING, fixture.apps.view.readiness)
            assertTrue(
                AppsReadiness.READY !in fixture.publishedReadiness,
                "observers must not see READY before the first list finishes: ${fixture.publishedReadiness}",
            )
        }

    @Test
    fun installStatusPushDoesNotOverwriteInFlightInstallStage() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID) }
            runCurrent()
            assertEquals(
                AppsStage.SENT,
                fixture.apps.view.operations
                    .single()
                    .stage,
            )

            // Status 22 (uninstalled) arrives while the request is still in flight:
            // it is its own projected fact and must not rewrite the SENT stage.
            fixture.emitPayload(
                RpmCodec.INSTALL_STATUS,
                0,
                """{"appInfo":{"packageName":"a.pkg"},"appStatus":22,"errorCode":0}""",
            )
            runCurrent()

            val stages =
                fixture.apps.view.operations
                    .filter { it.packageName == "a.pkg" }
                    .map { it.stage }
            assertTrue(AppsStage.SENT in stages, "in-flight stage must survive the push: $stages")
            assertTrue(AppsStage.UNINSTALLED in stages, "status 22 projects as uninstalled: $stages")

            val installId = fixture.moduleWriter.lastRequestId(RpmCodec.INSTALL_REQUEST)
            fixture.emitPayload(
                RpmCodec.INSTALL_RESPONSE,
                installId,
                """{"packageName":"a.pkg","result":2}""",
            )
            val installs =
                fixture.apps.view.operations
                    .filter { it.kind == AppsOperationKind.INSTALL }
            assertEquals(listOf(AppsStage.DOWNLOAD_STARTED), installs.map { it.stage })
        }

    @Test
    fun installValidationRejectsBadAuthorityPortAndPackageShapes() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            fixture.control.turn { fixture.apps.openInstallDialog() }

            fun rejected(
                packageName: String,
                url: String,
            ) {
                fixture.control.turn { fixture.apps.submitInstall(packageName, url, SELECTION_ID) }
                assertTrue(
                    fixture.apps.view.installDialogOpen,
                    "dialog must stay open for $packageName $url",
                )
                assertNotNull(fixture.apps.view.installError)
            }

            rejected("a.pkg", "http://[not-ip]/a.apk")
            rejected("a.pkg", "http://[::1]:0/a.apk")
            rejected("a.pkg", "http://[::1]:65536/a.apk")
            rejected("a.pkg", "http://example.com:99999/a.apk")
            rejected("bad pkg", "http://192.168.1.10/a.apk")
            rejected("1bad.pkg", "http://192.168.1.10/a.apk")
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "http://[::1]:8080/a.apk", SELECTION_ID) }
            assertTrue(!fixture.apps.view.installDialogOpen)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))
        }

    @Test
    fun installValidationRejectsBadIpv6ZoneAndNumericQuadAndAllowsEmptyPort() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            fixture.control.turn { fixture.apps.openInstallDialog() }

            fun rejected(url: String) {
                fixture.control.turn { fixture.apps.submitInstall("a.pkg", url, SELECTION_ID) }
                assertTrue(fixture.apps.view.installDialogOpen, "dialog must stay open for $url")
                assertNotNull(fixture.apps.view.installError)
            }

            // An IPv4 tail cannot be followed by compressed zero groups.
            rejected("http://[1.2.3.4::]/a.apk")
            // Zone ids are interface names: no punctuation, empty, or a second '%'.
            rejected("http://[fe80::1%eth!0]/a.apk")
            rejected("http://[fe80::1%]/a.apk")
            rejected("http://[fe80::1%eth%30]/a.apk")
            // A four-part all-numeric host is an IPv4 attempt, never a DNS name.
            rejected("http://999.999.999.999/a.apk")
            rejected("http://256.1.1.1/a.apk")
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            // RFC 3986 port is *DIGIT: an empty port means the scheme default.
            fixture.control.turn { fixture.apps.submitInstall("a.pkg", "http://example.com:/a.apk", SELECTION_ID) }
            assertTrue(!fixture.apps.view.installDialogOpen)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.control.turn {
                fixture.apps.openInstallDialog()
                fixture.apps.submitInstall("a.pkg", "http://[fe80::1%eth0]/a.apk", SELECTION_ID)
            }
            assertTrue(!fixture.apps.view.installDialogOpen)
            assertEquals(2, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))
        }

    @Test
    fun staleSelectionActionsAreRejected() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())

            fixture.control.turn { fixture.apps.action(AppsAction.Open("a.pkg", SELECTION_ID + 99)) }
            runCurrent()
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
            assertTrue(fixture.notices.contains("设备已切换，请重试"), fixture.notices.toString())

            fixture.control.turn {
                fixture.apps.openInstallDialog()
                fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID + 99)
            }
            assertTrue(fixture.apps.view.installDialogOpen)
            assertEquals("设备已切换，请重试", fixture.apps.view.installError)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))
        }

    @Test
    fun staleConfirmationTokenCannotCloseNewPopup() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(listOf(TvApp("a.pkg", "Alpha"), TvApp("b.pkg", "Beta")))

            fixture.control.turn { fixture.apps.action(AppsAction.AskUninstall("a.pkg", SELECTION_ID)) }
            val first = assertNotNull(fixture.apps.view.confirmation)
            fixture.control.turn { fixture.apps.action(AppsAction.AskUninstall("b.pkg", SELECTION_ID)) }
            val second = assertNotNull(fixture.apps.view.confirmation)
            assertTrue(second.id != first.id)

            fixture.control.turn { fixture.apps.action(AppsAction.ConfirmUninstall(first.id)) }
            runCurrent()
            assertEquals(second.id, assertNotNull(fixture.apps.view.confirmation).id)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST))

            fixture.control.turn { fixture.apps.action(AppsAction.DismissUninstall(first.id)) }
            assertEquals(second.id, assertNotNull(fixture.apps.view.confirmation).id)

            fixture.control.turn { fixture.apps.action(AppsAction.ConfirmUninstall(second.id)) }
            assertNull(fixture.apps.view.confirmation)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST))
        }

    // ------------------------------------------------------------------ close

    @Test
    fun closeRevokesUnsettledOperationsAndRejectsFurtherActions() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            fixture.moduleWriter.autoComplete = false
            fixture.control.turn { fixture.apps.action(AppsAction.Open("a.pkg", SELECTION_ID)) }
            runCurrent()
            val pendingHandle = fixture.moduleWriter.handles.last()

            fixture.control.turn { fixture.apps.close() }
            runCurrent()

            assertNull(fixture.observer)
            assertTrue(pendingHandle.revoked)
            fixture.control.turn { fixture.apps.action(AppsAction.Open("b.pkg", SELECTION_ID)) }
            runCurrent()
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
        }

    private companion object {
        const val SELECTION_ID = 1L
        const val IDC_SESSION_ID = 10L
        val MODULE_REF =
            IdcModuleRef(
                selectionId = SELECTION_ID,
                idcSessionId = IDC_SESSION_ID,
                moduleId = 7,
                instanceId = 1L,
                key = ModuleKey(name = "com.yunos.idc.appstore", category = ""),
            )
    }
}

/** RPM frame shape and page validation, built byte by byte to stay independent of the encoder. */
class RpmCodecTest {
    @Test
    fun decodeReadsBigEndianHeaderAndRejectsOutOfRangeSizes() {
        val body = """{"result":2}""".toByteArray(Charsets.UTF_8)
        val payload =
            ByteBuffer
                .allocate(8 + body.size)
                .putInt(RpmCodec.INSTALL_RESPONSE)
                .putInt(42)
                .put(body)
                .array()
        val message = assertNotNull(RpmCodec.decode(payload))
        assertEquals(8, message.type)
        assertEquals(42, message.requestId)
        assertEquals(2, message.int("result"))
        assertNull(RpmCodec.decode(ByteArray(9)))
        assertNull(RpmCodec.decode(ByteArray(262_145)))
        assertNull(
            RpmCodec.decode(
                ByteBuffer
                    .allocate(10)
                    .putInt(5)
                    .putInt(1)
                    .putShort(0)
                    .array(),
            ),
        )
    }

    @Test
    fun status22IsUninstalledNeverRejected() {
        assertEquals(AppsStage.UNINSTALLED, RpmCodec.installationStage(22))
        assertEquals(AppsStage.REJECTED, RpmCodec.installationStage(20))
        assertEquals(AppsStage.CONFIRMED, RpmCodec.installationStage(18))
    }

    @Test
    fun operationRequestCarriesTypeRequestAndInstallFields() {
        val payload =
            RpmCodec.operationRequest(
                AppsOperationKind.INSTALL,
                7,
                "a.pkg",
                url = "http://192.168.1.10/a.apk",
            )
        val header = ByteBuffer.wrap(payload)
        assertEquals(RpmCodec.INSTALL_REQUEST, header.int)
        assertEquals(7, header.int)
        val bodyText = String(payload, 8, payload.size - 8, Charsets.UTF_8)
        assertTrue(bodyText.contains(""""packageName":"a.pkg""""), bodyText)
        assertTrue(bodyText.contains(""""apkUrl":"http://192.168.1.10/a.apk""""), bodyText)
        assertContentEquals(payload, RpmCodec.decode(payload)?.let { RpmCodec.encode(it.type, it.requestId, it.body) })
    }

    @Test
    fun appsFieldAcceptsArraySingleObjectAndMissingButRejectsAnyBadItem() {
        fun messageWith(bodyJson: String): RpmCodec.Message {
            val body = Json.parseToJsonElement(bodyJson) as JsonObject
            return RpmCodec.Message(RpmCodec.LIST_RESPONSE, 1, body)
        }

        assertEquals(
            listOf(TvApp("a.pkg", "Alpha", "1")),
            RpmCodec.apps(messageWith("""{"apps":[{"packageName":"a.pkg","appName":"Alpha","versionName":"1"}]}""")),
        )
        assertEquals(
            listOf(TvApp("a.pkg", "Alpha", "")),
            RpmCodec.apps(messageWith("""{"apps":{"packageName":"a.pkg","appName":"Alpha"}}""")),
        )
        assertEquals(emptyList(), RpmCodec.apps(messageWith("{}")))
        assertNull(RpmCodec.apps(messageWith("""{"apps":[{"packageName":"a.pkg"},{"packageName":""}]}""")))
        assertNull(RpmCodec.apps(messageWith("""{"apps":[{"packageName":"a.pkg","appName":"${"x".repeat(257)}"}]}""")))
        assertNull(
            RpmCodec.apps(messageWith("""{"apps":[{"packageName":"a.pkg","versionName":"${"v".repeat(129)}"}]}""")),
        )
        assertNull(RpmCodec.apps(messageWith("""{"apps":[42]}""")))
        assertNull(RpmCodec.apps(messageWith("""{"apps":"nope"}""")))
    }
}
