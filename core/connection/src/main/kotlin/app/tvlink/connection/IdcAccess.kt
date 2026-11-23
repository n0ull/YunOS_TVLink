package app.tvlink.connection

import app.tvlink.device.DeviceTarget
import app.tvlink.proto.idc.IdcConnection
import app.tvlink.proto.idc.IdcModuleKey
import app.tvlink.proto.idc.IdcPacket
import java.util.concurrent.atomic.AtomicBoolean

data class SelectedTarget(
    val selectionId: Long,
    val description: DeviceTarget,
)

data class IdcSessionRef(
    val selectionId: Long,
    val connectionId: Long,
)

data class IdcContext(
    val target: SelectedTarget? = null,
    val session: IdcSessionRef? = null,
    val rcsVersion: Int? = null,
)

data class ModuleRef(
    val session: IdcSessionRef,
    val moduleId: Int,
    val instanceId: Long,
)

sealed interface ModuleObservation {
    val ref: ModuleRef

    data class Online(
        override val ref: ModuleRef,
        val key: IdcModuleKey,
        val version: Int,
        val properties: String,
    ) : ModuleObservation

    data class Offline(
        override val ref: ModuleRef,
    ) : ModuleObservation

    class Payload(
        override val ref: ModuleRef,
        bytes: ByteArray,
        release: () -> Unit = {},
    ) : ModuleObservation,
        AutoCloseable {
        private val closed = AtomicBoolean()

        @Volatile private var content: ByteArray? = bytes
        private var onRelease: (() -> Unit)? = release

        fun copyBytes(): ByteArray = checkNotNull(content) { "IDC payload already released" }.copyOf()

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            content = null
            val release = onRelease
            onRelease = null
            release?.invoke()
        }
    }
}

class CommandObservation(
    val session: IdcSessionRef,
    packet: IdcPacket,
    release: () -> Unit = {},
) : AutoCloseable {
    private val closed = AtomicBoolean()

    @Volatile private var content: IdcPacket? = packet
    private var onRelease: (() -> Unit)? = release
    val packet: IdcPacket get() = checkNotNull(content) { "IDC command observation already released" }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        content = null
        val release = onRelease
        onRelease = null
        release?.invoke()
    }
}

interface IdcAccess {
    fun observeCommands(
        types: Set<Int>,
        sink: (CommandObservation) -> Unit,
    ): AutoCloseable

    fun observeModule(
        key: IdcModuleKey,
        sink: (ModuleObservation) -> Unit,
    ): AutoCloseable

    fun writer(session: IdcSessionRef): WriterAdmission

    fun suspectUnresponsive(session: IdcSessionRef)
}

sealed interface WriterAdmission {
    data class Created(
        val writer: IdcWriter,
    ) : WriterAdmission

    data object Unavailable : WriterAdmission

    data object Busy : WriterAdmission
}

interface IdcWriter {
    suspend fun writeCommand(packet: IdcPacket): IdcConnection.WriteResult

    suspend fun writeModule(
        module: ModuleRef,
        payload: ByteArray,
    ): IdcConnection.WriteResult

    fun revoke()
}
