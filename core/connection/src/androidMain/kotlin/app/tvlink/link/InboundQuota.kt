package app.tvlink.link

/**
 * The one global budget of in-flight inbound IDC frames, shared across sessions and selections.
 *
 * A frame consumes a slot while it is being delivered and gives it back when delivery ends.
 * Exhaustion is a fault, not a drop: the caller closes the session instead of letting protocol
 * state drift. Publishers that retain a frame (later module slices) hold the slot by simply
 * not releasing it until their last consumer closes.
 */
internal class InboundQuota(
    private val capacity: Int = GLOBAL_CAPACITY,
) {
    private var inFlight = 0

    @Synchronized
    fun tryAcquire(): Boolean {
        if (inFlight >= capacity) return false
        inFlight++
        return true
    }

    @Synchronized
    fun release() {
        check(inFlight > 0) { "Inbound frame released without being acquired" }
        inFlight--
    }

    @Synchronized
    fun inFlightCount(): Int = inFlight

    companion object {
        const val GLOBAL_CAPACITY = 4
    }
}
