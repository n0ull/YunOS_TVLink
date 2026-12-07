package app.tvlink.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

internal class IdcHeartbeat(
    private val monotonicMillis: () -> Long,
    private val write: (Int, () -> Boolean) -> Deferred<IdcTransport.WriteResult>,
) {
    private class Probe(
        val sequence: Int,
    ) {
        val ack = CompletableDeferred<Long?>()
    }

    private val lock = Any()
    private var nextSequence = 1
    private var lastAck = 0
    private var latestBeat = 0
    private var previousBeat = 0
    private var pendingProbe: Probe? = null

    fun beat(): Boolean =
        synchronized(lock) {
            // Count missed periodic beats even when manual probes allocate extra sequence numbers.
            if (previousBeat > lastAck) return false
            previousBeat = latestBeat
            latestBeat = nextSequence++
            write(latestBeat) { true }
            true
        }

    fun acknowledge(sequence: Int) {
        synchronized(lock) {
            if (sequence !in 1 until nextSequence) return
            lastAck = maxOf(lastAck, sequence)
            val probe = pendingProbe
            if (probe?.sequence == sequence) probe.ack.complete(monotonicMillis())
        }
    }

    suspend fun ping(timeoutMillis: Long): Boolean {
        if (timeoutMillis <= 0) return false
        val writeDeadline = monotonicMillis() + timeoutMillis
        val (probe, ticket) =
            synchronized(lock) {
                if (pendingProbe != null) return false
                val probe = Probe(nextSequence++)
                pendingProbe = probe
                probe to write(probe.sequence) { synchronized(lock) { pendingProbe === probe } }
            }
        try {
            val written = withTimeoutOrNull(timeoutMillis) { ticket.await() }
            if (written !is IdcTransport.WriteResult.Written || written.completedAtMillis > writeDeadline) return false
            val deadline = written.completedAtMillis + timeoutMillis
            // An echo may arrive before the writer publishes its receipt.
            val ack =
                if (probe.ack.isCompleted) {
                    probe.ack.await()
                } else {
                    val remaining = deadline - monotonicMillis()
                    withTimeoutOrNull(remaining) { probe.ack.await() }
                }
            return ack != null && ack <= deadline
        } finally {
            synchronized(lock) { pendingProbe = null }
            ticket.cancel()
        }
    }

    fun stopped() {
        synchronized(lock) { pendingProbe?.ack?.complete(null) }
    }
}
