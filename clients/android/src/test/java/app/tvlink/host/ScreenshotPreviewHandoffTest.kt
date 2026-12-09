package app.tvlink.host

import app.tvlink.app.ScreenshotPinLease
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Deterministic handoff between decode effects and the presented frame: pins are
 * offered from the IO side, adopted on the main side, and the exact window in
 * which the panel may leave between those points must leak no pin.
 */
class ScreenshotPreviewHandoffTest {
    private class FakePin(
        override val imageId: Long,
    ) : ScreenshotPinLease {
        var closeCount = 0
        val isClosed: Boolean
            get() = closeCount > 0

        override fun close() {
            closeCount++
        }
    }

    private fun presentFrame(
        handoff: ScreenshotPreviewHandoff,
        imageId: Long,
        pin: FakePin,
    ): ScreenshotPreviewHandoff.Adoption? {
        val generation = checkNotNull(handoff.begin())
        assertTrue(handoff.offerPin(generation, pin), "pin for $imageId must be offered")
        val adoption = handoff.adopt(generation)
        adoption?.previousPin?.close()
        return adoption
    }

    @Test
    fun secondFrameIsDrivenByLatestIdAndReplacesThePinnedFirstFrame() {
        val handoff = ScreenshotPreviewHandoff()
        var presentedId: Long? = null

        assertEquals(1L, handoff.nextCandidate(latestId = 1L, presentedId = presentedId))
        val firstPin = FakePin(imageId = 1L)
        val firstAdoption = checkNotNull(presentFrame(handoff, imageId = 1L, pin = firstPin))
        presentedId = 1L
        assertNull(firstAdoption.previousPin)
        assertNull(handoff.nextCandidate(latestId = 1L, presentedId = presentedId))
        assertNull(handoff.nextCandidate(latestId = null, presentedId = presentedId))

        // The presented pin holds the service's displayedId back, yet the next
        // frame must still be picked up from latestId and swapped in.
        assertEquals(2L, handoff.nextCandidate(latestId = 2L, presentedId = presentedId))
        val secondPin = FakePin(imageId = 2L)
        val secondAdoption = checkNotNull(presentFrame(handoff, imageId = 2L, pin = secondPin))
        presentedId = 2L

        assertSame(firstPin, secondAdoption.previousPin)
        assertEquals(1, firstPin.closeCount, "the replaced frame's pin is released exactly once")
        assertEquals(0, secondPin.closeCount, "the presented frame's pin stays held")
        assertSame(secondPin, handoff.presentedPin)
        assertNull(handoff.nextCandidate(latestId = 2L, presentedId = presentedId))
    }

    @Test
    fun disposeBetweenPinOfferAndAdoptionClosesThePinAndAdoptsNothing() {
        val handoff = ScreenshotPreviewHandoff()
        val generation = checkNotNull(handoff.begin())
        val pin = FakePin(imageId = 1L)

        // The pin lands in the outer reference (inside NonCancellable)...
        assertTrue(handoff.offerPin(generation, pin))
        // ...and the panel leaves before the main thread adopts it.
        handoff.dispose()

        assertNull(handoff.adopt(generation), "a disposed panel must never adopt")
        assertEquals(1, pin.closeCount, "the in-flight pin is closed by dispose, exactly once")
        assertNull(handoff.presentedPin)
        assertTrue(handoff.isDisposed)

        // The effect's finally runs after dispose: still no double close, no leak.
        handoff.releaseCandidate(generation)
        assertEquals(1, pin.closeCount)
    }

    @Test
    fun supersededEffectPinIsClosedOnOfferAndNeverAdopted() {
        val handoff = ScreenshotPreviewHandoff()
        val staleGeneration = checkNotNull(handoff.begin())
        val freshGeneration = checkNotNull(handoff.begin())

        val stalePin = FakePin(imageId = 1L)
        assertFalse(handoff.offerPin(staleGeneration, stalePin))
        assertTrue(stalePin.isClosed, "a superseded effect's pin is closed on offer")
        assertNull(handoff.adopt(staleGeneration), "a superseded effect must not overwrite the screen")

        val freshPin = FakePin(imageId = 2L)
        assertTrue(handoff.offerPin(freshGeneration, freshPin))
        val adoption = checkNotNull(handoff.adopt(freshGeneration))
        assertSame(freshPin, adoption.pin)
        assertFalse(freshPin.isClosed)
    }

    @Test
    fun releaseCandidateClosesAnUnadoptedPinExactlyOnce() {
        val handoff = ScreenshotPreviewHandoff()
        val generation = checkNotNull(handoff.begin())
        val pin = FakePin(imageId = 1L)
        assertTrue(handoff.offerPin(generation, pin))

        handoff.releaseCandidate(generation)
        handoff.releaseCandidate(generation)

        assertEquals(1, pin.closeCount)
        assertNull(handoff.adopt(generation))
    }

    @Test
    fun disposeClosesThePresentedPin() {
        val handoff = ScreenshotPreviewHandoff()
        val pin = FakePin(imageId = 1L)
        checkNotNull(presentFrame(handoff, imageId = 1L, pin = pin))
        assertFalse(pin.isClosed)

        handoff.dispose()

        assertEquals(1, pin.closeCount)
        assertNull(handoff.presentedPin)
    }
}
