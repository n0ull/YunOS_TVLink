package app.tvlink.link

import java.net.ServerSocket
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.coroutines.CompletableDeferred

/** Serial [ControlAccess] matching production `ControlLoop` mutual exclusion. */
internal open class SerialControlAccess : ControlAccess {
    private val lock = ReentrantLock()

    override fun <T> turn(block: () -> T): T = lock.withLock { block() }
}

/** Reserves and releases an ephemeral loopback port so IDC-only tests never dial host port 3988. */
internal fun unusedLocalPort(): Int = ServerSocket(0).use { it.localPort }

/** Multi-waiter virtual clock for `:connection` retry tests without busy-spinning. */
internal class VirtualLinkClock(
    initialMillis: Long = 0L,
) : MonotonicClock {
    private data class Waiter(
        val wakeAt: Long,
        val signal: CompletableDeferred<Unit>,
    )

    private val lock = Any()
    private var now = initialMillis
    private val waiters = mutableListOf<Waiter>()

    override fun nowMillis(): Long = synchronized(lock) { now }

    override suspend fun sleep(millis: Long) {
        if (millis <= 0L) return
        val waiter =
            synchronized(lock) {
                val target = now + millis
                Waiter(target, CompletableDeferred()).also { waiters += it }
            }
        try {
            waiter.signal.await()
        } finally {
            synchronized(lock) { waiters.remove(waiter) }
        }
    }

    fun hasWaiterAt(deadline: Long): Boolean = synchronized(lock) { waiters.any { it.wakeAt == deadline } }

    fun advance(millis: Long) {
        require(millis >= 0L)
        val due =
            synchronized(lock) {
                now += millis
                val ready = waiters.filter { it.wakeAt <= now }
                waiters.removeAll(ready.toSet())
                ready
            }
        due.forEach { it.signal.complete(Unit) }
    }
}
