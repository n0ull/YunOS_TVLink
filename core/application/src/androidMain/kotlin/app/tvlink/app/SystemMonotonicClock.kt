package app.tvlink.app

import kotlinx.coroutines.delay

/**
 * Wall-backed monotonic clock for the Android host and JVM tests. This is the one
 * JVM-only primitive of the app boundary; R6-B moves it to the Android source set.
 */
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
