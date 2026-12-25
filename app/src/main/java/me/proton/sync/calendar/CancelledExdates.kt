package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * Which cancelled occurrences of a series make the EXDATE set its update carries (CalendarSyncAdapter
 * .collectCancelledExdates; B-119, 2.2.10): its live exception rows with STATUS_CANCELED, wherever they sit, but for
 * those that are an event of their own on Proton. Pure, so the rule is tested without a phone.
 *
 * In the set, as through 2.2.9: a date the user deleted on this phone (the calendar app inserts a cancelled exception,
 * which never carries a _SYNC_ID: it goes up as this EXDATE, never as an event of its own), pending or sent, and the
 * download's placeholder of each EXDATE Proton holds (CalendarMapper.buildExdateExceptionOps: no _SYNC_ID either).
 *
 * Out of it since 2.2.10: Proton's own single edit with STATUS:CANCELLED, which the download writes as a cancelled
 * exception WITH its own _SYNC_ID (CalendarMapper.buildEventValues) and a mapping. Proton keeps that occurrence as an
 * event of its own, and its clients show a single edit whatever the series' EXDATEs say. Through 2.2.9 every update of
 * the series that carried a deleted occurrence sent such an edit's date as an EXDATE of the series as well, and wrote it
 * into the series' row: nothing showed, but once that edit was restored or removed on Proton (the occurrence given back
 * to the series), the EXDATE kept the occurrence hidden. Out of it too: a tombstone (DELETED = 1), no exclusion of a live
 * series.
 *
 * The rule reads the row alone, as an Events selection: a mapping is the app's own record, which SQL on the provider
 * cannot see, so the _SYNC_ID tells, as for the download's purge (CalendarSyncAdapter.purgeExdatePlaceholders). Every row
 * the download writes carries one. A mapped row without one is a single edit made on this phone whose id was not written
 * back, or one whose deletion has begun: its date belongs in the set then (CancelledSingleEdits). A single edit of
 * Proton's that a calendar app cancels on this phone (AOSP's Calendar and Etar set the STATUS of an edited occurrence they
 * delete) is dealt with before any series goes up (CalendarSyncAdapter.sendCancelledSingleEdits, CancelledSingleEdits):
 * of a series this account organises, its _SYNC_ID is cleared so its date joins this set and goes up with the series'
 * update, and then the edit is deleted on Proton, as Proton web deletes such an occurrence; as Proton has it, it is settled
 * with nothing sent; an invitation's is the guests' rule's.
 *
 * A blank _SYNC_ID counts as none, as in PhoneOnlyRows. Read by the full re-sync's series rows too
 * (FullResyncCalendar.seriesRowsQuery), so the rows that decide an update's emails are the ones it carries.
 */
internal object CancelledExdates {

    /** A row that is no event of its own on Proton, as an Events selection: no _SYNC_ID, a blank one counting as none. */
    const val NO_PROTON_EVENT_SQL = "TRIM(COALESCE(${CalendarContract.Events._SYNC_ID},'')) = ''"

    /** The rows of series [parentId] whose dates make its EXDATE set, as an Events selection and its arguments. */
    fun selection(parentId: Long): Pair<String, Array<String>> =
        "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.STATUS} = ? AND " +
            "${CalendarContract.Events.DELETED} = 0 AND $NO_PROTON_EVENT_SQL AND " +
            "(${GuestExclusions.MARK_COLUMN} IS NULL OR ${GuestExclusions.MARK_COLUMN} != ?)" to
            arrayOf(parentId.toString(), CalendarContract.Events.STATUS_CANCELED.toString(), OLD_FORM)

    /**
     * The mark (in GuestExclusions.MARK_COLUMN) of a changed occurrence made before its series was switched between timed and all-day: deleted
     * later, its row names no date of the series ([selection]), also where its start is a UTC midnight by chance.
     */
    const val OLD_FORM = "old_form"

    /** The rows of series [parentId] that get it once the series [allDay] says is switched, and, with [marked], those that have it from an earlier switch. */
    fun oldForm(parentId: Long, allDay: Boolean, marked: Boolean): Pair<String, Array<String>> =
        if (marked) "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${GuestExclusions.MARK_COLUMN} = ?" to arrayOf(parentId.toString(), OLD_FORM)
        else "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.DELETED} = 0 AND COALESCE(${CalendarContract.Events.ORIGINAL_ALL_DAY}, 0) != ${if (allDay) 1 else 0}" to
            arrayOf(parentId.toString())

    /**
     * The log line of series [parentId]'s upload for a set of [dates] dates (CalendarSyncAdapter
     * .uploadCancelledOccurrenceParent); [goes]: whether it goes up (CalendarSyncAdapter.parentUpdateGoes). With no date
     * the cancelled rows that asked for it are events of their own on Proton (a guest's single edit, or one of Proton's
     * own whose state is not known), or name no occurrence: the series goes up only for its own change, waiting for an
     * upload of its own, and otherwise not at all. Here, so the upload's suspend function does not grow for it (the ART
     * limits).
     */
    fun uploadLine(parentId: Long, dates: Int, goes: Boolean): String = when {
        dates > 0 -> "Uploading parent $parentId EXDATE update ($dates exclusion(s))"
        goes -> "Uploading parent $parentId for its own change only: no EXDATE of it to send (its cancelled rows that asked are events of their own on Proton, or name no occurrence)"
        else -> "Parent $parentId: no EXDATE of it to send, so it is not sent (its cancelled rows that asked are events of their own on Proton, or name no occurrence)"
    }
}
