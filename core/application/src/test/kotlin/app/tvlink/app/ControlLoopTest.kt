package app.tvlink.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class ControlLoopTest {
    @Test
    fun throwingTurnStillSettlesItsHeldSnapshotInThatSameTurn() {
        val loop = ControlLoop()
        var published = "initial"
        var deferredSnapshot: String? = null
        loop.setOnTurnEnd {
            val pending = deferredSnapshot
            deferredSnapshot = null
            if (pending != null) published = pending
        }

        assertFailsWith<IllegalStateException> {
            loop.turn<Unit> {
                deferredSnapshot = "acceptance"
                throw IllegalStateException("directory delivery failed")
            }
        }

        // Settled by the failing turn's finally, not leaked into the next turn.
        assertEquals("acceptance", published)
        assertNull(deferredSnapshot)

        loop.turn { published = "newer" }
        assertEquals("newer", published, "a later direct publish must not be overwritten by a stale flush")
    }

    @Test
    fun successfulTurnStillRunsTheTurnEndHook() {
        val loop = ControlLoop()
        var published = "initial"
        var deferredSnapshot: String? = null
        loop.setOnTurnEnd {
            val pending = deferredSnapshot
            deferredSnapshot = null
            if (pending != null) published = pending
        }

        loop.turn { deferredSnapshot = "acceptance" }

        assertEquals("acceptance", published)
        assertNull(deferredSnapshot)
    }
}
