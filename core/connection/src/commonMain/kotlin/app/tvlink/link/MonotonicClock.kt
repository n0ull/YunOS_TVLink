package app.tvlink.link

/** The one clock DeviceLink uses for deadlines; AppControl supplies the instance. */
interface MonotonicClock {
    fun nowMillis(): Long

    suspend fun sleep(millis: Long)
}

/**
 * Read-only turn access DeviceLink receives from AppControl.
 * Async device results re-enter application state through here, never around it.
 */
interface ControlAccess {
    fun <T> turn(block: () -> T): T
}
