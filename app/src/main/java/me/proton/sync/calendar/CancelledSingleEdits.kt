package me.proton.sync.calendar

/**
 * Proton's own single edits (an edited occurrence of a series, an event of its own on Proton) whose row is cancelled when
 * an upload starts (2.2.10, the review of B-119). Pure, so the rule is tested without a phone; CalendarSyncAdapter
 * .sendCancelledSingleEdits reads the rows and acts before the run's other uploads.
 *
 * A calendar app that deletes one occurrence which is a single edit cancels that row (AOSP's Calendar and Etar,
 * DeleteEventHelper.deleteExceptionEvent: STATUS_CANCELED on the edit's own row), which keeps its _SYNC_ID and its
 * mapping. Through 2.2.9 only its date went up, as an EXDATE of the series, which takes nothing off Proton: Proton web and
 * Proton's Android calendar show a single edit whatever the series' EXDATEs say. Since B-119 the date was left out of the
 * set too, so nothing went up at all. Either way the phone hid the occurrence while Proton and every other device kept
 * showing it. Proton web deletes such an occurrence of the user's own series with two operations in one request
 * (getDeleteRecurringEventActions, SINGLE): the single edit is deleted, and the series gets the EXDATE. The upload sends
 * them as two requests, the series' first: the row's _SYNC_ID is cleared (its mapping kept), so its date joins the
 * series' set (CancelledExdates) and goes up with the series' update; once Proton took that, the edit is deleted on Proton
 * (settled as any deletion, its guests' cancellation included) and its row stays as a date cancelled on this phone. In
 * that order an answer lost on the way leaves nothing to undo: the edit still shows on Proton until its deletion goes,
 * and once it went, the next upload sends it again, finds it gone and tells its guests (SentUpdate.DELETION; review finding
 * R11-REV-4), or, for one that mails nobody, the next download finds it gone with its date already excluded from the series.
 * Either way its row stays as a cancelled date (CalendarSyncAdapter.settleDeleteResponse, deleteVanishedEvents), which hides
 * the occurrence where the provider ignores the series' EXDATE column. Each step that waits is taken up again at the next sync
 * from where it stopped: the row stays dirty with its mapping until the edit's deletion is settled.
 *
 * Whether the phone cancelled the row is told by its shared fingerprint (EventConflictGuard, which covers STATUS) against
 * the one its last sync recorded, as the guests' rule tells it (GuestExclusions.cancelledOnPhone): equal, the row is as
 * Proton had it, Proton's own cancelled single edit, and nothing goes up for it (no update of its series either, which it
 * used to ask for). A mapping from before the app cached IsOrganizer, or from before it recorded the baseline (last written
 * before 1.6.25), says neither: Proton's copy is read once first ([needsProtonCopy]; CalendarSyncAdapter.readProtonCopy),
 * its IsOrganizer is cached in the mapping as the download caches it, and without a baseline the row counts as cancelled
 * on this phone when Proton's copy is not cancelled ([cancelledOnProton]). Through the review of the merge of B-119 such a
 * row went on as before, and was settled with nothing sent. A read that fails waits, the row dirty. A guest's copy is no
 * part of this: an invitation's single edit is the guests' rule's (GuestExclusions), which reads Proton's copy itself.
 *
 * A calendar app that deletes a single edit's row instead (a tombstone) shows the series' own occurrence there again,
 * unless it also excludes the date: in the series' EXDATE column, or with a cancelled row at that occurrence ([occurrenceOf],
 * 2.2.10, review finding F2 of the merge of B-119). Excluded, the occurrence is deleted, and such a tombstone of a series
 * this account organises goes the same way, the series' update first (with the column the app wrote), then the edit's
 * deletion with its guests' cancellation alone; its date told apart in the column is no change of the series' own to
 * mail about ([ownChange]). Not excluded, its plain deletion gives Proton the state the phone shows, and its guests get
 * no cancellation of an occurrence that is back (CalendarSyncAdapter.sendDeletionCancellations).
 *
 * And one whose series is gone from the phone (CalendarSyncAdapter.seriesGone; 2.2.10, round 12) is an event by itself: it
 * comes down and shows as one, here and on Proton web, which deletes it as a single event (getDeleteEventActions,
 * isOrphanSingleEdit). Every edited occurrence of a series deleted on the phone up to round 11 is left so (DeletedSeries), and
 * so are the ones an invitation keeps when its series is deleted. Cancelled on the phone, it asked for the update of a series
 * that was not there, which counted as done, so it was settled with nothing sent and stayed on Proton for good. It goes as any
 * deleted event now, whoever organises it, with no update of a series before it.
 */
internal object CancelledSingleEdits {

    /** What the upload does with one dirty, cancelled exception row. */
    enum class Action {
        /** As before this rule: a date cancelled on this phone, a placeholder, a guest's copy, or nothing known of it. */
        AS_BEFORE,

        /** Nothing to send: its DIRTY is cleared, and it asks for no upload of its series. */
        SETTLE,

        /** Its date goes up with its series' update, then the edit is deleted on Proton. */
        DELETE,

        /** Not in this run: it stays dirty for the next sync. */
        WAIT,
    }

    /**
     * The action for a dirty, live, cancelled exception row: [mapped] (it has a mapping), [syncId] (its _SYNC_ID; blank
     * counts as none, as in PhoneOnlyRows), [rowFingerprint] (its shared fingerprint now, null when it could not be read),
     * [baseline] (the one its mapping recorded at the last sync, null when none), [organizer] (the mapping's cached
     * IsOrganizer, or the one Proton's copy gave: 1 when this account organises it, 0 for an invitation, null when not
     * known) and [cancelledOnProton] (whether Proton's copy is cancelled, read when [needsProtonCopy] says so; null when not
     * read).
     *  - Neither a mapping nor a _SYNC_ID: no event of Proton's ([Action.AS_BEFORE]).
     *  - A _SYNC_ID without a mapping: nothing is known to decide on, and nothing is sent ([Action.SETTLE]).
     *  - Its row unreadable now ([Action.WAIT]).
     *  - As last synced ([Action.SETTLE]): Proton's own cancelled single edit, whoever organises it.
     *  - An invitation's single edit is the guests' rule's, and an organiser still not known decides nothing
     *    ([Action.AS_BEFORE]).
     *  - No baseline: cancelled on Proton too, Proton's own cancelled single edit ([Action.SETTLE]); not cancelled there,
     *    cancelled on this phone ([Action.DELETE]); Proton's copy not read, nothing is decided yet ([Action.WAIT]).
     *  - Changed on this phone ([Action.DELETE]).
     * A mapped row without a _SYNC_ID goes the same way as one with it: a single edit made on this phone whose id was not
     * written back, or one whose deletion an earlier run began. One whose series is gone from the phone ([seriesGone]) goes
     * as this account's own whoever organises it: it is an event by itself, and nothing of a guests' rule is left for it.
     */
    fun action(
        mapped: Boolean,
        syncId: String?,
        rowFingerprint: String?,
        baseline: String?,
        organizer: Int?,
        cancelledOnProton: Boolean? = null,
        seriesGone: Boolean = false
    ): Action = when {
        !mapped && syncId.isNullOrBlank() -> Action.AS_BEFORE
        !mapped -> Action.SETTLE
        rowFingerprint == null -> Action.WAIT
        baseline != null && rowFingerprint == baseline -> Action.SETTLE
        organizer != 1 && !seriesGone -> Action.AS_BEFORE
        baseline != null -> Action.DELETE
        cancelledOnProton == null -> Action.WAIT
        cancelledOnProton -> Action.SETTLE
        else -> Action.DELETE
    }

    /**
     * Whether [action] needs Proton's copy of the single edit read first (2.2.10): its mapping records no IsOrganizer
     * ([organizer] null), or no baseline ([baseline] null) for one this account organises, and its row ([rowFingerprint])
     * is not known to be as last synced, which settles it whoever organises it. An invitation's (0) goes the guests' way,
     * which reads Proton's copy itself when its baseline is not known; not one whose series is gone ([seriesGone], [action]).
     */
    fun needsProtonCopy(rowFingerprint: String?, baseline: String?, organizer: Int?, seriesGone: Boolean = false): Boolean =
        rowFingerprint != null && (baseline == null || rowFingerprint != baseline) &&
            (organizer == null || ((organizer == 1 || seriesGone) && baseline == null))

    /**
     * Whether Proton's copy of an event is cancelled, read from its cleartext cards ([cards]: the Data of its shared and
     * calendar parts of Type 0 or 2), which need no key: Proton web keeps STATUS in the calendar's signed card
     * (CALENDAR_SIGNED_FIELDS in WebClients' calendar constants). A STATUS:CANCELLED line of a card, unfolded, its value in
     * any case; none (no STATUS anywhere is CONFIRMED) is not cancelled.
     */
    fun cancelledOnProton(cards: List<String?>): Boolean = cards.any { card ->
        card.orEmpty().replace("\r\n ", "").replace("\r\n\t", "").replace("\n ", "").replace("\n\t", "")
            .split("\r\n", "\n", "\r")
            .any { line ->
                val name = line.substringBefore(':').substringBefore(';').trim()
                name.equals("STATUS", ignoreCase = true) && line.contains(':') &&
                    line.substringAfter(':').trim().equals("CANCELLED", ignoreCase = true)
            }
    }

    /**
     * Whether a [Action.DELETE] goes now: only while its series' update can go up in this run. [context]: the calendar's
     * upload context was prepared (else [Action.WAIT], as every upload of that calendar waits). [seriesOrganized]: the
     * series has a mapping and this account organises it (false: [Action.AS_BEFORE], without a mapping its upload would
     * create it, and a guest's series is the guests' rule's; null: not known, its IsOrganizer could not be read from Proton
     * yet, [Action.WAIT]). It waits ([Action.WAIT]) while the series waits for the answer to its collision prompt
     * ([seriesHeld]), for the download the one-time repair asks for ([seriesReset], RepairHold.waitsForDownload), or while
     * its calendar's default reminders could not be read ([remindersUnread], DefaultReminders.holdsUpload): its update
     * waits then too.
     */
    fun deleteNow(context: Boolean, seriesOrganized: Boolean?, seriesHeld: Boolean, seriesReset: Boolean, remindersUnread: Boolean): Action =
        when {
            !context -> Action.WAIT
            seriesOrganized == null -> Action.WAIT
            !seriesOrganized -> Action.AS_BEFORE
            seriesHeld || seriesReset || remindersUnread -> Action.WAIT
            else -> Action.DELETE
        }

    /**
     * Whether [deleteNow]'s [Action.WAIT] is the wait for the answer to the series' collision prompt ([seriesHeld], with
     * the calendar's [context] prepared and a series this account organises, [seriesOrganized]): whatever else it waits
     * for, nothing of it goes up before that answer, so it keeps no open Local to Remote full re-sync's record (2.2.10,
     * review finding F1 of round 7; CalendarSyncAdapter.heldForAnswer), as its series' own row keeps none. A wait for
     * anything else (no context, an IsOrganizer not read, the one-time repair's download, a reminders read that failed)
     * waits for no answer of the user's: such a row keeps the record as any row the upload took and could not send.
     */
    fun waitsForAnswer(context: Boolean, seriesOrganized: Boolean?, seriesHeld: Boolean): Boolean =
        context && seriesOrganized == true && seriesHeld

    /**
     * The row whose full re-sync question (CalendarSyncAdapter.resyncNoEmails) decides the emails of a series' update for
     * its single edits [edits] (each one's row, and whether it is a tombstone; CalendarSyncAdapter.readyForSeriesUpdate;
     * 2.2.10, review finding F2 of round 7): the first live cancelled edit, whose question reads its series' rows as they
     * now are (FullResyncCalendar.stillResync: the series row and its cancelled occurrences, the edit itself among them once
     * its _SYNC_ID is cleared); when every edit is a tombstone, the series' own row, by its id (an edit's ORIGINAL_ID) in the
     * edits' calendar. A tombstone's question reads that row alone (FullResyncRules.seriesOf: a deletion goes up on its
     * own), while the update carries the series' row: asked of a tombstone still as prepared, a series changed after the
     * press went up as the re-sync's, its guests never told of the change. Asked of a series row that is none of the run's
     * rows still as prepared, the question answers no, and the update goes as in any sync. Null for no edit.
     */
    fun updateAsker(edits: List<Pair<DirtyRow, Boolean>>): DirtyRow? {
        edits.firstOrNull { (_, tombstone) -> !tombstone }?.let { return it.first }
        val first = edits.firstOrNull()?.first ?: return null
        val seriesId = first.originalId ?: return first
        return DirtyRow(androidEventId = seriesId, androidCalId = first.androidCalId, deleted = 0)
    }

    /**
     * Whether the series' update has to go up for the dates [rowExdates] (each row's EXDATE value as the series' set writes
     * it, null when it could not be read) before their edits are deleted: one of them is not in the series' EXDATE column
     * yet ([column], as read), or could not be read. The column holds Proton's EXDATEs and what an accepted update wrote
     * back, so a date in it is on Proton already: an earlier run's update, or 2.2.9's, which sent such a date with every
     * deleted occurrence.
     */
    fun seriesUpdateNeeded(rowExdates: List<String?>, column: String?): Boolean {
        val held = column.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        return rowExdates.any { it == null || it !in held }
    }

    /**
     * Whether a series' update tells its guests of its new EXDATEs with its update email ([newExdates]: the ones its row's
     * EXDATE column does not hold yet): only when one of them is no date in [toldApart] (null: none), the dates whose
     * occurrence gets its own cancellation in this run, a single edit deleted on the phone whose guests get its CANCEL
     * with its deletion (2.2.10). Proton web sends that CANCEL alone (getDeleteRecurringEventActions, SINGLE: the series'
     * update with the EXDATE goes without an email); through the review of the merge of B-119 the guests got the
     * series' update email for the same occurrence too. A plain occurrence deleted on the phone has no such cancellation
     * here: its date is told by the update email, as before. Any other change of the series is told as before as well
     * (the caller compares the row with its baseline).
     */
    fun exdatesTold(newExdates: List<String>, toldApart: Set<String>?): Boolean = newExdates.any { it !in toldApart.orEmpty() }

    /**
     * Whether a series' row has a shared change of its own besides the dates [toldApart] (EXDATE values whose occurrence's
     * single edit is deleted with its own cancellation in this run, or by the one-time repair, whose date the update
     * tells nobody of either): its shared values [values] (EventConflictGuard.SHARED_COLUMNS, as read) differ from
     * [baseline], the fingerprint its last sync recorded, and still differ with those dates taken out of its EXDATE column
     * ([withoutDates]; [zone], the row's zone, normalised).
     * A calendar app that deletes a single edit's row and excludes its date writes it into that column, which made the
     * series' update mail its guests beside the occurrence's cancellation (2.2.10, review finding F2 of the merge of B-119).
     */
    fun ownChange(values: List<String?>, baseline: String, toldApart: Set<String>, zone: String): Boolean =
        EventConflictGuard.fingerprintOf(values) != baseline &&
            (toldApart.isEmpty() || EventConflictGuard.fingerprintOf(withoutDates(values, toldApart, zone)) != baseline)

    /**
     * [values] with each value of its EXDATE column that names an occurrence of [dates] taken out (the same text, or the
     * same start read in [zone], GuestExclusions.instantsOf; a date for an all-day row), the others kept as written, in
     * their order. As they are when the column holds none of them.
     */
    fun withoutDates(values: List<String?>, dates: Set<String>, zone: String): List<String?> {
        val i = EventConflictGuard.COLUMN_EXDATE
        val column = values.getOrNull(i) ?: return values
        val allDay = values.getOrNull(EventConflictGuard.COLUMN_ALL_DAY)?.trim() == "1"
        val told = GuestExclusions.instantsOf(dates.joinToString(","), zone, allDay)
        val kept = column.split(",").filter { value ->
            val v = value.trim()
            v.isNotEmpty() && v !in dates && GuestExclusions.instantsOf(v, zone, allDay).none { it in told }
        }
        return values.toMutableList().also { it[i] = kept.joinToString(",") }
    }

    /** What the phone shows at the occurrence of a single edit whose row was deleted ([occurrenceOf]). */
    enum class Occurrence {
        /** Deleted: its series hides it, by its EXDATE column or a cancelled row. */
        EXCLUDED,

        /** Shown again: the series' own occurrence is back there, on the phone and, once the edit is deleted, on Proton. */
        BACK,

        /** Not known: the series deleted too, not on the phone, or a row not read. */
        UNKNOWN,
    }

    /**
     * What the phone shows at the occurrence of a single edit whose row a calendar app deleted: [seriesLive] (its series'
     * row is there, not deleted), [inColumn] (its start is in the series' EXDATE column), [hiddenByRow] (a live cancelled
     * row of the series stands at it; null when that could not be read, asked only when the column does not tell).
     */
    fun occurrenceOf(seriesLive: Boolean, inColumn: Boolean, hiddenByRow: () -> Boolean?): Occurrence = when {
        !seriesLive -> Occurrence.UNKNOWN
        inColumn -> Occurrence.EXCLUDED
        else -> when (hiddenByRow()) {
            true -> Occurrence.EXCLUDED
            false -> Occurrence.BACK
            null -> Occurrence.UNKNOWN
        }
    }

    /**
     * The log line of one single edit's deletion on Proton (CalendarSyncAdapter.deleteCancelledSingleEdit): row [rowId],
     * Proton's [protonId]; [tombstone], its row deleted rather than cancelled; [repaired], one the one-time repair handed
     * over (CancelledEditRepair), and [passed] for such a one whose occurrence has passed (the owner's decision of
     * 2026-12-19: one still to come mails its guests its cancellation, as any other, with the cancellations switch on);
     * [quiet], the deletion as it goes: it mails nobody (such a past one, or a full re-sync's row). A repaired row still to
     * come that a full re-sync sends says so, not that its guests get its cancellation (2.2.10, review finding R6-2: the
     * line read the repair's past-or-future alone, while the deletion went quietly). [seriesGone]: no series went before it.
     */
    fun deletionLine(
        rowId: Long, protonId: String, tombstone: Boolean, repaired: Boolean, passed: Boolean, quiet: Boolean, seriesGone: Boolean = false
    ): String =
        "Local event $rowId is a single edit of Proton's " +
            (if (seriesGone) "cancelled on this phone, its series gone from it"
            else if (tombstone) "deleted on this phone with its occurrence excluded there, its series up to date on Proton"
            else "cancelled on this phone: its date went up with its series' update") +
            ", deleting the edit $protonId on Proton" + when {
                !repaired -> ""
                passed -> " (cancelled before 2.2.10, its occurrence past: nobody is emailed)"
                quiet -> " (cancelled before 2.2.10, a full re-sync's: nobody is emailed)"
                else -> " (cancelled before 2.2.10, its occurrence still to come: its guests get its cancellation where " +
                    "cancellations are sent, and no update of the series)"
            }

    /** The log line of a run's actions, counts only. Null when there is nothing to tell. */
    fun summary(deleted: Int, settled: Int, other: Int): String? =
        if (deleted == 0 && settled == 0 && other == 0) null
        else "Cancelled single edits of Proton's: $deleted deleted on Proton with their dates excluded from their series, " +
            "$settled settled as Proton has them, $other waiting for a later sync or put back as Proton has them"
}
