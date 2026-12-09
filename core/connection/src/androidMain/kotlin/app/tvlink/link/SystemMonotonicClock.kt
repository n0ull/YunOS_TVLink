package app.tvlink.link

import kotlinx.coroutines.delay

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
