package app.tvlink.link

import kotlinx.coroutines.delay

/** The one clock DeviceLink uses for deadlines; AppControl supplies the instance. */
interface MonotonicClock {
    fun nowMillis(): Long

    suspend fun sleep(millis: Long)
}

object SystemMonotonicClock : MonotonicClock {
    override fun nowMillis(): Long = System.nanoTime() / 1_000_000

    override suspend fun sleep(millis: Long) {
        // Loop because delay may return early; a deadline must never fire ahead of time.
        var remaining = millis
        while (remaining > 0) {
            val startedAt = nowMillis()
            delay(remaining)
            remaining -= nowMillis() - startedAt
        }
    }
}

/** Settlement of a close, reported only once resources actually stopped. */
data class CloseReport(
    val closed: Boolean,
    val failedOwner: String? = null,
    val unsettled: Int = 0,
)

/**
 * Read-only turn access DeviceLink receives from AppControl.
 * Async device results re-enter application state through here, never around it.
 */
interface ControlAccess {
    fun <T> turn(block: () -> T): T

    /**
     * True while the calling thread already holds this loop's turn. Subscription
     * contracts use it to deliver a replay inline instead of asking for a nested
     * turn (which the real loop rejects), without guessing from exceptions.
     */
    val isInTurn: Boolean
        get() = false
}
