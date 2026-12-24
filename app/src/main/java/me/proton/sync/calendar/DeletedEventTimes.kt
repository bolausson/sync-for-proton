package me.proton.sync.calendar

import java.time.ZoneId

/**
 * When an event deleted on this phone was to take place, for the cancellation its guests are mailed
 * (CalendarSyncAdapter.mailDeletionCancellations, [deletedEventCancellation]; 2.2.10, with review finding R9CAL-REV-1).
 *
 * As its guests have it: from the lines the event's mapping keeps of Proton's copy (cached_dtstart_line, cached_dtend_line,
 * cached_rrule), which the last download or upload of it left ([of]). The deleted row may hold other times. The download
 * writes none into it (CalendarMapper.withoutExpansion: with them the provider shows a deleted one-off event again), so a
 * meeting moved on Proton web before the deletion went up still has its old time there; and one moved on the phone and
 * deleted before a sync has a time no guest ever saw. The email's subject and text name the time, often all a guest has to
 * tell which meeting is off.
 *
 * The lines do not always say how long the event is: Proton's clients write no DTEND for an all-day event of one day and for
 * a timed one that ends as it starts (WebClients withoutRedundantDtEnd), and an imported event may keep its length in a
 * DURATION, which the mapping's lines do not hold. The mapping's record of the times last synced does (cached_times,
 * SyncedTimes). Until review finding R9FIX-REV-1 the deleted row's end stood for such a one that still starts where the row
 * does, so an event of two days that Proton web had cut to one was cancelled as one of two.
 * Pure, so it is tested without a device.
 */
internal data class DeletedEventTimes(
    val startMillis: Long,
    val endMillis: Long,
    val allDay: Boolean,
    /** The zone as the upload writes it (ICalUtils.normalizeTimezone). */
    val timezone: String,
    /** The RRULE line with its CRLF, "" for an event that does not repeat. */
    val rruleLine: String,
) {
    companion object {
        /** Whether Proton's copy of a deleted event, last changed at [changeTime], is newer than the one the phone last saw ([lastModified]; 2.2.13, B-126). */
        fun isNewer(changeTime: Long, lastModified: Long): Boolean = changeTime > 0 && changeTime > lastModified

        /**
         * The times the mapping's lines give ([dtStartLine], [dtEndLine], and [rrule] without its name), read with the phone's
         * rules, as the email writes them. Without a DTEND the event is as long as the last sync recorded ([record],
         * CalendarEventSyncEntity.cachedTimes, of the same version as the lines: a download into the deleted row records
         * Proton's times there although the row takes none, CalendarMapper.timesAsWritten).
         *
         * Lines that do not say when it starts (a mapping from before they were kept, a zone this phone does not know, text
         * that is no date, or a time without a zone, which Proton keeps for none of its own events) leave it to that record,
         * and without one to the deleted [row]'s own times. Without a record (an event last synced before 1.11.5) no DTEND
         * says no length (a day for an all-day event), but while the event still starts where the row does, the row's end
         * stands, as it may be such an import.
         */
        fun of(dtStartLine: String?, dtEndLine: String?, rrule: String?, row: DeletedEventTimes, record: String? = null): DeletedEventTimes {
            val synced = Synced.of(record, series = !rrule.isNullOrBlank())
            val start = IcalPropLine.parse(dtStartLine)?.takeIf { it.name == "DTSTART" }
            fun asRecorded(): DeletedEventTimes = if (synced == null) row else DeletedEventTimes(
                startMillis = synced.startMillis,
                endMillis = synced.startMillis + synced.length,
                allDay = if (start == null) row.allDay else start.param("VALUE").equals("DATE", ignoreCase = true),
                timezone = ICalUtils.normalizeTimezone(synced.timezone),
                rruleLine = if (start == null) row.rruleLine else rruleLineOf(rrule, synced.startMillis)
            )
            if (start == null || IcalTimeValues.single(start) is IcalTimeValue.Floating) return asRecorded()
            val end = IcalPropLine.parse(dtEndLine)?.takeIf { it.name == "DTEND" }
            // As a one-off event's, a series too: its first occurrence is the one the email names, by its start and its end.
            val lines = RawEventTimes(
                dtStart = start, dtEnd = end, duration = null, recurrenceId = null, rdate = null, exdates = emptyList(), hasRrule = false
            )
            val times = try {
                DownloadTimes.compute(lines, ZoneRulesLookup.PHONE, ZoneId.systemDefault())
            } catch (e: DownloadTimes.Unevaluable) {
                return asRecorded()
            }
            val startMillis = times.dtStart ?: return asRecorded()
            return DeletedEventTimes(
                startMillis = startMillis,
                endMillis = when {
                    end != null -> times.dtEnd ?: startMillis
                    synced != null -> startMillis + synced.length
                    startMillis == row.startMillis && times.allDay == row.allDay -> row.endMillis
                    else -> times.dtEnd ?: startMillis
                },
                allDay = times.allDay,
                timezone = ICalUtils.normalizeTimezone(times.eventTimezone ?: "UTC"),
                rruleLine = rruleLineOf(rrule, startMillis)
            )
        }

        /**
         * Whether a single edit is over at [nowMillis] by the times its guests have ([of]; [shared]: its row's own values,
         * EventConflictGuard.SHARED_COLUMNS, null where the row could not be read). One without any time counts as over: no email
         * goes on a guess (CancelledEditRepair.quiet).
         */
        fun over(dtStartLine: String?, dtEndLine: String?, record: String?, shared: List<String?>?, nowMillis: Long, zone: ZoneId): Boolean {
            fun number(column: Int) = shared?.getOrNull(column)?.trim()?.toLongOrNull()
            val start = number(EventConflictGuard.COLUMN_DTSTART)
            val length = shared?.getOrNull(EventConflictGuard.COLUMN_DURATION)?.takeIf { it.isNotBlank() }?.let { RangeTrimPlanner.durationMillis(it) }
            val row = DeletedEventTimes(
                start ?: NO_TIME, number(EventConflictGuard.COLUMN_DTEND) ?: ((start ?: NO_TIME) + (length ?: 0L)),
                (number(EventConflictGuard.COLUMN_ALL_DAY) ?: 0L) != 0L, "UTC", ""
            )
            val times = of(dtStartLine, dtEndLine, rrule = null, row = row, record = record)
            if (times.startMillis == NO_TIME) return true
            return CancelledEditRepair.occurrencePassed(times.startMillis, times.endMillis, null, times.allDay, nowMillis, zone) ?: true
        }

        private const val NO_TIME = Long.MIN_VALUE

        private fun rruleLineOf(rrule: String?, startMillis: Long): String =
            rrule?.trim()?.takeIf { it.isNotEmpty() }?.let { "RRULE:${ICalUtils.clampRrule(it, startMillis)}\r\n" }.orEmpty()
    }

    /** The times the last sync recorded of the event (SyncedTimes): its start and [length] in milliseconds, and its zone. */
    private class Synced(val startMillis: Long, val length: Long, val timezone: String) {
        companion object {
            /**
             * [record] read as the upload reads a row's end, its DTEND or DTSTART plus DURATION ([series]: the event repeats;
             * UploadTimes.endMillis). Null without a record, or for one that holds no start or neither of the two.
             */
            fun of(record: String?, series: Boolean): Synced? {
                val (start, end, duration, zone) = SyncedTimes.times(record) ?: return null
                val startMillis = start.toLongOrNull() ?: return null
                if (end.isEmpty() && duration.isEmpty()) return null
                val endMillis = UploadTimes.endMillis(startMillis, end.toLongOrNull() ?: 0L, duration.ifEmpty { null }, series)
                return Synced(startMillis, endMillis - startMillis, zone)
            }
        }
    }
}
