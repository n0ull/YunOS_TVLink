package app.tvlink.host

import app.tvlink.app.Notice

/**
 * Presents one notice at a time and confirms it by id only after its presentation
 * actually ended (timeout or manual dismiss). If a higher-priority notice preempts
 * the showing one, [showNotice] is cancelled and throws, so the preempted notice is
 * never confirmed here — the queue already dropped it, and confirming by its id at
 * that point could only ever hit a later notice in a naive implementation.
 */
internal class NoticePresenter(
    private val showNotice: suspend (Notice) -> Unit,
    private val acknowledgeNotice: (Long) -> Unit,
) {
    suspend fun present(notice: Notice) {
        showNotice(notice)
        acknowledgeNotice(notice.id)
    }
}
