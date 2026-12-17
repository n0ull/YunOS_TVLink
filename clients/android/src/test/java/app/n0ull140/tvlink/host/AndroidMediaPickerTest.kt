package app.n0ull140.tvlink.host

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

// Picks are exercised on a real Default pool so cancellation races stay real.
@Suppress("InjectDispatcher")
class AndroidMediaPickerTest {
    private suspend fun awaitPending(
        picks: PendingMediaPicks,
        requestId: Long,
    ): PendingMediaPicks.PendingPick =
        withTimeout(5_000) {
            checkNotNull(picks.pendingPick.first { it != null && it.requestId == requestId })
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
    fun anActivityRebuildNeverLaunchesTheSameRequestTwice() =
        runBlocking {
            val picks = PendingMediaPicks()
            val first: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.VIDEO) }
            val firstPick = awaitPending(picks, 1)

            // The host claims the single native launch under the stable owner…
            assertTrue(picks.tryClaimLaunch(firstPick.requestId))
            assertEquals(firstPick, picks.nativeOccupiedPick.value)
            // …and an Activity rebuild only re-registers the launcher: claiming the
            // same unfinished request again must not launch a second picker.
            assertFalse(picks.tryClaimLaunch(firstPick.requestId))
            assertFalse(picks.tryClaimLaunch(firstPick.requestId))
            assertEquals(firstPick, picks.pendingPick.value)

            val source = BytesMediaSource("clip.mp4", "video/mp4", byteArrayOf(4))
            assertTrue(picks.deliver(firstPick.requestId, source))
            assertSame(source, withTimeout(5_000) { first.await() })
            assertNull(picks.nativeOccupiedPick.value)
        }

    @Test
    fun aCancelledLaunchKeepsNativeOccupancyUntilItsLateCallbackFreesIt() =
        runBlocking {
            val picks = PendingMediaPicks()
            val first: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.VIDEO) }
            val firstPick = awaitPending(picks, 1)
            assertTrue(picks.tryClaimLaunch(firstPick.requestId))

            // Logical cancel releases the suspended caller but not the picker: the
            // system picker is still showing for request 1.
            picks.cancelPick()
            assertNull(withTimeout(5_000) { first.await() })
            assertEquals(firstPick, picks.nativeOccupiedPick.value)
            assertNull(picks.pendingPick.value)

            // The next pick is queued logically, yet cannot claim a launch over the
            // still-open picker, and re-claiming the cancelled request fails too.
            val second: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.AUDIO) }
            val secondPick = awaitPending(picks, 2)
            assertFalse(picks.tryClaimLaunch(firstPick.requestId))
            assertFalse(picks.tryClaimLaunch(secondPick.requestId))
            assertTrue(second.isActive)

            // The late callback for request 1 frees occupancy and is discarded; it
            // must never complete the queued second pick.
            val stale = BytesMediaSource("stale.mp4", "video/mp4", byteArrayOf(5))
            assertFalse(picks.deliver(firstPick.requestId, stale))
            assertNull(picks.nativeOccupiedPick.value)
            assertTrue(second.isActive)
            assertEquals(secondPick, picks.pendingPick.value)

            // Only now may the second request launch, exactly once.
            assertTrue(picks.tryClaimLaunch(secondPick.requestId))
            assertFalse(picks.tryClaimLaunch(secondPick.requestId))
            val fresh = BytesMediaSource("song.mp3", "audio/mpeg", byteArrayOf(6))
            assertTrue(picks.deliver(secondPick.requestId, fresh))
            assertSame(fresh, withTimeout(5_000) { second.await() })
        }

    @Test
    fun cancellingBeforeAnyLaunchLeavesTheNativePickerFree() =
        runBlocking {
            val picks = PendingMediaPicks()
            val first: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.VIDEO) }
            awaitPending(picks, 1)
            picks.cancelPick()
            assertNull(withTimeout(5_000) { first.await() })

            // Never launched, so nothing occupies the system picker: the next
            // request claims its launch immediately.
            val second: Deferred<app.tvlink.app.MediaSource?> =
                async(Dispatchers.Default) { picks.awaitPick(MediaKind.IMAGE) }
            val secondPick = awaitPending(picks, 2)
            assertTrue(picks.tryClaimLaunch(secondPick.requestId))
            assertTrue(picks.deliver(secondPick.requestId, null))
            assertNull(withTimeout(5_000) { second.await() })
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

    @Test
    fun onlyOldCastCopiesAreRemoved() {
        val dir =
            java.nio.file.Files
                .createTempDirectory("cast-upgrade")
                .toFile()
        try {
            val keep = dir.resolve("video.mp4").apply { writeText("video") }
            dir.resolve("cast-test.tmp").writeText("partial")
            dir.resolve("cast-test.cache").writeText("old")
            clearLegacyCastFiles(dir)
            assertEquals(listOf(keep), dir.listFiles()?.toList())
        } finally {
            dir.deleteRecursively()
        }
    }
}
