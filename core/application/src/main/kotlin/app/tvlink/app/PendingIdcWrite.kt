package app.tvlink.app

import app.tvlink.protocol.IdcTransport
import kotlinx.coroutines.Deferred

/**
 * One admitted IDC frame write as the application services see it. DeviceLink's handle is
 * adapted to this port (the same pattern as the remote IB batch port) so a service never
 * touches the connection internals; [release] returns any claim the write owned.
 */
internal interface PendingIdcWrite {
    val result: Deferred<IdcTransport.WriteResult>

    fun revoke()

    fun release()
}

/** Admission outcome of one IDC frame write; [Unavailable] means nothing was queued. */
internal sealed interface PendingIdcAdmission {
    data class Accepted(
        val handle: PendingIdcWrite,
    ) : PendingIdcAdmission

    data object Unavailable : PendingIdcAdmission
}
