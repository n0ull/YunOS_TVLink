package app.tvlink.app

import app.tvlink.link.ControlAccess
import java.util.concurrent.locks.ReentrantLock

/**
 * The single serial turn every snapshot mutation runs in.
 *
 * A turn from another thread waits for the current one; a nested turn on the same
 * thread is a programming error and fails loudly instead of corrupting state.
 */
internal class ControlLoop : ControlAccess {
    private val lock = ReentrantLock()

    @Volatile
    private var turnEndHook: (() -> Unit)? = null

    fun setOnTurnEnd(hook: (() -> Unit)?) {
        turnEndHook = hook
    }

    override fun <T> turn(block: () -> T): T {
        check(!lock.isHeldByCurrentThread) { "Control turns cannot nest" }
        lock.lock()
        try {
            return block()
        } finally {
            try {
                turnEndHook?.invoke()
            } finally {
                lock.unlock()
            }
        }
    }

    fun requireTurn() {
        check(lock.isHeldByCurrentThread) { "Domain entry requires its application's active control turn" }
    }
}
