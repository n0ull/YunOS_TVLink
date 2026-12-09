package app.tvlink.link

import app.tvlink.protocol.IdcCodec
import app.tvlink.protocol.IdcConst
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * C6 subscription lifetime: a module broadcast right after login, before any
 * service could track the session, is replayed as the initial directory after
 * the accepted-session event in the same turn; a late filtered subscriber gets
 * the same order from its replay instead of missing the one-time broadcast.
 */
class IdcSubscriptionC6Test {
    /**
     * Faithful turn double: [isInTurn] tracks the calling thread exactly like the
     * production loop, and a nested turn fails loudly. A subscription made inside
     * the acceptance callback therefore has to take the inline replay path; a
     * double that always reported "not in turn" would hide a nested-turn bug.
     */
    private class ImmediateControl : ControlAccess {
        private val active = ThreadLocal<Boolean>()

        override val isInTurn: Boolean
            get() = active.get() == true

        override fun <T> turn(block: () -> T): T {
            check(active.get() != true) { "Control turns cannot nest" }
            active.set(true)
            return try {
                block()
            } finally {
                active.set(false)
            }
        }
    }

    private val immediateControl = ImmediateControl()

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
    fun broadcastRightAfterLoginIsReplayedAfterSessionAccepted() {
        val tv =
            LoopbackTv(
                modulesOnLogin = listOf(7 to "com.yunos.idc.appstore", 9 to "com.yunos.tv.asr:etao"),
            )
        tv.use {
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            val observer = RecordingObserver()
            val subscription = selection.observeIdcInbound(observer)
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { observer.online(7).size == 1 }
                awaitCondition { observer.online(9).size == 1 }

                val events = observer.events()
                val acceptedIndex = events.indexOfFirst { event -> event is IdcInboundEvent.SessionAccepted }
                val firstOnlineIndex = events.indexOfFirst { event -> event is IdcInboundEvent.ModuleOnline }
                assertTrue(acceptedIndex >= 0, "accepted session missing: $events")
                assertTrue(
                    acceptedIndex < firstOnlineIndex,
                    "directory must follow acceptance: $events",
                )
                val accepted = events[acceptedIndex] as IdcInboundEvent.SessionAccepted
                assertEquals(selection.state.selectionId, accepted.selectionId)
                assertEquals(selection.state.idcSessionId, accepted.idcSessionId)
                assertEquals(1, observer.online(7).size, "early broadcast delivered exactly once: $events")
                assertEquals(1, observer.online(9).size)
            } finally {
                subscription.close()
                selection.close()
            }
        }
    }

    @Test
    fun lateFilteredSubscriptionReplaysTheAcceptedDirectory() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.phase == LanePhase.CONNECTED }

                tv.sendModuleAvailability(7, "com.yunos.idc.appstore", online = true)
                tv.sendModuleAvailability(8, "com.yunos.tv.asr:etao", online = true)
                // Let both broadcasts land in the directory before anyone subscribes.
                Thread.sleep(300)

                val appsObserver = RecordingObserver()
                val appsSubscription =
                    selection.observeIdcInboundFiltered(
                        IdcInboundFilter(moduleKey = ModuleKey("com.yunos.idc.appstore")),
                        appsObserver,
                    )
                try {
                    val replayed = appsObserver.events()
                    assertEquals(
                        listOf("accepted", "online:7"),
                        replayed.map { event ->
                            when (event) {
                                is IdcInboundEvent.SessionAccepted -> "accepted"
                                is IdcInboundEvent.ModuleOnline -> "online:${event.module.moduleId}"
                                else -> "other"
                            }
                        },
                        "late subscriber must see acceptance then its directory: $replayed",
                    )

                    val otherObserver = RecordingObserver()
                    val otherSubscription =
                        selection.observeIdcInboundFiltered(
                            IdcInboundFilter(moduleKey = ModuleKey("other.module")),
                            otherObserver,
                        )
                    try {
                        assertEquals(1, otherObserver.events().size)
                        assertTrue(otherObserver.events().single() is IdcInboundEvent.SessionAccepted)

                        tv.sendModuleAvailability(7, "com.yunos.idc.appstore", online = false)
                        awaitCondition {
                            appsObserver.events().filterIsInstance<IdcInboundEvent.ModuleOffline>().size == 1
                        }
                        assertTrue(otherObserver.events().filterIsInstance<IdcInboundEvent.ModuleOffline>().isEmpty())
                    } finally {
                        otherSubscription.close()
                    }
                } finally {
                    appsSubscription.close()
                }
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun packetFilteredSubscriptionReceivesCommandsWithoutModuleEvents() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            try {
                selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                awaitCondition { selection.state.phase == LanePhase.CONNECTED }

                val observer = RecordingObserver()
                val subscription =
                    selection.observeIdcInboundFiltered(
                        IdcInboundFilter(packetId = IdcConst.ID_CMD_SYSPROP_RESP),
                        observer,
                    )
                try {
                    tv.sendModuleAvailability(7, "com.yunos.idc.appstore", online = true)
                    tv.sendSysPropResponse(3, "ro.product.model", "M638_ALI")
                    awaitCondition {
                        observer.events().filterIsInstance<IdcInboundEvent.Command>().size == 1
                    }
                    assertTrue(observer.events().filterIsInstance<IdcInboundEvent.ModuleOnline>().isEmpty())
                    assertTrue(observer.events().any { it is IdcInboundEvent.SessionAccepted })
                } finally {
                    subscription.close()
                }
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun subscribeInsideAcceptanceCallbackGetsDirectoryExactlyOnce() {
        LoopbackTv(
            modulesOnLogin = listOf(7 to "com.yunos.idc.appstore", 9 to "com.yunos.tv.asr:etao"),
        ).use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            try {
                val lateObserver = RecordingObserver()
                val subscribed = AtomicBoolean(false)
                val mainObserver =
                    IdcInboundObserver { event ->
                        if (event is IdcInboundEvent.SessionAccepted && subscribed.compareAndSet(false, true)) {
                            selection.observeIdcInboundFiltered(
                                IdcInboundFilter(moduleKey = ModuleKey("com.yunos.idc.appstore")),
                                lateObserver,
                            )
                        }
                    }
                val subscription = selection.observeIdcInbound(mainObserver)
                try {
                    selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
                    awaitCondition { lateObserver.online(7).size == 1 }

                    assertEquals(
                        listOf("accepted", "online:7"),
                        lateObserver.events().map { event ->
                            when (event) {
                                is IdcInboundEvent.SessionAccepted -> "accepted"
                                is IdcInboundEvent.ModuleOnline -> "online:${event.module.moduleId}"
                                else -> "other"
                            }
                        },
                        "in-callback subscriber must see acceptance then directory exactly once",
                    )
                } finally {
                    subscription.close()
                }
            } finally {
                selection.close()
            }
        }
    }

    @Test
    fun subscribeAfterCloseDeliversNothing() {
        LoopbackTv().use { tv ->
            val selection = DeviceSelection(ConnectionPorts(idc = tv.port))
            selection.select(DeviceSelection.Target(ip = "127.0.0.1"), immediateControl) { }
            awaitCondition { selection.state.phase == LanePhase.CONNECTED }

            selection.close()

            val observer = RecordingObserver()
            val subscription = selection.observeIdcInboundFiltered(IdcInboundFilter(), observer)
            Thread.sleep(200)
            assertTrue(observer.events().isEmpty(), "closed owner must deliver nothing: ${observer.events()}")
            subscription.close()
        }
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition was not met in time" }
            Thread.sleep(10)
        }
    }

    private class LoopbackTv(
        private val modulesOnLogin: List<Pair<Int, String>> = emptyList(),
    ) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort
        private val stopped = AtomicBoolean(false)

        @Volatile
        private var currentSocket: Socket? = null
        private val outputLock = Any()

        private val thread =
            Thread({ serve() }, "c6-loopback-tv").apply {
                isDaemon = true
                start()
            }

        fun sendModuleAvailability(
            moduleId: Int,
            name: String,
            online: Boolean,
        ) {
            val json =
                """{"m_name":"$name","m_ver":1,"m_extprop":"","m_id":$moduleId,"isOnline":$online}"""
            sendRawFrame(IdcConst.ID_MODULE_AVAILABILITY, lpStringBody(json))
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
            synchronized(outputLock) {
                socket.getOutputStream().write(loginFrame())
                socket.getOutputStream().flush()
            }
            // Broadcast immediately, in the same flush window as the login reply,
            // which is the race the acceptance gate exists for.
            modulesOnLogin.forEach { (moduleId, name) ->
                val json =
                    """{"m_name":"$name","m_ver":1,"m_extprop":"","m_id":$moduleId,"isOnline":true}"""
                synchronized(outputLock) {
                    socket.getOutputStream().write(
                        IdcCodec.encodeFrame(IdcConst.ID_MODULE_AVAILABILITY, 777, lpStringBody(json)),
                    )
                    socket.getOutputStream().flush()
                }
            }
            while (true) {
                val frame = reader.readFrame() ?: break
                if (frame.packetId == IdcConst.ID_HEARTBEAT) {
                    synchronized(outputLock) {
                        val echo =
                            IdcCodec.encodeFrame(IdcConst.ID_HEARTBEAT, frame.key, frame.body)
                        socket.getOutputStream().write(echo)
                        socket.getOutputStream().flush()
                    }
                }
            }
        }

        private fun loginFrame(): ByteArray {
            val json =
                """{"dev_name":"客厅电视","dev_model":"M638_ALI","dev_uuid":"uuid-1",""" +
                    """"dev_os":"","dev_os_ver":"","dev_ddhParams":[],"dev_ddhparamkeys":[]}"""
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
