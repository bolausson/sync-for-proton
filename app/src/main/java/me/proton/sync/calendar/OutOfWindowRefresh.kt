package me.proton.sync.calendar

import android.content.ContentProviderClient
import android.provider.CalendarContract
import me.proton.sync.SyncLog
import me.proton.sync.db.entities.CalendarEventSyncEntity

/**
 * Which mapped events a windowed run of a Custom range downloads by id although Proton's window did not return them
 * (2.2.10, B-013): CalendarSyncAdapter.refreshOutsideWindow.
 *
 * A large calendar in a Custom range is listed by its date window only (the dense path), and Proton's all-time id list
 * only decides what was deleted. So an event Proton moved from inside the window to a date outside it was still listed
 * there, and stayed on the phone at its old time, next week instead of four months ahead; a series Proton ended before
 * the window (an UNTIL from "this and all future events" edited or deleted in Proton) kept showing its later
 * occurrences. And an event outside the window that the app had marked to be downloaded again was never downloaded:
 * not the re-time pass's (EventRetimePlanner.RETIME_TAG, for a rule change or a shape the download no longer writes),
 * not the blank-event repair's (BlankEventRepair: stored modify time 0).
 *
 * Picked: an event this run's all-time list still has, its window did not return, whose row on the phone is there and
 * either reaches into the window ([overlaps], with a day of margin at each end, so a row at the edge, where Proton's
 * reading of the window and the phone's may differ by a time zone, is not fetched at every run) or is marked to be
 * downloaded again ([needsDownload]). A row with an unsent edit is taken too: a newer copy from Proton goes to the
 * collision guard, as in the window. The download's own gate then applies only what Proton changed since. A row that
 * is gone or being deleted is left to the deletion pass and the upload. Pure apart from [readRows] and
 * [readOccurring], so it is tested without a device.
 *
 * A series counts as reaching into the window only when it has an occurrence there ([readOccurring]: Android's own
 * expansion of the phone's rows), not merely when its first date is before the window's end and its last after the
 * window's start. Proton's window lists a series only when it occurs in the window, so a yearly or quarterly series
 * with no occurrence in it, or a weekly one whose occurrences there are all cancelled, was downloaded by id at every
 * run and never left the list (2.2.10, found on the test phone: 124 events at each sync of a 90-day window).
 */
internal object OutOfWindowRefresh {
    private const val TAG = "CalendarSync"

    /** The margin at each end of the window inside which a row is not taken for its time alone. */
    const val EDGE_MARGIN_MILLIS = 24L * 3600 * 1000

    /** One row of the calendar as the refresh reads it. */
    class Row(
        val id: Long,
        val dtStart: Long?,
        val dtEnd: Long?,
        /** LAST_DATE: the provider's end of the row's last occurrence; null for a series without end. */
        val lastDate: Long?,
        val series: Boolean,
        val deleted: Boolean
    )

    class Picked(val ids: List<String>, val inRange: Int, val marked: Int)

    /** Whether the download must apply [m]'s event again although Proton did not change it. */
    fun needsDownload(m: CalendarEventSyncEntity): Boolean = m.syncTag == EventRetimePlanner.RETIME_TAG || m.lastModified == 0L ||
        // One the one-time look after the update has still to see (CalendarSyncAdapter.lookAtEveryEventOnce).
        (m.cachedModifyTime ?: 0) < 0

    private fun looksOnly(m: CalendarEventSyncEntity) = (m.cachedModifyTime ?: 0) < 0 && m.syncTag != EventRetimePlanner.RETIME_TAG && m.lastModified != 0L

    /** Whether [row]'s last occurrence was over by [from]; a series without an end never is. */
    fun endedBefore(row: Row, from: Long): Boolean = (row.lastDate ?: if (row.series) null else row.dtEnd ?: row.dtStart)?.let { it <= from } == true

    /**
     * Whether [row] reaches into [from, to): its start before [to], and its end, LAST_DATE (for a one-off event its end,
     * else DTEND, else its start), after [from]. A series without LAST_DATE never ends. Unknown start: no.
     */
    fun overlaps(row: Row, from: Long, to: Long): Boolean {
        val start = row.dtStart ?: return false
        if (start >= to) return false
        val end = row.lastDate ?: if (row.series) return true else row.dtEnd ?: start
        return end > from
    }

    /**
     * The events to download by id, in mapping order. [windowStartMillis] and [windowEndMillis]: this run's window;
     * [windowIds] what it returned; [allTimeIds] Proton's all-time list of this run; [occurring] the rows with an
     * occurrence inside the window less its margins ([readOccurring]), or null when that could not be read: a series
     * then counts by its first and last dates ([overlaps]), as before.
     */
    fun pick(
        mappings: Collection<CalendarEventSyncEntity>,
        windowIds: Set<String>,
        allTimeIds: Set<String>,
        rows: Map<Long, Row>,
        windowStartMillis: Long,
        windowEndMillis: Long,
        occurring: Set<Long>? = null
    ): Picked {
        val from = windowStartMillis + EDGE_MARGIN_MILLIS
        val to = windowEndMillis - EDGE_MARGIN_MILLIS
        val ids = ArrayList<String>()
        var inRange = 0
        var marked = 0
        for (m in mappings) {
            if (m.protonEventId in windowIds || m.protonEventId !in allTimeIds) continue
            val row = m.androidEventId?.let { rows[it] } ?: continue
            if (row.deleted) continue
            when {
                // For the look alone nothing that is over already: its reminders no longer matter, and it would be one request each.
                looksOnly(m) && endedBefore(row, from) -> continue
                needsDownload(m) -> marked++
                from < to && reachesInto(row, from, to, occurring) -> inRange++
                else -> continue
            }
            ids.add(m.protonEventId)
        }
        return Picked(ids, inRange, marked)
    }

    /**
     * Whether [row] reaches into [from, to): a series only by an occurrence there when [occurring] is known, any other
     * row (and a series without [occurring]) by its dates ([overlaps]).
     */
    fun reachesInto(row: Row, from: Long, to: Long, occurring: Set<Long>?): Boolean =
        if (row.series && occurring != null) row.id in occurring else overlaps(row, from, to)

    /** The window [windowStartMillis, windowEndMillis) less [EDGE_MARGIN_MILLIS] at each end, as [pick] uses it. */
    fun innerWindow(windowStartMillis: Long, windowEndMillis: Long): Pair<Long, Long> =
        (windowStartMillis + EDGE_MARGIN_MILLIS) to (windowEndMillis - EDGE_MARGIN_MILLIS)

    /**
     * The rows of the Android calendar [androidCalId] with an occurrence in [from, to), from Android's own expansion of
     * the rows (CalendarContract.Instances), or null when it could not be read.
     */
    fun readOccurring(provider: ContentProviderClient, androidCalId: Long, from: Long, to: Long): Set<Long>? = try {
        if (from >= to) emptySet() else {
            val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
                .appendPath(from.toString()).appendPath(to.toString()).build()
            provider.query(
                uri, arrayOf(CalendarContract.Instances.EVENT_ID),
                "${CalendarContract.Instances.CALENDAR_ID} = ?", arrayOf(androidCalId.toString()), null
            )?.use { c ->
                val out = HashSet<Long>()
                while (c.moveToNext()) out.add(c.getLong(0))
                out
            }
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the occurrences of calendar $androidCalId for the refresh outside the window: ${e.message}")
        null
    }

    /** Every row of the Android calendar [androidCalId] by id, or null when the provider could not be read. */
    fun readRows(provider: ContentProviderClient, androidCalId: Long): Map<Long, Row>? = try {
        val projection = arrayOf(
            CalendarContract.Events._ID,
            CalendarContract.Events.DTSTART,
            CalendarContract.Events.DTEND,
            CalendarContract.Events.LAST_DATE,
            CalendarContract.Events.RRULE,
            CalendarContract.Events.RDATE,
            CalendarContract.Events.DELETED
        )
        provider.query(
            CalendarContract.Events.CONTENT_URI, projection,
            "${CalendarContract.Events.CALENDAR_ID} = ?", arrayOf(androidCalId.toString()), null
        )?.use { c ->
            val out = HashMap<Long, Row>()
            while (c.moveToNext()) {
                val id = c.getLong(0)
                out[id] = Row(
                    id = id,
                    dtStart = if (c.isNull(1)) null else c.getLong(1),
                    dtEnd = if (c.isNull(2)) null else c.getLong(2),
                    lastDate = if (c.isNull(3)) null else c.getLong(3),
                    series = !c.getString(4).isNullOrBlank() || !c.getString(5).isNullOrBlank(),
                    deleted = !c.isNull(6) && c.getInt(6) != 0
                )
            }
            out
        }
    } catch (e: Exception) {
        SyncLog.w(TAG, "Could not read the events of calendar $androidCalId for the refresh outside the window: ${e.message}")
        null
    }
}
