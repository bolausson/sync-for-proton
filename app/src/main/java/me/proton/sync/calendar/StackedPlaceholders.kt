package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * Class (b) of CalendarSyncAdapter.sweepDuplicateLocalRows: the download's cancelled-occurrence placeholders stacked on one
 * occurrence of a series (2.2.10, the reviews of B-119 and of the guest's deletions, one rule since their merge). Pure, so
 * the rule is tested without a phone.
 *
 * Through 2.2.9 the sweep kept one row of each (ORIGINAL_SYNC_ID, ORIGINAL_INSTANCE_TIME) among every cancelled row of a
 * calendar and hard-deleted the rest, whatever they were. Several kinds of row meet at one occurrence:
 *  - the download's placeholder of each EXDATE of a series (CalendarMapper.buildExdateExceptionOps): no _SYNC_ID, no
 *    mapping, clean;
 *  - Proton's own cancelled single edit at its RECURRENCE-ID, with a _SYNC_ID and a mapping of its own (or the mapping
 *    alone, its _SYNC_ID not written back or cleared for its deletion, CancelledSingleEdits). It meets a placeholder where
 *    the series holds an EXDATE at the edit's date, which Proton keeps for its Proton-to-Proton invitations with a
 *    cancelled occurrence (WebClients getSingleEditRecurringData), and which 2.2.9 sent up with every deleted occurrence
 *    (B-119). Deleting its row left its mapping, and the next deletion pass sent the deletion of that edit to Proton: an
 *    event the user never touched;
 *  - a deletion the user made on this phone that the upload has not sent yet (DIRTY): deleting it lost the deletion
 *    before it ever reached Proton;
 *  - a guest's own exclusion (GuestExclusions.MARK_COLUMN), which Proton keeps nowhere: deleting it brought the occurrence
 *    back once the organiser's copy no longer excluded it.
 *
 * So no row goes but a placeholder ([isPlaceholder]: a clean, unmarked cancelled row without a _SYNC_ID and without a
 * mapping), and of the placeholders of one occurrence all but one go; that one too when another row of the occurrence
 * (tracked, dirty or marked, each cancelled) hides it already. Deleted with [DELETE_SELECTION], so a row that changed
 * meanwhile stays. A row that names no occurrence (no ORIGINAL_INSTANCE_TIME) is left alone.
 */
internal object StackedPlaceholders {

    /**
     * The selection a delete re-checks for each picked row (with its _ID): the placeholder's conditions
     * (OrphanPlaceholders.DELETE_SELECTION) and no guest's mark.
     */
    val DELETE_SELECTION = OrphanPlaceholders.DELETE_SELECTION +
        " AND (${GuestExclusions.MARK_COLUMN} IS NULL OR ${GuestExclusions.MARK_COLUMN} = '')"

    /** Whether [row] is one of the download's placeholders: clean, unmarked, no _SYNC_ID, no mapping ([mappedIds]). */
    fun isPlaceholder(row: OrphanPlaceholders.Row, mappedIds: Set<Long>): Boolean =
        row.syncId.isNullOrEmpty() && row.id !in mappedIds && !row.dirty && !row.marked

    /** The placeholders of [rows] (one calendar's) that go. [mappedIds]: the calendar's mapped rows. */
    fun pick(rows: List<OrphanPlaceholders.Row>, mappedIds: Set<Long>): Set<Long> {
        val out = LinkedHashSet<Long>()
        rows.filter {
            it.status == CalendarContract.Events.STATUS_CANCELED && !it.originalSyncId.isNullOrEmpty() && it.originalInstance != null
        }
            .groupBy { it.originalSyncId to it.originalInstance }
            .values.forEach { group ->
                val placeholders = group.filter { isPlaceholder(it, mappedIds) }
                // Another row of the occurrence hides it already: no placeholder needs to stay.
                val hidden = placeholders.size < group.size
                placeholders.drop(if (hidden) 0 else 1).mapTo(out) { it.id }
            }
        return out
    }
}
