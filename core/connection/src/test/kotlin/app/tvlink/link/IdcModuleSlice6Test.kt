package app.tvlink.link

import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import app.tvlink.protocol.IdcTransport
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class IdcModuleSlice6Test {
    private val immediateControl =
        object : ControlAccess {
            override fun <T> turn(block: () -> T): T = block()
        }

    private class RecordingObserver : IdcInboundObserver {
        private val recorded = mutableListOf<IdcInboundEvent>()

        override fun onEvent(event: IdcInboundEvent) {
            synchronized(recorded) { recorded += event }
        }

        fun events(): List<IdcInboundEvent> = synchronized(recorded) { recorded.toList() }

        fun online(moduleId: Int): List<IdcInboundEvent.ModuleOnline> =
            events().filterIsInstance<IdcInboundEvent.ModuleOnline>().filter { it.module.moduleId == moduleId }
    }

    @Test
    fun moduleLifecycleReusesRepeatsReplacesAndEndsOnFin() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selectConnected(selection, tv)
                tv.sendModuleAvailability(7, "com.yunos.tv.asr:etao", online = true)
                awaitCondition { observer.online(7).size == 1 }
                val firstRef = observer.online(7).single().module
                assertEquals(ModuleKey("com.yunos.tv.asr:etao", ""), firstRef.key)

                tv.sendModuleAvailability(7, "com.yunos.tv.asr:etao", online = true)
                Thread.sleep(300)
                assertEquals(1, observer.online(7).size)

                tv.sendModuleAvailability(7, "other.mod", online = true)
                awaitCondition { observer.online(7).size == 2 }
                val events = observer.events()
                val offlineIndex = events.indexOfFirst { it is IdcInboundEvent.ModuleOffline }
                val onlineIndex = events.indexOfLast { it is IdcInboundEvent.ModuleOnline }
                assertTrue(offlineIndex in 0 until onlineIndex, "offline must precede replacement online: $events")
                val replacementRef = observer.online(7).last().module
                assertTrue(replacementRef.instanceId != firstRef.instanceId)

                tv.sendVConnFin(7)
                awaitCondition {
                    observer.events().filterIsInstance<IdcInboundEvent.ModuleOffline>().size == 2
                }

                tv.sendModuleAvailability(9, "com.yunos.tv.asr:etao", online = false)
                Thread.sleep(250)
                assertEquals(2, observer.events().filterIsInstance<IdcInboundEvent.ModuleOffline>().size)
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    @Test
    fun moduleWriteSendsSynOnceBeforeTheFirstPayloadOnly() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selectConnected(selection, tv)
                tv.sendModuleAvailability(7, "com.yunos.tv.asr:etao", online = true)
                awaitCondition { observer.online(7).size == 1 }
                val ref = observer.online(7).single().module
                val state = selection.state

                val first =
                    assertIs<IdcFrameAdmission.Accepted>(
                        selection.writeIdcModule(ref, "one".toByteArray()),
                    )
                awaitCondition { tv.frames().count { it.packetId == IdcConst.ID_VCONN_DATA } == 1 }
                awaitWritten(first.handle)

                val second =
                    assertIs<IdcFrameAdmission.Accepted>(
                        selection.writeIdcModule(ref, "two".toByteArray()),
                    )
                awaitCondition { tv.frames().count { it.packetId == IdcConst.ID_VCONN_DATA } == 2 }
                awaitWritten(second.handle)
                second.handle.release()

                val frames = tv.frames()
                assertEquals(
                    listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA, IdcConst.ID_VCONN_DATA),
                    frames.map { it.packetId },
                )
                assertEquals("one", String(IdcCodec.decodeVConnDataBody(frames[1].body).payload, Charsets.UTF_8))
                assertEquals("two", String(IdcCodec.decodeVConnDataBody(frames[2].body).payload, Charsets.UTF_8))

                tv.sendModuleAvailability(7, "com.yunos.tv.asr:etao", online = false)
                awaitCondition {
                    observer.events().filterIsInstance<IdcInboundEvent.ModuleOffline>().isNotEmpty()
                }
                assertEquals(
                    IdcFrameAdmission.Unavailable,
                    selection.writeIdcModule(ref, "three".toByteArray()),
                )
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    @Test
    fun oversizedModulePayloadIsNeverWritten() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selectConnected(selection, tv)
                tv.sendModuleAvailability(7, "com.yunos.tv.asr:etao", online = true)
                awaitCondition { observer.online(7).size == 1 }
                val ref = observer.online(7).single().module
                val state = selection.state

                val admission =
                    assertIs<IdcFrameAdmission.Accepted>(
                        selection.writeIdcModule(
                            ref,
                            ByteArray(IdcConst.MAX_VCONN_PAYLOAD_BYTES + 1),
                        ),
                    )
                val outcome = runBlocking { withTimeout(5_000) { admission.handle.result.await() } }
                assertEquals(IdcTransport.WriteResult.NotWritten("PayloadTooLarge"), outcome)
                Thread.sleep(250)
                assertTrue(tv.frames().isEmpty(), "oversized payload reached the wire: ${tv.frames()}")
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    @Test
    fun commandFramesRoundTripAndReturnTheirInboundQuota() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selectConnected(selection, tv)
                val state = selection.state
                val body = IdcCodec.encodeSysPropRequestBody("ro.product.model", 3)
                val admission =
                    assertIs<IdcFrameAdmission.Accepted>(
                        selection.writeIdcFrame(
                            state.selectionId,
                            state.idcSessionId,
                            IdcConst.ID_CMD_SYSPROP_REQ,
                            body,
                        ),
                    )
                awaitCondition { tv.frames().any { it.packetId == IdcConst.ID_CMD_SYSPROP_REQ } }
                awaitWritten(admission.handle)
                admission.handle.release()

                repeat(6) { index ->
                    tv.sendSysPropResponse(3, "ro.product.model", "value-$index")
                }
                awaitCondition {
                    observer.events().filterIsInstance<IdcInboundEvent.Command>().size == 6
                }
                assertEquals(LanePhase.CONNECTED, selection.state.phase)
                val firstCommand =
                    observer
                        .events()
                        .filterIsInstance<IdcInboundEvent.Command>()
                        .first()
                val response = IdcCodec.decodeSysPropResponseBody(firstCommand.body)
                assertEquals(3, response.cmdReqId)
                assertEquals("value-0", response.propValue)
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    @Test
    fun garbledModuleFrameIsSkippedAndTheSessionSurvives() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selectConnected(selection, tv)
                tv.sendRawFrame(IdcConst.ID_MODULE_AVAILABILITY, ByteBuffer.allocate(4).putInt(100).array())
                tv.sendModuleAvailability(7, "com.yunos.tv.asr:etao", online = true)
                awaitCondition { observer.online(7).size == 1 }
                assertEquals(LanePhase.CONNECTED, selection.state.phase)
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    @Test
    fun pendingAttemptPublishesItsSessionStateWhenASlotFrees() {
        LoopbackTv().use { tv ->
            val releaseRetiredSlots = CountDownLatch(1)
            val selection =
                DeviceSelection(
                    ports = ConnectionPorts(idc = tv.port),
                    clock = SystemMonotonicClock,
                    retryScope = CoroutineScope(SupervisorJob()),
                    workerThread = { name, task ->
                        Thread({
                            if (name == "link-retire") releaseRetiredSlots.await()
                            task.run()
                        }, name).apply { isDaemon = true }
                    },
                )
            val published = mutableListOf<DeviceSelection.State>()
            val onChange: (DeviceSelection.State) -> Unit = { state ->
                synchronized(published) { published += state }
            }
            try {
                val target = DeviceSelection.Target(ip = "127.0.0.1")
                selection.select(target, immediateControl, onChange)
                selection.select(target, immediateControl, onChange)
                val third = selection.select(target, immediateControl, onChange)
                Thread.sleep(250)
                assertTrue(
                    synchronized(published) { published.none { it.selectionId == third.selectionId } },
                    "pending attempt must not publish before a slot frees",
                )

                releaseRetiredSlots.countDown()

                awaitCondition {
                    synchronized(published) {
                        published.any {
                            it.selectionId == third.selectionId &&
                                it.phase == LanePhase.CONNECTING &&
                                it.idcSessionId > 0
                        }
                    }
                }
                awaitCondition {
                    selection.state.selectionId == third.selectionId &&
                        selection.state.phase == LanePhase.CONNECTED
                }
            } finally {
                releaseRetiredSlots.countDown()
                selection.close()
            }
        }
    }

    @Test
    fun moduleDirectoryOverflowFaultsTheSession() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selectConnected(selection, tv)
                repeat(64) { index -> tv.sendModuleAvailability(index + 1, "mod.${index + 1}", online = true) }
                awaitCondition {
                    observer.events().filterIsInstance<IdcInboundEvent.ModuleOnline>().size == 64
                }
                tv.sendModuleAvailability(65, "mod.65", online = true)
                awaitCondition { selection.state.phase != LanePhase.CONNECTED }
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    @Test
    fun structuredModuleKeysNeverCollideWithBareColonNames() {
        // The identity is the pair, never a joined string: a bare name containing a colon
        // is a different module kind from the name/category pair it spells when joined.
        assertEquals(ModuleKey("a:b", ""), ModuleKey(name = "a:b", category = ""))
        assertTrue(ModuleKey("a:b", "") != ModuleKey("a", "b"))
        assertTrue(ModuleKey("com.yunos.tv.asr", "etao") != ModuleKey("com.yunos.tv.asr:etao", ""))
    }

    @Test
    fun genericCommandEntryRefusesVConnPacketIds() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selectConnected(selection, tv)
                val state = selection.state
                // VConn traffic must enter through the module path, which owns the SYN edge;
                // the generic command entry refuses every VConn packet id synchronously.
                for (packetId in listOf(IdcConst.ID_VCONN_SYN, IdcConst.ID_VCONN_DATA, IdcConst.ID_VCONN_FIN)) {
                    assertEquals(
                        IdcFrameAdmission.Unavailable,
                        selection.writeIdcFrame(state.selectionId, state.idcSessionId, packetId, byteArrayOf(1)),
                        "packetId $packetId must be refused by the generic entry",
                    )
                }
                Thread.sleep(200)
                assertTrue(tv.frames().isEmpty(), "a refused VConn frame reached the wire: ${tv.frames()}")
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    private fun selectConnected(
        selection: DeviceSelection,
        tv: LoopbackTv,
    ) {
        selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
        awaitCondition { selection.state.phase == LanePhase.CONNECTED }
        tv.awaitLogin()
    }

    private fun awaitWritten(handle: IdcFrameWriterHandle) {
        val outcome =
            runBlocking {
                withTimeout(5_000) { handle.result.await() }
            }
        assertTrue(outcome is IdcTransport.WriteResult.Written, "write was not written: $outcome")
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met in time" }
            Thread.sleep(10)
        }
    }

    private class LoopbackTv : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val stopped = AtomicBoolean(false)
        private val receivedFrames = mutableListOf<IdcCodec.Frame>()
        private val loginLatch = java.util.concurrent.CountDownLatch(1)

        @Volatile
        private var currentSocket: Socket? = null

        private val outputLock = Any()

        private val thread =
            Thread({ serve() }, "slice6-loopback-tv").apply {
                isDaemon = true
                start()
            }

        fun awaitLogin() {
            assertTrue(loginLatch.await(5, TimeUnit.SECONDS), "TV never saw the login")
        }

        fun frames(): List<IdcCodec.Frame> = synchronized(receivedFrames) { receivedFrames.toList() }

        fun sendModuleAvailability(
            moduleId: Int,
            name: String,
            online: Boolean,
        ) {
            val json =
                """{"m_name":"$name","m_ver":1,"m_extprop":"","m_id":$moduleId,"isOnline":$online}"""
            sendRawFrame(IdcConst.ID_MODULE_AVAILABILITY, lpStringBody(json))
        }

        fun sendVConnFin(moduleId: Int) {
            sendRawFrame(IdcConst.ID_VCONN_FIN, IdcCodec.encodeVConnSynBody(moduleId))
        }

        fun sendSysPropResponse(
            cmdReqId: Int,
            key: String,
            value: String,
        ) {
            val params = """{"prop_key":"$key","prop_val":"$value"}"""
            val body =
                ByteBuffer.allocate(lpStringBody("""{"cmdReqID":$cmdReqId}""").size + lpStringBody(params).size)
            body.put(lpStringBody("""{"cmdReqID":$cmdReqId}"""))
            body.put(lpStringBody(params))
            sendRawFrame(IdcConst.ID_CMD_SYSPROP_RESP, body.array())
        }

        fun sendRawFrame(
            packetId: Int,
            body: ByteArray,
        ) {
            val socket = checkNotNull(currentSocket) { "no client session" }
            synchronized(outputLock) {
                socket.getOutputStream().write(IdcCodec.encodeFrame(packetId, 777, body))
                socket.getOutputStream().flush()
            }
        }

        private fun serve() {
            while (!stopped.get()) {
                val socket =
                    try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        return
                    }
                currentSocket = socket
                try {
                    handleSession(socket)
                } catch (_: Exception) {
                    // Client disconnect is an expected way for a session to end.
                } finally {
                    if (currentSocket === socket) currentSocket = null
                    runCatching { socket.close() }
                }
            }
        }

        private fun handleSession(socket: Socket) {
            val reader = IdcCodec.FrameReader(socket.getInputStream())
            reader.readFrame() ?: return
            loginLatch.countDown()
            socket.getOutputStream().write(loginFrame())
            socket.getOutputStream().flush()
            while (true) {
                val frame = reader.readFrame() ?: break
                if (frame.packetId == IdcConst.ID_HEARTBEAT) {
                    synchronized(outputLock) {
                        val echo =
                            IdcCodec.encodeFrame(IdcConst.ID_HEARTBEAT, frame.key, frame.body)
                        socket.getOutputStream().write(echo)
                        socket.getOutputStream().flush()
                    }
                } else {
                    synchronized(receivedFrames) { receivedFrames += frame }
                }
            }
        }

        private fun loginFrame(): ByteArray {
            val json =
                """{"dev_name":"客厅电视","dev_model":"M638_ALI","dev_uuid":"uuid-1",""" +
                    """"dev_os":"","dev_os_ver":"","dev_ddhparamkeys":[]}"""
            val jsonBytes = json.toByteArray(Charsets.UTF_8)
            val body = ByteBuffer.allocate(12 + 4 + jsonBytes.size)
            body.putInt(1)
            body.putInt(777)
            body.putInt(0)
            body.putInt(jsonBytes.size)
            body.put(jsonBytes)
            return IdcCodec.encodeFrame(IdcConst.ID_LOGIN_RESP, 777, body.array())
        }

        override fun close() {
            stopped.set(true)
            runCatching { serverSocket.close() }
            runCatching { currentSocket?.close() }
            thread.interrupt()
        }
    }
}

private fun lpStringBody(value: String): ByteArray {
    val bytes = value.toByteArray(Charsets.UTF_8)
    val body = ByteBuffer.allocate(4 + bytes.size)
    body.putInt(bytes.size)
    body.put(bytes)
    return body.array()
}
