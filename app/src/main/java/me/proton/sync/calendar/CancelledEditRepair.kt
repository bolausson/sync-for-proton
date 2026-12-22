package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentValues
import android.provider.CalendarContract
import me.proton.sync.SyncUtils
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * The one-time repair of single edits of Proton's that a calendar app cancelled under 2.2.9 or earlier (2.2.10, review
 * finding F1 of the merge of B-119; CalendarSyncAdapter.runCancelledEditRepair, once per account, before the upload reads
 * its rows).
 *
 * AOSP's Calendar and Etar delete an edited occurrence by cancelling its own row (DeleteEventHelper.deleteExceptionEvent:
 * STATUS_CANCELED), which keeps its _SYNC_ID and its mapping. Through 2.2.9 only its date went up, as an EXDATE of the
 * series, which takes nothing off Proton (its clients show a single edit whatever the series' EXDATEs say), and the row's
 * DIRTY was cleared. 2.2.10 deletes such an edit as Proton web does (CancelledSingleEdits), but only from a dirty row, so
 * an edit cancelled before the update stayed on Proton, for the guests and on every other device, until it changed there.
 *
 * The repair hands those rows to the upload: live, clean, cancelled exception rows that are an event of their own on
 * Proton (a _SYNC_ID) and whose shared fingerprint differs from the one their mapping recorded at the last sync by their
 * STATUS alone ([cancelledOnPhone]): cancelled on this phone after that sync, and never sent. Proton's own cancelled
 * single edit matches its baseline and is left alone, and so is a row whose mapping records no baseline (last written
 * before 1.6.25), which no comparison can tell. Each is marked DIRTY ([mark], re-checked at the write), so the upload
 * deletes it as Proton web does: for the organiser the series' EXDATE first, then the edit; for a guest of a
 * Proton-to-Proton invitation `attendee_delete_single_edit` (GuestExclusions), which mails nobody, as a guest's deletion
 * never does. For the organiser the series' update for its date mails nobody, and the edit's own cancellation goes only
 * for an occurrence still to come (the owner's decision of 2026-12-19, "Email future ones"): its guests get it as for any
 * single edit deleted on the phone, with the cancellations switch on, one email for the occurrence. One that has passed
 * ([occurrencePassed]) goes up quietly, as a full re-sync's rows do: the deletion was made before the update, often long
 * ago, and nobody needs to hear of a past occurrence. Through the first build of this repair every row went quietly, so
 * guests kept an occurrence still to come that the organiser had cancelled ([stillWaiting] keeps the record of the rows
 * handed over while each waits).
 *
 * Pure but for the reads and writes below, so the rule is tested without a phone. Logs nothing by itself.
 */
internal object CancelledEditRepair {

    private const val CHUNK = 400

    /** The statuses a row may have had before a calendar app cancelled it: none, tentative, confirmed. */
    private val STATUSES_BEFORE: List<String?> = listOf(
        null, CalendarContract.Events.STATUS_TENTATIVE.toString(), CalendarContract.Events.STATUS_CONFIRMED.toString()
    )

    private val STATUS_INDEX = EventConflictGuard.SHARED_COLUMNS.indexOf(CalendarContract.Events.STATUS)

    /** Of the rows of [ids]: live, clean, cancelled exception rows that are an event of their own on Proton. */
    fun selection(ids: List<Long>): Pair<String, Array<String>> =
        "${CalendarContract.Events._ID} IN (${ids.joinToString(",") { "?" }}) AND " +
            "${CalendarContract.Events.ORIGINAL_ID} IS NOT NULL AND ${CalendarContract.Events.STATUS} = ? AND " +
            "${CalendarContract.Events.DELETED} = 0 AND ${CalendarContract.Events.DIRTY} = 0 AND " +
            "NOT (${CancelledExdates.NO_PROTON_EVENT_SQL})" to
            (ids.map { it.toString() } + CalendarContract.Events.STATUS_CANCELED.toString()).toTypedArray()

    /**
     * Whether a cancelled row's shared values [shared] (EventConflictGuard.SHARED_COLUMNS, as read) differ from [baseline],
     * the fingerprint its mapping recorded at the last sync, by its STATUS alone: with the STATUS it had before (none,
     * tentative or confirmed) the row is as last synced. Null baseline: not told.
     */
    fun cancelledOnPhone(shared: List<String?>, baseline: String?): Boolean {
        if (baseline == null || STATUS_INDEX !in shared.indices) return false
        if (shared[STATUS_INDEX]?.trim() != CalendarContract.Events.STATUS_CANCELED.toString()) return false
        if (EventConflictGuard.fingerprintOf(shared) == baseline) return false
        return STATUSES_BEFORE.any { before ->
            EventConflictGuard.fingerprintOf(shared.toMutableList().also { it[STATUS_INDEX] = before }) == baseline
        }
    }

    /**
     * The rows of [baselines] (by row, the fingerprint each one's mapping recorded) the repair takes: those [selection]
     * picks whose shared values tell they were cancelled on this phone ([cancelledOnPhone]). Throws when the provider
     * cannot be read (the repair then waits for the next sync).
     */
    fun candidates(q: ResyncFingerprint.Query, baselines: Map<Long, String>): List<Long> =
        baselines.keys.sorted().chunked(CHUNK).flatMap { chunk ->
            val (selection, args) = selection(chunk)
            ResyncFingerprint.readStates(q, selection, args)
                .filter { cancelledOnPhone(it.shared, baselines[it.id]) }
                .map { it.id }
        }

    /**
     * The selection [mark] writes with, its one argument the row's id: the row still live, clean and cancelled. On the
     * table's own uri: the provider ignores a selection given with a row's uri.
     */
    const val MARK_SELECTION = "${CalendarContract.Events._ID} = ? AND ${CalendarContract.Events.DELETED} = 0 AND " +
        "${CalendarContract.Events.DIRTY} = 0 AND ${CalendarContract.Events.STATUS} = ${CalendarContract.Events.STATUS_CANCELED}"

    /** Row [id] marked DIRTY as the sync adapter, only while it is still as read ([MARK_SELECTION]); true when written. */
    fun mark(provider: ContentProviderClient, account: Account, id: Long): Boolean =
        provider.update(
            SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account),
            ContentValues().apply { put(CalendarContract.Events.DIRTY, 1) },
            MARK_SELECTION, arrayOf(id.toString())
        ) > 0

    /**
     * Of the rows [ids] the repair handed over, those that still wait for the upload: live, cancelled and dirty. Null when
     * they cannot be read.
     */
    fun stillWaiting(provider: ContentProviderClient, ids: Set<Long>): Set<Long>? {
        val out = HashSet<Long>()
        try {
            for (chunk in ids.sorted().chunked(CHUNK)) {
                provider.query(
                    CalendarContract.Events.CONTENT_URI, arrayOf(CalendarContract.Events._ID),
                    "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }}) AND ${CalendarContract.Events.DELETED} = 0 AND " +
                        "${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.STATUS} = ?",
                    (chunk.map { it.toString() } + CalendarContract.Events.STATUS_CANCELED.toString()).toTypedArray(), null
                )?.use { c -> while (c.moveToNext()) out.add(c.getLong(0)) } ?: return null
            }
        } catch (e: Exception) {
            return null
        }
        return out
    }

    /** The record's row ids, from what the preferences hold (anything unreadable dropped). */
    fun parseIds(raw: Set<String>?): Set<Long> = raw.orEmpty().mapNotNullTo(HashSet()) { it.trim().toLongOrNull() }

    /** [ids] as the preferences hold them. */
    fun formatIds(ids: Set<Long>): Set<String> = ids.mapTo(HashSet()) { it.toString() }

    /**
     * Whether the occurrence of a single edit the repair handed over has passed at [nowMillis] (the owner's decision of
     * 2026-12-19, "Email future ones"): its guests hear of one still to come, by the occurrence's cancellation, and of
     * none that has passed. Its times are the row's own (the single edit's, where its guests have it): [dtStart], [dtEnd]
     * and [duration] as the provider holds them; its end is DTEND, else DTSTART plus DURATION, else DTSTART (an end before
     * the start counts as the start). A timed occurrence has passed when its end is before now. An all-day one
     * ([allDay]) is read as the provider reads it, on UTC's dates whatever its zone (CalendarInstancesHelper): it has passed
     * when its last day is before today in the phone's zone [zone], which for a one-day occurrence is its start's date, so
     * one of today still goes, as a timed one does until its end. Null when its start does not read.
     */
    fun occurrencePassed(dtStart: Long?, dtEnd: Long?, duration: String?, allDay: Boolean, nowMillis: Long, zone: ZoneId): Boolean? {
        val start = dtStart ?: return null
        val end = maxOf(start, dtEnd ?: duration?.let { RangeTrimPlanner.durationMillis(it) }?.let { start + it } ?: start)
        if (!allDay) return end < nowMillis
        // The provider's dates are UTC's: an end at a UTC midnight is the day before's end, an empty one the start's day.
        val lastDay = Instant.ofEpochMilli(if (end > start) end - 1 else start).atZone(ZoneOffset.UTC).toLocalDate()
        return lastDay < Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
    }

    /**
     * Whether the upload deletes a row the repair handed over quietly, its guests mailed nothing ([occurrencePassed]): by
     * its shared values [shared] (EventConflictGuard.SHARED_COLUMNS, as read; null when the row could not be read). A row
     * whose start does not read, or that could not be read, stays quiet, as every row the repair handed over was before
     * that decision: no email goes on a guess.
     */
    fun quiet(shared: List<String?>?, nowMillis: Long, zone: ZoneId): Boolean {
        val values = shared ?: return true
        return occurrencePassed(
            values.getOrNull(EventConflictGuard.COLUMN_DTSTART)?.trim()?.toLongOrNull(),
            values.getOrNull(EventConflictGuard.COLUMN_DTEND)?.trim()?.toLongOrNull(),
            values.getOrNull(EventConflictGuard.COLUMN_DURATION)?.takeIf { it.isNotBlank() },
            (values.getOrNull(EventConflictGuard.COLUMN_ALL_DAY)?.trim()?.toLongOrNull() ?: 0L) != 0L,
            nowMillis, zone
        ) ?: true
    }

    /**
     * The repair's log line, counts only: [found] rows taken, [marked] of them handed to the upload. Where cancellations are
     * sent, as each row's own deletion line says (CancelledSingleEdits.deletionLine): with the switch off, for a guest's
     * row and for a full re-sync's, nobody is mailed (as review finding R6-2 found of the row's line).
     */
    fun summary(found: Int, marked: Int): String =
        "Repair of single edits cancelled on this phone before 2.2.10: $found found, $marked handed to the upload, " +
            "which deletes them on Proton as its web does, mailing the guests of an occurrence still to come its " +
            "cancellation where cancellations are sent, and nobody else"
}
