package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * Which cancelled rows of a series the download deletes as its own EXDATE placeholders before it writes new ones, or once
 * the series is gone (CalendarSyncAdapter.purgeExdatePlaceholders, which says why each condition is there). Pure, so the
 * rule is tested on a real SQLite.
 *
 * Never a row a mapping names (2.2.10, review finding R13-UI-1): it is an event of its own on Proton, whatever the row looks
 * like, and with its row gone the next deletion pass deletes that event on Proton. By its columns alone such a row can read
 * as a placeholder: the upload clears the _SYNC_ID of an edited occurrence cancelled on the phone before it sends the series'
 * update (CancelledSingleEdits), and "Keep Proton's" then cleared its DIRTY and left it without the id
 * (EventConflictGuard.droppedEdit gives it back now). The provider knows no mappings, so the purge asks for them first
 * ([unlinked]) and leaves those rows out ([selection]).
 */
internal object PlaceholderPurge {

    private val OF_SERIES = "${CalendarContract.Events.CALENDAR_ID} = ? AND ${CalendarContract.Events.ORIGINAL_SYNC_ID} = ? AND " +
        "${CalendarContract.Events.STATUS} = ? AND ${CalendarContract.Events._SYNC_ID} IS NULL"

    private fun ofSeries(calendarId: Long, seriesProtonId: String) =
        arrayOf(calendarId.toString(), seriesProtonId, CalendarContract.Events.STATUS_CANCELED.toString())

    /**
     * Every cancelled row without a _SYNC_ID of series [seriesProtonId] in calendar [calendarId], a pending or a marked one
     * included, as an Events selection and its arguments: the rows the purge looks for a mapping of. Whatever their DIRTY,
     * so one an answer settles between this read and the delete is known too.
     */
    fun unlinked(calendarId: Long, seriesProtonId: String): Pair<String, Array<String>> = OF_SERIES to ofSeries(calendarId, seriesProtonId)

    /**
     * The rows the purge deletes, as an Events selection and its arguments: of those of [unlinked] the clean ones (DIRTY 0:
     * a pending one is the only record of the user's deletion), less the ones a mapping names ([tracked], their row ids) and,
     * with [keepOwn], less a guest's own exclusions (GuestExclusions.MARK).
     */
    fun selection(calendarId: Long, seriesProtonId: String, keepOwn: Boolean, tracked: Set<Long>): Pair<String, Array<String>> =
        OF_SERIES + " AND ${CalendarContract.Events.DIRTY} = 0" +
            (if (keepOwn) " AND (${GuestExclusions.MARK_COLUMN} IS NULL OR ${GuestExclusions.MARK_COLUMN} != ?)" else "") +
            (if (tracked.isEmpty()) "" else " AND ${CalendarContract.Events._ID} NOT IN (${tracked.sorted().joinToString(",")})") to
            ofSeries(calendarId, seriesProtonId) + (if (keepOwn) arrayOf(GuestExclusions.MARK) else emptyArray())
}
