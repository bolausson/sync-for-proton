package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentResolver
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import me.proton.sync.FullResyncRecord
import me.proton.sync.SyncUtils
import me.proton.sync.db.daos.CalendarEventSyncDao

/**
 * The other side of B-016 (2.2.10): an event a calendar app saved in a shape the provider's clean-up of a sync adapter's
 * write leaves without a length is given its length as Android keeps it for its kind, before a write of this app's sync
 * adapter reaches the row. Two shapes:
 *  - a repeating event (RRULE or RDATE) saved with DTEND and no DURATION, which gets DURATION and no DTEND;
 *  - a one-off event or a single edit (neither RRULE nor RDATE) saved with DURATION and no DTEND, which gets DTEND and
 *    no DURATION.
 *
 * Android holds a series to DURATION and every other row to DTEND (CalendarContract), but checks that only for a sync
 * adapter. A plain insert or update validates the row (CalendarProvider2.validateEventData), which takes DTEND or DURATION
 * on any row; every insert or update of a sync adapter runs scrubEventData instead, which sets a series' DTEND to NULL,
 * and the DURATION of any other row without a DTEND to NULL (its one-off and its single-edit branch alike), computing the
 * other column in neither case. So the first write of this app to such a row took its length: the _SYNC_ID, UID and
 * DIRTY = 0 an upload writes back, a Local to Remote full re-sync's stamps and its DIRTY mark, a member's colour from
 * Proton, the debug fixtures. Its occurrences then showed with no length (an all-day series a single day, a one-off event
 * ending where it starts), a Local to Remote re-sync sent it with none, and as the row no longer held what its baseline
 * and its stamp had been taken from, it looked changed: a collision prompt for a change of Proton's, a prepared row sent
 * as an edit with its emails, a guest asked again. And the download's unchanged-skip never wrote it again.
 *
 * The length written is the row's own. A series gets DTEND minus DTSTART ([durationOf]) in the forms the download writes
 * and the upload reads (DownloadTimes.seriesSeconds, UploadTimes.endMillis): "P<seconds>S" timed, "P<days>D" all-day, the
 * form the provider keeps an all-day length in (CalendarProvider2.fixAllDayTime turns the download's seconds into days).
 * A one-off event or a single edit gets DTSTART plus its DURATION ([endOf]) as DTEND, as Android computed its end from the
 * two (calendarcommon2 Duration.addTo: exact seconds, a day 86400 of them) and as the upload sends it. In the same write the
 * other column is set to NULL, so the provider's clean-up finds nothing to change, then and at every later write. The
 * occurrences stay where they are and keep the row's length: Android expands a timed series by adding the same length to
 * each occurrence's start, the length it took from DTEND too while the row had no DURATION (CalendarInstancesHelper), and
 * the end the upload sends is the same either way, to the second (an all-day event's to the day). What the update also
 * corrects is what the provider computed from a series: an all-day series of more than one day had been shown a day long
 * (the expansion gives an all-day series without DURATION one day, whatever its DTEND says), a series saved with its end
 * before its start with occurrences ending before they start, a one-off event the provider expanded at its insert with no
 * DTEND with occurrences of no length, and the series' last date had been DTEND, the end of the first occurrence
 * (CalendarProvider2.calculateLastDate), which may have kept its later occurrences from some views; the provider computes
 * them again from the length.
 *
 * Only because the write carries the row's whole expansion set as read (EventExpansion, 2.2.10): DTSTART, RRULE, RDATE,
 * EXRULE, EXDATE, ALL_DAY, both zones and a single edit's links, each as read, NULL as NULL, with the new DTEND and
 * DURATION ([lengthWrite]). The provider expands a row again only from an update that carries DTSTART, and then from that
 * update's own values; the first build of this conversion wrote DTEND and DURATION alone, and on a Samsung Galaxy Note 10+
 * (Android 12) the rows were right while the instances every calendar app shows kept the lengths from before.
 *
 * A row an earlier version's write already left with neither DTEND nor DURATION gets back the length its mapping's time
 * record still holds ([restored], [passCalendars]): the record of an upload was taken before the upload's writes back, so
 * it holds the row as it went up. Without it the phone showed the event with no length for good, and its next upload (an
 * edit, a Local to Remote re-sync) sent Proton none either.
 *
 * Run as each calendar sync starts (with the restore) and again before its upload (CalendarSyncAdapter.convertSeriesLengths),
 * for the row an upload is about to read (CalendarSyncAdapter.readEventRow), before a Local to Remote full re-sync's stamps
 * and before its DIRTY mark (with the restore; SyncSettingsActivity.performFullResyncLocalToRemote), and before the writes
 * that run outside a sync (the collision prompt's "Keep Proton's", the debug fixtures). Each row is written only while it
 * still holds what was read, every column of the set it carries included ([recheck]), so a calendar app's edit made
 * meanwhile is never overwritten. A row whose full
 * re-sync stamp named it as it stood keeps that standing ([restamp]), and a mapping's baselines follow the row
 * ([rebaselined], [rebaseline]), so no unchanged row looks changed to the collision check (EventConflictGuard, whose
 * fingerprint covers DTEND and DURATION), the upload's time record (SyncedTimes) or a full re-sync (ResyncFingerprint).
 * Only the account's own rows; the write is the sync adapter's, so it marks nothing as changed and asks for no sync.
 *
 * A failure never stops a pass halfway with its writes unaccounted for ([Pass]): a row whose write throws is left as it
 * was for the next pass, the others are written, and the baselines of every row written follow it, also when a later step
 * failed (a row written is no longer at risk, so no later pass would come back to its baselines).
 *
 * The pure parts ([durationOf], [endOf], [lengthAtRisk], [converted], [restored], [rebaselined], [restamp], [recheck],
 * [lengthWrite], [Pass.summary]) are tested on the JVM; the rest reads and writes the phone's calendar and the mappings.
 */
internal object SeriesLengths {

    private const val DAY_MS = 86_400_000L

    /** Rows per read, as the app's other bulk passes chunk their ids. */
    private const val CHUNK = 400

    /** A series: RRULE or RDATE not empty, as CalendarProvider2.scrubEventData tells one (TextUtils.isEmpty). */
    private val SERIES_SQL: String =
        "((${Events.RRULE} IS NOT NULL AND ${Events.RRULE} != '') OR (${Events.RDATE} IS NOT NULL AND ${Events.RDATE} != ''))"

    /** No series: a one-off event, a single edit or a cancelled occurrence (the clean-up's two other branches). */
    private val SINGLE_SQL: String =
        "(${Events.RRULE} IS NULL OR ${Events.RRULE} = '') AND (${Events.RDATE} IS NULL OR ${Events.RDATE} = '')"

    private val NO_DURATION_SQL: String = "(${Events.DURATION} IS NULL OR ${Events.DURATION} = '')"

    /**
     * A series with no DURATION that is no changed occurrence of another series (ORIGINAL_SYNC_ID or ORIGINAL_INSTANCE_TIME
     * set): the provider's clean-up takes those links off at any write, which no length can prevent, so such a row is left
     * as it is. On the Events table's own columns, so it serves the read (the provider's view has them too) and an update's
     * selection, which the provider runs on that table.
     */
    private val SERIES_WITHOUT_LENGTH_SQL: String =
        "$SERIES_SQL AND $NO_DURATION_SQL AND " +
            "${Events.ORIGINAL_INSTANCE_TIME} IS NULL AND (${Events.ORIGINAL_SYNC_ID} IS NULL OR ${Events.ORIGINAL_SYNC_ID} = '')"

    /** A series the clean-up leaves without a length: one with a DTEND and no DURATION. */
    val SERIES_SHAPE_SQL: String = "$SERIES_WITHOUT_LENGTH_SQL AND ${Events.DTEND} IS NOT NULL"

    /** A one-off event or a single edit the clean-up leaves without a length: one with a DURATION and no DTEND. */
    val SINGLE_SHAPE_SQL: String =
        "$SINGLE_SQL AND ${Events.DURATION} IS NOT NULL AND ${Events.DURATION} != '' AND ${Events.DTEND} IS NULL"

    /** The rows the provider's clean-up of a sync adapter's write leaves without a length: either shape. */
    val SHAPE_SQL: String = "(($SERIES_SHAPE_SQL) OR ($SINGLE_SHAPE_SQL))"

    /** A series it already left so: no DTEND either ([restored]). */
    val SERIES_LOST_SQL: String = "$SERIES_WITHOUT_LENGTH_SQL AND ${Events.DTEND} IS NULL"

    /**
     * A one-off event or a single edit it already left so: neither DTEND nor DURATION ([restored]). Not a cancelled
     * occurrence: the download writes those of a series with DURATION, which the clean-up takes at once, and their length
     * shows nowhere; a pass would read every one of them at every sync for nothing.
     */
    val SINGLE_LOST_SQL: String =
        "$SINGLE_SQL AND $NO_DURATION_SQL AND ${Events.DTEND} IS NULL AND " +
            "(${Events.STATUS} IS NULL OR ${Events.STATUS} != ${Events.STATUS_CANCELED})"

    /** The rows it already left without a length: either kind. */
    val LOST_SQL: String = "(($SERIES_LOST_SQL) OR ($SINGLE_LOST_SQL))"

    /**
     * The DURATION that keeps the length of a series from [startMillis] to [endMillis], DTEND minus DTSTART: "P<seconds>S"
     * for a timed series, as the download writes one (DownloadTimes.seriesSeconds), and "P<days>D" for an all-day one, as
     * the provider stores one (CalendarProvider2.fixAllDayTime). Counted between whole seconds (whole days), so the end the
     * upload computes from it (UploadTimes.endMillis), which it writes to the second (to the day), is DTEND's own. Instants:
     * the zones the times are shown in and a clock change between them change nothing, as Android adds the same length to
     * every occurrence's start.
     *
     * A timed series' zero length is kept ("P0S", no length, as the row had), and an end before the start is no length
     * too: Android keeps a length without a sign ("P<n>S", "P<n>D"; AOSP's fixAllDayTime reads the digits between the P and
     * the S), this app never writes a negative one (DownloadTimes.seriesSeconds), Proton drops such an end (WebClients
     * icsSurgery/vevent.ts), the upload sends none for it (UploadTimes.endMillis), and the provider's own clean-up left such
     * a row with no length at its next write anyway. An all-day series lasts at least one day ("P1D" for an end on or
     * before its start): the length it had on the phone (the expansion gave an all-day series without DURATION one day),
     * the one Proton web shows for it and the shortest the download writes (DownloadTimes.seriesSeconds); "P0D" showed
     * each occurrence ending where it starts, which a view asking for the day by its times in a zone west of UTC misses.
     * The upload sends the same either way (no DTEND for an all-day event of a day or less). Pure.
     */
    fun durationOf(startMillis: Long, endMillis: Long, allDay: Boolean): String =
        if (allDay) {
            "P${maxOf(1L, Math.floorDiv(endMillis, DAY_MS) - Math.floorDiv(startMillis, DAY_MS))}D"
        } else {
            "P${maxOf(0L, Math.floorDiv(endMillis, 1000L) - Math.floorDiv(startMillis, 1000L))}S"
        }

    /**
     * The DTEND that keeps the length of a one-off event or a single edit from [startMillis] for [duration] (its DURATION
     * as stored): DTSTART plus that many seconds, read as the upload reads them (IcalDurations: a day 86400 seconds, as
     * calendarcommon2's Duration.addTo adds them, so a clock change in between changes nothing), and the upload's end is
     * the same either way (UploadTimes.endMillis). A zero length is kept (DTEND equal to DTSTART, as Android showed the
     * event), a negative one is no length (the upload sends none for it). An all-day event's end is that day's UTC midnight,
     * as the provider keeps every all-day DTEND (fixAllDayTime sets a part of a day back to midnight) and as the upload
     * sends it (the end's date). Null when [duration] is no value IcalDurations reads: such a row is left as it is. Pure.
     */
    fun endOf(startMillis: Long, duration: String?, allDay: Boolean): Long? {
        val seconds = IcalDurations.seconds(duration) ?: return null
        val end = startMillis + maxOf(0L, seconds) * 1000L
        return if (allDay) maxOf(startMillis, Math.floorDiv(end, DAY_MS) * DAY_MS) else end
    }

    /**
     * Whether a row with these values ([rrule], [rdate], [dtEnd] and [duration] as a cursor's getString gives them, null for
     * SQL NULL) is in a shape the provider's clean-up leaves without a length: a series with a DTEND and no DURATION, or a
     * one-off event or a single edit with a DURATION and no DTEND. A value counts when it is not empty, as the provider
     * counts it (TextUtils.isEmpty); a series' DTEND when it is a number, as the provider reads it (ContentValues.getAsLong);
     * another row's DTEND when it is not NULL, as the read and the update select it ([SINGLE_SHAPE_SQL]). Pure.
     */
    fun lengthAtRisk(rrule: String?, rdate: String?, dtEnd: String?, duration: String?): Boolean =
        if (isSeries(rrule, rdate)) {
            dtEnd?.toLongOrNull() != null && duration.isNullOrEmpty()
        } else {
            dtEnd == null && !duration.isNullOrEmpty()
        }

    /** [lengthAtRisk] of EventConflictGuard.SHARED_COLUMNS values as read. Pure. */
    fun lengthAtRisk(shared: List<String?>): Boolean = lengthAtRisk(
        shared[EventConflictGuard.COLUMN_RRULE], shared[EventConflictGuard.COLUMN_RDATE],
        shared[EventConflictGuard.COLUMN_DTEND], shared[EventConflictGuard.COLUMN_DURATION]
    )

    private fun isSeries(rrule: String?, rdate: String?) = !rrule.isNullOrEmpty() || !rdate.isNullOrEmpty()

    private fun isSeries(shared: List<String?>) = isSeries(shared[EventConflictGuard.COLUMN_RRULE], shared[EventConflictGuard.COLUMN_RDATE])

    private fun allDayOf(shared: List<String?>) = (shared[EventConflictGuard.COLUMN_ALL_DAY]?.toLongOrNull() ?: 0L) != 0L

    /**
     * [shared] (EventConflictGuard.SHARED_COLUMNS values as read) as the conversion leaves the row, everything else as it
     * was: a series with no DTEND and its length in DURATION ([durationOf]), a one-off event or a single edit with its end
     * in DTEND ([endOf]) and no DURATION; timed or all-day by its ALL_DAY. Null when the row is not at risk ([lengthAtRisk]),
     * or its start, its end or its length cannot be read. Pure.
     */
    fun converted(shared: List<String?>): List<String?>? {
        if (!lengthAtRisk(shared)) return null
        val start = shared[EventConflictGuard.COLUMN_DTSTART]?.toLongOrNull() ?: return null
        if (!isSeries(shared)) return withEnd(shared, endOf(start, shared[EventConflictGuard.COLUMN_DURATION], allDayOf(shared)) ?: return null)
        val end = shared[EventConflictGuard.COLUMN_DTEND]?.toLongOrNull() ?: return null
        return withLength(shared, durationOf(start, end, allDayOf(shared)))
    }

    /**
     * A row the provider's clean-up already left with neither DTEND nor DURATION ([shared] as read), and the length its
     * mapping's time record ([cachedTimes], SyncedTimes: the row's times as the last sync left them) still holds: the row as
     * that sync left it (for the baselines taken then) and the row with that length as Android keeps it for its kind. A
     * calendar app cannot leave a row so (the provider's validation wants DTEND or DURATION); a sync adapter's write did,
     * this app's before 2.2.10 among them, after an upload whose record holds the row as it went up. Only while the row
     * still starts at the recorded start, in the recorded zone, and the record has the shape the clean-up took: a series'
     * a DTEND and no DURATION (a download's record of a series has DURATION, or neither when the download itself left none,
     * which the re-time pass downloads again, EventRetimePlanner), another row's a DURATION and no DTEND (the download
     * writes such a row with DTEND). Null otherwise. Pure.
     */
    fun restored(shared: List<String?>, cachedTimes: String?): Pair<List<String?>, List<String?>>? {
        if (!shared[EventConflictGuard.COLUMN_DTEND].isNullOrEmpty() || !shared[EventConflictGuard.COLUMN_DURATION].isNullOrEmpty()) return null
        val (start, end, duration, zone) = SyncedTimes.times(cachedTimes) ?: return null
        if (start != shared[EventConflictGuard.COLUMN_DTSTART]?.trim().orEmpty()) return null
        if (zone != shared[EventConflictGuard.COLUMN_EVENT_TIMEZONE]?.trim().orEmpty()) return null
        val startMillis = start.toLongOrNull() ?: return null
        if (!isSeries(shared)) {
            if (end.isNotEmpty() || duration.isEmpty()) return null
            val endMillis = endOf(startMillis, duration, allDayOf(shared)) ?: return null
            return shared.toMutableList().also { it[EventConflictGuard.COLUMN_DURATION] = duration } to withEnd(shared, endMillis)
        }
        if (end.isEmpty() || duration.isNotEmpty()) return null
        val endMillis = end.toLongOrNull() ?: return null
        return shared.toMutableList().also { it[EventConflictGuard.COLUMN_DTEND] = end } to
            withLength(shared, durationOf(startMillis, endMillis, allDayOf(shared)))
    }

    private fun withLength(shared: List<String?>, duration: String): List<String?> = shared.toMutableList().also {
        it[EventConflictGuard.COLUMN_DTEND] = null
        it[EventConflictGuard.COLUMN_DURATION] = duration
    }

    private fun withEnd(shared: List<String?>, endMillis: Long): List<String?> = shared.toMutableList().also {
        it[EventConflictGuard.COLUMN_DTEND] = endMillis.toString()
        it[EventConflictGuard.COLUMN_DURATION] = null
    }

    /**
     * A mapping's baselines after its row went from [before] (the row as its baselines may name it: as read for a
     * conversion, as the last sync left it for a restore) to [after]: the collision check's fingerprint ([fingerprint],
     * EventConflictGuard.fingerprintOf) and the upload's time record ([cachedTimes], SyncedTimes.encode). Each that named
     * [before] becomes [after], so a row whose only change is its shape still reads as unchanged since the last sync; one
     * that differed (a change made on the phone, not sent yet) stays, so that change still shows. Null when neither changes.
     * Pure.
     */
    fun rebaselined(fingerprint: String?, cachedTimes: String?, before: List<String?>, after: List<String?>): Pair<String?, String?>? {
        val fp = if (fingerprint != null && fingerprint == EventConflictGuard.fingerprintOf(before)) {
            EventConflictGuard.fingerprintOf(after)
        } else fingerprint
        val times = if (cachedTimes != null && cachedTimes == SyncedTimes.encode(before)) SyncedTimes.encode(after) else cachedTimes
        return if (fp == fingerprint && times == cachedTimes) null else fp to times
    }

    /**
     * The stamp a row takes with its write from [current] (as read) to [after] (B-092): when its stamp ([stamp], the
     * STAMP_COLUMN as read) named the row as read, with [guests] (its guest rows, which the write leaves) and [deleted], the
     * same record with the fingerprint of the row as written, so a row still as a Local to Remote full re-sync prepared it
     * stays so and goes up as the re-sync's, with no emails. Null when it has no stamp, or one that no longer names it (a
     * change made since, which the write does not hide): the stamp is then left as it is. Pure.
     */
    fun restamp(
        stamp: String?,
        current: List<String?>,
        after: List<String?>,
        deleted: Boolean,
        guests: Collection<ResyncFingerprint.Guest>,
    ): String? {
        val (record, fingerprint) = FullResyncRecord.stampOf(stamp) ?: return null
        if (ResyncFingerprint.of(current, deleted, guests) != fingerprint) return null
        return FullResyncRecord.stamp(record, ResyncFingerprint.of(after, deleted, guests))
    }

    /**
     * The selection of the update of row [id] as it was read ([row]: its expansion set, EventExpansion.rowOf; [stamp]): only
     * while the row still holds every column of the set the write carries as read (EventExpansion.checkedColumns and
     * recheck: the start, the end or the length, or neither for a restore, the all-day flag, the rule, the dates, the zones,
     * a single edit's links, and DELETED as read, as a deleted row takes the length alone, EventExpansion.written),
     * still is what the write is for ([SERIES_SHAPE_SQL], [SINGLE_SHAPE_SQL], [SERIES_LOST_SQL], [SINGLE_LOST_SQL]: a
     * series still a series, a one-off event still none), and, when the update writes its stamp too ([withStamp]), still
     * has the stamp it was read with. A calendar app's write between the read and the update, or a stamp written meanwhile,
     * is so never overwritten with a value or a stamp from before it: the update then changes nothing, and the next pass
     * reads the row again. Through the Events directory, which honours a selection (an Events/<id> URI refuses one). Pure.
     */
    fun recheck(id: Long, row: Map<String, String?>, stamp: String?, withStamp: Boolean): Pair<String, Array<String>> {
        val end = row[Events.DTEND]
        val duration = row[Events.DURATION]?.takeIf { it.isNotEmpty() }
        val shape = when {
            isSeries(row[Events.RRULE], row[Events.RDATE]) -> if (end != null) SERIES_SHAPE_SQL else SERIES_LOST_SQL
            duration != null -> SINGLE_SHAPE_SQL
            else -> SINGLE_LOST_SQL
        }
        val (set, setArgs) = EventExpansion.recheck(row, EventExpansion.checkedColumns(row))
        val selection = "${Events._ID} = ? AND $set AND $shape" +
            (if (withStamp) " AND ${ResyncFingerprint.STAMP_COLUMN} = ?" else "")
        val args = listOf(id.toString()) + setArgs + listOfNotNull(if (withStamp) stamp.orEmpty() else null)
        return selection to args.toTypedArray()
    }

    /**
     * What the write of a row's length carries (EventExpansion.written): the new DTEND and DURATION of [after] (the row as
     * the conversion or the restore leaves it), and every other column of the row's expansion set as read ([row],
     * EventExpansion.rowOf), so the provider expands its occurrences again with the length. Null when one of those was
     * read as a BLOB: the row is then left as it is. Pure.
     */
    fun lengthWrite(row: Map<String, String?>, after: List<String?>): Map<String, Any?>? = EventExpansion.written(
        row,
        mapOf(
            Events.DTEND to after[EventConflictGuard.COLUMN_DTEND]?.toLongOrNull(),
            Events.DURATION to after[EventConflictGuard.COLUMN_DURATION],
        )
    )

    /**
     * One row given its length: its id, the row as its baselines may name it ([before]: as read for a conversion, as the
     * last sync left it for a restore) and as written ([after]); [restoredLength] for a length a write had taken already.
     * [baselinesFollow] is false for a one-off event's or a single edit's restore: an upload before 2.2.10 sent that event's
     * end as the epoch (UploadTimes.endMillis read its empty DTEND as 0), so a record taken then names no end Proton holds,
     * and the end must not read as untouched since then (Proton's own text, the epoch's, would go up again for it,
     * UploadTimes.plan): its next upload sends the phone's end. A record of 2.2.10's (a conversion that failed before the
     * upload, which sent DTSTART plus the DURATION) names Proton's end, and the phone's text of it is the same instant. A
     * series' upload always sent its DTEND, so its baselines follow.
     */
    class Converted(
        val id: Long,
        val before: List<String?>,
        val after: List<String?>,
        val restoredLength: Boolean = false,
        val baselinesFollow: Boolean = true,
    ) {
        /** A series given its length in DURATION; else a one-off event or a single edit given its end in DTEND. */
        val series: Boolean get() = SeriesLengths.isSeries(after)

        /** The id only: the shared values are the event's title, notes and place among the rest (B-117). */
        override fun toString(): String = "Converted(id=$id, restoredLength=$restoredLength)"
    }

    /**
     * What one pass did: the rows it wrote ([written]), those whose write threw and were left as they were for the next pass
     * ([failed]), how many mappings' baselines followed their row ([rebaselined]), and the first failure ([failure]): of a
     * read, which ends the pass there (the rows written before stay so, their baselines followed), of a row's write or of a
     * mapping's. Never thrown by a pass: a sync logs it and goes on, a Local to Remote preparation stops on it before its
     * stamps.
     */
    class Pass(
        val written: List<Converted>,
        val failed: List<Long>,
        val rebaselined: Int,
        val failure: Exception?,
    ) {
        /** Whether there is anything to log. */
        val eventful: Boolean get() = written.isNotEmpty() || failed.isNotEmpty() || failure != null

        /** The log line's account of it: counts and row ids, and a failure's class; never a value of a row. Pure. */
        fun summary(): String {
            val restored = written.filter { it.restoredLength }
            val series = written.filter { !it.restoredLength && it.series }
            val single = written.filter { !it.restoredLength && !it.series }
            fun ids(rows: List<Long>) = rows.joinToString(",")
            return "${series.size} repeating event(s) saved with an end time and no length keep it in DURATION (no DTEND): " +
                "rows ${ids(series.map { it.id })}; ${single.size} one-off event(s) or single edit(s) saved with a length and no " +
                "end time keep it as DTEND (no DURATION): rows ${ids(single.map { it.id })}; ${restored.size} given back the " +
                "length an earlier write took, as their last upload recorded it: rows ${ids(restored.map { it.id })}; " +
                "${failed.size} not written, left for the next pass: rows ${ids(failed)}; $rebaselined mapping baseline(s) " +
                "kept in step" + (failure?.let { "; failed: ${it.javaClass.simpleName}" } ?: "")
        }

        override fun toString(): String = "Pass(${summary()})"
    }

    /**
     * The account's pass: every row at risk ([SHAPE_SQL]) of the calendars [calIds], live rows and deleted ones whose
     * deletion waits to go up (a Local to Remote full re-sync stamps those too), converted as the sync adapter of [account];
     * every row of them already left without a length ([LOST_SQL]) whose mapping's time record still holds it ([restored];
     * the records through [dao]) given it back; and the mappings' baselines of the rows written kept in step ([rebaseline]).
     * Never throws ([Pass]).
     */
    suspend fun passCalendars(provider: ContentProviderClient, account: Account, dao: CalendarEventSyncDao, calIds: List<Long>): Pass {
        val done = Written()
        try {
            if (calIds.isNotEmpty()) {
                val args = calIds.map { it.toString() }.toTypedArray()
                val q = ResyncFingerprint.queryOf(provider)
                // The lost rows first: a failed read then leaves the calendars as they were.
                val lost = ResyncFingerprint.readStates(q, inCalendars(calIds, LOST_SQL), args)
                write(provider, account, q, ResyncFingerprint.readStates(q, inCalendars(calIds, SHAPE_SQL), args).mapNotNull(::conversion), done)
                if (lost.isNotEmpty()) {
                    val records = records(dao, account.name, lost.map { it.id })
                    write(provider, account, q, lost.mapNotNull { restoration(it, records[it.id]) }, done)
                }
            }
        } catch (e: Exception) {
            done.fail(e)
        }
        return done.finish(dao, account.name)
    }

    /**
     * Rows [ids] alone (the row an upload is about to read): those of them at risk ([SHAPE_SQL]) converted as the sync
     * adapter of [account], and the mappings' baselines of the rows written kept in step through [dao]. No restore: the
     * passes of the account give that. Never throws ([Pass]).
     */
    suspend fun passRows(provider: ContentProviderClient, account: Account, dao: CalendarEventSyncDao, ids: Collection<Long>): Pass =
        convertRows(provider, account, ids).finish(dao, account.name)

    /**
     * [passRows] without the mappings: for a write outside a sync whose own work, or the download it asks for, takes the
     * row's baselines again. Never throws ([Pass]).
     */
    fun passRows(provider: ContentProviderClient, account: Account, ids: Collection<Long>): Pass = convertRows(provider, account, ids).pass(0)

    /** [passRows] without the mappings through a client of [resolver]'s calendar provider. Never throws ([Pass]). */
    fun passRows(resolver: ContentResolver, account: Account, ids: Collection<Long>): Pass {
        if (ids.isEmpty()) return Written().pass(0)
        val client = try {
            resolver.acquireContentProviderClient(CalendarContract.AUTHORITY)
        } catch (e: Exception) {
            return Written().also { it.fail(e) }.pass(0)
        } ?: return Written().also { it.fail(IllegalStateException("no calendar provider")) }.pass(0)
        val done = try {
            client.use { convertRows(it, account, ids) }
        } catch (e: Exception) {
            Written().also { it.fail(e) }
        }
        return done.pass(0)
    }

    /** Rows [ids] at risk, converted; a read's failure recorded. */
    private fun convertRows(provider: ContentProviderClient, account: Account, ids: Collection<Long>): Written {
        val done = Written()
        try {
            val q = ResyncFingerprint.queryOf(provider)
            val states = ids.distinct().chunked(CHUNK).flatMap { chunk ->
                ResyncFingerprint.readStates(
                    q,
                    "${Events._ID} IN (${chunk.joinToString(",") { "?" }}) AND $SHAPE_SQL",
                    chunk.map { it.toString() }.toTypedArray()
                )
            }
            write(provider, account, q, states.mapNotNull(::conversion), done)
        } catch (e: Exception) {
            done.fail(e)
        }
        return done
    }

    /** The time records of the mappings of rows [ids] of [accountName] (cached_times), by row id, for a restore. */
    private suspend fun records(dao: CalendarEventSyncDao, accountName: String, ids: Collection<Long>): Map<Long, String?> {
        val out = HashMap<Long, String?>()
        for (chunk in ids.distinct().chunked(CHUNK)) {
            for (m in dao.getByAndroidIds(accountName, chunk)) m.androidEventId?.let { out[it] = m.cachedTimes }
        }
        return out
    }

    /**
     * The mappings of the rows [converted] gave their length (those whose baselines follow, [Converted.baselinesFollow])
     * kept in step ([rebaselined]): each baseline that named the row as it stood names the row as it stands now. Each
     * chunk's read and each mapping's write on its own, so one that fails leaves the others to follow their rows. Returns
     * how many mappings changed, and the first failure.
     */
    suspend fun rebaseline(dao: CalendarEventSyncDao, accountName: String, converted: List<Converted>): Pair<Int, Exception?> {
        val byRow = converted.filter { it.baselinesFollow }.associateBy { it.id }
        var changed = 0
        var failure: Exception? = null
        for (chunk in byRow.keys.chunked(CHUNK)) {
            val mappings = try {
                dao.getByAndroidIds(accountName, chunk)
            } catch (e: Exception) {
                failure = failure ?: e
                continue
            }
            for (m in mappings) {
                val c = byRow[m.androidEventId] ?: continue
                val (fingerprint, times) = rebaselined(m.sharedFingerprint, m.cachedTimes, c.before, c.after) ?: continue
                try {
                    dao.setBaseline(accountName, m.protonEventId, fingerprint, times)
                    changed++
                } catch (e: Exception) {
                    failure = failure ?: e
                }
            }
        }
        return changed to failure
    }

    /** One row's write: [state] as read, [before] as its baselines may name it, [after] as written. */
    private class Plan(
        val state: ResyncFingerprint.RowState,
        val before: List<String?>,
        val after: List<String?>,
        val restoredLength: Boolean,
        val baselinesFollow: Boolean,
    )

    /** The conversion of a row read at risk ([converted]), or null. */
    private fun conversion(s: ResyncFingerprint.RowState): Plan? =
        converted(s.shared)?.let { Plan(s, s.shared, it, restoredLength = false, baselinesFollow = true) }

    /** The restore of a row read without a length whose mapping's time record is [record] ([restored]), or null. */
    private fun restoration(s: ResyncFingerprint.RowState, record: String?): Plan? =
        restored(s.shared, record)?.let { (asSynced, after) -> Plan(s, asSynced, after, restoredLength = true, baselinesFollow = isSeries(s.shared)) }

    /** What a pass wrote so far, the rows whose write threw and its first failure. */
    private class Written {
        val rows = ArrayList<Converted>()
        val failed = ArrayList<Long>()
        var failure: Exception? = null

        fun fail(e: Exception) {
            if (failure == null) failure = e
        }

        fun pass(rebaselined: Int) = Pass(rows, failed, rebaselined, failure)

        /** The baselines of every row written follow it, whatever failed before: then the pass. */
        suspend fun finish(dao: CalendarEventSyncDao, accountName: String): Pass {
            if (rows.isEmpty()) return pass(0)
            val (changed, rebaselineFailure) = SeriesLengths.rebaseline(dao, accountName, rows)
            rebaselineFailure?.let { fail(it) }
            return pass(changed)
        }
    }

    private fun inCalendars(calIds: List<Long>, shape: String) = "${Events.CALENDAR_ID} IN (${calIds.joinToString(",") { "?" }}) AND $shape"

    /**
     * Each of [plans] written as the sync adapter of [account] into [done]: the new length in DTEND or DURATION and the other
     * column NULL in one update that carries the row's whole expansion set as read ([lengthWrite]), with the stamp that keeps
     * a prepared row as prepared ([restamp]), only while the row still holds what was read ([recheck]). A row gone since the
     * read, or with a BLOB in the set, is left as it is; a row whose write throws is left as it was ([Written.failed]) and the
     * next one is written. Throws only when the rows' sets or the guests of the stamped rows cannot be read, before any
     * write.
     */
    private fun write(provider: ContentProviderClient, account: Account, q: ResyncFingerprint.Query, plans: List<Plan>, done: Written) {
        if (plans.isEmpty()) return
        // Each row's whole expansion set, which its write carries (EventExpansion): the provider expands a row again only from
        // an update that carries DTSTART, and then from that update's own values.
        val sets = EventExpansion.read(q, plans.map { it.state.id })
        // The guests only of the rows a full re-sync stamped: its fingerprint covers them, and the write leaves them.
        val stamped = plans.filter { FullResyncRecord.stampOf(it.state.stamp) != null }.map { it.state.id }
        val guests = if (stamped.isEmpty()) emptyMap() else ResyncFingerprint.readGuests(q, stamped)
        val uri = SyncUtils.asCallerSyncAdapter(Events.CONTENT_URI, account)
        for (p in plans) {
            val s = p.state
            val row = sets[s.id]?.let { EventExpansion.rowOf(s.shared, it) } ?: continue
            val carried = lengthWrite(row, p.after) ?: continue
            val stamp = restamp(s.stamp, s.shared, p.after, s.deleted, guests[s.id].orEmpty())
            val values = EventExpansion.contentValues(carried).apply {
                if (stamp != null) put(ResyncFingerprint.STAMP_COLUMN, stamp)
            }
            val (selection, args) = recheck(s.id, row, s.stamp, withStamp = stamp != null)
            try {
                if (provider.update(uri, values, selection, args) > 0) {
                    done.rows.add(Converted(s.id, p.before, p.after, p.restoredLength, p.baselinesFollow))
                }
            } catch (e: Exception) {
                done.failed.add(s.id)
                done.fail(e)
            }
        }
    }
}
