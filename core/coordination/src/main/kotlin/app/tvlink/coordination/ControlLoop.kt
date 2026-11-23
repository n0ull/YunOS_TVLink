package app.tvlink.coordination

import kotlinx.coroutines.delay

interface ControlAccess {
    fun requireTurn(): Long
}

/** The opening side stays with the application; domains only receive access. */
class ControlLoop {
    private val active = ThreadLocal<Long?>()
    private var nextTurn = 0L
    private var isRunning = false

    val access: ControlAccess =
        object : ControlAccess {
            override fun requireTurn(): Long =
                checkNotNull(active.get()) {
                    "Domain entry requires its application's active control turn"
                }
        }

    fun <T> turn(block: () -> T): T {
        val id =
            synchronized(this) {
                check(!isRunning) { "Control turns cannot overlap or nest" }
                check(nextTurn != Long.MAX_VALUE) { "Control turn identities exhausted" }
                isRunning = true
                ++nextTurn
            }
        active.set(id)
        try {
            return block()
        } finally {
            active.remove()
            synchronized(this) { isRunning = false }
        }
    }
}

interface MonotonicClock {
    fun now(): Long

    suspend fun waitUntil(deadline: Long)
}

object SystemMonotonicClock : MonotonicClock {
    override fun now(): Long = System.nanoTime() / 1_000_000

    override suspend fun waitUntil(deadline: Long) {
        while (true) {
            val remaining = deadline - now()
            if (remaining <= 0) return
            delay(remaining)
        }
    }
}

sealed interface CloseReport {
    data object Closed : CloseReport

    data class Failed(
        val owner: String,
        val unsettled: Int,
    ) : CloseReport
}
