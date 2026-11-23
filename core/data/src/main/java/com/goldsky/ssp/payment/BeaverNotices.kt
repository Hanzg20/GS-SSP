package com.goldsky.ssp.payment

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * What 小海狸 has to say out loud (owner 2026-11-23): announcements, notices and reminders.
 * Anyone posts here (a reminder coming due, a new alert, a store announcement); feature/apex
 * BeaverNoticeHost shows them one at a time -- 小海狸 comes out with a speech bubble, then
 * goes back to his corner. Process-wide, in memory: a notice posted while the app is closed
 * still has its system notification (ReminderWorker).
 */
object BeaverNotices {
    enum class Kind { ANNOUNCEMENT, NOTICE, REMINDER }

    /**
     * [key]: the same key twice is shown once (a reminder's id, "alert:low_stock:3").
     * [stayMillis]: how long the bubble stays without a tap; 0 = until tapped.
     */
    data class Notice(
        val key: String,
        val kind: Kind,
        val text: String,
        val title: String? = null,
        val stayMillis: Long = 10_000L
    )

    private val _queue = MutableStateFlow<List<Notice>>(emptyList())
    val queue: StateFlow<List<Notice>> = _queue
    private val seen = LinkedHashSet<String>()

    fun post(notice: Notice) {
        synchronized(seen) {
            if (!seen.add(notice.key)) return
            if (seen.size > 500) seen.remove(seen.first())
        }
        _queue.update { it + notice }
    }

    /** The bubble is closed (tapped, or its time ran out). */
    fun dismiss(key: String) {
        _queue.update { list -> list.filterNot { it.key == key } }
    }
}
