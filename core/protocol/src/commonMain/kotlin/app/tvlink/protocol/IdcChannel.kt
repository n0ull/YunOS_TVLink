package app.tvlink.protocol

import kotlin.concurrent.Volatile
import kotlinx.coroutines.Deferred

/** One IDC session. The writer settles each queued frame on actual write, revocation or failure. */
interface IdcChannel : AutoCloseable {
    val isOpen: Boolean

    fun connectAndLogin(
        timeoutMs: Int,
        loginType: IdcLoginType,
        startSession: Boolean = true,
        startReader: Boolean = true,
        permission: () -> Boolean = { true },
    ): IdcDeviceInfo?

    fun sessionEndpoints(): SessionEndpoints?

    fun startReader()

    fun enqueue(
        packetId: Int,
        body: ByteArray,
        management: Boolean = false,
        permission: () -> Boolean = { true },
    ): Deferred<IdcWriteResult>

    fun enqueueModuleData(
        moduleId: Int,
        payload: ByteArray,
        permission: () -> Boolean = { true },
        synState: ModuleSynState,
    ): Deferred<IdcWriteResult>
}

/**
 * The actual endpoints of an accepted session socket. [localHost]/[remoteHost] are the
 * canonical, zone-stripped text form for source comparison and for URLs handed to the TV;
 * [localBindHost]/[remoteDialHost] keep an IPv6 `%zone` so a later dial/bind on that
 * interface works for link-local peers. [isIpv6] describes the remote (TV) address
 * family, which the local address shares on a LAN link.
 */
data class SessionEndpoints(
    val localHost: String,
    val remoteHost: String,
    val isIpv6: Boolean,
    val localBindHost: String = localHost,
    val remoteDialHost: String = remoteHost,
)

data class IdcDeviceInfo(
    val ip: String,
    val name: String = "",
    val model: String = "",
    val uuid: String = "",
    val os: String = "",
    val osVer: String = "",
    val udpPort: Int = 0,
    val ddhParams: Map<String, ByteArray> = emptyMap(),
    val rcsVersion: Int? = null,
    val connKey: Int = 0,
    val projectionPort: Int? = null,
)

internal fun LoginResponse.toDeviceInfo(host: String): IdcDeviceInfo =
    IdcDeviceInfo(
        ip = host,
        name = devName,
        model = devModel,
        uuid = devUuid,
        os = devOs,
        osVer = devOsVer,
        udpPort = udpPort,
        ddhParams = ddhParams,
        // Zero means no reported version. The screenshot gate lives in the application.
        rcsVersion = ver.takeIf { it > 0 },
        connKey = connKey,
        projectionPort = IdcCodec.decodeProjectionPort(ddhParams),
    )

/**
 * Settlement of one write, in three states: [Written] is certain to have reached the
 * wire, [NotWritten] is certain never to have been written (revoked before the write,
 * queue full, oversized here, or the session already closed), and [Uncertain] covers a
 * write that failed or timed out while it may already be on the wire. An [Uncertain]
 * outcome must never be replayed automatically.
 */
sealed interface IdcWriteResult {
    data class Written(
        val completedAtMillis: Long,
    ) : IdcWriteResult

    data class NotWritten(
        val reason: String,
    ) : IdcWriteResult

    data class Uncertain(
        val reason: String,
    ) : IdcWriteResult
}

/**
 * SYN state of one module instance, owned by DeviceLink and consulted by the single
 * writer thread at execution time. [isWritten] flips only after this transport has
 * actually written the instance's VConnSyn, so a task revoked before writing leaves it
 * false for the next queued task to compensate, while a task whose SYN write already
 * started can never cause a second SYN.
 */
class ModuleSynState {
    @Volatile
    var isWritten: Boolean = false
        internal set
}
