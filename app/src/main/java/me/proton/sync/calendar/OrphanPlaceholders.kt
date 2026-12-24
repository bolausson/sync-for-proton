package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * Cancelled-occurrence placeholders whose series is gone from the phone (2.2.10, found on the S23 on 2026-12-19: four in
 * a calendar shared with the account, left by series deleted before 2.1.0, when a deletion did not purge them yet).
 *
 * The download writes a placeholder for each EXDATE of a series: STATUS_CANCELED, no _SYNC_ID, ORIGINAL_SYNC_ID the
 * series' Proton id, ORIGINAL_ID its row, DIRTY 0. A sync adapter's delete of the series' row keeps its exceptions
 * (AOSP), and the app purges them since 2.1.0 (CalendarSyncAdapter.purgeAfterDelete); those left before, or by a removal
 * that went another way, stayed for good: they hide nothing, but sit in the calendar and in its row counts.
 *
 * [pick] finds them among one calendar's rows for CalendarSyncAdapter.sweepDuplicateLocalRows: a clean cancelled row
 * without a _SYNC_ID whose ORIGINAL_SYNC_ID names no row of the calendar (a deleted one included) and whose ORIGINAL_ID,
 * if any, names none either. Never a cancelled occurrence the user deleted that the upload has not sent (DIRTY 1), nor one
 * of Proton's own cancelled single edits (it has a _SYNC_ID), nor a placeholder whose series is still there in any form.
 * The sweep then also checks that no row of any calendar has the ORIGINAL_ID (a series moved elsewhere), and deletes with
 * the same conditions in its selection. Pure, so it is tested without a device.
 *
 * A guest's own exclusion (GuestExclusions.MARK) of a series whose download is awaited is no placeholder of a series gone
 * (review finding CAL-DL-2): the bulk-deletion restore ("Keep on Proton") keeps those rows while it deletes the series' row
 * and downloads it again, and until that download writes the series they have none. Deleted then, the occurrences the
 * guest deleted came back with the series. So [pick] leaves a marked row whose series is [waiting]: one the restore
 * recorded (AwaitedSeries), until its download wrote it or a whole listing of the calendar no longer has it, whatever
 * kept it off the phone meanwhile (review finding R7-CALDL-REV-1: through it only an event whose download counted a
 * failure waited, and a passing failure of its GET, an event that does not decrypt or a listing that failed count none);
 * an event the calendar still maps, whose row a provider may have lost while the mapping waits for the deletion pass or
 * the bulk-deletion question that brings the restore; and an event of the calendar Proton still lists whose download
 * counted a failure (EventDownloadFailures' counts).
 */
internal object OrphanPlaceholders {

    /**
     * One row of the calendar as the duplicate sweep reads it, for [pick], StackedPlaceholders.pick and its visible
     * duplicates: [originalInstance] is ORIGINAL_INSTANCE_TIME (null when none), [marked] whether it is a guest's own
     * exclusion (GuestExclusions.MARK_COLUMN): a series gone takes those too, one whose download is awaited does not ([pick]).
     */
    class Row(
        val id: Long,
        val syncId: String?,
        val originalSyncId: String?,
        val originalId: Long?,
        val status: Int,
        val dirty: Boolean,
        val originalInstance: Long? = null,
        val marked: Boolean = false,
        /** The mark of a date kept on this phone alone (KeptDates), null on every other row. */
        val keptAs: String? = null,
    )

    /** The selection a delete re-checks for each picked row (with its _ID), so nothing changed meanwhile goes. */
    val DELETE_SELECTION = "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.DIRTY} = 0 AND " +
        "${CalendarContract.Events._SYNC_ID} IS NULL AND ${CalendarContract.Events.STATUS} = ${CalendarContract.Events.STATUS_CANCELED}"

    /**
     * The placeholders of [rows] (one calendar's, deleted ones included) whose series no row of the calendar holds; a
     * guest's own exclusion only while its series is not [waiting] (the Proton ids of the calendar's series whose download
     * is awaited: CalendarSyncAdapter.seriesAwaited). Never a mapped row ([mappedIds]), as StackedPlaceholders and
     * PlaceholderPurge: it is an event of its own on Proton, which its row going would delete there (review finding R13-UI-1).
     */
    fun pick(rows: List<Row>, waiting: Set<String> = emptySet(), mappedIds: Set<Long> = emptySet()): Set<Long> {
        val syncIds = rows.mapNotNullTo(HashSet()) { row -> row.syncId?.takeIf { it.isNotEmpty() } }
        val ids = rows.mapTo(HashSet()) { it.id }
        return rows.filter { row ->
            row.status == CalendarContract.Events.STATUS_CANCELED && row.syncId.isNullOrEmpty() && !row.dirty &&
                !row.originalSyncId.isNullOrEmpty() && row.originalSyncId !in syncIds &&
                (row.originalId == null || row.originalId !in ids) && row.id !in mappedIds &&
                !(row.marked && row.originalSyncId in waiting)
        }.mapTo(LinkedHashSet()) { it.id }
    }
}
