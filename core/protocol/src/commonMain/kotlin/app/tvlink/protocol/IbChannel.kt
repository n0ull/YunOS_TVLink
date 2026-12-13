package app.tvlink.protocol

import kotlinx.coroutines.Deferred

/** One IB session. After a partial batch failure the channel must close to prevent stuck input. */
interface IbChannel : AutoCloseable {
    val isOpen: Boolean

    fun connect(
        timeoutMs: Int,
        permission: () -> Boolean = { true },
    ): IbSessionInfo?

    fun writeBatch(
        commands: List<IbCommand>,
        permission: () -> Boolean = { true },
    ): Deferred<IbWriteResult>
}

/** Outcome of the HELLO exchange: the raw version text, its integer code and the signed sid. */
data class IbSessionInfo(
    val versionText: String,
    val versionCode: Int?,
    val sessionId: Int,
)

sealed interface IbWriteResult {
    data class Written(
        val completedFrames: Int,
        val completedAtMillis: Long,
    ) : IbWriteResult

    /** Zero frames were written; [noWrite] says whether the channel itself is still healthy. */
    enum class NoWrite {
        QUEUE_FULL,
        INVALID_BATCH,
        UNUSABLE,
    }

    data class NotWritten(
        val reason: String,
        val noWrite: NoWrite,
    ) : IbWriteResult

    data class Failed(
        val completedFrames: Int,
        val reason: String,
    ) : IbWriteResult
}
