package app.tvlink.connection

import app.tvlink.proto.ib.IbCommand

data class IbSessionRef(
    val selectionId: Long,
    val connectionId: Long,
)

data class IbContext(
    val target: SelectedTarget? = null,
    val session: IbSessionRef? = null,
    val version: Int? = null,
)

data class IbAppObservation(
    val session: IbSessionRef,
    val sequence: Long,
    val packageName: String,
)

interface IbAccess {
    fun writer(session: IbSessionRef): IbWriterAdmission

    fun reportInputLoss(session: IbSessionRef)

    fun observeCurrentApp(sink: (IbAppObservation) -> Unit): AutoCloseable
}

sealed interface IbWriterAdmission {
    data class Created(
        val writer: IbWriter,
    ) : IbWriterAdmission

    data object Busy : IbWriterAdmission

    data object Unavailable : IbWriterAdmission
}

sealed interface IbWriteResult {
    data object Written : IbWriteResult

    data class NotWritten(
        val reason: NoWrite,
    ) : IbWriteResult

    data object Unconfirmed : IbWriteResult

    enum class NoWrite { QUEUE_FULL, INVALID_BATCH, WRITER_REVOKED, SESSION_UNAVAILABLE, TIMED_OUT }
}

enum class IbWriterAvailability { READY, WRITER_REVOKED, SESSION_UNAVAILABLE }

interface IbWriter {
    fun availability(): IbWriterAvailability

    suspend fun writeBatch(
        commands: List<IbCommand>,
        timeoutMillis: Long,
    ): IbWriteResult

    fun revoke()
}
