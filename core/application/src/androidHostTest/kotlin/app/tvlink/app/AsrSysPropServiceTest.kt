package app.tvlink.app

import app.tvlink.link.IdcFrameAdmission
import app.tvlink.link.IdcFrameWriterHandle
import app.tvlink.link.IdcInboundEvent
import app.tvlink.link.IdcInboundFilter
import app.tvlink.link.IdcInboundObserver
import app.tvlink.link.IdcModuleRef
import app.tvlink.link.ModuleKey
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcWriteResult
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

/**
 * ASR text sessions and system-property queries: full frame sequence and gaps, escaped
 * 64 KiB bound, single flight, timeout compensation, reply matching by session and
 * `cmdReqID`, and stale-result discard (依据 spec S9/S13 与 inventory 3.6).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AsrSysPropServiceTest {
    private class FakeHandle : IdcFrameWriterHandle {
        val outcome = CompletableDeferred<IdcWriteResult>()
        override val result = outcome
        override val selectionId: Long = SELECTION_ID
        override val idcSessionId: Long = IDC_SESSION_ID
        var revoked = false
        var released = false

        /**
         * Whether a revocation settles the outcome as certainly-not-written, the way a
         * queued transport write does. A handle whose native write already started clears
         * this so the test can settle it Uncertain instead.
         */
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

        fun completeNotWritten(reason: String = "QueueFull") {
            outcome.complete(IdcWriteResult.NotWritten(reason))
        }

        fun completeUncertain(reason: String = "Timeout") {
            outcome.complete(IdcWriteResult.Uncertain(reason))
        }
    }

    private class FakeModuleWriter {
        var autoComplete = true
        var completeNotWrittenOnRevoke = true
        val payloads = mutableListOf<String>()
        val calls = mutableListOf<IdcModuleRef>()
        val handles = mutableListOf<FakeHandle>()

        fun write(
            module: IdcModuleRef,
            payload: ByteArray,
        ): IdcFrameAdmission {
            calls += module
            payloads += String(payload, Charsets.UTF_8)
            val handle = FakeHandle()
            handle.completeNotWrittenOnRevoke = completeNotWrittenOnRevoke
            if (autoComplete) handle.completeWritten()
            handles += handle
            return IdcFrameAdmission.Accepted(handle)
        }
    }

    private class FakeCommandWriter {
        var autoOutcome: IdcWriteResult? = IdcWriteResult.Written(0)
        val packetIds = mutableListOf<Int>()
        val calls = mutableListOf<Pair<Long, Long>>()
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
        val moduleWriter = FakeModuleWriter()
        val commandWriter = FakeCommandWriter()
        val notices = mutableListOf<String>()
        private val subscriptions = mutableListOf<Pair<IdcInboundFilter, IdcInboundObserver>>()

        val control = ControlLoop()

        private val observeInboundFiltered: (IdcInboundFilter, IdcInboundObserver) -> AutoCloseable =
            { filter, observer ->
                val entry = filter to observer
                subscriptions += entry
                AutoCloseable { subscriptions.remove(entry) }
            }

        val asr =
            AsrTextService(
                scope = scope.backgroundScope,
                clock = TestClock(scope),
                control = control,
                observeInboundFiltered = observeInboundFiltered,
                writeModule = moduleWriter::write,
                notify = { notices += it },
            )
        val sysProp =
            SysPropService(
                scope = scope.backgroundScope,
                clock = TestClock(scope),
                control = control,
                observeInboundFiltered = observeInboundFiltered,
                writeFrame = commandWriter::write,
                notify = { notices += it },
            )

        fun connected(
            selectionId: Long = SELECTION_ID,
            idcSessionId: Long = IDC_SESSION_ID,
        ) {
            control.turn {
                asr.onSelectionState(selectionId, idcSessionId, connected = true)
                sysProp.onSelectionState(selectionId, idcSessionId, connected = true)
            }
        }

        fun emit(event: IdcInboundEvent) {
            control.turn {
                subscriptions.toList().forEach { (filter, observer) ->
                    if (filter.matches(event)) observer.onEvent(event)
                }
            }
        }

        fun onlineModule(ref: IdcModuleRef = MODULE_REF) {
            emit(IdcInboundEvent.ModuleOnline(ref))
        }
    }

    // ------------------------------------------------------------------ ASR frames

    @Test
    fun streamingJsonMatchesTheDecompiledPacket() {
        assertEquals(
            """{"asr_name":"com.yunos.tv.asr:etao","asr_data":{"pk_type":"asr_streaming",""" +
                """"pk_content":{"result_code":0,"device":"TVLink","question":"打开优酷","finish":"true"}}}""",
            AsrTextService.streamingJson("打开优酷"),
        )
        assertEquals(
            """{"asr_name":"com.yunos.tv.asr:etao","asr_data":{"pk_type":"record_start","pk_content":{}}}""",
            AsrTextService.simpleJson("record_start"),
        )
        assertTrue(AsrTextService.streamingJson("say \"hi\"").contains(""""question":"say \"hi\"""""))
    }

    @Test
    fun fullSessionIsSentWith150msGapsAndReportedWritten() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            assertEquals(1, fixture.moduleWriter.payloads.size)
            advanceTimeBy(149)
            runCurrent()
            assertEquals(1, fixture.moduleWriter.payloads.size)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(2, fixture.moduleWriter.payloads.size)
            advanceTimeBy(149)
            runCurrent()
            assertEquals(2, fixture.moduleWriter.payloads.size)
            advanceTimeBy(1)
            runCurrent()

            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[0].contains("\"pk_type\":\"record_start\""))
            assertTrue(fixture.moduleWriter.payloads[1].contains("\"pk_type\":\"asr_streaming\""))
            assertTrue(fixture.moduleWriter.payloads[1].contains("\"question\":\"打开优酷\""))
            assertTrue(fixture.moduleWriter.payloads[1].contains("\"finish\":\"true\""))
            assertTrue(fixture.moduleWriter.payloads[1].contains("\"result_code\":0"))
            assertTrue(fixture.moduleWriter.payloads[2].contains("\"pk_type\":\"record_stop\""))
            assertEquals(listOf("语音指令已写出，电视执行未确认"), fixture.notices)
        }

    @Test
    fun blankAndEscapedOversizedTextAreRejectedWithoutWriting() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn {
                fixture.asr.send("   ", SELECTION_ID)
                fixture.asr.send("\u0000".repeat(16_384), SELECTION_ID)
            }
            runCurrent()

            assertEquals(listOf("语音指令为空或过长", "语音指令为空或过长"), fixture.notices)
            assertTrue(fixture.moduleWriter.payloads.isEmpty())
        }

    @Test
    fun escapedFrameExactlyAtTheLimitIsSentAndOneByteOverIsRejected() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.onlineModule()
            val overhead = AsrTextService.streamingJson("").toByteArray(Charsets.UTF_8).size
            val atLimit = "a".repeat(IdcConst.MAX_VCONN_PAYLOAD_BYTES - overhead)

            fixture.control.turn { fixture.asr.send(atLimit, SELECTION_ID) }
            runCurrent()
            advanceTimeBy(300)
            runCurrent()
            assertEquals(3, fixture.moduleWriter.payloads.size)

            fixture.control.turn { fixture.asr.send(atLimit + "a", SELECTION_ID) }
            runCurrent()
            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertEquals("语音指令为空或过长", fixture.notices.last())
        }

    @Test
    fun offlineModuleIsReportedUnavailableAndStaleModuleEventsAreIgnored() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            fixture.onlineModule(MODULE_REF.copy(idcSessionId = 999L))
            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()

            assertEquals(
                listOf("当前电视的语音模块不可用", "当前电视的语音模块不可用"),
                fixture.notices,
            )
            assertTrue(fixture.moduleWriter.payloads.isEmpty())
        }

    @Test
    fun secondCommandWhileSendingIsBusy() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("第一条", SELECTION_ID) }
            runCurrent()
            fixture.control.turn { fixture.asr.send("第二条", SELECTION_ID) }
            runCurrent()

            assertEquals(listOf("上一条语音指令仍在发送"), fixture.notices)
            assertEquals(1, fixture.moduleWriter.payloads.size)

            fixture.moduleWriter.handles.forEach { it.completeWritten() }
            advanceTimeBy(300)
            runCurrent()
        }

    @Test
    fun timeoutDuringStreamingCompensatesWithOneRecordStop() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            fixture.moduleWriter.handles[0].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            assertEquals(2, fixture.moduleWriter.payloads.size)

            advanceTimeBy(5_000)
            runCurrent()

            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[2].contains("\"pk_type\":\"record_stop\""))
            assertTrue(fixture.moduleWriter.handles[1].revoked)
            fixture.moduleWriter.handles[2].completeWritten()
            runCurrent()
            assertEquals(listOf("语音指令发送结果未确认"), fixture.notices)
        }

    @Test
    fun deadlineCrossedDuringTheLastGapStillCompensatesWithRecordStop() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            fixture.moduleWriter.handles[0].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            advanceTimeBy(4_750)
            fixture.moduleWriter.handles[1].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()

            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[2].contains("\"pk_type\":\"record_stop\""))
            fixture.moduleWriter.handles[2].completeWritten()
            runCurrent()
            assertEquals(listOf("语音指令发送结果未确认"), fixture.notices)
        }

    @Test
    fun stopRevokedBeforeWriteOnTimeoutTriggersOneBoundedCompensatingRecordStop() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            fixture.moduleWriter.handles[0].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            fixture.moduleWriter.handles[1].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[2].contains("\"pk_type\":\"record_stop\""))

            // Withhold the final stop past the 5s session deadline: the timeout revokes
            // it before its write, it settles certainly-not-written, and exactly one
            // compensating stop follows.
            advanceTimeBy(4_700)
            runCurrent()
            assertTrue(fixture.moduleWriter.handles[2].revoked)
            assertEquals(4, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[3].contains("\"pk_type\":\"record_stop\""))

            // Withhold the compensation too: its 1s bound ends the operation
            // unconfirmed instead of pinning single-flight, with no further stop.
            advanceTimeBy(1_000)
            runCurrent()
            assertEquals(4, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.handles[3].revoked)
            assertEquals(listOf("语音指令发送结果未确认"), fixture.notices)

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            assertEquals(5, fixture.moduleWriter.payloads.size)
            assertEquals(listOf("语音指令发送结果未确认"), fixture.notices)
        }

    @Test
    fun finalStopSettledNotWrittenBeforeTheDeadlineIsCompensatedOnce() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            fixture.moduleWriter.handles[0].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            fixture.moduleWriter.handles[1].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[2].contains("\"pk_type\":\"record_stop\""))

            // The final stop is revoked before its write and settles certainly-not-written:
            // exactly one compensating stop is attempted.
            fixture.moduleWriter.handles[2].completeNotWritten("Revoked")
            runCurrent()
            assertEquals(4, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[3].contains("\"pk_type\":\"record_stop\""))

            fixture.moduleWriter.handles[3].completeWritten()
            runCurrent()
            assertEquals(listOf("语音指令发送结果未确认"), fixture.notices)
        }

    @Test
    fun finalStopUncertainMidWriteIsNeverReplayed() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            // A revocation now settles nothing: the writes are modelled as already inside
            // their native write, so only an explicit settlement can close them.
            fixture.moduleWriter.completeNotWrittenOnRevoke = false
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            fixture.moduleWriter.handles[0].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            fixture.moduleWriter.handles[1].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()
            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertTrue(fixture.moduleWriter.payloads[2].contains("\"pk_type\":\"record_stop\""))

            // The final stop enters its native write and the session deadline passes: it is
            // revoked, but a possibly-written frame must never be replayed as a second stop.
            advanceTimeBy(4_700)
            runCurrent()
            assertTrue(fixture.moduleWriter.handles[2].revoked)
            assertEquals(3, fixture.moduleWriter.payloads.size)

            fixture.moduleWriter.handles[2].completeUncertain("Timeout")
            runCurrent()
            assertEquals(3, fixture.moduleWriter.payloads.size)
            assertEquals(listOf("语音指令发送结果未确认"), fixture.notices)

            // The operation has ended unconfirmed instead of pinning single-flight.
            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            assertEquals(4, fixture.moduleWriter.payloads.size)
        }

    @Test
    fun moduleGoingOfflineMidSendSuppressesTheReport() =
        runTest {
            val fixture = Fixture(this)
            fixture.moduleWriter.autoComplete = false
            fixture.connected()
            fixture.onlineModule()

            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            runCurrent()
            fixture.moduleWriter.handles[0].completeWritten()
            runCurrent()
            advanceTimeBy(150)
            runCurrent()

            fixture.emit(IdcInboundEvent.ModuleOffline(MODULE_REF))
            runCurrent()

            assertTrue(fixture.moduleWriter.handles[1].revoked)
            assertTrue(fixture.notices.isEmpty(), "offline operation must not report: ${fixture.notices}")
            fixture.control.turn { fixture.asr.send("打开优酷", SELECTION_ID) }
            assertEquals(listOf("当前电视的语音模块不可用"), fixture.notices)
        }

    @Test
    fun downstreamModulePayloadsAreDiscarded() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.onlineModule()

            fixture.emit(IdcInboundEvent.ModulePayload(MODULE_REF, """{"asr_language":"mandarin"}""".toByteArray()))

            assertTrue(fixture.notices.isEmpty())
            assertTrue(fixture.moduleWriter.payloads.isEmpty())
        }

    // ------------------------------------------------------------------ SysProp

    @Test
    fun explicitReadReusesTheMatchingDetailAndCancelsOtherBackgroundReads() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val props = fixture.sysProp
            val brand = DeviceProperty.BRAND
            fixture.control.turn {
                props.loadDetails(SELECTION_ID)
                props.query(brand.key, SELECTION_ID)
            }
            runCurrent()
            assertTrue(props.view.pending)
            assertEquals(1, fixture.commandWriter.bodies.size)
            fixture.emit(sysPropResponseEvent(cmdReqId = 1, key = brand.key, value = "TV"))
            runCurrent()
            assertEquals("TV", props.details[brand])
            assertEquals(PropertyResult.Value(brand.key, "TV"), props.view.result)
            assertTrue(!props.view.pending && props.loadingDetails)

            fixture.control.turn { props.query("ro.custom", SELECTION_ID) }
            runCurrent()
            assertTrue(fixture.commandWriter.handles[1].revoked)
            fixture.emit(sysPropResponseEvent(cmdReqId = 2, key = DeviceProperty.SYSTEM_VERSION.key, value = "old"))
            runCurrent()
            assertNull(props.view.result)
            assertNull(props.details[DeviceProperty.SYSTEM_VERSION])
            fixture.emit(sysPropResponseEvent(cmdReqId = 3, key = "ro.custom", value = "new"))
            runCurrent()
            assertEquals(PropertyResult.Value("ro.custom", "new"), props.view.result)
            assertTrue(lpStringsOf(fixture.commandWriter.bodies.last())[1].contains(DeviceProperty.SYSTEM_VERSION.key))

            fixture.control.turn { props.onSelectionState(SELECTION_ID, IDC_SESSION_ID + 1, connected = true) }
            runCurrent()
            assertTrue(props.details.isEmpty())
            assertTrue(!props.loadingDetails)
            assertEquals(PropertyView(), props.view)
            assertTrue(fixture.notices.isEmpty())
        }

    @Test
    fun missingDetailsTimeOutSilentlyAndOnlyMissingValuesAreRetried() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val props = fixture.sysProp
            fixture.control.turn { props.loadDetails(SELECTION_ID + 1) }
            assertTrue(fixture.commandWriter.bodies.isEmpty())
            fixture.control.turn { props.loadDetails(SELECTION_ID) }
            runCurrent()
            fixture.emit(sysPropResponseEvent(cmdReqId = 1, key = DeviceProperty.BRAND.key, value = "brand"))
            runCurrent()
            advanceTimeBy(10_000)
            runCurrent()
            assertTrue(!props.loadingDetails)
            assertEquals(PropertyView(), props.view)
            assertTrue(fixture.notices.isEmpty())
            fixture.control.turn { props.loadDetails(SELECTION_ID) }
            runCurrent()
            assertTrue(lpStringsOf(fixture.commandWriter.bodies.last())[1].contains(DeviceProperty.SYSTEM_VERSION.key))
        }

    @Test
    fun propertyQueryReturnsTheTVValueUnderTheRequestedKey() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.control.turn { fixture.sysProp.query("ro.product.model", SELECTION_ID) }
            runCurrent()

            assertEquals(listOf(IdcConst.ID_CMD_SYSPROP_REQ), fixture.commandWriter.packetIds)
            val request = lpStringsOf(fixture.commandWriter.bodies.single())
            assertEquals("""{"cmdReqID":1}""", request[0])
            assertTrue(request[1].contains("\"prop_key\":\"ro.product.model\""), request[1])
            assertNull(fixture.sysProp.view.result)

            fixture.emit(sysPropResponseEvent(cmdReqId = 999, key = "ro.product.model", value = "WRONG"))
            runCurrent()
            assertNull(fixture.sysProp.view.result)

            // The echoed key is not trusted; the value is published under the requested key.
            fixture.emit(sysPropResponseEvent(cmdReqId = 1, key = "some.other.key", value = "M638_ALI"))
            runCurrent()
            assertEquals(PropertyResult.Value("ro.product.model", "M638_ALI"), fixture.sysProp.view.result)
        }

    @Test
    fun emptyPropertyValueIsPublishedAsEmpty() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.control.turn { fixture.sysProp.query("ro.empty", SELECTION_ID) }
            runCurrent()
            fixture.emit(sysPropResponseEvent(cmdReqId = 1, key = "ro.empty", value = ""))
            runCurrent()

            assertEquals(PropertyResult.Value("ro.empty", ""), fixture.sysProp.view.result)
        }

    @Test
    fun propertyQueryTimesOutAsUnconfirmedAndRevokesTheWrite() =
        runTest {
            val fixture = Fixture(this)
            // Keep the command write unsettled so timeout genuinely revokes an in-flight handle.
            fixture.commandWriter.autoOutcome = null
            fixture.connected()

            fixture.control.turn { fixture.sysProp.query("ro.product.model", SELECTION_ID) }
            runCurrent()
            val writeHandle = fixture.commandWriter.handles.single()
            assertTrue(!writeHandle.revoked)

            advanceTimeBy(5_000)
            runCurrent()

            assertEquals(PropertyResult.Unconfirmed, fixture.sysProp.view.result)
            assertTrue(writeHandle.revoked)
        }

    @Test
    fun invalidPropertyKeysAreRejectedLocally() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val invalidKeys = listOf("", " ", "a".repeat(1_025), "a\u0000b", "é".repeat(513))

            fixture.control.turn {
                invalidKeys.forEach { fixture.sysProp.query(it, SELECTION_ID) }
            }
            runCurrent()

            assertEquals(List(invalidKeys.size) { "属性键无效" }, fixture.notices)
            assertTrue(fixture.commandWriter.bodies.isEmpty())
            assertNull(fixture.sysProp.view.result)
            // The rejection is also published inline for the settings card.
            assertEquals("属性键无效", fixture.sysProp.view.errorText)

            // A valid query clears the inline error again.
            fixture.control.turn { fixture.sysProp.query("ro.product.model", SELECTION_ID) }
            runCurrent()
            assertNull(fixture.sysProp.view.errorText)
        }

    @Test
    fun propertyQueryAcceptsExactly1024Utf8BytesAndRejectsStaleSelection() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            val key = "🎬".repeat(256)
            fixture.control.turn {
                fixture.sysProp.query(key + "a", SELECTION_ID)
                assertTrue(fixture.commandWriter.bodies.isEmpty())
                fixture.sysProp.query(key, SELECTION_ID)
            }
            runCurrent()
            val body = lpStringsOf(fixture.commandWriter.bodies.single())
            assertTrue(body[1].contains(key))
            val stale = sysPropResponseEvent(cmdReqId = 1, key = key, value = "stale", selectionId = SELECTION_ID + 1)
            fixture.emit(stale)
            runCurrent()
            assertNull(fixture.sysProp.view.result)
            fixture.emit(sysPropResponseEvent(cmdReqId = 1, key = key, value = "current"))
            runCurrent()
            assertEquals(PropertyResult.Value(key, "current"), fixture.sysProp.view.result)
        }

    @Test
    fun propertyWriteAndReplyShareOneDeadline() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()
            fixture.commandWriter.autoOutcome = null
            fixture.control.turn { fixture.sysProp.query("ro.model", SELECTION_ID) }
            runCurrent()
            advanceTimeBy(4_999)
            val handle = fixture.commandWriter.handles.single()
            handle.completeWritten()
            runCurrent()
            assertNull(fixture.sysProp.view.result)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(PropertyResult.Unconfirmed, fixture.sysProp.view.result)
            assertTrue(handle.released)
        }

    @Test
    fun secondPropertyQueryWhilePendingIsBusyAndIdsIncreaseMonotonically() =
        runTest {
            val fixture = Fixture(this)
            fixture.commandWriter.autoOutcome = null
            fixture.connected()

            fixture.control.turn { fixture.sysProp.query("ro.one", SELECTION_ID) }
            runCurrent()
            fixture.control.turn { fixture.sysProp.query("ro.two", SELECTION_ID) }
            runCurrent()
            assertEquals(listOf("上一次属性查询仍在进行"), fixture.notices)
            assertEquals(1, fixture.commandWriter.bodies.size)

            fixture.commandWriter.handles[0].completeWritten()
            runCurrent()
            fixture.emit(sysPropResponseEvent(cmdReqId = 1, key = "ro.one", value = "one"))
            runCurrent()
            assertEquals(PropertyResult.Value("ro.one", "one"), fixture.sysProp.view.result)

            fixture.control.turn { fixture.sysProp.query("ro.two", SELECTION_ID) }
            runCurrent()
            assertEquals(2, fixture.commandWriter.bodies.size)
            assertEquals("""{"cmdReqID":2}""", lpStringsOf(fixture.commandWriter.bodies[1])[0])
        }

    @Test
    fun staleSessionRepliesAreDiscardedAfterAReconnect() =
        runTest {
            val fixture = Fixture(this)
            fixture.connected()

            fixture.control.turn { fixture.sysProp.query("ro.product.model", SELECTION_ID) }
            runCurrent()
            fixture.emit(
                sysPropResponseEvent(cmdReqId = 1, key = "ro.product.model", value = "STALE", idcSessionId = 999L),
            )
            runCurrent()
            assertNull(fixture.sysProp.view.result)

            advanceTimeBy(5_000)
            runCurrent()
            assertEquals(PropertyResult.Unconfirmed, fixture.sysProp.view.result)
        }

    @Test
    fun sessionChangeCancelsThePendingQueryAndClearsTheResult() =
        runTest {
            val fixture = Fixture(this)
            fixture.commandWriter.autoOutcome = null
            fixture.connected()

            fixture.control.turn { fixture.sysProp.query("ro.product.model", SELECTION_ID) }
            runCurrent()
            val writeHandle = fixture.commandWriter.handles.single()
            assertTrue(!writeHandle.revoked)

            fixture.control.turn {
                fixture.sysProp.onSelectionState(SELECTION_ID, IDC_SESSION_ID + 1, connected = true)
            }
            runCurrent()

            assertNull(fixture.sysProp.view.result)
            assertTrue(writeHandle.revoked)

            fixture.emit(sysPropResponseEvent(cmdReqId = 1, key = "ro.product.model", value = "LATE"))
            runCurrent()
            assertNull(fixture.sysProp.view.result)
        }

    @Test
    fun failedPropertyWriteIsPublishedUnconfirmed() =
        runTest {
            val fixture = Fixture(this)
            fixture.commandWriter.autoOutcome = IdcWriteResult.NotWritten("QueueFull")
            fixture.connected()

            fixture.control.turn { fixture.sysProp.query("ro.product.model", SELECTION_ID) }
            runCurrent()

            assertEquals(PropertyResult.Unconfirmed, fixture.sysProp.view.result)
        }

    private fun sysPropResponseEvent(
        cmdReqId: Int,
        key: String,
        value: String,
        idcSessionId: Long = IDC_SESSION_ID,
        selectionId: Long = SELECTION_ID,
    ): IdcInboundEvent.Command {
        val params = """{"prop_key":"$key","prop_val":"$value"}"""
        val body =
            ByteBuffer.allocate(lpStringBody("""{"cmdReqID":$cmdReqId}""").size + lpStringBody(params).size)
        body.put(lpStringBody("""{"cmdReqID":$cmdReqId}"""))
        body.put(lpStringBody(params))
        return IdcInboundEvent.Command(
            selectionId = selectionId,
            idcSessionId = idcSessionId,
            packetId = IdcConst.ID_CMD_SYSPROP_RESP,
            body = body.array(),
        )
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
                key = ModuleKey(name = "com.yunos.tv.asr", category = "etao"),
            )
    }
}

private fun lpStringBody(value: String): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    val body = ByteBuffer.allocate(4 + bytes.size)
    body.putInt(bytes.size)
    body.put(bytes)
    return body.array()
}

private fun lpStringsOf(body: ByteArray): List<String> {
    val buffer = ByteBuffer.wrap(body)
    val values = mutableListOf<String>()
    while (buffer.hasRemaining()) {
        val length = buffer.int
        val bytes = ByteArray(length)
        buffer.get(bytes)
        values += String(bytes, Charsets.UTF_8)
    }
    return values
}
