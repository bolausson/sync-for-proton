package me.proton.sync.calendar

/**
 * One calendar's rows with changes the upload has not sent yet, as the download reads them before it applies Proton's
 * copies (CalendarSyncAdapter.readDirtyEventIds, one query per calendar). As a set, the live rows with unsent edits
 * (DIRTY = 1, DELETED = 0): what the collision guard, the reminder backfill, the guest baseline and the re-time gate
 * have always read. [deleted]: the rows deleted on this phone whose deletion has not gone up yet (DELETED = 1; 2.2.10,
 * round 9), read in the same query. The download writes Proton's newer copy into such a row without the event's times
 * ([deletedOnPhone]; CalendarSyncAdapter.writeFetchedEventRows, CalendarMapper.withoutExpansion). Up to round 9 it wrote
 * them too, and for a one-off event the provider then gave the deleted event an occurrence again, shown until its deletion
 * went up, longer when that failed. Leaving the row and its mapping alone altogether was no answer either (review finding
 * R9CAL-REV-1): the deletion's cancellation is mailed from them, and went out without the guests and the SEQUENCE Proton's
 * newer copy had. Pure.
 */
internal class LocalEdits(private val dirty: Set<Long>, val deleted: Set<Long>) : Set<Long> by dirty {

    /** As a set, the rows with unsent edits alone: equal to any set of the same ids. */
    override fun equals(other: Any?): Boolean = dirty == other

    override fun hashCode(): Int = dirty.hashCode()

    /** Counts only: a line that prints the set lists no rows. */
    override fun toString(): String = "LocalEdits(dirty=${dirty.size}, deleted=${deleted.size})"

    companion object {
        /** The rows of the read ([rows]: each row's id and whether it is deleted), split. */
        fun of(rows: List<Pair<Long, Boolean>>): LocalEdits {
            val dirty = HashSet<Long>()
            val deleted = HashSet<Long>()
            for ((id, isDeleted) in rows) (if (isDeleted) deleted else dirty).add(id)
            return LocalEdits(dirty, deleted)
        }

        /**
         * Whether row [rowId] is one the download's read ([edits]) found deleted on this phone, its deletion not sent yet.
         * False for any other set: a read that failed knows of no such row, as it knows of no edited one.
         */
        fun deletedOnPhone(edits: Set<Long>, rowId: Long): Boolean = (edits as? LocalEdits)?.deleted?.contains(rowId) == true
    }
}
