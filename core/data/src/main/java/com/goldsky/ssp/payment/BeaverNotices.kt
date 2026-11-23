package com.goldsky.ssp.payment

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * What 小海狸 has to say out loud (owner 2026-11-23): announcements, notices and reminders.
 * Anyone posts here (a reminder coming due, new alerts, a store announcement); feature/apex
 * BeaverNoticeHost shows them one at a time -- 小海狸 comes out of his corner with a speech
 * bubble, then goes back. Process-wide, in memory: a notice posted while the app is closed
 * still has its system notification (ReminderWorker).
 *
 * Levels (like the best assistants, not like Clippy): URGENT stays until tapped, with a chime;
 * NORMAL closes itself after 10 s; QUIET is never posted -- it is only the corner badge.
 */
object BeaverNotices {
    enum class Kind { ANNOUNCEMENT, NOTICE, REMINDER }
    enum class Priority { URGENT, NORMAL, QUIET }

    /** One line of a summary bubble; [action] = where "去处理" goes (see [Notice.action]). */
    data class Line(val text: String, val action: String? = null)

    /**
     * [key]: the same key twice is shown once (a reminder's id, "alert:low_stock:3").
     * [action]: a place in the app the host knows ("products", "journal", "delivery",
     * "transactions", "apex"); null = no "去处理" button. [lines]: a summary of several things.
     */
    data class Notice(
        val key: String,
        val kind: Kind,
        val text: String,
        val title: String? = null,
        val priority: Priority = Priority.NORMAL,
        val action: String? = null,
        val lines: List<Line> = emptyList()
    ) {
        val stayMillis: Long get() = if (priority == Priority.URGENT) 0L else 10_000L
    }

    private val _queue = MutableStateFlow<List<Notice>>(emptyList())
    val queue: StateFlow<List<Notice>> = _queue
    private val seen = LinkedHashSet<String>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** True the first time [key] is asked about (and remembers it). */
    fun firstTime(key: String): Boolean = synchronized(seen) {
        val added = seen.add(key)
        if (seen.size > 500) seen.remove(seen.first())
        added
    }

    fun post(notice: Notice) {
        if (notice.priority == Priority.QUIET || !firstTime(notice.key)) return
        _queue.update { list -> (list + notice).sortedBy { it.priority.ordinal } }
    }

    /** The bubble is closed (tapped, or its time ran out). */
    fun dismiss(key: String) {
        _queue.update { list -> list.filterNot { it.key == key } }
    }

    /** How long "稍后" waits (a debug build's test hook can shorten it). */
    var snoozeMillis = 30 * 60_000L

    /** "稍后": close it now, say it again in [millis]. */
    fun snooze(notice: Notice, millis: Long = snoozeMillis) {
        dismiss(notice.key)
        scope.launch {
            delay(millis)
            post(notice.copy(key = "${notice.key}#later${System.currentTimeMillis()}"))
        }
    }
}
