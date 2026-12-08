package app.tvlink.app

import app.tvlink.link.ControlAccess
import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.link.ModuleKey
import app.tvlink.link.MonotonicClock
import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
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
 * install result mapping, install-status pushes, slot accounting until the real
 * write settles, and the close report (依据 spec S12 与 inventory 3.7).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppsServiceTest {
    private class FakeHandle : IdcFrameWriterHandle {
        val outcome = CompletableDeferred<IdcTransport.WriteResult>()
        override val result = outcome
        override val selectionId: Long = SELECTION_ID
        override val idcSessionId: Long = IDC_SESSION_ID
        var revoked = false
        var released = false
        var completeNotWrittenOnRevoke = true

        override fun revoke() {
            revoked = true
            if (completeNotWrittenOnRevoke && !outcome.isCompleted) {
                outcome.complete(IdcTransport.WriteResult.NotWritten("Revoked"))
            }
        }

        override fun release() {
            released = true
        }

        fun completeWritten() {
            outcome.complete(IdcTransport.WriteResult.Written(0))
        }

        fun completeNotWritten() {
            outcome.complete(IdcTransport.WriteResult.NotWritten("Revoked"))
        }
    }

    private class FakeModuleWriter {
        var autoComplete = true
        var completeNotWrittenOnRevoke = true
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
            RpmCodec.decode(payload)?.let { messages += it }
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
        var autoOutcome: IdcTransport.WriteResult? = IdcTransport.WriteResult.Written(0)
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
        val filters = mutableListOf<IdcInboundFilter>()
        var observer: IdcInboundObserver? = null

        private val immediateControl =
            object : ControlAccess {
                override fun <T> turn(block: () -> T): T = block()
            }

        val apps =
            AppsService(
                scope = scope.backgroundScope,
                clock = clock,
                control = immediateControl,
                requireTurn = {},
                observeInboundFiltered = { filter, inboundObserver ->
                    filters += filter
                    observer = inboundObserver
                    AutoCloseable { if (observer === inboundObserver) observer = null }
                },
                writeFrame = commandWriter::write,
                writeModule = moduleWriter::write,
                notify = { notices += it },
            )

        fun connected(pageActive: Boolean = true) {
            apps.onSelectionState(
                selectionId = SELECTION_ID,
                idcSessionId = IDC_SESSION_ID,
                connected = true,
                pageActive = pageActive,
            )
        }

        fun emit(event: IdcInboundEvent) {
            checkNotNull(observer).onEvent(event)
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

            fixture.apps.setPageActive(true)
            runCurrent()

            assertEquals(listOf(IdcConst.ID_CMD_LAUNCH_STH), fixture.commandWriter.packetIds)
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.SYSTEM_REQUEST))
            assertEquals(AppsReadiness.WAITING_FOR_SYSTEM_INFO, fixture.apps.view.readiness)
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

            fixture.apps.action(AppsAction.Refresh, SELECTION_ID)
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

            fixture.apps.action(AppsAction.Refresh, SELECTION_ID)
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

            fixture.apps.action(AppsAction.Open("a.pkg"), SELECTION_ID)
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

            fixture.apps.action(AppsAction.AskUninstall("a.pkg"), SELECTION_ID)
            val confirmation = assertNotNull(fixture.apps.view.confirmation)
            assertEquals("a.pkg", confirmation.packageName)
            assertEquals(30_000L, confirmation.remainingMillis)

            advanceTimeBy(1_000)
            runCurrent()
            val ticking = assertNotNull(fixture.apps.view.confirmation)
            assertTrue(ticking.remainingMillis in 1..29_500, "remaining was ${ticking.remainingMillis}")

            fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id), SELECTION_ID)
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

            fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id), SELECTION_ID)
            runCurrent()
            assertEquals(1, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST), "token must be single-use")
        }

    @Test
    fun expiredUninstallConfirmationCannotBeUsed() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(listOf(TvApp("a.pkg", "Alpha")))
            fixture.apps.action(AppsAction.AskUninstall("a.pkg"), SELECTION_ID)
            val confirmation = assertNotNull(fixture.apps.view.confirmation)

            advanceTimeBy(30_000)
            runCurrent()
            assertNull(fixture.apps.view.confirmation)

            fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id), SELECTION_ID)
            runCurrent()
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST))
        }

    @Test
    fun moduleSwitchInvalidatesPendingUninstallConfirmation() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(listOf(TvApp("a.pkg", "Alpha")))
            fixture.apps.action(AppsAction.AskUninstall("a.pkg"), SELECTION_ID)
            val confirmation = assertNotNull(fixture.apps.view.confirmation)

            fixture.emit(IdcInboundEvent.ModuleOffline(MODULE_REF))
            assertNull(fixture.apps.view.confirmation)

            fixture.apps.action(AppsAction.ConfirmUninstall(confirmation.id), SELECTION_ID)
            runCurrent()
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.UNINSTALL_REQUEST))
        }

    @Test
    fun invalidInstallKeepsDialogOpenAndValidInstallMapsResultTwoToDownloadStarted() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())

            fixture.apps.openInstallDialog()
            fixture.apps.submitInstall("", "not-a-url", SELECTION_ID)
            assertTrue(fixture.apps.view.installDialogOpen)
            assertNotNull(fixture.apps.view.installError)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.apps.submitInstall("a.pkg", "file:///a.apk", SELECTION_ID)
            assertTrue(fixture.apps.view.installDialogOpen)
            assertNotNull(fixture.apps.view.installError)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.apps.submitInstall("a.pkg", "https://user:pw@example.test/a.apk", SELECTION_ID)
            assertTrue(fixture.apps.view.installDialogOpen)
            assertEquals(0, fixture.moduleWriter.count(RpmCodec.INSTALL_REQUEST))

            fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID)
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

            fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID)
            val secondId = fixture.moduleWriter.lastRequestId(RpmCodec.INSTALL_REQUEST)
            fixture.emitPayload(RpmCodec.INSTALL_RESPONSE, secondId, """{"packageName":"a.pkg","result":0}""")
            install =
                fixture.apps.view.operations
                    .last { it.kind == AppsOperationKind.INSTALL }
            assertEquals(AppsStage.ACKNOWLEDGED, install.stage)

            fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID)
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
            fixture.apps.submitInstall("a.pkg", "http://192.168.1.10/a.apk", SELECTION_ID)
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
            var entries =
                fixture.apps.view.operations.filter {
                    it.kind == AppsOperationKind.INSTALL && it.packageName == "a.pkg"
                }
            assertEquals(1, entries.size)
            assertEquals(AppsStage.CONFIRMED, entries.single().stage)

            // The identical push again is still applied: no content-based dedupe.
            fixture.emitPayload(
                RpmCodec.INSTALL_STATUS,
                0,
                """{"appInfo":{"packageName":"a.pkg"},"appStatus":18,"errorCode":0}""",
            )
            entries =
                fixture.apps.view.operations.filter {
                    it.kind == AppsOperationKind.INSTALL && it.packageName == "a.pkg"
                }
            assertEquals(1, entries.size)
            assertEquals(AppsStage.CONFIRMED, entries.single().stage)

            fixture.emitPayload(
                RpmCodec.INSTALL_STATUS,
                0,
                """{"appInfo":{"packageName":"b.pkg"},"appStatus":10,"errorCode":0}""",
            )
            val other =
                fixture.apps.view.operations.filter {
                    it.kind == AppsOperationKind.INSTALL && it.packageName == "b.pkg"
                }
            assertEquals(listOf(AppsStage.DOWNLOAD_STARTED), other.map { it.stage })
        }

    @Test
    fun cancelledOperationsHoldSlotsUntilWritesSettle() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = true
            fixture.readyWith(emptyList())
            // From here on writes stay unsettled until the test settles them.
            fixture.moduleWriter.autoComplete = false
            fixture.moduleWriter.completeNotWrittenOnRevoke = false

            repeat(8) { index ->
                fixture.apps.action(AppsAction.Open("pkg.$index"), SELECTION_ID)
            }
            runCurrent()
            assertEquals(8, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
            assertEquals(
                8,
                fixture.apps.view.operations
                    .count { it.stage == AppsStage.SENDING },
            )

            fixture.apps.action(AppsAction.Open("pkg.ninth"), SELECTION_ID)
            runCurrent()
            assertEquals(8, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
            assertTrue(fixture.notices.contains("操作正忙，请稍后重试"), fixture.notices.toString())

            fixture.apps.action(AppsAction.Cancel, SELECTION_ID)
            runCurrent()
            assertEquals(
                8,
                fixture.apps.view.operations
                    .count { it.stage == AppsStage.CANCELLED },
            )
            assertTrue(
                fixture.notices.any { it.contains("电视端操作可能继续") },
                fixture.notices.toString(),
            )

            // Cancelled locally, but the writes have not settled: the slot is still held.
            fixture.apps.action(AppsAction.Open("pkg.ninth"), SELECTION_ID)
            runCurrent()
            assertEquals(8, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))

            fixture.moduleWriter.handles
                .takeLast(8)
                .forEach { it.completeNotWritten() }
            runCurrent()
            fixture.apps.action(AppsAction.Open("pkg.ninth"), SELECTION_ID)
            runCurrent()
            assertEquals(9, fixture.moduleWriter.count(RpmCodec.OPEN_REQUEST))
        }

    @Test
    fun deferredInitialListResumesOnceCancelledListWriteSettles() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            // Settle the initial list write first, so the refresh below is the
            // stalled one whose settlement must resume the deferred demand.
            runCurrent()
            fixture.moduleWriter.autoComplete = false
            fixture.moduleWriter.completeNotWrittenOnRevoke = false

            fixture.apps.action(AppsAction.Refresh, SELECTION_ID)
            runCurrent()
            val listCountAfterRefresh = fixture.moduleWriter.count(RpmCodec.LIST_REQUEST)
            val stalledHandle = fixture.moduleWriter.handles.last()

            // Leave and re-enter the page before the cancelled write settles: the new
            // initial-list demand is deferred behind isListWriteUnsettled until settlement.
            fixture.apps.setPageActive(false)
            fixture.apps.setPageActive(true)
            runCurrent()
            assertEquals(listCountAfterRefresh, fixture.moduleWriter.count(RpmCodec.LIST_REQUEST))

            stalledHandle.completeNotWritten()
            runCurrent()
            assertEquals(listCountAfterRefresh + 1, fixture.moduleWriter.count(RpmCodec.LIST_REQUEST))
        }

    // ------------------------------------------------------------------ close

    @Test
    fun closeFreezesUnsettledWriteAtTheCommonDeadline() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            fixture.moduleWriter.autoComplete = false
            fixture.moduleWriter.completeNotWrittenOnRevoke = false
            fixture.apps.action(AppsAction.Open("a.pkg"), SELECTION_ID)
            runCurrent()
            val handle = fixture.moduleWriter.handles.last()

            fixture.apps.beginClose(fixture.clock.nowMillis() + 5_000)
            assertNull(fixture.apps.closeResult())

            advanceTimeBy(5_000)
            runCurrent()
            val frozen = assertNotNull(fixture.apps.closeResult())
            assertEquals(false, frozen.closed)
            assertEquals("Apps", frozen.failedOwner)
            assertTrue(frozen.unsettled >= 1)

            handle.completeWritten()
            runCurrent()
            assertEquals(frozen, fixture.apps.closeResult(), "a late settlement must not rewrite the freeze")
        }

    @Test
    fun closeWithoutUnsettledWorkReportsClosed() =
        runTest {
            val fixture = Fixture(this)
            fixture.readyWith(emptyList())
            runCurrent()

            fixture.apps.beginClose(fixture.clock.nowMillis() + 5_000)
            runCurrent()

            assertEquals(true, fixture.apps.closeResult()?.closed)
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
