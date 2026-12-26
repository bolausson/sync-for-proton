package me.proton.sync.calendar

import me.proton.sync.api.models.CalendarModelEventsResponse
import me.proton.sync.api.protonErrorCode
import me.proton.sync.contacts.ContactUploadRefusals
import me.proton.sync.db.entities.CalendarEventSyncEntity
import retrofit2.Response

/**
 * Which events of a calendar a run has to fetch (2.3.4, B-146). Through 2.3.3 the flat path, that of "All events" and of small
 * calendars in a custom range, fetched every event of a calendar, one request each, whenever anything in it had changed and at
 * every "Sync now": thousands for one moved appointment (a customer's question, 2026-12-26).
 *
 * Proton keeps a feed of a calendar's changes since a cursor (`modelevents/{cursor}`), which its own web and Android calendars
 * read. Asked on 2026-12-26 with a real calendar: an event made, its title, its reminders or its colour alone changed, and its
 * deletion are all in it, several changes of one event as its last; a cursor that is no longer good is refused with HTTP 400.
 * A guest's answer is not in it, as it never moved the calendar's counter either (that is what the attendee poll is for).
 *
 * What is deleted is still decided by Proton's whole list of ids and never by the feed, so an incomplete feed can leave an
 * event old and never take one away. Whatever the feed cannot tell makes the run fetch everything, as before.
 */
internal object CalendarChanges {
    /** Pages read at most; a feed longer than that is not worth more than fetching everything. */
    const val MAX_PAGES = 50

    /**
     * What the feed told: the [ids] of the events made, changed or deleted, and whether the calendar's [settings] changed. Its
     * default reminders are among them, and an event that uses them is not named when they change: its new reminders come only
     * with a look at every event (CalendarSyncAdapter.settleUnchangedPersonalPart, PersonalBaseline.defaultsMoved).
     */
    class Changes(
        val ids: Set<String>, val settings: Boolean,
        /** Where the feed ended: what the next run asks from. Null when Proton gave none. */
        val next: String? = null
    )

    /** The feed was not read for a reason that passes (the network, a server error, a verification Proton asks for): nothing is known of it. */
    class Unanswered(val httpCode: Int?, cause: Throwable? = null) : Exception("the feed of changes did not answer" + (httpCode?.let { " (HTTP $it)" } ?: ""), cause)

    /** At so many failed reads in a row a run does without the feed and fetches everything, so a feed that is broken for good stops no sync. */
    const val MOST_UNANSWERED = 3

    /**
     * What changed since [cursor], read with [read] page by page; null when Proton does not say: a cursor it refuses, its request
     * to load everything anew (Refresh), or a feed without an end. Throws [Unanswered] when it only did not answer this time.
     */
    suspend fun since(cursor: String, read: suspend (String) -> Response<CalendarModelEventsResponse>): Changes? {
        val ids = HashSet<String>()
        var settings = false
        var at = cursor
        repeat(MAX_PAGES) {
            val answer = read(at)
            if (!answer.isSuccessful) {
                val body = try { answer.errorBody()?.string() } catch (_: Exception) { null }
                if (ContactUploadRefusals.isTransient(answer.code(), protonErrorCode(body))) throw Unanswered(answer.code())
                return null
            }
            val page = answer.body() ?: return null
            if (page.refresh != 0) return null
            page.events.orEmpty().forEach { ids.add(it.id ?: return null) }
            if (!page.settings.isNullOrEmpty()) settings = true
            if (page.more == 0) return Changes(ids, settings, page.next?.takeIf { it.isNotBlank() })
            val next = page.next
            if (next.isNullOrBlank() || next == at) return null
            at = next
        }
        return null
    }

    /**
     * The events of [listed], Proton's whole list, to fetch: the ones the phone has not ([mappings]), the ones Proton [changed],
     * the ones the app marked to be downloaded again (OutOfWindowRefresh.needsDownload), and the ones an earlier run did not
     * bring to the phone as they are on Proton ([stand]: a failed request or write, a collision still open).
     */
    fun toFetch(
        listed: List<String>,
        mappings: Map<String, CalendarEventSyncEntity>,
        changed: Set<String>,
        stand: Stand
    ): List<String> = listed.filter { id ->
        val m = mappings[id]
        m == null || id in changed || stand.isLeft(id) || m.androidEventId == null || OutOfWindowRefresh.needsDownload(m)
    }

    /** At most so many events are kept for the next run ([Stand.left]); with more it fetches everything. */
    const val MOST_LEFT = 5000

    /** So long after a look at every event a background sync takes the next one, and a sync the user started, who waits for it. */
    const val LOOK_MILLIS = 7L * 24 * 3600 * 1000
    const val LOOK_LATEST_MILLIS = 30L * 24 * 3600 * 1000

    /**
     * What stands behind the phone's copy of a calendar, kept beside the calendar's counter (SyncPreferences.fetchAgainKey): with it a run
     * fetches only changes, without it everything.
     *
     * Through 2.3.3 every run looked at every event, and more than the download lived on that: a guest list recorded once the
     * invitation emails are switched on (CalendarSyncAdapter.lookAtEveryEventOnce sees to that one), a write the phone had refused, an
     * answer in which Proton itself was not up to date. So every event is looked at again once a week, whatever happened ([lookedAt]).
     */
    class Stand(
        /** When a run last looked at every event of the calendar. */
        val lookedAt: Long,
        /** The events that are not on the phone as they are on Proton, by [mark]. */
        val left: Set<String>
    ) {
        fun isLeft(eventId: String): Boolean = mark(eventId) in left

        /** Whether every event has to be looked at again: the last time is longer ago than [every], or the phone's clock was set back. */
        fun needsLook(now: Long, every: Long): Boolean = now - lookedAt !in 0..every

        /** The text to store, or null where too much is left: the next run then fetches everything. */
        fun text(): String? = if (left.size > MOST_LEFT) null else "$lookedAt" + left.joinToString("") { "\n$it" }

        companion object {
            /** What [text] gave; null when nothing readable is stored. */
            fun of(stored: String?): Stand? {
                val lines = stored?.split("\n") ?: return null
                return Stand(lines[0].toLongOrNull() ?: return null, lines.drop(1).filterTo(HashSet()) { it.isNotEmpty() })
            }

            fun marks(eventIds: Collection<String>): Set<String> = eventIds.mapTo(HashSet()) { mark(it) }

            /** Short, as thousands may be kept; two events with the same one are both fetched. */
            private fun mark(eventId: String): String = Integer.toHexString(eventId.hashCode())
        }
    }
}
