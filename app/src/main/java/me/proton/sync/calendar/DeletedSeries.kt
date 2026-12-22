package me.proton.sync.calendar

import android.content.ContentProviderClient
import android.provider.CalendarContract

/**
 * The edited occurrences of a series the user deletes whole on this phone (2.2.10, round 12).
 *
 * An occurrence somebody changed (a single edit) is an event of its own, on Proton and on the phone. Android's calendar
 * provider marks only the series' own row as deleted: it drops the exceptions that were never synced and leaves the synced
 * ones as they are (AOSP CalendarProvider2.deleteEventInternal: "Exceptions that have been synced shouldn't be deleted -- the
 * sync adapter will take care of that"). Through round 11 nothing did. The series' deletion went to Proton alone, and the one
 * moved occurrence of a weekly meeting that was called off stayed on the phone, on Proton and with its guests.
 *
 * What Proton web does ("Delete all events in this series", getDeleteRecurringEventActions, RECURRING_TYPES.ALL):
 *  - of the user's own series it deletes the series and every single edit, and mails a cancellation for the series and for
 *    each edit its guests were told of (not for one only the organiser has: [organizersOwn]);
 *  - of a series the user was invited to it deletes the series and the edits the organiser cancelled; the other edits stay, as
 *    events of their own.
 * So does the app ([goes]), once Proton took the series' own deletion (CalendarSyncAdapter.markEditsDeleted) and only then: a
 * deletion that waits for an answer, was refused, or was never the user's (a row the provider lost, a series deleted on Proton)
 * takes no edit with it. Each edit's row is then deleted as a calendar app deletes one, which leaves it to the upload as a
 * deleted row of its own: sent at once, tried again should that fail, with its own answer and its own cancellation.
 *
 * An edit changed on the phone and not sent yet goes with its series too, not before it as a change ([changedEdits]): its
 * guests would hear of the change and then of the cancellation. "This and all following" shortens the series' rule and deletes
 * no series' row, so none of this applies to it.
 *
 * Pure but for [liveEdits].
 */
internal object DeletedSeries {

    /**
     * Whether an edited occurrence goes with its series: every one of a series this account organises ([organizer], the
     * mapping's cached IsOrganizer, 1); of an invitation (0) only a [cancelled] one, by the organiser or by the user on this
     * phone. None while who organises it is not known.
     */
    fun goes(organizer: Int?, cancelled: Boolean): Boolean = when (organizer) {
        1 -> true
        0 -> cancelled
        else -> false
    }

    /**
     * Of the run's changed and deleted rows ([rows]) the deleted ones that are no exception themselves, each with the live
     * exceptions among the rows that name it, by its row (ORIGINAL_ID) or its Proton id (ORIGINAL_SYNC_ID): edited occurrences
     * with an unsent change whose series is deleted on the phone too. Without those that have none.
     */
    fun changedEdits(rows: List<DirtyRow>): Map<DirtyRow, List<DirtyRow>> {
        val live = rows.filter { it.deleted != 1 && isException(it) }
        if (live.isEmpty()) return emptyMap()
        val bySeriesRow = live.groupBy { it.originalId }
        val bySeriesId = live.groupBy { it.originalSyncId }
        val out = LinkedHashMap<DirtyRow, List<DirtyRow>>()
        for (series in rows) {
            if (series.deleted != 1 || isException(series)) continue
            val edits = LinkedHashSet(bySeriesRow[series.androidEventId].orEmpty())
            if (!series.syncId.isNullOrBlank()) edits.addAll(bySeriesId[series.syncId].orEmpty())
            if (edits.isNotEmpty()) out[series] = edits.toList()
        }
        return out
    }

    private fun isException(row: DirtyRow): Boolean = row.originalId != null || !row.originalSyncId.isNullOrBlank()

    /**
     * Whether Proton's value of an event's IsPersonalSingleEdit ([flag], a JSON true in both of Proton's clients) says that
     * only the organiser has it: an occurrence whose reminders or colour they changed for themselves. Its guests never heard of
     * it and have the series' occurrence there, which the series' cancellation takes.
     */
    fun organizersOwn(flag: Any?): Boolean = flag == true

    /**
     * Whether the deletion of an edited occurrence tells its guests nothing: only its organiser had the edit ([organizersOwn] of
     * [flag], which reads Proton's copy and is asked last), and its series is gone with it, whose own cancellation takes the
     * occurrence the guests have. [occurrence]: what the phone shows at its date, which without a live series it cannot tell.
     * While the series lives the deletion calls that one occurrence off, and its guests hear of it whoever had the edit, as from
     * Proton web (getDeleteRecurringEventActions, RECURRING_TYPES.SINGLE).
     *
     * Asked at every try of the deletion (CalendarSyncAdapter.uploadDeletedRow; review finding R12-REV-3). Asked only as the series
     * went, one whose deletion did not get through then was cancelled at the next sync, for guests who had never heard of it.
     */
    fun tellsNobody(occurrence: CancelledSingleEdits.Occurrence, flag: () -> Any?): Boolean =
        occurrence == CancelledSingleEdits.Occurrence.UNKNOWN && organizersOwn(flag())

    /** One live exception row of a series ([liveEdits]): as the row its deletion goes up from, and whether it is cancelled. */
    class Edit(val row: DirtyRow, val cancelled: Boolean)

    /**
     * The live exception rows of the series that is row [seriesRow] and Proton's event [seriesProtonId], by either link. Each
     * [Edit.row] leaves out the series' Proton id: with the series gone from Proton its occurrence is excluded nowhere there,
     * so an invitation's goes as the plain deletion (CalendarSyncAdapter.guestEditDeleted). Throws when they cannot be read.
     */
    fun liveEdits(provider: ContentProviderClient, seriesRow: Long, seriesProtonId: String): List<Edit> {
        val cursor = provider.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(
                CalendarContract.Events._ID, CalendarContract.Events.CALENDAR_ID, CalendarContract.Events._SYNC_ID,
                CalendarContract.Events.STATUS
            ),
            "${CalendarContract.Events.DELETED} = 0 AND (${CalendarContract.Events.ORIGINAL_ID} = ? OR " +
                "${CalendarContract.Events.ORIGINAL_SYNC_ID} = ?)",
            arrayOf(seriesRow.toString(), seriesProtonId), null
        ) ?: throw IllegalStateException("no cursor for the occurrences of row $seriesRow")
        return cursor.use { c ->
            buildList {
                while (c.moveToNext()) add(
                    Edit(
                        DirtyRow(
                            androidEventId = c.getLong(0), androidCalId = c.getLong(1), deleted = 1, syncId = c.getString(2),
                            originalId = seriesRow
                        ),
                        cancelled = !c.isNull(3) && c.getInt(3) == CalendarContract.Events.STATUS_CANCELED
                    )
                )
            }
        }
    }
}
