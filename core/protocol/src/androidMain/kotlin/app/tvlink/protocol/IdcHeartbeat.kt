package app.tvlink.protocol

internal class IdcHeartbeat(
    private val write: (Int) -> Unit,
) {
    private val lock = Any()
    private var nextSequence = 1
    private var lastAck = 0
    private var latestBeat = 0
    private var previousBeat = 0

    fun beat(): Boolean =
        synchronized(lock) {
            if (previousBeat > lastAck) return false
            previousBeat = latestBeat
            latestBeat = nextSequence++
            write(latestBeat)
            true
        }

    fun acknowledge(sequence: Int) {
        synchronized(lock) {
            if (sequence in 1 until nextSequence) {
                lastAck = maxOf(lastAck, sequence)
            }
        }
    }
}
