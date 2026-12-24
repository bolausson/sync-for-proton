package me.proton.sync.calendar

import android.accounts.Account
import android.content.ContentProviderClient
import android.content.ContentValues
import android.provider.CalendarContract
import me.proton.sync.SyncUtils

/**
 * A guest's own deletion of one occurrence of a repeating event it was invited to (2.2.10, the owner's decision of
 * 2026-12-19: "Fix in 2.2.10"). Until then such a deletion never reached Proton and did not last on the phone either: the
 * upload sent the series' answer again (uploadAttendeeRsvp, the only thing a guest's copy sends), wrote the exclusion into
 * the series row and cleared the cancelled row, which then looked like one of the download's placeholders; at the
 * organiser's next change the download purged that row (CD-5) and emptied the EXDATE column (B-036), and the occurrence
 * showed again.
 *
 * What Proton keeps of such a deletion (WebClients, read 2026-12-19):
 *  - A plain occurrence (no event of its own on Proton): nothing. Proton web offers a guest only "delete all events in this
 *    series" for it (getDeleteEventActions: canOnlyDeleteAll for an invitation that is not a single edit, the type every
 *    attendee's delete gets, EventPopover), which removes the guest's copy and declines; Proton's Android calendar the same
 *    (HandleDeleteUseCase.handleDeleteAsAttendee: a recurring event goes as ALL_EVENTS). There is no request that excludes
 *    one occurrence from a guest's copy, so nothing goes up for it: the phone keeps the deletion itself. The cancelled row
 *    is marked as the guest's own ([MARK_COLUMN], a sync-adapter column calendar apps cannot write), the download keeps
 *    the marked rows and their dates in the series' EXDATE column ([merged]) while it still drops what the organiser's
 *    copy no longer excludes (the unmarked placeholders), and the series' answer is not sent again: a deletion is no answer.
 *  - A single edit (an occurrence the organiser changed, an event of its own) of a Proton-to-Proton invitation: Proton web
 *    deletes it with PUT calendar/v1/{calendarId}/events/{singleEditId}/attendee_delete_single_edit, whose body is the
 *    series' signed calendar card (Type 2, CalendarEventContent) with the occurrence's EXDATE added ([attendeeCard];
 *    getAttendeeDeleteSingleEditPayload, veventHelper.getCalendarSignedPartWithExdate, deleteSingleRecurrence), signed with
 *    the calendar member's address key. Proton deletes the single edit itself and answers with the series; the phone keeps
 *    the exclusion marked as well. Type 2 is signed cleartext: no session key. For any other invitation web deletes the
 *    single edit through events/sync and excludes nothing, which the upload of a deleted row already does; a single edit
 *    cancelled on the phone stays cancelled there.
 *
 * How Proton web shows the guest's copy afterwards (deserialize.readCalendarEvent): the shared cards, then the calendar's,
 * each property of a later card replacing an earlier one's, so the guest's own calendar card's EXDATE list stands for the
 * organiser's when it has one. This app merges every card's lines (CalendarDecryptor.mergeParts), so it hides the union:
 * the same occurrences as web, and also one the organiser excluded after the guest's card was written.
 *
 * The same flow for the organiser, found in the review of this work and in the review of B-119: a single edit this account
 * organises that a calendar app of AOSP's family cancels on the phone (STATUS_CANCELED on its row) only added its date to
 * the series' EXDATE, and the single edit stayed on Proton. It goes as Proton web deletes it now, its series' update first
 * and then its deletion as a deleted row's (CancelledSingleEdits, CalendarSyncAdapter.sendCancelledSingleEdits).
 *
 * Pure parts here, unit-tested; the provider reads and writes at the end, CalendarSyncAdapter calls them.
 */
internal object GuestExclusions {

    /**
     * Whether a new exception row stays on the phone alone (CalendarSyncAdapter.keepGuestsDate, 2.2.13): its series' record says that somebody else
     * organises it ([seriesOrganizer], the mapping's IsOrganizer, 0). Not known (null): it goes up as before, but for one left behind by an
     * invitation that is gone from Proton by now, and its record with it ([strangersLeftover]).
     */
    fun isOnlyOnPhone(seriesOrganizer: Int?, strangersLeftover: Boolean = false): Boolean = seriesOrganizer == 0 || seriesOrganizer == null && strangersLeftover

    /** The sync-adapter column marking a cancelled occurrence row as this account's own exclusion of a guest's series. */
    const val MARK_COLUMN: String = CalendarContract.Events.SYNC_DATA9

    /** Its value. */
    const val MARK: String = "guest_exclusion"

    /** Whether a mapping's cached IsOrganizer says the event is a copy this account was invited to (Proton's IsOrganizer 0). */
    fun isGuestCopy(cachedIsOrganizer: Int?): Boolean = cachedIsOrganizer == 0

    /**
     * Whether an event is a single edit (an occurrence of a series that is an event of its own on Proton, with a
     * RECURRENCE-ID): told by its row first, an exception row ([originalId], ORIGINAL_ID; [originalSyncId],
     * ORIGINAL_SYNC_ID), then by its mapping's [cachedRecurrenceId], which also marks one the download could not link to its
     * series (a row with neither). Through the review of round 7 (finding F3) the mapping alone told it: it records the
     * RECURRENCE-ID only since 1.6.13, written when a download or an upload rewrites the event, so a single edit last
     * synced before that and unchanged since took a plain event's way (its deletion's, its guests' cancellation's).
     */
    fun isSingleEdit(originalId: Long?, originalSyncId: String?, cachedRecurrenceId: String?): Boolean =
        originalId != null || !originalSyncId.isNullOrBlank() || !cachedRecurrenceId.isNullOrBlank()

    /** Whether a single edit ([singleEdit], [isSingleEdit]) is one of an event this account was invited to. */
    fun isGuestSingleEdit(cachedIsOrganizer: Int?, singleEdit: Boolean): Boolean = isGuestCopy(cachedIsOrganizer) && singleEdit

    /**
     * Whether a deleted event's record says too little for the way of its deletion, so Proton's copy is read first
     * (CalendarSyncAdapter.deletedRowMapping, 2.2.10): [organizer], its cached IsOrganizer; [singleEdit], [isSingleEdit];
     * [recurrenceIdRecorded] and [baselineRecorded], whether it records a RECURRENCE-ID and the shared baseline; [mayMail],
     * whether its deletion may mail its guests a cancellation, asked only where that decides.
     *  - IsOrganizer not recorded (a record from before 1.3.83): for a single edit, whose way depends on it (an
     *    invitation's goes as Proton web deletes it for a guest), and where the cancellation may go (only for this
     *    account's own event).
     *  - This account's own event that is no single edit by its row, in a record that records neither a RECURRENCE-ID nor
     *    the baseline (last written before 1.6.25, so possibly before 1.6.13, whose missing RECURRENCE-ID says nothing):
     *    where the cancellation may go. A single edit the download could not link to its series (its row has neither
     *    ORIGINAL_ID nor ORIGINAL_SYNC_ID) is told only by Proton's copy then, and its cancellation must never name the
     *    series' UID alone, which cancels the whole series for its guests (CalendarSyncAdapter.mailDeletionCancellations;
     *    review finding F3 of round 7, the case its skeptic found).
     */
    fun deletionReadsCopy(
        organizer: Int?,
        singleEdit: Boolean,
        recurrenceIdRecorded: Boolean,
        baselineRecorded: Boolean,
        mayMail: () -> Boolean
    ): Boolean = when {
        organizer == null -> singleEdit || mayMail()
        organizer == 1 && !singleEdit && !recurrenceIdRecorded && !baselineRecorded -> mayMail()
        else -> false
    }

    /**
     * One cancelled occurrence row of a series that waits for the upload (DIRTY): its row, the occurrence's start
     * (ORIGINAL_INSTANCE_TIME), ORIGINAL_ALL_DAY, its _SYNC_ID (a single edit's Proton id, null for a plain occurrence) and
     * whether it is marked already.
     */
    data class Pending(val id: Long, val instance: Long, val allDay: Boolean, val syncId: String?, val marked: Boolean) {
        val onProton: Boolean get() = !syncId.isNullOrBlank()
    }

    /** The values of an EXDATE column, trimmed, without the empty ones. */
    fun values(column: String?): List<String> = column.orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * The plain pending rows (no event of their own on Proton) that are the guest's own exclusions: every one marked
     * already, and each one whose occurrence the series' EXDATE column does not exclude ([held], [instantsOf] the column).
     * A pending row the column excludes is a placeholder of one of Proton's exclusions that the phone marked as changed
     * (Samsung's provider marks the rows the download inserts, a Local to Remote full re-sync marks every row): the calendar
     * apps never write the series' column when they delete an occurrence, they add the cancelled row. Such a row is only
     * settled, so it stays a placeholder and goes when the organiser's copy no longer excludes it.
     */
    fun ownOf(pending: List<Pending>, held: Set<Long>): List<Pending> =
        pending.filter { !it.onProton && (it.marked || it.instance !in held) }

    /**
     * The occurrence starts an EXDATE column's values name, as Android keeps them, which is how the download computes the
     * placeholders' ORIGINAL_INSTANCE_TIME (DownloadTimes: exdateColumn and exdateInstants): a date's UTC midnight (an
     * all-day occurrence), a UTC time, or a local time read in the series' [zone] (the form the download and the write-back
     * write; a zone java.time does not know reads it as UTC). A wall time that occurs twice (a fall-back overlap) takes the
     * later instant, as the provider expands a series (LocalTimes.toInstant with providerExpands; through the review of
     * 2.2.10 the earlier one, so an organiser's exclusion on such a date did not count as held). For an all-day series
     * ([allDay]) every value names the UTC midnight of the date written in it, as DownloadTimes keeps an all-day series'
     * exclusions. A value that is none of these is left out.
     */
    fun instantsOf(column: String?, zone: String, allDay: Boolean = false): Set<Long> {
        val rules = (try { java.time.ZoneId.of(zone) } catch (_: Exception) { java.time.ZoneOffset.UTC }).rules
        val out = HashSet<Long>()
        for (value in values(column)) {
            try {
                when {
                    Regex("\\d{8}").matches(value) || (allDay && Regex("\\d{8}T\\d{6}Z?").matches(value)) ->
                        out.add(java.time.LocalDate.parse(value.take(8), java.time.format.DateTimeFormatter.BASIC_ISO_DATE).atStartOfDay(java.time.ZoneOffset.UTC).toInstant().toEpochMilli())
                    Regex("\\d{8}T\\d{6}Z").matches(value) ->
                        out.add(java.time.LocalDateTime.parse(value.dropLast(1), LOCAL).toInstant(java.time.ZoneOffset.UTC).toEpochMilli())
                    Regex("\\d{8}T\\d{6}").matches(value) ->
                        out.add(LocalTimes.toInstant(java.time.LocalDateTime.parse(value, LOCAL), rules, providerExpands = true).toEpochMilli())
                }
            } catch (_: Exception) {
                // An impossible date: it names no occurrence.
            }
        }
        return out
    }

    private val LOCAL: java.time.format.DateTimeFormatter = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

    /** [column] with each of [added] it lacks appended, in order, or null when it lacks none: nothing to write. */
    fun columnWith(column: String?, added: Collection<String>): String? {
        val out = LinkedHashSet(values(column))
        val before = out.size
        for (value in added) value.trim().takeIf { it.isNotEmpty() }?.let { out.add(it) }
        return if (out.size > before) out.joinToString(",") else null
    }

    /**
     * The EXDATE column a download writes over a guest's series that has exclusions of its own ([kept]): [written], what
     * Proton's copy gives (null when it holds none, or proves none: ClearedFields emptied it), with the kept ones added.
     * Null for no value at all.
     */
    fun merged(written: String?, kept: Collection<String>): String? =
        LinkedHashSet(values(written) + kept.map { it.trim() }.filter { it.isNotEmpty() }).takeIf { it.isNotEmpty() }?.joinToString(",")

    /**
     * [column] (a series' EXDATE column as read) without its values that name one of [stale], marked rows that name no
     * occurrence of the series as the download writes it any more (CalendarSyncAdapter.staleGuestExclusions; review finding
     * CAL-DL-3): each value that reads as one of their starts in [zone] and [allDay] (the row's zone and flag as read, which
     * an earlier download wrote them in; [instantsOf]), or that is the text the download writes for one in that zone
     * (exdateValueFor, the UTC form for a zone java.time does not know), so the later wall time of a fall-back overlap goes
     * too. Such a value names no occurrence of the series as written, whoever wrote it. [column] itself when none goes, null
     * when none is left. Pure.
     */
    fun columnWithout(column: String?, stale: Collection<Kept>, zone: String, allDay: Boolean): String? {
        if (column == null || stale.isEmpty()) return column
        val instants = stale.mapTo(HashSet()) { it.instance }
        val texts = stale.mapTo(HashSet()) { k ->
            try {
                exdateValueFor(k.instance, k.allDay, zone)
            } catch (_: Exception) {
                exdateValueFor(k.instance, k.allDay, "UTC")
            }
        }
        val all = values(column)
        val left = all.filter { v -> v !in texts && instantsOf(v, zone, allDay).none { it in instants } }
        if (left.size == all.size) return column
        return left.takeIf { it.isNotEmpty() }?.joinToString(",")
    }

    // ---- The deletion of a single edit, as Proton web sends it ----

    /**
     * The series' calendar card that deletes one of its single edits for a guest, as Proton web builds it
     * (getAttendeeDeleteSingleEditPayload: veventHelper.getCalendarSignedPartWithExdate over deleteSingleRecurrence of the
     * series): UID ([uid], the series' own), DTSTAMP, EXDATE, STATUS and TRANSP of the series as web reads it, the shared
     * signed card ([sharedSigned]) first and then the calendar's ([calendarSigned]), each property of the later card
     * replacing the earlier's (readCalendarEvent), with the occurrence that started at [instance] excluded in the form of
     * the series' DTSTART (exdate.toExdate: a date, a local time with its TZID, or UTC) unless an EXDATE holds it already.
     * Lines are unfolded; [now] stands in for a DTSTAMP neither card has. Null when the shared card holds no DTSTART.
     */
    fun attendeeCard(prodIdLine: String, uid: String, sharedSigned: String?, calendarSigned: String?, instance: Long, now: String): String? {
        val shared = eventLines(sharedSigned)
        val calendar = eventLines(calendarSigned)
        val dtStart = shared.firstOrNull { nameOf(it) == "DTSTART" } ?: return null
        fun pick(name: String): List<String> = calendar.filter { nameOf(it) == name }.ifEmpty { shared.filter { nameOf(it) == name } }
        val exdates = pick("EXDATE")
        val excluded = exdateLineFor(dtStart, instance)
        val value = excluded.substringAfter(':')
        val held = exdates.any { line -> line.substringAfter(':').split(',').any { it.trim() == value } }
        val cr = "\r\n"
        return buildString {
            append("BEGIN:VCALENDAR").append(cr).append(prodIdLine).append(cr).append("VERSION:2.0").append(cr)
            append("BEGIN:VEVENT").append(cr)
            append("UID:").append(uid).append(cr)
            append(pick("DTSTAMP").firstOrNull() ?: "DTSTAMP:$now").append(cr)
            for (line in exdates) append(line).append(cr)
            if (!held) append(excluded).append(cr)
            pick("STATUS").firstOrNull()?.let { append(it).append(cr) }
            pick("TRANSP").firstOrNull()?.let { append(it).append(cr) }
            append("END:VEVENT").append(cr).append("END:VCALENDAR")
        }
    }

    /**
     * The EXDATE line that excludes the occurrence starting at [instance] from a series whose DTSTART line is [dtStart]:
     * VALUE=DATE and its UTC date for an all-day series (Android keeps an all-day occurrence at its UTC midnight), the local
     * time with the TZID for a zoned one, else the UTC time. A TZID java.time does not know gives the UTC time.
     */
    fun exdateLineFor(dtStart: String, instance: Long): String {
        val params = dtStart.substringBefore(':').split(';').drop(1)
        val value = dtStart.substringAfter(':').trim()
        val tzid = params.firstOrNull { it.startsWith("TZID=", ignoreCase = true) }?.substringAfter('=')?.trim('"')
        val date = params.any { it.equals("VALUE=DATE", ignoreCase = true) } || Regex("\\d{8}").matches(value)
        return when {
            date -> "EXDATE;VALUE=DATE:" + ICalUtils.formatDate(instance)
            !tzid.isNullOrBlank() && !value.endsWith("Z") ->
                try {
                    "EXDATE;TZID=$tzid:" + ICalUtils.formatLocalTimestamp(instance, tzid)
                } catch (_: Exception) {
                    "EXDATE:" + ICalUtils.formatTimestamp(instance)
                }
            else -> "EXDATE:" + ICalUtils.formatTimestamp(instance)
        }
    }

    /** What became of a guest's request deleting a single edit ([editVerdict]). */
    enum class EditVerdict {
        /** Proton deleted the single edit and stored the exclusion in the guest's copy of the series. */
        TAKEN,
        /** The single edit is no longer on Proton (Code 2501). */
        GONE,
        /** Proton does not let this account change it (2011, 2026): asking again changes nothing. */
        REFUSED,
        /** Any other refusal: may pass on a later attempt, up to the deletions' three strikes. */
        REJECTED,
        /** About the connection or the session (ContactUploadRefusals.isTransient): sent again at the next sync. */
        RETRY
    }

    /**
     * The verdict on Proton's answer to the deletion of a guest's single edit: [httpCode], and [protonCode], the Code of the
     * answer's body (a success is Code 1000, as every single-event answer).
     */
    fun editVerdict(httpCode: Int, protonCode: Int?): EditVerdict = when {
        httpCode in 200..299 -> if (protonCode == null || protonCode == 1000 || protonCode == 1001) EditVerdict.TAKEN else EditVerdict.REJECTED
        me.proton.sync.contacts.ContactUploadRefusals.isTransient(httpCode, protonCode) -> EditVerdict.RETRY
        protonCode == 2501 -> EditVerdict.GONE
        protonCode == 2011 || protonCode == 2026 -> EditVerdict.REFUSED
        else -> EditVerdict.REJECTED
    }

    /**
     * Whether a cancelled single edit was cancelled on the phone ([rowFingerprint], the row's shared fingerprint now,
     * differs from [baseline], the one its last sync recorded), and not one Proton itself cancelled whose row the phone
     * marked as changed. Without a baseline (a mapping last written before 1.6.25) Proton's copy tells, where it was read
     * ([cancelledOnProton], 2.2.10): not cancelled there, the phone cancelled it. Not known: no.
     */
    fun cancelledOnPhone(rowFingerprint: String?, baseline: String?, cancelledOnProton: Boolean? = null): Boolean =
        if (baseline == null) cancelledOnProton == false else rowFingerprint != null && rowFingerprint != baseline

    /** The unfolded lines of [text]'s event (RFC 5545 3.1), without its BEGIN and END lines and any nested component. */
    private fun eventLines(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        val unfolded = ArrayList<String>()
        for (raw in text.split("\r\n", "\n", "\r")) {
            if ((raw.startsWith(" ") || raw.startsWith("\t")) && unfolded.isNotEmpty()) {
                unfolded[unfolded.size - 1] = unfolded[unfolded.size - 1] + raw.substring(1)
            } else if (raw.isNotBlank()) {
                unfolded.add(raw.trimEnd())
            }
        }
        val out = ArrayList<String>()
        var depth = 0
        for (line in unfolded) {
            val name = nameOf(line)
            if (name == "BEGIN" || name == "END") {
                val component = line.substringAfter(':').trim().uppercase()
                if (component == "VCALENDAR" || component == "VEVENT") continue
                if (name == "BEGIN") depth++ else if (depth > 0) depth--
                continue
            }
            if (depth == 0 && name != null) out.add(line)
        }
        return out
    }

    /** The upper-case name of a content line, or null for no property. */
    private fun nameOf(line: String): String? {
        val end = line.indexOfFirst { it == ':' || it == ';' }
        if (end <= 0) return null
        return line.substring(0, end).trim().uppercase().takeIf { n -> n.all { it in 'A'..'Z' || it in '0'..'9' || it == '-' } }
    }

    // ---- The provider ----

    /**
     * The cancelled occurrence rows of series row [seriesId] that wait for the upload: dirty, live, STATUS_CANCELED. Null
     * when they cannot be read.
     */
    fun readPending(provider: ContentProviderClient, seriesId: Long): List<Pending>? = try {
        provider.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(
                CalendarContract.Events._ID, CalendarContract.Events.ORIGINAL_INSTANCE_TIME,
                CalendarContract.Events.ORIGINAL_ALL_DAY, CalendarContract.Events._SYNC_ID, MARK_COLUMN
            ),
            "${CalendarContract.Events.ORIGINAL_ID} = ? AND ${CalendarContract.Events.STATUS} = ? AND " +
                "${CalendarContract.Events.DIRTY} = 1 AND ${CalendarContract.Events.DELETED} = 0",
            arrayOf(seriesId.toString(), CalendarContract.Events.STATUS_CANCELED.toString()),
            null
        )?.use { c ->
            buildList {
                while (c.moveToNext()) {
                    if (c.isNull(1)) continue
                    add(Pending(c.getLong(0), c.getLong(1), !c.isNull(2) && c.getInt(2) == 1, c.getString(3), c.getString(4) == MARK))
                }
            }
        }
    } catch (e: Exception) {
        null
    }

    /** One of the exclusions a guest's series keeps on the phone: its row, the occurrence's start, ORIGINAL_ALL_DAY. */
    data class Kept(val id: Long, val instance: Long, val allDay: Boolean)

    /**
     * The marked cancelled rows ([MARK_COLUMN]) of the series that is row [seriesRowId] and Proton's event [seriesProtonId]
     * in calendar [calendarId]: live, by either link (a calendar app sets ORIGINAL_ID, the provider fills the other). Null
     * when they cannot be read.
     */
    fun readKept(provider: ContentProviderClient, calendarId: Long, seriesRowId: Long, seriesProtonId: String): List<Kept>? = try {
        provider.query(
            CalendarContract.Events.CONTENT_URI,
            arrayOf(CalendarContract.Events._ID, CalendarContract.Events.ORIGINAL_INSTANCE_TIME, CalendarContract.Events.ORIGINAL_ALL_DAY),
            "${CalendarContract.Events.CALENDAR_ID} = ? AND (${CalendarContract.Events.ORIGINAL_ID} = ? OR " +
                "${CalendarContract.Events.ORIGINAL_SYNC_ID} = ?) AND ${CalendarContract.Events.STATUS} = ? AND " +
                "$MARK_COLUMN = ? AND ${CalendarContract.Events.DELETED} = 0",
            arrayOf(
                calendarId.toString(), seriesRowId.toString(), seriesProtonId,
                CalendarContract.Events.STATUS_CANCELED.toString(), MARK
            ),
            null
        )?.use { c ->
            buildList { while (c.moveToNext()) if (!c.isNull(1)) add(Kept(c.getLong(0), c.getLong(1), !c.isNull(2) && c.getInt(2) == 1)) }
        }
    } catch (e: Exception) {
        null
    }

    /**
     * The occurrences of a series this account was invited to that it deleted on the phone under a version before 2.2.10,
     * as an Events selection and its arguments (review finding R13-UPG-1): of the series that is row [seriesRowId] and
     * Proton's event [seriesProtonId] in calendar [calendarId], by either link, the live, clean, cancelled rows with an
     * occurrence and a title that carry neither a Proton id nor the mark ([MARK]). Those versions sent Proton the series'
     * answer alone for such a deletion and cleared the calendar app's row, which then read as one of the download's
     * placeholders: the first download that writes the series now would purge it, and the occurrence would show again.
     * The title tells the two apart: a calendar app's row has one (AOSP's DeleteEventHelper writes it, and the provider's
     * insert of an exception copies the series' values), the download's placeholders never had one (every version since
     * 1.2.47 writes them through CalendarMapper.buildExdateExceptionOps, which sets none), and they stay the download's to
     * purge. With [ids] (no more than 400), only those rows, for the mark's own update, which so leaves a row changed since
     * it was read. Rows a mapping names are left out by the caller. Pure.
     */
    fun olderOwn(calendarId: Long, seriesRowId: Long, seriesProtonId: String, ids: Collection<Long> = emptyList()): Pair<String, Array<String>> =
        "${CalendarContract.Events.CALENDAR_ID} = ? AND (${CalendarContract.Events.ORIGINAL_ID} = ? OR " +
            "${CalendarContract.Events.ORIGINAL_SYNC_ID} = ?) AND ${CalendarContract.Events.STATUS} = ? AND " +
            "${CalendarContract.Events.DELETED} = 0 AND ${CalendarContract.Events.DIRTY} = 0 AND " +
            "${CalendarContract.Events._SYNC_ID} IS NULL AND ($MARK_COLUMN IS NULL OR $MARK_COLUMN != ?) AND " +
            "${CalendarContract.Events.ORIGINAL_INSTANCE_TIME} IS NOT NULL AND " +
            "TRIM(COALESCE(${CalendarContract.Events.TITLE}, '')) != ''" +
            (if (ids.isEmpty()) "" else " AND ${CalendarContract.Events._ID} IN (${ids.joinToString(",") { "?" }})") to
            arrayOf(calendarId.toString(), seriesRowId.toString(), seriesProtonId, CalendarContract.Events.STATUS_CANCELED.toString(), MARK) +
            ids.map { it.toString() }

    /**
     * Marks rows [ids] of [olderOwn]'s selection for the same series as the guest's own exclusions, as the sync adapter of
     * [account], with that selection in the update: a row restored, deleted or given an id since it was read stays as it is.
     * Returns how many. Throws when the provider refuses.
     */
    fun markOlderOwn(provider: ContentProviderClient, account: Account, calendarId: Long, seriesRowId: Long, seriesProtonId: String, ids: Collection<Long>): Int {
        val values = ContentValues().apply { put(MARK_COLUMN, MARK) }
        var done = 0
        for (chunk in ids.chunked(400)) {
            val (selection, args) = olderOwn(calendarId, seriesRowId, seriesProtonId, chunk)
            done += provider.update(SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), values, selection, args)
        }
        return done
    }

    /** Mark rows [ids] as the guest's own exclusions, as the sync adapter of [account] (their dirty flag is left). Returns how many. */
    fun mark(provider: ContentProviderClient, account: Account, ids: Collection<Long>): Int {
        if (ids.isEmpty()) return 0
        val values = ContentValues().apply { put(MARK_COLUMN, MARK) }
        var done = 0
        for (chunk in ids.chunked(400)) {
            done += provider.update(
                SyncUtils.asCallerSyncAdapter(CalendarContract.Events.CONTENT_URI, account), values,
                "${CalendarContract.Events._ID} IN (${chunk.joinToString(",") { "?" }})",
                chunk.map { it.toString() }.toTypedArray()
            )
        }
        return done
    }
}
