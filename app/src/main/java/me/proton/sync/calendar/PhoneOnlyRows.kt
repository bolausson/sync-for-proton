package me.proton.sync.calendar

import android.provider.CalendarContract

/**
 * Which event rows came from Proton and which exist only on this phone. Pure, so the rule is tested without a phone.
 *
 * A row came from Proton when it has a mapping, a _SYNC_ID (the event's Proton id) or an ORIGINAL_SYNC_ID (an exception
 * of a Proton series): the forced Remote to Local wipe and "Remove synced data" spare everything else, because nothing
 * can bring it back. Everything else is the only copy: an event made on the phone that has not reached Proton yet, one
 * held for the user's choice in a calendar someone else shared, one kept on this phone for good. The passes that
 * delete a calendar's rows follow the same rule: the bulk-deletion restore deletes only rows from Proton, and a
 * calendar that leaves the phone (CalendarLeavesPhone) keeps its row there while it holds rows of its own, and goes
 * once nothing in it is left to keep ([removeKeptCalendarRow]).
 *
 * A blank id counts as no id, in Kotlin and in the SQL alike.
 *
 * Since 2.3.2 (B-038) every pass that takes rows off the phone by itself, with no button that orders it, goes by [usersOwn]:
 * a Proton id alone does not say that Proton still has the event, or has it as the phone does.
 */
internal object PhoneOnlyRows {

    /** Whether row [id] came from Proton: mapped ([mappedIds]), or carrying a Proton id. */
    fun isFromProton(id: Long, syncId: String?, originalSyncId: String?, mappedIds: Set<Long>): Boolean =
        id in mappedIds || !syncId.isNullOrBlank() || !originalSyncId.isNullOrBlank()

    /** One event row as [usersOwn] reads it. [changedByApp]: DIRTY, and an app but this one wrote it, or that cannot be told. */
    data class Row(
        val id: Long,
        val syncId: String?,
        val originalSyncId: String?,
        val deleted: Boolean = false,
        val changedByApp: Boolean = false,
        /** Its shared content now (EventConflictGuard.fingerprintOf). */
        val fingerprint: String? = null,
        val dirty: Boolean = false,
        /** GuestExclusions.MARK_COLUMN. */
        val mark: String? = null,
    )

    /** One event mapping. [baseline]: the shared content both sides last had, null when not known. */
    data class Mapped(val protonEventId: String, val androidEventId: Long?, val baseline: String? = null)

    /**
     * The one definition of a row that is the user's own and not merely the phone's copy of what Proton has. Of [rows], one
     * calendar's, by id, those that
     *  - came from nowhere but this phone ([isFromProton]);
     *  - hold a change Proton does not have: made by an app and not sent, or content other than what both sides last had (a
     *    refused change kept here). Marked DIRTY alone is none: a Local to Remote re-sync marks every row, and some phones the
     *    rows a download writes, with no app named. In a subscribed or holiday calendar ([feed]), which takes no changes, only
     *    changed content counts, not a reminder;
     *  - are of an event in [spoken], by the mapping or by the Proton id the row itself carries, which outlives the mappings
     *    (a start-over): one the user is being asked about or has decided to keep, all of them gone from Proton.
     * A series and its single edits, excluded dates among them, are the user's together: one without the other shows dates
     * that are not there. Nobody's any more are a row deleted here, unless Proton never had it; an event of [answered], for which
     * "Delete from phone" was the answer, with everything of its series; and an occurrence that is no event of its own on
     * Proton, once its series has left the phone, row and mapping, for good (not where the calendar is downloaded again,
     * [comesBack]). [mapped] are the calendar's mappings. Pure.
     */
    fun usersOwn(
        rows: List<Row>, mapped: List<Mapped>, spoken: Set<String>, answered: Set<String> = emptySet(), feed: Boolean = false, comesBack: Boolean = false
    ): Set<Long> {
        val byRow = mapped.filter { it.androidEventId != null }.associateBy { it.androidEventId }
        fun eventOf(row: Row) = row.syncId?.takeIf { it.isNotBlank() } ?: byRow[row.id]?.protonEventId
        fun familyOf(row: Row) = row.originalSyncId?.takeIf { it.isNotBlank() } ?: eventOf(row)
        val families = HashSet<String>()
        val own = HashSet<Long>()
        val mappedRows = byRow.keys.filterNotNullTo(HashSet())
        val eventsHere = mapped.mapTo(HashSet()) { it.protonEventId }
        rows.filter { !it.deleted }.mapNotNullTo(eventsHere) { it.syncId?.takeIf { id -> id.isNotBlank() } }
        fun nobodys(row: Row): Boolean = row.deleted || familyOf(row) in answered || eventOf(row) in answered ||
            !comesBack && eventOf(row) == null && row.originalSyncId !in eventsHere
        for (row in rows) {
            val mapping = byRow[row.id]
            val otherContent = mapping?.baseline != null && row.fingerprint != null && row.fingerprint != mapping.baseline
            val theirs = !isFromProton(row.id, row.syncId, row.originalSyncId, mappedRows) ||
                !nobodys(row) && (
                    otherContent || row.changedByApp && !(feed && mapping?.baseline != null) ||
                        row.syncId in spoken || mapping?.protonEventId in spoken || row.originalSyncId in spoken
                    )
            if (theirs) {
                own += row.id
                familyOf(row)?.let { families += it }
            }
        }
        for (row in rows) if (familyOf(row) in families) own += row.id
        return own
    }

    /** What the bulk-deletion restore does with one row of a calendar it downloads again ([restoreOf]). */
    enum class Restore {
        /** A row from Proton: deleted, and downloaded again. */
        DELETE,

        /** The phone's own row (not sent yet, waiting for the user's choice, kept here): it stays. */
        PHONE_ONLY,

        /** This account's own exclusion of an occurrence of a series it was invited to: it stays (review finding CAL-DL-2). */
        GUEST_EXCLUSION,
    }

    /**
     * What the bulk-deletion restore ("Keep on Proton") does with row [id] ([syncId], [originalSyncId] and [mark], the
     * GuestExclusions.MARK_COLUMN, as read; [mappedIds] the calendar's mapped rows). A guest's own exclusion
     * (GuestExclusions.MARK) carries its series' ORIGINAL_SYNC_ID, so it looked like Proton's and was deleted, but Proton keeps
     * none of them: the guest's deleted occurrences came back for good. It stays now ([Restore.GUEST_EXCLUSION]), linked
     * to its series by that id. So does a date kept on this phone alone (KeptDates, 2.2.13). Any other row from Proton ([isFromProton]) goes ([Restore.DELETE]); the rest is the phone's
     * own ([Restore.PHONE_ONLY]). Pure.
     */
    fun restoreOf(id: Long, syncId: String?, originalSyncId: String?, mark: String?, mappedIds: Set<Long>): Restore = when {
        mark == GuestExclusions.MARK || KeptDates.isMark(mark) -> Restore.GUEST_EXCLUSION
        isFromProton(id, syncId, originalSyncId, mappedIds) -> Restore.DELETE
        else -> Restore.PHONE_ONLY
    }

    /** The rows that carry no Proton id, as an Events selection ([isFromProton] without the mappings). */
    const val PHONE_ONLY_SQL =
        "TRIM(COALESCE(${CalendarContract.Events._SYNC_ID},'')) = '' AND " +
            "TRIM(COALESCE(${CalendarContract.Events.ORIGINAL_SYNC_ID},'')) = ''"

    /**
     * Whether a calendar row kept on this phone for Proton calendar [protonId], removed there or switched off here (the kept-for marker in its
     * CAL_SYNC1) goes now, so it does not stay for good, empty and unmapped, and writable in every calendar app. Only
     * once nothing keeps it: the phone does not show that calendar again ([listedIds], CalendarSyncAdapter
     * .calendarsOfThisPhone; a re-share or the switch takes the row back), no
     * calendar mapping points at the row ([rowMapped]), no event kept there with "Keep on phone" still has its mapping
     * ([keptEventMappings]), and it holds nothing: [liveRows] (live rows but the download's cancelled-date placeholders)
     * and [phoneOnlyRows] (live rows that carry no Proton id) are both 0. A count that could not be read (null) keeps it.
     */
    fun removeKeptCalendarRow(
        protonId: String,
        listedIds: Set<String>,
        rowMapped: Boolean,
        keptEventMappings: Int,
        liveRows: Int?,
        phoneOnlyRows: Int?,
    ): Boolean = protonId !in listedIds && !rowMapped && keptEventMappings == 0 && liveRows == 0 && phoneOnlyRows == 0
}
