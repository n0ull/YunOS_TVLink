package app.tvlink.apps

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcAccess
import app.tvlink.connection.IdcContext
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.IdcWriter
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.connection.SelectedTarget
import app.tvlink.connection.WriterAdmission
import app.tvlink.coordination.CloseReport
import app.tvlink.coordination.ControlLoop
import app.tvlink.coordination.MonotonicClock
import app.tvlink.device.DeviceTarget
import app.tvlink.proto.idc.CmdLaunchSth
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.IdcPacket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class AppsTest {
    @Test
    fun pageDemandWaitsForConnectionAndPreparationIsSingleFlight() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                val connected = driver.context
                driver.context = connected.copy(session = null)
                driver.page(1)
                assertEquals(AppsReadiness.NO_CONNECTION, driver.view.readiness)
                assertNull(driver.idc.writes.poll())
                driver.context = connected
                driver.input()
                val wake = driver.idc.next()
                assertEquals(RpmCodec.WAKE_ACTION, assertIs<CmdLaunchSth>(wake.command).action)
                repeat(3) { driver.page(1) }
                assertNull(driver.idc.writes.poll())
                driver.idc.online()
                driver.idc.online()
                driver.pumpUntil { driver.view.readiness == AppsReadiness.WAITING_FOR_SYSTEM_INFO }
                assertNull(driver.idc.writes.poll(), "Module availability cannot overtake the in-flight wake receipt")
                wake.complete()
                val info = driver.nextAfterPumping(RpmCodec.SYSTEM_REQUEST)
                driver.idc.respond(info, RpmCodec.SYSTEM_RESPONSE, "{}")
                driver.pumpOne()
                assertNull(driver.idc.writes.poll(), "An early response cannot start a second write on the same writer")
                info.complete()
                val list = driver.nextAfterPumping(RpmCodec.LIST_REQUEST)
                list.complete()
                driver.idc.respond(list, RpmCodec.LIST_RESPONSE, """{"isFinished":true,"apps":[]}""")
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertEquals(AppsReadiness.READY, driver.view.readiness)
                assertTrue(driver.view.apps.isEmpty())
                assertNull(assertIs<AppsRefresh.Finished>(driver.view.refresh).problem)
            }
        }

    @Test
    fun leavingBeforeConnectionClearsOnlyTheMatchingVisitDemand() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                val connected = driver.context
                driver.context = connected.copy(session = null)
                driver.page(1)
                driver.page(null)
                driver.context = connected
                driver.input()
                driver.idc.online()
                driver.pumpOne()
                assertNull(driver.idc.writes.poll())
                driver.page(2)
                val info = driver.idc.next()
                assertEquals(RpmCodec.SYSTEM_REQUEST, info.message?.type)
            }
        }

    @Test
    fun paginationMergesObjectsAndQuotedBracesAndCoalescesOneRefreshAfterPackageChange() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                val list = driver.prepare()
                driver.action(AppsAction.Refresh(1))
                assertNull(driver.idc.writes.poll())
                list.complete()
                driver.idc.respond(
                    list,
                    RpmCodec.LIST_RESPONSE,
                    """{"apps":{"packageName":"com.a","appName":"A {quoted}"}}""",
                )
                driver.idc.respond(list, RpmCodec.LIST_RESPONSE, """{"apps":[{"packageName":"com.b"}]}""")
                driver.idc.respond(
                    list,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":[{"packageName":"com.wrong"}]}""",
                    request = 999,
                )
                driver.idc.respond(
                    list,
                    RpmCodec.INSTALL_STATUS,
                    """{"appInfo":{"packageName":"com.new"},"appStatus":18}""",
                    request = 0,
                )
                driver.idc.respond(
                    list,
                    RpmCodec.INSTALL_STATUS,
                    """{"appInfo":{"packageName":"com.new"},"appStatus":18}""",
                    request = 0,
                )
                driver.idc.respond(
                    list,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":[{"packageName":"com.a","appName":"A {quoted}"}]}""",
                )
                val refresh = driver.nextAfterPumping(RpmCodec.LIST_REQUEST)
                assertNotEquals(list.message?.requestId, refresh.message?.requestId)
                assertEquals(
                    setOf("com.a", "com.b"),
                    driver.view.apps
                        .map { it.packageName }
                        .toSet(),
                )
                driver.idc.respond(
                    list,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":[{"packageName":"com.stale"}]}""",
                )
                refresh.complete()
                driver.idc.respond(refresh, RpmCodec.LIST_RESPONSE, """{"isFinished":true,"apps":[]}""")
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertTrue(driver.view.apps.isEmpty())
                assertNull(driver.idc.writes.poll())
            }
        }

    @Test
    fun moduleReuseTerminatesOldRequestsAndDoesNotAdoptTheirLatePages() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                val old = driver.prepare()
                old.complete()
                val previous = driver.idc.module
                driver.idc.offline()
                driver.idc.module = previous.copy(instanceId = previous.instanceId + 1)
                driver.idc.online()
                val candidate = driver.nextWrite()
                val info =
                    if (candidate.command != null) {
                        assertIs<CmdLaunchSth>(candidate.command)
                        candidate.complete()
                        driver.nextAfterPumping(RpmCodec.SYSTEM_REQUEST)
                    } else {
                        candidate
                    }
                assertEquals(RpmCodec.SYSTEM_REQUEST, info.message?.type)
                assertNotEquals(old.ref, info.ref)
                assertNotEquals(old.message?.requestId, info.message?.requestId)
                driver.idc.respond(
                    old,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":[{"packageName":"com.old"}]}""",
                )
                info.complete()
                driver.idc.respond(info, RpmCodec.SYSTEM_RESPONSE, "{}")
                val fresh = driver.nextAfterPumping(RpmCodec.LIST_REQUEST)
                fresh.complete()
                driver.idc.respond(
                    fresh,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":{"packageName":"com.new"}}""",
                )
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertEquals(listOf("com.new"), driver.view.apps.map { it.packageName })
            }
        }

    @Test
    fun concurrentSideEffectsUseTheirOwnEchoAndInstallationObservationsDoNotConfirmAnotherRequest() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                driver.action(AppsAction.Install(1, "com.a", "http://example.test/a.apk"))
                val install = driver.idc.next()
                driver.action(AppsAction.Open(1, "com.b"))
                val open = driver.idc.next()
                install.complete()
                open.complete()
                driver.pumpUntil { driver.view.operations.count { it.stage == AppsOperationStage.SENT } == 2 }
                driver.idc.respond(install, RpmCodec.INSTALL_RESPONSE, """{"packageName":"com.a","result":2}""")
                driver.idc.respond(open, RpmCodec.OPEN_RESPONSE, """{"packageName":"com.wrong","result":0}""")
                driver.idc.respond(
                    install,
                    RpmCodec.INSTALL_STATUS,
                    """{"appInfo":{"packageName":"com.a"},"appStatus":18}""",
                    request = 0,
                )
                driver.pumpUntil { driver.view.installations.isNotEmpty() }
                assertEquals(
                    AppsOperationStage.DOWNLOAD_STARTED,
                    driver.view.operations
                        .first { it.packageName == "com.a" }
                        .stage,
                )
                assertEquals(
                    AppsOperationStage.SENT,
                    driver.view.operations
                        .first { it.packageName == "com.b" }
                        .stage,
                )
                driver.idc.respond(open, RpmCodec.OPEN_RESPONSE, """{"packageName":"com.b","result":0}""")
                driver.pumpUntil {
                    driver.view.operations.any {
                        it.packageName == "com.b" &&
                            it.stage == AppsOperationStage.CONFIRMED
                    }
                }
                assertEquals(
                    InstallationStatus.INSTALLED,
                    driver.view.installations
                        .single()
                        .status,
                )
            }
        }

    @Test
    fun confirmationIsSingleUseAndCannotCrossTargets() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                driver.action(AppsAction.AskUninstall(1, "com.a"))
                val confirmation = assertNotNull(driver.view.confirmation)
                driver.action(AppsAction.ConfirmUninstall(confirmation.id))
                val uninstall = driver.idc.next()
                assertEquals(RpmCodec.UNINSTALL_REQUEST, uninstall.message?.type)
                driver.action(AppsAction.ConfirmUninstall(confirmation.id))
                assertEquals(AppsProblem.STALE_TARGET, driver.view.lastRejection)
                assertNull(driver.idc.writes.poll())
                uninstall.complete()
                driver.action(AppsAction.AskUninstall(1, "com.b"))
                val stale = assertNotNull(driver.view.confirmation)
                driver.context = IdcContext(SelectedTarget(2, DeviceTarget("127.0.0.2")))
                driver.input()
                driver.action(AppsAction.ConfirmUninstall(stale.id))
                assertNull(driver.view.confirmation)
                assertEquals(AppsProblem.STALE_TARGET, driver.view.lastRejection)
                assertNull(driver.idc.writes.poll())
            }
        }

    @Test
    fun timeoutKeepsTheRealWriteChargedAndCloseReportsItUntilTheReceiptSettles() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                driver.action(AppsAction.Refresh(1))
                val blocked = driver.idc.next()
                driver.clock.advance(10_000)
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertEquals(AppsProblem.TIMEOUT, assertIs<AppsRefresh.Finished>(driver.view.refresh).problem)
                assertEquals(listOf(driver.context.session), driver.idc.suspected.toList())
                driver.action(AppsAction.Refresh(1))
                assertEquals(AppsProblem.BUSY, driver.view.lastRejection)
                assertNull(driver.idc.writes.poll())
                driver.module.beginClose()
                assertIs<CloseReport.Failed>(driver.module.close(driver.clock.now()))
                blocked.receipt.complete(IdcConnection.WriteResult.NotWritten("Revoked"))
                withTimeout(2_000) { driver.module.awaitStopped() }
                assertEquals(CloseReport.Closed, driver.module.close(driver.clock.now()))
            }
        }

    @Test
    fun cancelledSideEffectStillConsumesItsSlotUntilWritingActuallySettles() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                val writes =
                    (1..8).map {
                        driver.action(AppsAction.Open(1, "com.app$it"))
                        driver.idc.next()
                    }
                driver.action(AppsAction.Open(1, "com.ninth"))
                assertEquals(AppsProblem.BUSY, driver.view.lastRejection)
                val old =
                    driver.view.operations
                        .first()
                        .operationId
                driver.action(AppsAction.Cancel(old))
                driver.action(AppsAction.Open(1, "com.ninth"))
                assertEquals(AppsProblem.BUSY, driver.view.lastRejection)
                assertNull(driver.idc.writes.poll())
                writes.first().receipt.complete(IdcConnection.WriteResult.NotWritten("Revoked"))
                driver.pumpOne()
                driver.action(AppsAction.Open(1, "com.ninth"))
                assertEquals(
                    "com.ninth",
                    driver.idc
                        .next()
                        .message
                        ?.string("packageName"),
                )
                assertEquals(8, driver.view.operations.count { it.stage == AppsOperationStage.SENDING })
            }
        }

    @Test
    fun interruptedPagesKeepTheLastCompleteListAndConfirmationExpires() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                val first = driver.prepare()
                first.complete()
                driver.idc.respond(
                    first,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":{"packageName":"com.saved"}}""",
                )
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                driver.action(AppsAction.Refresh(1))
                val interrupted = driver.idc.next()
                interrupted.complete()
                driver.idc.respond(
                    interrupted,
                    RpmCodec.LIST_RESPONSE,
                    """{"isInterrupt":true,"apps":{"packageName":"com.partial"}}""",
                )
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertEquals(AppsProblem.INTERRUPTED, assertIs<AppsRefresh.Finished>(driver.view.refresh).problem)
                assertEquals(listOf("com.saved"), driver.view.apps.map { it.packageName })
                driver.action(AppsAction.AskUninstall(1, "com.saved"))
                val token = assertNotNull(driver.view.confirmation).id
                driver.clock.advance(30_000)
                driver.pumpUntil { driver.view.confirmation == null }
                driver.action(AppsAction.ConfirmUninstall(token))
                assertEquals(AppsProblem.STALE_TARGET, driver.view.lastRejection)
                assertNull(driver.idc.writes.poll())
            }
        }

    @Test
    fun expiredConfirmationCannotBeUsedBeforeTheTimerInputIsProcessed() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                driver.action(AppsAction.AskUninstall(1, "com.saved"))
                val token = assertNotNull(driver.view.confirmation).id

                driver.clock.advance(30_000)
                driver.action(AppsAction.ConfirmUninstall(token))

                assertNull(driver.view.confirmation)
                assertEquals(AppsProblem.STALE_TARGET, driver.view.lastRejection)
                assertTrue(driver.view.operations.isEmpty())
            }
        }

    @Test
    fun queuedPackageRefreshSurvivesAnInvalidPageAndWaitsForThePreviousWrite() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                driver.action(AppsAction.Refresh(1))
                val blocked = driver.idc.next()
                driver.idc.respond(
                    blocked,
                    RpmCodec.INSTALL_STATUS,
                    """{"appInfo":{"packageName":"com.changed"},"appStatus":18}""",
                    request = 0,
                )
                driver.pumpUntil { driver.view.installations.isNotEmpty() }
                driver.idc.respond(blocked, RpmCodec.LIST_RESPONSE, """{"isFinished":true,"apps":[42]}""")
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertEquals(AppsProblem.INVALID_RESPONSE, assertIs<AppsRefresh.Finished>(driver.view.refresh).problem)
                assertNull(driver.idc.writes.poll())

                blocked.complete()
                val followUp = driver.nextAfterPumping(RpmCodec.LIST_REQUEST)
                assertEquals(blocked.ref, followUp.ref)
                assertTrue(blocked.message?.requestId != followUp.message?.requestId)
            }
        }

    @Test
    fun leavingThePageClearsAPackageRefreshDemandWhileAListIsInFlight() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                driver.page(1)
                driver.action(AppsAction.Refresh(1))
                val blocked = driver.idc.next()
                driver.idc.respond(
                    blocked,
                    RpmCodec.INSTALL_STATUS,
                    """{"appInfo":{"packageName":"com.changed"},"appStatus":18}""",
                    request = 0,
                )
                driver.pumpUntil { driver.view.installations.isNotEmpty() }
                driver.page(null)
                blocked.complete()
                driver.idc.respond(blocked, RpmCodec.LIST_RESPONSE, """{"isFinished":true,"apps":[]}""")
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertNull(driver.idc.writes.poll())
            }
        }

    @Test
    fun installAcknowledgementDoesNotClaimInstallationCompleted() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                driver.ready()
                driver.action(AppsAction.Install(1, "com.a", "https://example.test/a.apk"))
                val install = driver.idc.next()
                install.complete()
                driver.idc.respond(install, RpmCodec.INSTALL_RESPONSE, """{"result":0}""")
                driver.pumpUntil {
                    driver.view.operations
                        .single()
                        .stage == AppsOperationStage.ACKNOWLEDGED
                }
                assertTrue(driver.view.installations.isEmpty())
            }
        }

    @Test
    fun identicalUnidentifiedPackageChangesAfterACompletedRefreshCannotBeDiscarded() =
        runBlocking<Unit> {
            AppsDriver().use { driver ->
                val first = driver.prepare()
                first.complete()
                driver.idc.respond(first, RpmCodec.LIST_RESPONSE, """{"isFinished":true,"apps":[]}""")
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                val notification = """{"appInfo":{"packageName":"com.a"},"appStatus":18}"""
                driver.idc.respond(first, RpmCodec.INSTALL_STATUS, notification, request = 0)
                val refreshed = driver.nextAfterPumping(RpmCodec.LIST_REQUEST)
                refreshed.complete()
                driver.idc.respond(
                    refreshed,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":{"packageName":"com.a","versionCode":1}}""",
                )
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                driver.idc.respond(first, RpmCodec.INSTALL_STATUS, notification, request = 0)
                val updated = driver.nextAfterPumping(RpmCodec.LIST_REQUEST)
                updated.complete()
                driver.idc.respond(
                    updated,
                    RpmCodec.LIST_RESPONSE,
                    """{"isFinished":true,"apps":{"packageName":"com.a","versionCode":2}}""",
                )
                driver.pumpUntil { driver.view.refresh is AppsRefresh.Finished }
                assertEquals(
                    2L,
                    driver.view.apps
                        .single()
                        .versionCode,
                )
            }
        }

    @Test
    fun oversizedAndInvalidUrlsAreRejectedBeforeDispatch() {
        assertEquals(false, isValidAppsAction(AppsAction.Install(1, "com.a", "file:///a.apk")))
        assertEquals(
            false,
            isValidAppsAction(AppsAction.Install(1, "com.a", "https://user:password@example.test/a.apk")),
        )
        assertEquals(false, isValidAppsAction(AppsAction.Open(1, "a".repeat(257))))
        assertTrue(isValidAppsAction(AppsAction.Install(1, "com.a", "https://example.test/a.apk")))
    }
}

private class AppsClock : MonotonicClock {
    private val time = MutableStateFlow(0L)

    override fun now() = time.value

    override suspend fun waitUntil(deadline: Long) {
        time.first { it >= deadline }
    }

    fun advance(time: Long) {
        this.time.value = time
    }
}

private class AppsDriver : AutoCloseable {
    val clock = AppsClock()
    private val control = ControlLoop()
    val idc = AppsIdc(clock)
    private val inputs = LinkedBlockingQueue<AppsInput>(128)
    val module = Apps(control.access, idc, clock, { inputs.offer(it) })
    var context = IdcContext(SelectedTarget(1, DeviceTarget("127.0.0.1")), idc.session)
    private var visit: Long? = null
    var view = module.initialView
        private set

    fun input(input: AppsInput = AppsInput.ContextChanged) =
        control.turn {
            val update = module.handle(context, input, clock.now(), visit)
            view = update.view
            module.afterCommit(update)
        }

    fun action(action: AppsAction) = input(AppsInput.Action(action))

    fun page(visit: Long?) {
        this.visit = visit
        input()
    }

    fun pumpOne() = input(assertNotNull(inputs.poll(2, TimeUnit.SECONDS)))

    fun pumpUntil(condition: () -> Boolean) {
        while (!condition()) pumpOne()
    }

    fun nextAfterPumping(type: Int): AppsWrite = nextWrite().also { assertEquals(type, it.message?.type) }

    fun nextWrite(): AppsWrite {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (idc.writes.peek() == null) {
            val incoming = inputs.poll()
            if (incoming != null) input(incoming) else Thread.sleep(1)
            check(System.nanoTime() < deadline) { "No RPM write" }
        }
        return idc.next()
    }

    fun prepare(): AppsWrite {
        input()
        idc.online()
        pumpUntil { view.readiness == AppsReadiness.WAITING_FOR_SYSTEM_INFO }
        page(1)
        val info = idc.next()
        assertEquals(RpmCodec.SYSTEM_REQUEST, info.message?.type)
        info.complete()
        idc.respond(info, RpmCodec.SYSTEM_RESPONSE, "{}")
        return nextAfterPumping(RpmCodec.LIST_REQUEST)
    }

    fun ready() {
        val list = prepare()
        list.complete()
        idc.respond(list, RpmCodec.LIST_RESPONSE, """{"isFinished":true,"apps":[]}""")
        pumpUntil { view.refresh is AppsRefresh.Finished }
    }

    override fun close() =
        runBlocking {
            input(AppsInput.Closing)
            idc.allWrites.forEach { it.receipt.complete(IdcConnection.WriteResult.NotWritten("Closed")) }
            while (inputs.isNotEmpty()) module.discard(checkNotNull(inputs.poll()))
            withTimeout(2_000) { module.awaitStopped() }
        }
}

private class AppsWrite(
    val command: IdcPacket?,
    val ref: ModuleRef?,
    val message: RpmCodec.Message?,
    private val clock: MonotonicClock,
) {
    val receipt = CompletableDeferred<IdcConnection.WriteResult>()

    fun complete() {
        receipt.complete(IdcConnection.WriteResult.Written(clock.now()))
    }
}

private class AppsIdc(
    private val clock: MonotonicClock,
) : IdcAccess {
    val session = IdcSessionRef(1, 1)
    var module = ModuleRef(session, 7, 1)
    val writes = LinkedBlockingQueue<AppsWrite>()
    val allWrites = CopyOnWriteArrayList<AppsWrite>()
    val suspected = CopyOnWriteArrayList<IdcSessionRef>()
    private var sink: ((ModuleObservation) -> Unit)? = null

    override fun observeCommands(
        types: Set<Int>,
        sink: (CommandObservation) -> Unit,
    ): AutoCloseable = AutoCloseable {}

    override fun observeModule(
        key: IdcModuleKey,
        sink: (ModuleObservation) -> Unit,
    ): AutoCloseable {
        assertEquals(RpmCodec.key, key)
        this.sink = sink
        return AutoCloseable { this.sink = null }
    }

    override fun writer(session: IdcSessionRef): WriterAdmission {
        if (this.session != session) return WriterAdmission.Unavailable
        return WriterAdmission.Created(
            object : IdcWriter {
                @Volatile private var isActive = true

                override suspend fun writeCommand(packet: IdcPacket) = write(AppsWrite(packet, null, null, clock))

                override suspend fun writeModule(
                    module: ModuleRef,
                    payload: ByteArray,
                ) = write(AppsWrite(null, module, RpmCodec.decode(payload), clock))

                private suspend fun write(write: AppsWrite): IdcConnection.WriteResult {
                    if (!isActive) return IdcConnection.WriteResult.NotWritten("Revoked")
                    allWrites.add(write)
                    writes.add(write)
                    return write.receipt.await()
                }

                override fun revoke() {
                    isActive = false
                }
            },
        )
    }

    override fun suspectUnresponsive(session: IdcSessionRef) {
        suspected.add(session)
    }

    fun next() = assertNotNull(writes.poll(2, TimeUnit.SECONDS))

    fun online() {
        sink?.invoke(ModuleObservation.Online(module, RpmCodec.key, 1, ""))
    }

    fun offline() {
        sink?.invoke(ModuleObservation.Offline(module))
    }

    fun respond(
        write: AppsWrite,
        type: Int,
        body: String,
        request: Int = checkNotNull(write.message).requestId,
    ) {
        val ref = checkNotNull(write.ref)
        val bytes = RpmCodec.encode(type, request, Json.parseToJsonElement(body).jsonObject)
        sink?.invoke(ModuleObservation.Payload(ref, bytes))
    }
}
