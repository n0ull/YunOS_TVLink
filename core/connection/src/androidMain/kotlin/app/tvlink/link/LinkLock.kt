package app.tvlink.link

internal actual class LinkLock actual constructor() {
    actual inline fun <T> withLock(block: () -> T): T = synchronized(this, block)
}
