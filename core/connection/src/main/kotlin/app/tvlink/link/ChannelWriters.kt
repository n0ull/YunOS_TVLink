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
