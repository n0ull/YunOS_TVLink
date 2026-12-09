// Sentence-style test names mirror the spec case titles (S1, S12, ...).
@file:Suppress("FunctionNaming")

package app.tvlink.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * S15 notice queue policy, exercised directly inside :application (the queue is internal;
 * acceptance covers the same rules through `TvLinkApp.state`/`acknowledgeNotice`).
 */
class NoticeQueueTest {
    @Test
    fun `capacity is three and the oldest normal notice is dropped`() {
        val queue = NoticeQueue()
        listOf("a", "b", "c", "d").forEach { queue.push(it) }

        assertEquals(listOf("b", "c", "d"), queue.snapshot().map { it.text })
    }

    @Test
    fun `a new error clears queued normal notices but keeps earlier errors`() {
        val queue = NoticeQueue()
        queue.push("first error", Severity.ERROR)
        queue.push("a")
        queue.push("b")

        queue.push("second error", Severity.ERROR)

        assertEquals(
            listOf("first error", "second error"),
            queue.snapshot().map { it.text },
        )
    }

    @Test
    fun `consecutive identical notices merge and keep the first id`() {
        val queue = NoticeQueue()
        val first = queue.push("same", Severity.ERROR)
        val second = queue.push("same", Severity.ERROR)

        assertEquals(first.id, second.id)
        assertEquals(1, queue.snapshot().size)
    }

    @Test
    fun `same text with a different severity does not merge`() {
        val queue = NoticeQueue()
        val first = queue.push("text", Severity.ERROR)
        val second = queue.push("text", Severity.NORMAL)

        assertTrue(second.id > first.id)
        assertEquals(listOf(Severity.ERROR, Severity.NORMAL), queue.snapshot().map { it.severity })
    }

    @Test
    fun `ids increase monotonically and removal uses the id`() {
        val queue = NoticeQueue()
        val a = queue.push("a")
        val b = queue.push("b")

        assertTrue(b.id > a.id)
        assertTrue(queue.remove(a.id))
        assertEquals(listOf("b"), queue.snapshot().map { it.text })
    }

    @Test
    fun `a late or unknown id is ignored without touching newer notices`() {
        val queue = NoticeQueue()
        val evicted = queue.push("evicted")
        queue.push("b")
        queue.push("c")
        val newest = queue.push("d")

        assertFalse(queue.remove(evicted.id))
        assertFalse(queue.remove(999_999L))
        assertEquals(listOf("b", "c", "d"), queue.snapshot().map { it.text })
        assertEquals(newest.id, queue.snapshot().last().id)
    }
}
