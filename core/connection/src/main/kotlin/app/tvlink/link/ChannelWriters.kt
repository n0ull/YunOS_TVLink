package app.tvlink.link

import app.tvlink.protocol.IbTransport
import app.tvlink.protocol.IdcTransport
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Deferred

/**
 * Admission to write one IB batch on the current IB session.
 *
 * At most eight writers may be outstanding at once across click, continuous input and mode
 * frames; the ninth caller is told [Busy] synchronously so it can surface a busy notice
 * instead of queueing without bound.
 */
sealed interface IbWriteAdmission {
    data class Accepted(
        val handle: IbWriterHandle,
    ) : IbWriteAdmission

    data object Busy : IbWriteAdmission

    data object Unavailable : IbWriteAdmission
}

/**
 * One admitted IB batch. [revoke] blocks frames that have not been written yet (a batch
 * already half-written is closed by the transport); [release] returns the writer slot and
 * is idempotent, so the settle path may call both. [sessionId] stamps the IB session the
 * batch was admitted on, so a settlement belonging to a replaced session under the same
 * selection can be recognized and discarded by the caller.
 */
class IbWriterHandle internal constructor(
    val result: Deferred<IbTransport.WriteResult>,
    private val revoked: AtomicBoolean,
    val sessionId: Long,
    private val onRelease: () -> Unit,
) {
    private val released = AtomicBoolean()

    fun revoke() {
        revoked.set(true)
    }

    fun release() {
        if (released.compareAndSet(false, true)) onRelease()
    }
}

/**
 * Structured identity of a module kind: [name] and [category] stay separate fields, as the
 * wire carries them. They are never joined into a `name:category` string for identity, so a
 * bare name containing a colon ([ModuleKey] with an empty category) can never collide with a
 * structured name/category pair.
 */
data class ModuleKey(
    val name: String,
    val category: String = "",
)

/**
 * Identity of one live IDC module instance. A module id alone is not an identity: the TV
 * reuses ids, so a replacement instance gets a new [instanceId] and writes addressed to an
 * older instance are refused. The module kind is the structured [key]; [name] and [category]
 * are read-only projections of it for callers that only display or compare one field.
 */
data class IdcModuleRef(
    val selectionId: Long,
    val idcSessionId: Long,
    val moduleId: Int,
    val instanceId: Long,
    val key: ModuleKey,
) {
    val name: String get() = key.name

    val category: String get() = key.category
}

/**
 * One inbound IDC event, delivered to observers inside the application's control turn.
 * The global inbound frame quota is held while an event is delivered and returned right
 * after the observers have processed or discarded it.
 */
sealed interface IdcInboundEvent {
    val selectionId: Long
    val idcSessionId: Long

    /**
     * The IDC session was accepted. This is delivered before the initial module
     * directory of that session, in the same control turn that publishes the
     * accepted selection, so a subscriber first learns the session identity and
     * only then sees which modules were already online when it was accepted.
     */
    data class SessionAccepted(
        override val selectionId: Long,
        override val idcSessionId: Long,
    ) : IdcInboundEvent

    data class ModuleOnline(
        val module: IdcModuleRef,
    ) : IdcInboundEvent {
        override val selectionId: Long get() = module.selectionId
        override val idcSessionId: Long get() = module.idcSessionId
    }

    data class ModuleOffline(
        val module: IdcModuleRef,
    ) : IdcInboundEvent {
        override val selectionId: Long get() = module.selectionId
        override val idcSessionId: Long get() = module.idcSessionId
    }

    class ModulePayload(
        val module: IdcModuleRef,
        val payload: ByteArray,
    ) : IdcInboundEvent {
        override val selectionId: Long get() = module.selectionId
        override val idcSessionId: Long get() = module.idcSessionId
    }

    /** A decoded-shape command frame kept raw; the owning service decodes it with Protocol. */
    class Command(
        override val selectionId: Long,
        override val idcSessionId: Long,
        val packetId: Int,
        val body: ByteArray,
    ) : IdcInboundEvent
}

/**
 * Subscription filter for inbound IDC events. A null field leaves that family
 * unrestricted: with both fields null every event matches, a module key alone
 * admits only that module's lifetime and payload events, and a packet id alone
 * admits only that command. [IdcInboundEvent.SessionAccepted] matches every
 * filter, because it carries the session identity the following events belong to.
 */
data class IdcInboundFilter(
    val moduleKey: ModuleKey? = null,
    val packetId: Int? = null,
    /** Additional module keys accepted beside [moduleKey] (e.g. a bare-name alias). */
    val moduleKeys: Set<ModuleKey> = emptySet(),
) {
    fun matches(event: IdcInboundEvent): Boolean =
        when (event) {
            is IdcInboundEvent.SessionAccepted -> true
            is IdcInboundEvent.Command -> matchesCommand(event)
            is IdcInboundEvent.ModuleOnline -> matchesModule(event.module.key)
            is IdcInboundEvent.ModuleOffline -> matchesModule(event.module.key)
            is IdcInboundEvent.ModulePayload -> matchesModule(event.module.key)
        }

    private fun matchesCommand(command: IdcInboundEvent.Command): Boolean {
        val wantsCommandEvents = packetId != null || moduleKey == null
        val isPacketMatch = packetId == null || command.packetId == packetId
        return wantsCommandEvents && isPacketMatch
    }

    private fun matchesModule(eventModuleKey: ModuleKey): Boolean {
        val hasModuleFilter = moduleKey != null || moduleKeys.isNotEmpty()
        val wantsModuleEvents = hasModuleFilter || packetId == null
        val hasNoModuleFilter = moduleKey == null && moduleKeys.isEmpty()
        val matchesSingleKey = moduleKey == eventModuleKey
        val matchesExtraKey = eventModuleKey in moduleKeys
        val isModuleKeyMatch = hasNoModuleFilter || matchesSingleKey || matchesExtraKey
        return wantsModuleEvents && isModuleKeyMatch
    }
}

/** Receives inbound IDC events; always invoked inside the control turn. */
fun interface IdcInboundObserver {
    fun onEvent(event: IdcInboundEvent)
}

/** Admission to write one IDC frame (a command, or a module payload with its SYN edge). */
sealed interface IdcFrameAdmission {
    data class Accepted(
        val handle: IdcFrameWriterHandle,
    ) : IdcFrameAdmission

    data object Unavailable : IdcFrameAdmission
}

/**
 * The one admitted IDC frame write port, exposed by DeviceLink to its in-module consumers
 * and to test doubles. [result] settles with the transport's three-state outcome
 * (Written / NotWritten / Uncertain); [revoke] before the write keeps the frame off the
 * wire and never disturbs a SYN another queued task still needs; [release] is idempotent.
 * There is no second forwarding handle type: services consume this contract directly.
 */
interface IdcFrameWriterHandle {
    val result: Deferred<IdcTransport.WriteResult>
    val selectionId: Long
    val idcSessionId: Long

    fun revoke()

    fun release()
}

/** DeviceLink's own [IdcFrameWriterHandle]; the transport settles [result] and frees its slot. */
internal class DeviceIdcFrameWriterHandle internal constructor(
    override val result: Deferred<IdcTransport.WriteResult>,
    private val revoked: AtomicBoolean,
    override val selectionId: Long,
    override val idcSessionId: Long,
    private val onRelease: () -> Unit = {},
) : IdcFrameWriterHandle {
    private val released = AtomicBoolean()

    override fun revoke() {
        revoked.set(true)
    }

    override fun release() {
        if (released.compareAndSet(false, true)) onRelease()
    }
}

/** Admission to write one IDC key click on the current IDC session. */
sealed interface IdcWriteAdmission {
    data class Accepted(
        val handle: IdcWriterHandle,
    ) : IdcWriteAdmission

    data object Unavailable : IdcWriteAdmission
}

/** One admitted IDC click; revoking before the write keeps the click off the wire. */
class IdcWriterHandle internal constructor(
    val result: Deferred<IdcTransport.WriteResult>,
    private val revoked: AtomicBoolean,
) {
    fun revoke() {
        revoked.set(true)
    }

    /** No slot to return on this lane; releasing is just revoking any still-queued click. */
    fun release() = revoke()
}
