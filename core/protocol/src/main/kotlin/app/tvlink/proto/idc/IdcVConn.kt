package app.tvlink.proto.idc

import kotlinx.coroutines.CompletableDeferred

data class IdcModuleKey(
    val name: String,
    val category: String = "",
)

/** One wire module lifetime. The connection's writer owns SYN state; revocation shares the final permit. */
class IdcVConn internal constructor(
    private val connection: IdcConnection,
    val moduleId: Int,
    val key: IdcModuleKey,
) {
    private val lock = Any()

    @Volatile var isActive = true
        private set
    private var isSynWritten = false

    fun send(
        payload: ByteArray,
        permission: () -> Boolean = { true },
    ): CompletableDeferred<IdcConnection.WriteResult> {
        if (payload.size > 65_536) return CompletableDeferred(IdcConnection.WriteResult.NotWritten("PayloadTooLarge"))
        return connection.sendModule(this, payload.copyOf(), permission)
    }

    internal fun revoke() {
        synchronized(lock) { isActive = false }
    }

    private fun acquire(permission: () -> Boolean): Boolean = synchronized(lock) { isActive && permission() }

    internal fun writePayload(
        payload: ByteArray,
        permission: () -> Boolean,
    ): Boolean {
        if (!isSynWritten) {
            if (!connection.writePacket(VConnSyn(moduleId)) { acquire(permission) }) return false
            isSynWritten = true
        }
        return connection.writePacket(VConnData(moduleId, payload)) { acquire(permission) }
    }
}
