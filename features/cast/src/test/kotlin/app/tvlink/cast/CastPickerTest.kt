package app.tvlink.cast

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class CastPickerTest {
    @Test
    fun closingSealsTheNativeCallbackSlot() {
        val picker = CastPicker({ true }, { _, _, _ -> error("Closed picker handed off media") })
        assertTrue(picker.queue(1, 1, CastPicker.Kind.IMAGE))
        assertTrue(picker.claim(assertNotNull(picker.launchRequest)))

        picker.close()

        assertNull(picker.beginResult())
        assertFalse(picker.isBusy)
        assertFalse(picker.queue(1, 1, CastPicker.Kind.IMAGE))
    }

    @Test
    fun closingWaitsForPreparationToReturnAndReleaseTheMedia() =
        runBlocking<Unit> {
            val picker = CastPicker({ true }, { _, _, _ -> error("Closed picker handed off media") })
            assertTrue(picker.queue(1, 1, CastPicker.Kind.VIDEO))
            assertTrue(picker.claim(assertNotNull(picker.launchRequest)))
            val request = assertNotNull(picker.beginResult())
            picker.close()
            val stopped = async(start = CoroutineStart.UNDISPATCHED) { picker.awaitPreparation() }
            assertFalse(stopped.isCompleted)
            assertFalse(picker.canPrepare(request))

            val media = PreparedCastMedia(File("prepared.mp4"))
            picker.complete(request, media)

            withTimeout(1_000) { stopped.await() }
            assertTrue(media.isReleased)
            assertFalse(picker.isBusy)
        }

    @Test
    fun stalledLateReleaseKeepsTheSlotBusyWithoutBlockingClosure() =
        runBlocking<Unit> {
            val picker = CastPicker({ true }, { _, _, _ -> error("Cancelled picker handed off media") })
            assertTrue(picker.queue(1, 1, CastPicker.Kind.VIDEO))
            assertTrue(picker.claim(assertNotNull(picker.launchRequest)))
            val request = assertNotNull(picker.beginResult())
            picker.cancel()

            val releaseStarted = CountDownLatch(1)
            val allowRelease = CountDownLatch(1)
            val media =
                PreparedCastMedia(File("late.mp4")) {
                    releaseStarted.countDown()
                    allowRelease.await(5, TimeUnit.SECONDS)
                }
            Executors.newFixedThreadPool(2).asCoroutineDispatcher().use { dispatcher ->
                val completion = async(dispatcher) { picker.complete(request, media) }
                try {
                    assertTrue(releaseStarted.await(2, TimeUnit.SECONDS))
                    val next = async(dispatcher) { picker.queue(2, 2, CastPicker.Kind.VIDEO) }
                    assertFalse(withTimeout(2_000) { next.await() })
                    val closing = async(dispatcher) { picker.close() }
                    withTimeout(2_000) { closing.await() }
                    val settled = async(start = CoroutineStart.UNDISPATCHED) { picker.awaitPreparation() }
                    assertFalse(settled.isCompleted)
                    allowRelease.countDown()
                    withTimeout(2_000) { settled.await() }
                    assertTrue(media.isReleased)
                    assertFalse(picker.isBusy)
                } finally {
                    allowRelease.countDown()
                    completion.await()
                }
            }
        }

    @Test
    fun launchPreparationRunsOnInjectedScopeAndCompletesIfScopeWasAlreadyCancelled() =
        runBlocking<Unit> {
            Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
                val activeScope = CoroutineScope(SupervisorJob() + dispatcher)
                val delivered = CountDownLatch(1)
                var receivedTitle: String? = null
                val activePicker =
                    CastPicker(
                        permitsPick = { true },
                        receive = { _, media, _ ->
                            receivedTitle = media?.title
                            delivered.countDown()
                        },
                        preparationScope = activeScope,
                    )
                try {
                    assertTrue(activePicker.queue(1, 1, CastPicker.Kind.AUDIO))
                    assertTrue(activePicker.claim(assertNotNull(activePicker.launchRequest)))
                    val first = assertNotNull(activePicker.beginResult())
                    activePicker.launchPreparation(first) {
                        activePicker.complete(first, PreparedCastMedia(File("track.mp3")))
                    }
                    assertTrue(delivered.await(2, TimeUnit.SECONDS))
                    assertEquals("track.mp3", receivedTitle)
                    assertFalse(activePicker.isBusy)
                } finally {
                    activeScope.cancel()
                }

                val cancelledScope = CoroutineScope(SupervisorJob() + dispatcher).apply { cancel() }
                var deliveredMedia: PreparedCastMedia? = null
                var isFailureDelivered = false
                val cancelledPicker =
                    CastPicker(
                        permitsPick = { true },
                        receive = { _, media, isFailure ->
                            deliveredMedia = media
                            isFailureDelivered = isFailure
                        },
                        preparationScope = cancelledScope,
                    )
                assertTrue(cancelledPicker.queue(2, 1, CastPicker.Kind.IMAGE))
                assertTrue(cancelledPicker.claim(assertNotNull(cancelledPicker.launchRequest)))
                val second = assertNotNull(cancelledPicker.beginResult())
                cancelledPicker.launchPreparation(second) {
                    error("Cancelled scope should not start preparation block")
                }
                withTimeout(1_000) { cancelledPicker.awaitPreparation() }
                assertNull(deliveredMedia)
                assertFalse(isFailureDelivered)
                assertFalse(cancelledPicker.isBusy)
            }
        }
}
