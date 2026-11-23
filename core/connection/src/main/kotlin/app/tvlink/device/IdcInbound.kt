package app.tvlink.device

import app.tvlink.connection.CommandObservation
import app.tvlink.connection.IdcSessionRef
import app.tvlink.connection.ModuleObservation
import app.tvlink.connection.ModuleRef
import app.tvlink.coordination.ControlAccess
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.IdcPacket
import app.tvlink.proto.idc.IdcVConn
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/** Owns inbound retention, module identities and fan-out, including observations held by consumers. */
internal class IdcInbound(
    private val control: ControlAccess,
    private val schedule: (Session) -> Boolean,
) {
    internal class Session(
        val bound: IdcBinding,
        val fault: () -> Unit,
    ) {
        internal val events = ArrayDeque<Event>()
        internal var delivery: List<Event> = emptyList()
        internal val resources = mutableMapOf<Int, Resource>()
        internal var isAccepted = false
        internal var isScheduled = false

        @Volatile internal var isRevoked = false
        internal var frames = 0
        internal var metadata = 0
    }

    internal class Resource(
        val ref: ModuleRef,
        val channel: IdcVConn,
        val info: IdcConnection.ModuleInfo,
    )

    internal sealed interface Event {
        data class Packet(
            val packet: IdcPacket,
        ) : Event

        data class Module(
            val resource: Resource?,
            val isOnline: Boolean,
        ) : Event

        data class Payload(
            val resource: Resource?,
            val bytes: ByteArray,
        ) : Event
    }

    private val lock = Any()
    private var isClosed = false
    private var instanceCounter = 0L
    private val sessions = mutableSetOf<Session>()
    private val commandSinks = CopyOnWriteArrayList<Pair<Set<Int>, (CommandObservation) -> Unit>>()
    private val moduleSinks = CopyOnWriteArrayList<Pair<IdcModuleKey, (ModuleObservation) -> Unit>>()
    val retainedSessions: Int get() = synchronized(lock) { sessions.size }
    val retainedFrames: Int get() = synchronized(lock) { sessions.sumOf { it.frames } }

    fun open(
        bound: IdcBinding,
        fault: () -> Unit,
    ): Session =
        synchronized(lock) {
            Session(bound, fault).also {
                it.isRevoked = isClosed
                if (!isClosed) sessions.add(it)
            }
        }

    fun receivePacket(
        session: Session,
        packet: IdcPacket,
    ) = receive(session, listOf(Event.Packet(packet)))

    fun receivePayload(
        session: Session,
        id: Int,
        bytes: ByteArray,
    ) {
        val resource = synchronized(lock) { session.resources[id] }
        receive(session, listOf(Event.Payload(resource, bytes)))
    }

    fun receiveModule(
        session: Session,
        id: Int,
        name: String,
        isOnline: Boolean,
    ) {
        val connection = session.bound.connection
        val info = connection.modules[id].takeIf { isOnline }
        val channel = connection.moduleChannel(id).takeIf { isOnline }
        val size = info?.let { it.name.length + it.category.length + it.extProp.length } ?: name.length
        if (connection.modules.size > 64 || size > 2_048) {
            session.fault()
            return
        }
        val events =
            synchronized(lock) {
                if (session.isRevoked) return
                val previous = session.resources[id]
                if (info == null || channel == null) {
                    session.resources.remove(id)
                    listOf(Event.Module(previous, false))
                } else {
                    val resource =
                        if (previous?.channel === channel) {
                            Resource(previous.ref, channel, info)
                        } else {
                            Resource(ModuleRef(session.ref(), id, ++instanceCounter), channel, info)
                        }
                    session.resources[id] = resource
                    buildList {
                        if (previous != null && previous.channel !== channel) {
                            add(Event.Module(previous, false))
                        }
                        add(Event.Module(resource, true))
                    }
                }
            }
        receive(session, events)
    }

    private fun receive(
        session: Session,
        events: List<Event>,
    ) {
        var isOverflow = false
        val isDrainNeeded =
            synchronized(lock) {
                if (session.isRevoked || !session.bound.isActive) return
                val frames = events.count { it !is Event.Module }
                val metadata = events.size - frames
                val retainedFrames = sessions.sumOf { it.frames }
                val isFull = retainedFrames + frames > 4 || session.metadata + metadata > 64
                if (isFull) {
                    isOverflow = true
                    false
                } else {
                    session.frames += frames
                    session.metadata += metadata
                    session.events.addAll(events)
                    scheduleDrain(session)
                }
            }
        if (isOverflow) {
            session.fault()
        } else if (isDrainNeeded) {
            deliverDrain(session)
        }
    }

    fun accept(session: Session) {
        val isDrainNeeded =
            synchronized(lock) {
                session.isAccepted = true
                scheduleDrain(session)
            }
        if (isDrainNeeded) deliverDrain(session)
    }

    private fun scheduleDrain(session: Session): Boolean {
        if (session.isRevoked || !session.isAccepted) return false
        if (session.isScheduled || session.events.isEmpty()) return false
        session.isScheduled = true
        return true
    }

    private fun deliverDrain(session: Session) {
        if (!schedule(session)) discard(session)
    }

    fun drain(
        session: Session,
        work: MutableList<() -> Unit>,
    ) {
        control.requireTurn()
        if (!session.bound.isActive || session.isRevoked) {
            discard(session)
            return
        }
        synchronized(lock) {
            session.delivery = session.events.toList()
            session.events.clear()
        }
        work.add { deliver(session) }
    }

    private fun deliver(session: Session) {
        val events = synchronized(lock) { session.delivery.also { session.delivery = emptyList() } }
        var next = 0
        try {
            for (event in events) {
                next++
                if (!session.bound.isActive ||
                    session.isRevoked
                ) {
                    release(session, event)
                } else {
                    deliverEvent(session, event)
                }
            }
        } finally {
            events.drop(next).forEach { release(session, it) }
            val isDrainNeeded =
                synchronized(lock) {
                    session.isScheduled = false
                    scheduleDrain(session)
                }
            if (isDrainNeeded) deliverDrain(session)
        }
    }

    private fun deliverEvent(
        session: Session,
        event: Event,
    ) {
        when (event) {
            is Event.Packet -> {
                publishPacket(session, event.packet)
            }

            is Event.Module -> {
                try {
                    val resource = event.resource ?: return
                    val observation =
                        if (event.isOnline) {
                            ModuleObservation.Online(
                                resource.ref,
                                resource.channel.key,
                                resource.info.ver,
                                resource.info.extProp,
                            )
                        } else {
                            ModuleObservation.Offline(resource.ref)
                        }
                    moduleSinks.filter { it.first == resource.channel.key }.forEach { it.second(observation) }
                } finally {
                    release(session, event)
                }
            }

            is Event.Payload -> {
                publishPayload(session, event)
            }
        }
    }

    private fun publishPacket(
        session: Session,
        packet: IdcPacket,
    ) {
        val sinks = commandSinks.filter { packet.packetId in it.first }.map { it.second }
        val readers = AtomicInteger(sinks.size)
        val observations =
            sinks.map {
                CommandObservation(session.ref(), packet) { if (readers.decrementAndGet() == 0) releaseFrame(session) }
            }
        if (sinks.isEmpty()) releaseFrame(session)
        sinks.forEachIndexed { index, sink ->
            try {
                sink(observations[index])
            } catch (error: Exception) {
                observations.drop(index).forEach { it.close() }
                throw error
            }
        }
    }

    private fun publishPayload(
        session: Session,
        event: Event.Payload,
    ) {
        val resource = event.resource
        if (resource == null) {
            releaseFrame(session)
            return
        }
        val sinks = moduleSinks.filter { it.first == resource.channel.key }.map { it.second }
        val readers = AtomicInteger(sinks.size + 1)
        val observations =
            sinks.map {
                ModuleObservation.Payload(resource.ref, event.bytes) {
                    if (readers.decrementAndGet() == 0) releaseFrame(session)
                }
            }
        try {
            sinks.forEachIndexed { index, sink ->
                try {
                    sink(observations[index])
                } catch (error: Exception) {
                    observations.drop(index).forEach { it.close() }
                    throw error
                }
            }
        } finally {
            if (readers.decrementAndGet() == 0) releaseFrame(session)
        }
    }

    fun find(
        session: Session,
        ref: ModuleRef,
    ): IdcVConn? =
        synchronized(lock) {
            if (session.isRevoked || session.ref() != ref.session) return@synchronized null
            session.resources[ref.moduleId]?.takeIf { it.ref == ref && it.channel.isActive }?.channel
        }

    fun discard(session: Session) {
        synchronized(lock) {
            session.isRevoked = true
            session.resources.clear()
            session.events.forEach { release(session, it) }
            session.events.clear()
            session.delivery.forEach { release(session, it) }
            session.delivery = emptyList()
            if (session.frames == 0) sessions.remove(session)
        }
    }

    private fun release(
        session: Session,
        event: Event,
    ) {
        if (event is Event.Module) synchronized(lock) { session.metadata-- } else releaseFrame(session)
    }

    private fun releaseFrame(session: Session) =
        synchronized(lock) {
            check(session.frames > 0)
            session.frames--
            if (session.isRevoked && session.frames == 0) sessions.remove(session)
        }

    fun observeCommands(
        types: Set<Int>,
        sink: (CommandObservation) -> Unit,
    ): AutoCloseable {
        val entry = types.toSet() to sink
        synchronized(lock) {
            if (isClosed) return AutoCloseable {}
            check(commandSinks.size + moduleSinks.size < 16) { "Too many IDC subscriptions" }
            commandSinks.add(entry)
        }
        return AutoCloseable { commandSinks.remove(entry) }
    }

    fun observeModule(
        key: IdcModuleKey,
        sink: (ModuleObservation) -> Unit,
    ): AutoCloseable {
        val entry = key to sink
        synchronized(lock) {
            if (isClosed) return AutoCloseable {}
            check(commandSinks.size + moduleSinks.size < 16) { "Too many IDC subscriptions" }
            moduleSinks.add(entry)
        }
        return AutoCloseable { moduleSinks.remove(entry) }
    }

    fun seal() {
        val retained =
            synchronized(lock) {
                isClosed = true
                commandSinks.clear()
                moduleSinks.clear()
                sessions.toList()
            }
        retained.forEach(::discard)
    }

    private fun Session.ref() = IdcSessionRef(bound.targetLease.selectionId, bound.connectionId)
}
