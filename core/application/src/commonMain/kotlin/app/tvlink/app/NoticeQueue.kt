package app.tvlink.app

/**
 * Bounded notice queue behind the single-line snackbar: capacity 3, error notices clear the
 * queued normal ones, and consecutive identical texts merge into one entry. Every entry gets
 * a monotonic id from this owner; the UI confirms by id so a dismissal issued for an older
 * notice can never dismiss the one that replaced it.
 *
 * Not thread-safe by design: it is only touched inside AppControl's serial turn.
 * Internal to this module: external callers observe and confirm notices through
 * `TvLinkApp.state` and `acknowledgeNotice(id)`.
 */
internal class NoticeQueue {
    private val entries = ArrayDeque<Notice>()
    private var nextId = 0L

    fun push(
        text: String,
        severity: Severity = Severity.NORMAL,
    ): Notice {
        if (severity == Severity.ERROR) {
            entries.removeAll { it.severity == Severity.NORMAL }
        }
        val last = entries.lastOrNull()
        if (last != null && last.text == text && last.severity == severity) {
            return last
        }
        while (entries.size >= CAPACITY) {
            entries.removeFirst()
        }
        val notice = Notice(text = text, severity = severity, id = ++nextId)
        entries.addLast(notice)
        return notice
    }

    /** Removes the notice with [id]; returns false when no such notice is queued. */
    fun remove(id: Long): Boolean {
        val index = entries.indexOfFirst { it.id == id }
        if (index < 0) return false
        entries.removeAt(index)
        return true
    }

    fun snapshot(): List<Notice> = entries.toList()

    fun drain(): List<Notice> {
        val drained = entries.toList()
        entries.clear()
        return drained
    }

    private companion object {
        const val CAPACITY = 3
    }
}
