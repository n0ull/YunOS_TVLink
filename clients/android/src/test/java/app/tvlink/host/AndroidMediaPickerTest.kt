package app.tvlink.host

import app.tvlink.app.MediaKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// Picks are exercised on a real Default pool so cancellation races stay real.
@Suppress("InjectDispatcher")
class AndroidMediaPickerTest {
    private fun awaitPending(
        picks: PendingMediaPicks,
        requestId: Long,
    ): PendingMediaPicks.PendingPick {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (true) {
            val current = picks.pendingPick.value
            if (current != null && current.requestId == requestId) return current
            check(System.nanoTime() < deadline) { "pick $requestId never became pending" }
            Thread.sleep(5)
        }
    }

    @Test
    fun aStaleResultIsDroppedAndNeverCompletesTheNextPick() =
        runBlocking {
            val picks = PendingMediaPicks()
            val first: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.VIDEO) }
            val firstPick = awaitPending(picks, 1)

            // Cancelling (selection change / user cancel) drops the in-flight request…
            picks.cancelPick()
            assertNull(withTimeout(5_000) { first.await() })

            // …and a second pick proceeds under the next monotonic request id.
            val second: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.AUDIO) }
            val secondPick = awaitPending(picks, 2)
            assertEquals(MediaKind.AUDIO, secondPick.kind)

            // The system picker finally returns the FIRST pick's result: stale, dropped.
            val stale = BytesMediaSource("stale.mp4", "video/mp4", byteArrayOf(1))
            assertFalse(picks.deliver(firstPick.requestId, stale))
            assertTrue(second.isActive)
            assertEquals(secondPick, picks.pendingPick.value)

            // Only the matching request id completes the second pick.
            val fresh = BytesMediaSource("song.mp3", "audio/mpeg", byteArrayOf(2))
            assertTrue(picks.deliver(secondPick.requestId, fresh))
            assertSame(fresh, withTimeout(5_000) { second.await() })
            assertNull(picks.pendingPick.value)
        }

    @Test
    fun aSecondConcurrentPickIsRefusedInsteadOfHijackingTheFirst() =
        runBlocking {
            val picks = PendingMediaPicks()
            val first: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.VIDEO) }
            awaitPending(picks, 1)

            assertNull(picks.awaitPick(MediaKind.AUDIO))

            val source = BytesMediaSource("clip.mp4", "video/mp4", byteArrayOf(3))
            assertTrue(picks.deliver(1, source))
            assertSame(source, withTimeout(5_000) { first.await() })
        }
}
