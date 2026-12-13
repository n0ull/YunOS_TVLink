@file:OptIn(ExperimentalAtomicApi::class)

package app.tvlink.link

import app.tvlink.protocol.IbWriteResult
import app.tvlink.protocol.IdcWriteResult
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.Deferred

/** Admission to write one IB batch on the current IB session (capped at 8 in-flight writers). */
sealed interface IbWriteAdmission {
    data class Accepted(
        val handle: IbWriterHandle,
    ) : IbWriteAdmission

    data object Busy : IbWriteAdmission

    data object Unavailable : IbWriteAdmission
}

/** One admitted IB batch; interface so tests and services share one type without mirror wrappers. */
interface IbWriterHandle {
    val result: Deferred<IbWriteResult>
    val sessionId: Long

    fun revoke()

    fun release()
}

internal class DeviceIbWriterHandle(
    override val result: Deferred<IbWriteResult>,
    private val revoked: AtomicBoolean,
    override val sessionId: Long,
    private val onRelease: () -> Unit,
) : IbWriterHandle {
    private val released = AtomicBoolean(false)

    override fun revoke() {
        revoked.store(true)
    }

    override fun release() {
        if (released.compareAndSet(false, true)) onRelease()
    }
}

/** Structured identity of a module kind: [name] and [category] stay separate fields. */
data class ModuleKey(
    val name: String,
    val category: String = "",
)

/** Identity of one live IDC module instance. */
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

/** One inbound IDC event, delivered to observers inside the application's control turn. */
sealed interface IdcInboundEvent {
    val selectionId: Long
    val idcSessionId: Long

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

    class Command(
        override val selectionId: Long,
        override val idcSessionId: Long,
        val packetId: Int,
        val body: ByteArray,
    ) : IdcInboundEvent
}

/** Subscription filter for inbound IDC events. [IdcInboundEvent.SessionAccepted] matches every filter. */
data class IdcInboundFilter(
    val moduleKey: ModuleKey? = null,
    val packetId: Int? = null,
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
        val wantsCommand = packetId != null || moduleKey == null
        return wantsCommand && (packetId == null || command.packetId == packetId)
    }

    private fun matchesModule(eventKey: ModuleKey): Boolean {
        val hasModuleFilter = moduleKey != null || moduleKeys.isNotEmpty()
        val wantsModule = hasModuleFilter || packetId == null
        return wantsModule && (!hasModuleFilter || moduleKey == eventKey || eventKey in moduleKeys)
    }
}

fun interface IdcInboundObserver {
    fun onEvent(event: IdcInboundEvent)
}

/** Admission to write one IDC frame (a command, key click, or module payload). */
sealed interface IdcFrameAdmission {
    data class Accepted(
        val handle: IdcFrameWriterHandle,
    ) : IdcFrameAdmission

    data object Unavailable : IdcFrameAdmission
}

interface IdcFrameWriterHandle {
    val result: Deferred<IdcWriteResult>
    val selectionId: Long
    val idcSessionId: Long

    fun revoke()

    fun release()
}

internal class DeviceIdcFrameWriterHandle(
    override val result: Deferred<IdcWriteResult>,
    private val revoked: AtomicBoolean,
    override val selectionId: Long,
    override val idcSessionId: Long,
) : IdcFrameWriterHandle {
    override fun revoke() {
        revoked.store(true)
    }

    override fun release() = Unit
}
