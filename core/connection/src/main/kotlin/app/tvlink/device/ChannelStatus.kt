package app.tvlink.device

enum class ConnectionChannel { IDC, IB }

enum class ChannelPhase { IDLE, CONNECTING, READY, WAITING_TO_RETRY, UNAVAILABLE, RETIRING }

enum class InitialResult { PENDING, SUCCEEDED, FAILED }

internal enum class AttemptOrigin { AUTOMATIC, MANUAL_RETRY }

data class ChannelStatus(
    val phase: ChannelPhase = ChannelPhase.IDLE,
    val initialResult: InitialResult? = null,
    val hasBeenReady: Boolean = false,
    val retryAt: Long? = null,
)

enum class RetryOutcome { STARTED, ALREADY_READY, BUSY, STALE }

data class RetryFeedback(
    val sequence: Long,
    val channel: ConnectionChannel,
    val outcome: RetryOutcome,
)

internal fun InitialResult?.settle(isSuccessful: Boolean): InitialResult? =
    if (this == InitialResult.PENDING) {
        if (isSuccessful) InitialResult.SUCCEEDED else InitialResult.FAILED
    } else {
        this
    }
