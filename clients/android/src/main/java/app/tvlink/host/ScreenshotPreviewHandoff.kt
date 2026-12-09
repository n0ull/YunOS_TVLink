package app.tvlink.host

import app.tvlink.app.ScreenshotPinLease
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Handoff between a preview decode effect and the frame actually on screen.
 *
 * Why this exists: the candidate pin is acquired on IO inside a NonCancellable
 * block, but adoption happens back on the main thread. Between those two points
 * the panel may leave (dispose) or a newer effect may supersede this one. A pin
 * held only in a plain local across that gap would be dropped by neither the
 * effect's finally nor the panel's onDispose and would leak forever. So the
 * candidate pin lives in an [AtomicReference] written inside NonCancellable:
 * dispose and finally can always find it via getAndSet(null) and close it.
 * The effect generation and the disposed flag gate adoption, so a stale or
 * disposed candidate's pin is closed on offer and is never adopted over a
 * newer frame. State transitions are serialized by [lock]; the atomic
 * references are the storage those transitions drain.
 */
internal class ScreenshotPreviewHandoff {
    private class Candidate(
        val generation: Long,
        val pin: ScreenshotPinLease,
    )

    /** A pin adopted for the screen, plus the previous presented pin to close after the swap. */
    data class Adoption(
        val pin: ScreenshotPinLease,
        val previousPin: ScreenshotPinLease?,
    )

    private val lock = Any()
    private val currentGeneration = AtomicLong(0)
    private val disposed = AtomicBoolean(false)
    private val candidateRef = AtomicReference<Candidate?>(null)
    private val presentedPinRef = AtomicReference<ScreenshotPinLease?>(null)

    val presentedPin: ScreenshotPinLease?
        get() = presentedPinRef.get()

    val isDisposed: Boolean
        get() = disposed.get()

    /**
     * The decode candidate for the newest frame: [latestId] whenever it is not
     * already the presented frame. Driving decode off latestId (not the
     * service's displayedId) is what keeps new frames flowing while the
     * presented frame's pin holds displayedId advancement back.
     */
    fun nextCandidate(
        latestId: Long?,
        presentedId: Long?,
    ): Long? {
        if (disposed.get()) return null
        val candidateId = latestId ?: return null
        if (candidateId == presentedId) return null
        return candidateId
    }

    /** Starts a candidate effect, closing any unadopted pin of the superseded effect. */
    fun begin(): Long? {
        var staleCandidate: Candidate? = null
        val effectGeneration =
            synchronized(lock) {
                if (disposed.get()) {
                    null
                } else {
                    val nextGeneration = currentGeneration.incrementAndGet()
                    staleCandidate = candidateRef.getAndSet(null)
                    nextGeneration
                }
            }
        staleCandidate?.pin?.close()
        return effectGeneration
    }

    /**
     * Stores a just-acquired pin for adoption from the main thread. Call this
     * inside the NonCancellable IO block that acquired the pin, so the pin is
     * reachable from an outer reference before any suspension back towards
     * Main. Returns false when the panel is gone or the effect was superseded:
     * the pin is then closed immediately and never adopted.
     */
    fun offerPin(
        effectGeneration: Long,
        pin: ScreenshotPinLease,
    ): Boolean {
        val isStored =
            synchronized(lock) {
                val isEffectCurrent = currentGeneration.get() == effectGeneration
                val canStore = !disposed.get() && isEffectCurrent
                if (canStore) {
                    candidateRef.set(Candidate(effectGeneration, pin))
                    true
                } else {
                    false
                }
            }
        if (!isStored) pin.close()
        return isStored
    }

    /**
     * Atomically takes the offered pin as the presented pin when [effectGeneration]
     * is still current and the panel is alive. The caller swaps the previous
     * presented pin out only after this returns, so frame and pin move together.
     */
    fun adopt(effectGeneration: Long): Adoption? {
        var adoption: Adoption? = null
        synchronized(lock) {
            val candidate = candidateRef.get()
            val isCandidateCurrent = candidate?.generation == effectGeneration
            val candidatePin = candidate?.takeIf { isCandidateCurrent }?.pin
            val isEffectCurrent = currentGeneration.get() == effectGeneration
            if (candidatePin != null && !disposed.get() && isEffectCurrent) {
                candidateRef.getAndSet(null)
                val previousPin = presentedPinRef.getAndSet(candidatePin)
                adoption = Adoption(pin = candidatePin, previousPin = previousPin)
            }
        }
        return adoption
    }

    /** Closes the offered-but-unadopted pin of [effectGeneration], if it is still the candidate. */
    fun releaseCandidate(effectGeneration: Long) {
        var pinToClose: ScreenshotPinLease? = null
        synchronized(lock) {
            val candidate = candidateRef.get()
            if (candidate?.generation == effectGeneration) {
                pinToClose = candidateRef.getAndSet(null)?.pin
            }
        }
        pinToClose?.close()
    }

    /** Panel left: invalidate in-flight effects and close candidate and presented pins. */
    fun dispose() {
        var pinsToClose: List<ScreenshotPinLease> = emptyList()
        synchronized(lock) {
            if (disposed.compareAndSet(false, true)) {
                currentGeneration.incrementAndGet()
                val candidatePin = candidateRef.getAndSet(null)?.pin
                val presentedPin = presentedPinRef.getAndSet(null)
                pinsToClose = listOfNotNull(candidatePin, presentedPin)
            }
        }
        pinsToClose.forEach { it.close() }
    }
}
