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
    private val activeTurn = ThreadLocal<Long?>()
    private var nextTurn = 0L

    /** Runs at the end of every completed turn, still inside it; installed once by the owner. */
    @Volatile
    private var turnEndHook: (() -> Unit)? = null

    override val isInTurn: Boolean
        get() = activeTurn.get() != null

    fun setOnTurnEnd(hook: (() -> Unit)?) {
        turnEndHook = hook
    }

    override fun <T> turn(block: () -> T): T {
        check(!lock.isHeldByCurrentThread) { "Control turns cannot nest" }
        lock.lock()
        try {
            check(nextTurn != Long.MAX_VALUE) { "Control turn identities exhausted" }
            activeTurn.set(++nextTurn)
            // The hook settles whatever the block held back for turn end (the deferred
            // snapshot). It runs from finally, so a throwing block still settles its
            // own turn here instead of leaking the held state into the next turn,
            // where flushing it would overwrite a newer direct publication.
            try {
                return block()
            } finally {
                turnEndHook?.invoke()
            }
        } finally {
            activeTurn.remove()
            lock.unlock()
        }
    }

    fun requireTurn() {
        checkNotNull(activeTurn.get()) { "Domain entry requires its application's active control turn" }
    }
}
