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
 * Identity of one live IDC module instance. A module id alone is not an identity: the TV
 * reuses ids, so a replacement instance gets a new [instanceId] and writes addressed to an
 * older instance are refused. [name] is the normalized module key (`name:category` when the
 * broadcast carried a category, otherwise the bare name unchanged).
 */
data class IdcModuleRef(
    val selectionId: Long,
    val idcSessionId: Long,
    val moduleId: Int,
    val instanceId: Long,
    val name: String,
)

/**
 * One inbound IDC event, delivered to observers inside the application's control turn.
 * The global inbound frame quota is held while an event is delivered and returned right
 * after the observers have processed or discarded it.
 */
sealed interface IdcInboundEvent {
    val selectionId: Long
    val idcSessionId: Long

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
 * One admitted IDC frame write. [result] settles with the transport outcome; [revoke]
 * before the write keeps the frame off the wire; [release] is idempotent and returns the
 * module SYN claim when this write owned it but never wrote the SYN.
 */
class IdcFrameWriterHandle internal constructor(
    val result: Deferred<IdcTransport.WriteResult>,
    private val revoked: AtomicBoolean,
    val selectionId: Long,
    val idcSessionId: Long,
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
