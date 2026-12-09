package app.tvlink.host

import app.tvlink.app.Notice
import app.tvlink.app.Severity
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Root Snackbar presentation rules: a notice is confirmed by id only when its
 * presentation ends naturally or by manual dismiss; a preempting notice cancels the
 * showing one, which must never be confirmed (its late id is dead).
 */
class NoticePresenterTest {
    @Test
    fun completedPresentationAcknowledgesThatNoticeById() {
        runBlocking {
            val acknowledged = mutableListOf<Long>()
            val presenter =
                NoticePresenter(
                    showNotice = {},
                    acknowledgeNotice = { id -> acknowledged += id },
                )

            presenter.present(Notice("hello", id = 7))

            assertEquals(listOf(7L), acknowledged)
        }
    }

    @Test
    fun preemptedPresentationNeverAcknowledgesTheReplacedNotice() {
        runBlocking {
            val acknowledged = mutableListOf<Long>()
            var showCount = 0
            val presenter =
                NoticePresenter(
                    showNotice = {
                        showCount++
                        if (showCount == 1) throw CancellationException("preempted by an error notice")
                    },
                    acknowledgeNotice = { id -> acknowledged += id },
                )

            try {
                presenter.present(Notice("old normal", id = 1))
            } catch (_: CancellationException) {
                // Cancellation of the showing presentation: no confirmation may follow.
            }
            assertEquals(emptyList(), acknowledged)

            presenter.present(Notice("boom", Severity.ERROR, id = 2))

            assertEquals(listOf(2L), acknowledged)
        }
    }
}
