package app.tvlink.ui

import app.tvlink.application.AppStore
import app.tvlink.connection.ConnectionDriver
import app.tvlink.connection.IbAccess
import app.tvlink.connection.IbAppObservation
import app.tvlink.connection.IbContext
import app.tvlink.connection.IbSessionRef
import app.tvlink.connection.IbWriteResult
import app.tvlink.connection.IbWriter
import app.tvlink.connection.IbWriterAdmission
import app.tvlink.connection.IbWriterAvailability
import app.tvlink.connection.SelectedTarget
import app.tvlink.device.AsrTextService
import app.tvlink.device.ChannelPhase
import app.tvlink.device.ChannelStatus
import app.tvlink.device.ConnectionChange
import app.tvlink.device.DeviceTarget
import app.tvlink.device.PropertyQuery
import app.tvlink.device.RcController
import app.tvlink.device.RemoteAdmission
import app.tvlink.device.SelectionSnapshot
import app.tvlink.device.SysPropService
import app.tvlink.proto.ib.IbCommand
import app.tvlink.proto.ib.RcKey
import app.tvlink.screenshot.CaptureRejection
import app.tvlink.screenshot.ImageRead
import app.tvlink.screenshot.ImageSaveResult
import app.tvlink.screenshot.ScreenshotAction
import app.tvlink.screenshot.ScreenshotImages
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** UI 静默失败回归（M9）：断线时截屏/连拍/属性查询/按键必须给用户提示而非静默吞掉。
 *  测试 scope 直接用 Dispatchers.Default（无 DI 框架），故抑制 InjectDispatcher。 */
@Suppress("InjectDispatcher")
class UiSilentFailureTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val driver = ConnectionDriver()
    private val dm = driver.source // 无连接：所有通道不可用

    @AfterTest
    fun tearDown() {
        driver.destroy()
        scope.cancel()
    }

    @Test
    fun shotCaptureWithoutConnectionNotifies() =
        runBlocking<Unit> {
            val store = AppStore(UiSilentFailureTestImages).also { it.start() }
            try {
                store.dispatch(ScreenshotAction.Capture(0))
                val rejected = withTimeout(2_000) { store.view.first { it.screenshot.lastRejection != null } }
                assertEquals(CaptureRejection.UNAVAILABLE, rejected.screenshot.lastRejection)
            } finally {
                store.close()
            }
        }

    @Test
    fun propQueryWithoutConnectionIsRejectedAndNeverLooksPending() {
        val props = SysPropService(dm.idcAccess, dm.changes)
        try {
            assertEquals(false, props.getProp("ro.product.model", dm.state.value.selectionId))
            assertEquals(PropertyQuery.Idle, props.state.value)
        } finally {
            props.destroy()
        }
    }

    @Test
    fun keyClickWithoutConnectionNotifies() {
        val notices = mutableListOf<String>()
        val rc = RcController(dm.idcAccess, dm.ibAccess, dm.changes, permitsTarget = dm::permitsTarget)
        val asr = AsrTextService(dm.idcAccess, dm.changes)
        try {
            val remote = RemoteFeature(scope, dm.changes, rc, asr, dm::permitsTarget) { notices.add(it) }
            remote.keyClick(RcKey.UP, dm.state.value.selectionId)
            assertEquals(1, notices.size, "dropped key press should notify: $notices")
            assertTrue(notices[0].contains("未连接"))
        } finally {
            rc.destroy()
            asr.destroy()
        }
    }

    @Test
    fun remoteFeatureTranslatesFailureReasonsAndSuppressesRevokedTarget() =
        runBlocking<Unit> {
            val target = DeviceTarget(ip = "127.0.0.1")
            val session1 = IbSessionRef(selectionId = 1, connectionId = 1)
            val session2 = IbSessionRef(selectionId = 1, connectionId = 2)

            fun change(session: IbSessionRef) =
                ConnectionChange(
                    SelectionSnapshot(
                        selectionId = 1,
                        target = target,
                        ib = ChannelStatus(phase = ChannelPhase.READY, hasBeenReady = true),
                    ),
                    dm.changes.value.context,
                    IbContext(SelectedTarget(1, target), session, 329),
                )

            val changes = MutableStateFlow(change(session1))
            var isPermitted = true
            var isWriterBusy = false
            val deadSessions = mutableSetOf<IbSessionRef>()
            val results = ArrayDeque<IbWriteResult>()
            var writeGate: CompletableDeferred<Unit>? = null
            var writeEntered: CompletableDeferred<Unit>? = null
            val ib =
                object : IbAccess {
                    override fun writer(session: IbSessionRef): IbWriterAdmission {
                        if (isWriterBusy) return IbWriterAdmission.Busy
                        if (session in deadSessions) return IbWriterAdmission.Unavailable
                        return IbWriterAdmission.Created(
                            object : IbWriter {
                                private var isActive = true

                                override fun availability() =
                                    when {
                                        session in deadSessions -> IbWriterAvailability.SESSION_UNAVAILABLE
                                        !isActive -> IbWriterAvailability.WRITER_REVOKED
                                        else -> IbWriterAvailability.READY
                                    }

                                override suspend fun writeBatch(
                                    commands: List<IbCommand>,
                                    timeoutMillis: Long,
                                ): IbWriteResult {
                                    writeEntered?.complete(Unit)
                                    writeGate?.await()
                                    val receipt = results.removeFirstOrNull() ?: IbWriteResult.Written
                                    if (receipt == IbWriteResult.Unconfirmed) deadSessions.add(session)
                                    return receipt
                                }

                                override fun revoke() {
                                    isActive = false
                                }
                            },
                        )
                    }

                    override fun reportInputLoss(session: IbSessionRef) {
                        deadSessions.add(session)
                    }

                    override fun observeCurrentApp(sink: (IbAppObservation) -> Unit): AutoCloseable = AutoCloseable { }
                }
            val rc = RcController(dm.idcAccess, ib, changes, permitsTarget = { isPermitted && it == 1L })
            val asr = AsrTextService(dm.idcAccess, changes)
            val notices = LinkedBlockingQueue<String>()
            RemoteFeature(scope, changes, rc, asr, { isPermitted && it == 1L }) { notices.add(it) }
            try {
                withTimeout(2_000) { rc.state.first { it.isIbReady } }

                results.addLast(IbWriteResult.NotWritten(IbWriteResult.NoWrite.QUEUE_FULL))
                assertEquals(RemoteAdmission.ACCEPTED, rc.mouseClick(rc.state.value.input))
                assertTrue(assertNotNull(notices.poll(2, TimeUnit.SECONDS)).contains("未发送"))

                isWriterBusy = true
                assertEquals(RemoteAdmission.BUSY, rc.mouseMove(rc.state.value.input, 1, 2))
                assertTrue(assertNotNull(notices.poll(2, TimeUnit.SECONDS)).contains("输入正忙"))
                isWriterBusy = false

                results.addLast(IbWriteResult.Unconfirmed)
                assertEquals(RemoteAdmission.ACCEPTED, rc.mouseClick(rc.state.value.input))
                assertTrue(assertNotNull(notices.poll(2, TimeUnit.SECONDS)).contains("结果未确认"))

                changes.value = change(session2)
                withTimeout(2_000) { rc.state.first { it.isIbReady && it.input.session == session2 } }
                val entered = CompletableDeferred<Unit>()
                val gate = CompletableDeferred<Unit>()
                writeEntered = entered
                writeGate = gate
                results.addLast(IbWriteResult.Unconfirmed)
                assertEquals(RemoteAdmission.ACCEPTED, rc.mouseClick(rc.state.value.input))
                withTimeout(2_000) { entered.await() }
                isPermitted = false
                gate.complete(Unit)
                delay(50)
                assertTrue(notices.isEmpty(), "revoked target must suppress notices: $notices")
            } finally {
                rc.destroy()
                rc.awaitStopped()
                asr.destroy()
                asr.awaitStopped()
            }
        }
}

private object UiSilentFailureTestImages : ScreenshotImages {
    override fun isDecodable(bytes: ByteArray): Boolean = bytes.isNotEmpty()

    override suspend fun save(image: ImageRead): ImageSaveResult = ImageSaveResult.Saved("saved")
}
