package app.tvlink.app

import app.tvlink.link.ControlAccess
import java.util.concurrent.locks.ReentrantLock

/**
 * The single serial turn every snapshot mutation runs in.
 *
 * A turn from another thread waits for the current one; a nested turn on the same
 * thread is a programming error and fails loudly instead of corrupting state.
 */
class ControlLoop : ControlAccess {
    private val lock = ReentrantLock()
    private val activeTurn = ThreadLocal<Long?>()
    private var nextTurn = 0L

    override fun <T> turn(block: () -> T): T {
        check(!lock.isHeldByCurrentThread) { "Control turns cannot nest" }
        lock.lock()
        try {
            check(nextTurn != Long.MAX_VALUE) { "Control turn identities exhausted" }
            activeTurn.set(++nextTurn)
            return block()
        } finally {
            activeTurn.remove()
            lock.unlock()
        }
    }

    fun requireTurn() {
        checkNotNull(activeTurn.get()) { "Domain entry requires its application's active control turn" }
    }
}
