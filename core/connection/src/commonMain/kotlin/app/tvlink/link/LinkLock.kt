package app.tvlink.link

// Socket callbacks and caller actions share short, synchronous critical sections.
// Reentrancy matters when a transport closes inline and calls back into DeviceLink.
internal expect class LinkLock() {
    inline fun <T> withLock(block: () -> T): T
}
